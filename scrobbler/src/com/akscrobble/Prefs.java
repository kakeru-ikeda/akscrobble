package com.akscrobble;

import android.content.Context;
import android.content.SharedPreferences;

import com.akscrobble.core.Sources;

public final class Prefs {
    public static final String SESSION_KEY = "session_key";
    public static final String SESSION_API_KEY = "session_api_key";
    public static final String USER_NAME = "user_name";
    public static final String LEGACY_API_KEY = "api_key";
    public static final String LEGACY_API_SECRET = "api_secret";
    public static final String SANITIZE_CONFIG = "sanitize_config";
    public static final String SANITIZE_ENABLED = "sanitize_enabled";
    public static final String DISABLED_RULES = "disabled_rules";
    public static final String AUTH_INVALID = "auth_invalid";
    /** AUTH_INVALID を立てた時点の認証情報の指紋。異なれば再挑戦してよい。 */
    public static final String AUTH_INVALID_FOR = "auth_invalid_for";
    public static final String SIGNER_UNAVAILABLE = "signer_unavailable";
    public static final String SERVICE_PROBLEM = "service_problem";
    public static final String SERVICE_ENABLED = "service_enabled";
    public static final String REMOTE_ENABLED = "remote_enabled";
    public static final String REMOTE_PORT = "remote_port";
    public static final String REMOTE_CLIENTS = "remote_clients";
    public static final String LANGUAGE = "language";
    public static final String LAST_SENT_AT = "last_sent_at";
    public static final String SETUP_DISMISSED = "setup_dismissed";
    public static final String MIGRATION_NOTICE = "migration_notice";
    public static final String MIGRATED_SCROBSIGN = "migrated_scrobsign";
    public static final String CONFIG_SCRUBBED = "config_scrubbed";

    public static String sourceEnabledKey(String pkg) {
        return Sources.prefKey(pkg);
    }

    private final SharedPreferences preferences;

    public Prefs(Context context) {
        preferences = context.getSharedPreferences("aks", Context.MODE_PRIVATE);
    }

    public String getString(String key) {
        return preferences.getString(key, "");
    }

    public void putString(String key, String value) {
        preferences.edit().putString(key, value).apply();
    }

    public boolean getBoolean(String key) {
        return preferences.getBoolean(key,
                SANITIZE_ENABLED.equals(key) || key.startsWith(Sources.PREF_PREFIX));
    }

    public void putBoolean(String key, boolean value) {
        preferences.edit().putBoolean(key, value).apply();
    }

    public int getInt(String key, int fallback) {
        return preferences.getInt(key, fallback);
    }

    public void putInt(String key, int value) {
        preferences.edit().putInt(key, value).apply();
    }

    public long getLong(String key) {
        return preferences.getLong(key, 0L);
    }

    public void putLong(String key, long value) {
        preferences.edit().putLong(key, value).apply();
    }

    public void remove(String... keys) {
        SharedPreferences.Editor editor = preferences.edit();
        for (String key : keys) editor.remove(key);
        editor.apply();
    }

    private Prefs() {
        throw new AssertionError();
    }
}
