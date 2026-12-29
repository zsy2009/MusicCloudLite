package org.musiccloud.lite;

import org.json.JSONObject;

import java.util.regex.Pattern;

/** access / refresh 双令牌；只存在于内存和 Keystore 加密存储中。 */
final class Tokens {
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9._-]{1,8192}");

    final String access;
    final String refresh;

    Tokens(String access, String refresh) {
        this.access = access;
        this.refresh = refresh;
    }

    static Tokens parse(JSONObject object) {
        if (object == null) return null;
        String access = Json.text(object, "access_token");
        String refresh = Json.text(object, "refresh_token");
        if (!FORMAT.matcher(access).matches() || !FORMAT.matcher(refresh).matches()) return null;
        return new Tokens(access, refresh);
    }

    String serialize() {
        JSONObject object = new JSONObject();
        try {
            object.put("access_token", access);
            object.put("refresh_token", refresh);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
        return object.toString();
    }
}
