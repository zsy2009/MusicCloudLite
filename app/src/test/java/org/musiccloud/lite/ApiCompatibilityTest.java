package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.os.Build;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.io.File;
import java.lang.reflect.Modifier;

/**
 * 最低支持版本（API 26）与较新系统（API 35）的冒烟测试：登录页可加载、离线索引可创建、服务类保持 public。
 * 核心业务与边界主要在 API 28（Android 9 目标设备）上执行。
 */
@RunWith(RobolectricTestRunner.class)
public class ApiCompatibilityTest {
    private static final long OWNER = 99;

    @After
    public void tearDown() {
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        if (RuntimeEnvironment.getApplication() != null) {
            deleteRecursively(CacheStorage.ownerDirectory(RuntimeEnvironment.getApplication(), OWNER));
            RuntimeEnvironment.getApplication().deleteDatabase("lite_cache.db");
        }
    }

    @Test
    @Config(sdk = 26)
    public void minimumSupportedApi26LaunchesLoginAndCreatesStore() {
        smoke("26");
    }

    @Test
    @Config(sdk = 35)
    public void newerApi35LaunchesLoginAndCreatesStore() {
        smoke("35");
    }

    private void smoke(String expected) {
        Context app = RuntimeEnvironment.getApplication();
        assertEquals(expected, Integer.toString(Build.VERSION.SDK_INT));
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        app.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit();
        app.getSharedPreferences("lite_auth", Context.MODE_PRIVATE).edit().clear().commit();
        ApiClient.setForTests(new ApiClient(new MemoryVault()));

        assertTrue(Modifier.isPublic(PlaybackService.class.getModifiers()));
        assertTrue(Modifier.isPublic(DownloadService.class.getModifiers()));

        DownloadStore store = DownloadStore.get(app);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL));
        assertEquals("original", store.find(OWNER, 101, "original").quality);
        store.deleteAll(OWNER);

        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        try {
            MainActivity activity = controller.get();
            assertNotNull("登录页应在该 API 级别正常加载", activity.findViewById(R.id.loginUsername));
            assertNotNull(activity.findViewById(R.id.loginButton));
            assertFalse("空会话不应进入首页", activity.findViewById(R.id.songList) != null);
        } finally {
            controller.pause().stop().destroy();
        }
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

    private static final class MemoryVault implements SessionVault {
        @Override
        public Tokens readTokens() {
            return null;
        }

        @Override
        public long readUserId() {
            return 0;
        }

        @Override
        public String readUsername() {
            return "";
        }

        @Override
        public void saveSession(Tokens tokens, long userId, String username) { }

        @Override
        public void saveTokens(Tokens tokens) { }

        @Override
        public void saveProfile(long userId, String username) { }

        @Override
        public void clear() { }
    }
}
