package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 直接验证 LiteDataSource：MediaItem URI 中不含 token，数据源动态注入 token；
 * 首次播放 200 全量，拖动定位携带显式 Range 并返回正确字节；503/本地缓存路径也在此覆盖。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class LiteDataSourceTest {
    private static final String BASE = "http://127.0.0.1:18080/";

    private Context app;
    private ApiClient api;
    private File localFile;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        Assume.assumeTrue("需要先启动 python tools/mock_server.py --port 18080", serverReachable());
        app = RuntimeEnvironment.getApplication();
        MemoryVault vault = new MemoryVault();
        api = new ApiClient(vault);
        api.signIn("lite", "test1234");
        localFile = new File(app.getFilesDir(), "lite-datasource-test.flac");
    }

    @After
    public void tearDown() {
        if (localFile != null) localFile.delete();
    }

    @Test
    public void streamsWholeFileThenRangeAndReportsActualQualityWithGeneration() throws Exception {
        AtomicInteger callbackGeneration = new AtomicInteger(-1);
        AtomicLong callbackSong = new AtomicLong(-1);
        AtomicReference<String> callbackQuality = new AtomicReference<>("");
        DataSource.Factory factory = new LiteDataSource.Factory(api, app, (generation, songId, quality) -> {
            callbackGeneration.set(generation);
            callbackSong.set(songId);
            callbackQuality.set(quality);
        });

        URL fullUri = api.streamUri(101, "original", 7);
        assertTrue(!fullUri.toString().contains("token="));
        DataSource full = factory.createDataSource();
        try {
            long length = full.open(new DataSpec.Builder().setUri(Uri.parse(fullUri.toString())).build());
            assertEquals(494_600, length);
            byte[] all = readAll(full);
            assertEquals(494_600, all.length);
            assertEquals("fLaC", new String(all, 0, 4, StandardCharsets.US_ASCII));
            assertEquals(7, callbackGeneration.get());
            assertEquals(101, callbackSong.get());
            assertEquals("original", callbackQuality.get());
            assertEquals(fullUri.toString(), full.getUri().toString());

            // 第二次打开同一实例前会 close 上一个连接；拖动定位显式带 Range 结束端。
            DataSource ranged = factory.createDataSource();
            try {
                long rangedLength = ranged.open(new DataSpec.Builder()
                        .setUri(Uri.parse(api.streamUri(101, "original", 8).toString()))
                        .setPosition(1024)
                        .setLength(1024)
                        .build());
                assertEquals(1024, rangedLength);
                byte[] part = readAll(ranged);
                assertEquals(1024, part.length);
                assertEquals(all[1024], part[0]);
                assertEquals(all[2047], part[1023]);
                assertEquals(8, callbackGeneration.get());
            } finally {
                ranged.close();
            }
        } finally {
            full.close();
        }
    }

    @Test
    public void propagates503AndReadsLocalCacheWithFileDataSource() throws Exception {
        DataSource.Factory factory = new LiteDataSource.Factory(api, app, (generation, songId, quality) -> { });
        DataSource failing = factory.createDataSource();
        try {
            failing.open(new DataSpec.Builder()
                    .setUri(Uri.parse(api.streamUri(105, "high", 9).toString())).build());
            fail("105 high 应返回 503");
        } catch (HttpStatusException expected) {
            assertEquals(503, expected.status);
            assertEquals("所选音质暂不可用，请稍后重试或切换原声。", ApiClient.describe(expected));
        } finally {
            failing.close();
        }

        byte[] expected = "hello-lite-cache".getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream output = new FileOutputStream(localFile)) {
            output.write(expected);
        }
        DataSource local = factory.createDataSource();
        try {
            long length = local.open(new DataSpec.Builder().setUri(Uri.fromFile(localFile)).build());
            assertEquals(expected.length, length);
            assertBytes(expected, readAll(local));
            assertEquals(Uri.fromFile(localFile), local.getUri());
            assertEquals(C.RESULT_END_OF_INPUT, local.read(new byte[8], 0, 8));
        } finally {
            local.close();
        }
    }

    private static byte[] readAll(DataSource source) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = source.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            if (read > 0) output.write(buffer, 0, read);
        }
        return output.toByteArray();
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

    private static void assertBytes(byte[] expected, byte[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] != actual[i]) fail("字节不一致 @" + i);
        }
    }

    private static final class MemoryVault implements SessionVault {
        private Tokens tokens;
        private long userId;
        private String username = "";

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
