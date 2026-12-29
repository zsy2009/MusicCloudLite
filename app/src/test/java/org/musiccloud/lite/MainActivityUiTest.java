package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Binder;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.function.BooleanSupplier;

/**
 * 用 Robolectric + tools/mock_server.py 跑真实 Activity 流程：登录失败/成功、曲库、搜索、缓存页开关、退出登录。
 * 不依赖 AndroidKeyStore：测试向 ApiClient 注入内存会话；模拟器无法启动时仍能覆盖 UI 与网络协作。
 *
 * 需要先启动：python tools/mock_server.py --port 18080
 * 然后：gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ --tests '*MainActivityUiTest'
 * 其它构建地址会自动跳过。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class MainActivityUiTest {
    private static final String BASE = "http://127.0.0.1:18080/";

    private Context app;
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private MemoryVault vault;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        Assume.assumeTrue("需要先启动 python tools/mock_server.py --port 18080", serverReachable());
        app = RuntimeEnvironment.getApplication();
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        cleanLocalState();
        vault = new MemoryVault();
        ApiClient.setForTests(new ApiClient(vault));
        // 用占位 Binder 接管播放服务绑定：UI 流程中不真正创建 ExoPlayer / 前台服务。
        Shadows.shadowOf((android.app.Application) app).setComponentNameAndServiceForBindService(
                new ComponentName(app, PlaybackService.class), new Binder());
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        idle();
    }

    @After
    public void tearDown() {
        try {
            if (controller != null) controller.pause().stop().destroy();
        } catch (RuntimeException ignored) {
            // 测试异常退出时清理失败不影响结果。
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        if (app != null) cleanLocalState();
    }

    @Test
    public void loginLibrarySearchCacheOverlayAndLogoutWorkEndToEnd() throws Exception {
        // 1) 登录页校验与真实错误文案
        EditText username = activity.findViewById(R.id.loginUsername);
        EditText password = activity.findViewById(R.id.loginPassword);
        TextView error = activity.findViewById(R.id.loginError);
        TextView loginButton = activity.findViewById(R.id.loginButton);
        assertNotNull(username);
        assertNotNull(password);
        loginButton.performClick();
        idle();
        assertEquals(View.VISIBLE, error.getVisibility());
        assertEquals("请输入用户名", error.getText().toString());

        username.setText("lite");
        password.setText("wrong-password");
        loginButton.performClick();
        waitFor(() -> error.getVisibility() == View.VISIBLE && error.getText().toString().contains("用户名或密码错误"));
        assertNotNull("登录失败后仍应停留在登录页", activity.findViewById(R.id.loginUsername));
        assertNull("登录失败不应进入首页", activity.findViewById(R.id.songList));
        assertFalse(vault.hasSession());

        // 2) 成功登录 → 曲库 8 首
        password.setText("test1234");
        loginButton.performClick();
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 8;
        });
        assertTrue(vault.hasSession());
        assertEquals(42, vault.userId);
        ListView list = activity.findViewById(R.id.songList);
        assertNotNull(list);
        TextView homeSubtitle = activity.findViewById(R.id.homeSubtitle);
        assertTrue(homeSubtitle.getText().toString().contains("全部歌曲 · 8 首"));
        assertEquals(View.GONE, activity.findViewById(R.id.offlineBanner).getVisibility());
        assertEquals(View.GONE, activity.findViewById(R.id.homeState).getVisibility());

        // 3) 列表行绑定（标题、歌手、封面任务启动）
        View firstRow = list.getAdapter().getView(0, null, list);
        TextView rowTitle = firstRow.findViewById(R.id.songTitle);
        TextView rowSubtitle = firstRow.findViewById(R.id.songSubtitle);
        assertEquals("晨雾", rowTitle.getText().toString());
        assertTrue(rowSubtitle.getText().toString().contains("林间电台"));
        assertNotNull(firstRow.findViewById(R.id.songDownload));
        assertNotNull(firstRow.findViewById(R.id.songCached));

        // 4) 本地搜索
        EditText search = activity.findViewById(R.id.searchInput);
        ImageButton clear = activity.findViewById(R.id.searchClear);
        search.setText("林间");
        idle();
        waitFor(() -> list.getAdapter().getCount() == 3);
        assertEquals("找到 3 首", homeSubtitle.getText().toString());
        assertEquals(View.VISIBLE, clear.getVisibility());
        search.setText("没有这首歌");
        idle();
        waitFor(() -> activity.findViewById(R.id.homeState).getVisibility() == View.VISIBLE
                && activity.findViewById(R.id.homeStateTitle) != null
                && ((TextView) activity.findViewById(R.id.homeStateTitle)).getText().toString().equals("没有找到匹配的歌曲"));
        clear.performClick();
        idle();
        waitFor(() -> list.getAdapter().getCount() == 8);

        // 5) 缓存页：初始为空、可打开可关闭
        activity.findViewById(R.id.homeCache).performClick();
        idle();
        ListView cacheList = activity.findViewById(R.id.cacheList);
        assertNotNull("缓存页应已打开", cacheList);
        waitFor(() -> activity.findViewById(R.id.cacheEmpty) != null
                && activity.findViewById(R.id.cacheEmpty).getVisibility() == View.VISIBLE);
        assertEquals(0, cacheList.getAdapter().getCount());
        assertFalse(activity.findViewById(R.id.cacheClear).isEnabled());
        activity.findViewById(R.id.cacheBack).performClick();
        idle();
        assertNull("缓存页关闭后应移除视图", activity.findViewById(R.id.cacheList));
        assertNotNull("关闭缓存页后应回到曲库", activity.findViewById(R.id.songList));

        // 6) 退出登录确认 → 回到登录页并预填用户名
        activity.findViewById(R.id.homeLogout).performClick();
        idle();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("应弹出退出确认框", dialog);
        assertTrue(dialog.isShowing());
        Button positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        assertNotNull(positive);
        positive.performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.loginUsername) != null);
        assertNull(activity.findViewById(R.id.songList));
        assertEquals("lite", ((EditText) activity.findViewById(R.id.loginUsername)).getText().toString());
        assertFalse(vault.hasSession());
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void waitFor(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 400; i++) {
            idle();
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("等待界面状态超时");
    }

    private void cleanLocalState() {
        app.deleteDatabase("lite_cache.db");
        deleteRecursively(new File(app.getFilesDir(), "audio_cache"));
        deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit();
        app.getSharedPreferences("lite_auth", Context.MODE_PRIVATE).edit().clear().commit();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        file.delete();
    }

    private static boolean serverReachable() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(BASE + "api/songs").openConnection();
            connection.setConnectTimeout(1_500);
            connection.setReadTimeout(1_500);
            connection.setInstanceFollowRedirects(false);
            return connection.getResponseCode() == 401;
        } catch (IOException unavailable) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static final class MemoryVault implements SessionVault {
        Tokens tokens;
        long userId;
        String username = "";

        boolean hasSession() {
            return tokens != null && userId > 0;
        }

        @Override
        public Tokens readTokens() {
            return tokens;
        }

        @Override
        public long readUserId() {
            return userId;
        }

        @Override
        public String readUsername() {
            return username;
        }

        @Override
        public void saveSession(Tokens tokens, long userId, String username) {
            this.tokens = tokens;
            this.userId = userId;
            this.username = username;
        }

        @Override
        public void saveTokens(Tokens tokens) {
            this.tokens = tokens;
        }

        @Override
        public void saveProfile(long userId, String username) {
            this.userId = userId;
            this.username = username;
        }

        @Override
        public void clear() {
            tokens = null;
            userId = 0;
            username = "";
        }
    }
}
