package cn.xianhua.pocketkit.llm;

import org.json.JSONObject;

/**
 * Package-private {@code org.json} helpers that behave consistently on both Android's built-in
 * {@code org.json} and the host JVM {@code org.json:json} library.
 *
 * <p>On Android, {@link JSONObject#optString(String, String)} returns the literal string
 * {@code "null"} when a field is explicitly {@code null} in JSON; {@link #optNullableString}
 * avoids that pitfall.
 */
final class JsonSupport {

    private JsonSupport() {
    }

    static String optNullableString(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object value = obj.opt(key);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        return String.valueOf(value);
    }

    static int optInt(JSONObject obj, String key, int fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        return obj.optInt(key, fallback);
    }

    static long optLong(JSONObject obj, String key, long fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        return obj.optLong(key, fallback);
    }
}
