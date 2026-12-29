package org.musiccloud.lite;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 写入提交的安全性回归：同名最终文件已存在时（例如旧版误标 original 的低音质缓存仍占用同一路径），
 * 新原声必须换用不冲突的名称，绝不能删除/覆盖旧文件。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class CacheFilesSafetyTest {
    private static final long OWNER = 42;
    private Context app;
    private File ownerDir;

    @Before
    public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        DownloadStore.resetForTests();
        ownerDir = CacheStorage.ownerDirectory(app, OWNER);
        deleteRecursively(ownerDir);
        CacheStorage.ensureOwnerDirectory(app, OWNER);
    }

    @After
    public void tearDown() {
        DownloadStore.resetForTests();
        if (ownerDir != null) deleteRecursively(ownerDir);
    }

    @Test
    public void internalCommitKeepsExistingSameNameFileAndUsesUniqueFinalName() throws Exception {
        File legacy = new File(ownerDir, "101_original.flac");
        byte[] legacyBytes = "legacy-low-quality-cache-must-stay".getBytes(StandardCharsets.UTF_8);
        Files.write(legacy.toPath(), legacyBytes);

        byte[] freshBytes = new byte[8192];
        for (int i = 0; i < freshBytes.length; i++) freshBytes[i] = (byte) (i * 31 + 7);
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, CacheLocation.INTERNAL, 101,
                "audio/flac", null);
        String finalPath;
        try {
            writer.outputStream().write(freshBytes);
            finalPath = writer.commit(freshBytes.length);
        } catch (Exception failure) {
            writer.discard();
            throw failure;
        }

        assertNotEquals("新文件不得复用旧缓存占用的路径", legacy.getAbsolutePath(), finalPath);
        assertTrue("冲突时应生成带序号的最终名称：" + finalPath,
                finalPath.endsWith("101_original_2.flac"));
        assertArrayEquals("旧缓存文件内容必须保持不变", legacyBytes, Files.readAllBytes(legacy.toPath()));
        File fresh = new File(finalPath);
        assertTrue(fresh.isFile());
        assertEquals(freshBytes.length, fresh.length());
        assertArrayEquals("新原声文件内容应完整", freshBytes, Files.readAllBytes(fresh.toPath()));
        assertEquals("提交后不应残留 .part", 0, countPartials());
    }

    private int countPartials() {
        File[] files = ownerDir.listFiles();
        int count = 0;
        if (files != null) {
            for (File file : files) {
                if (file.getName().endsWith(".part")) count++;
            }
        }
        return count;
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
}
