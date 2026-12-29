package org.musiccloud.lite;

import org.json.JSONObject;

/** 对服务端可能返回 null 的字段做统一兜底。 */
final class Json {
    private Json() { }

    static String text(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return "";
        return object.optString(key, "");
    }
}
