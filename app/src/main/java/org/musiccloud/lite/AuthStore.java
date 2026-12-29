package org.musiccloud.lite;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 登录令牌用 AndroidKeyStore 的 AES-GCM 加密后保存到 SharedPreferences。
 * 不保存密码；allowBackup=false，令牌不会进入系统备份。
 */
final class AuthStore implements SessionVault {
    private static final String PREFS = "lite_auth";
    private static final String ENTRY = "session";
    private static final String USER_ID = "user_id";
    private static final String USERNAME = "username";
    private static final String ALIAS = "musiccloudlite.session.v1";
    private static final int IV_BYTES = 12;

    private final SharedPreferences preferences;

    AuthStore(Context context) {
        preferences = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @Override
    public synchronized Tokens readTokens() {
        String saved = preferences.getString(ENTRY, "");
        if (saved.isEmpty()) return null;
        try {
            ByteBuffer input = ByteBuffer.wrap(Base64.decode(saved, Base64.NO_WRAP));
            byte[] iv = new byte[IV_BYTES];
            input.get(iv);
            byte[] encrypted = new byte[input.remaining()];
            input.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, iv));
            JSONObject payload = new JSONObject(new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8));
            Tokens tokens = Tokens.parse(payload);
            if (tokens == null) throw new GeneralSecurityException("Invalid session payload");
            return tokens;
        } catch (GeneralSecurityException | IOException | org.json.JSONException | RuntimeException error) {
            // 密钥失效或数据损坏时只丢弃令牌；缓存音频按账号隔离，仍留在磁盘上。
            preferences.edit().remove(ENTRY).apply();
            return null;
        }
    }

    @Override
    public synchronized long readUserId() {
        return preferences.getLong(USER_ID, 0);
    }

    @Override
    public synchronized String readUsername() {
        return preferences.getString(USERNAME, "");
    }

    @Override
    public synchronized void saveSession(Tokens tokens, long userId, String username) throws IOException {
        byte[] encrypted = encrypt(tokens);
        boolean saved = preferences.edit()
                .putString(ENTRY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putLong(USER_ID, userId)
                .putString(USERNAME, username == null ? "" : username)
                .commit();
        if (!saved) throw new IOException("无法保存登录状态，请重试。");
    }

    @Override
    public synchronized void saveTokens(Tokens tokens) throws IOException {
        byte[] encrypted = encrypt(tokens);
        if (!preferences.edit().putString(ENTRY, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()) {
            throw new IOException("无法更新登录状态，请重试。");
        }
    }

    @Override
    public synchronized void saveProfile(long userId, String username) {
        preferences.edit().putLong(USER_ID, userId).putString(USERNAME, username == null ? "" : username).apply();
    }

    @Override
    public synchronized void clear() {
        preferences.edit().clear().apply();
    }

    private static byte[] encrypt(Tokens tokens) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES) throw new IOException("Unexpected keystore IV length");
            byte[] encrypted = cipher.doFinal(tokens.serialize().getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array();
        } catch (GeneralSecurityException | RuntimeException error) {
            throw new IOException("无法加密登录状态，请重试。", error);
        }
    }

    private static SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey existing) return existing;
        if (!create) throw new GeneralSecurityException("Session key missing");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
