package org.musiccloud.lite;

/** SharedPreferences 名称与键，避免 UI / 服务各写一套字符串。 */
final class Prefs {
    static final String FILE = "lite_prefs";
    static final String QUALITY = "quality";
    static final String USERNAME = "last_username";
    static final String NOTIFICATIONS_ASKED = "notifications_asked";
    static final String CACHE_LOCATION_PREFIX = "cache_location_";

    private Prefs() { }
}
