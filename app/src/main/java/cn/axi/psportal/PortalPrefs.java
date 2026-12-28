package cn.axi.psportal;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Device-protected SharedPreferences so settings work reliably even during direct boot.
 */
final class PortalPrefs {
    private static final String PREF_NAME = "portal_console_prefs";
    private static final String KEY_AUTO_WIFI_ADB = "auto_wifi_adb";
    private static final String KEY_SCREEN_TIMEOUT_MS = "screen_timeout_ms";
    private static final String KEY_APP_SORT_MODE = "app_sort_mode";

    static final int APP_SORT_RECENT = 0;
    static final int APP_SORT_INSTALL_TIME = 1;
    static final int APP_SORT_NAME = 2;

    private PortalPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        Context storageContext = context.createDeviceProtectedStorageContext();
        return storageContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    static boolean isAutoWifiAdbEnabled(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_WIFI_ADB, true);
    }

    static void setAutoWifiAdbEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_WIFI_ADB, enabled).apply();
    }

    static int getPreferredScreenTimeoutMs(Context context) {
        return prefs(context).getInt(KEY_SCREEN_TIMEOUT_MS, 300_000);
    }

    static void setPreferredScreenTimeoutMs(Context context, int timeoutMs) {
        prefs(context).edit().putInt(KEY_SCREEN_TIMEOUT_MS, timeoutMs).apply();
    }

    static int getAppSortMode(Context context) {
        int mode = prefs(context).getInt(KEY_APP_SORT_MODE, APP_SORT_RECENT);
        if (mode < APP_SORT_RECENT || mode > APP_SORT_NAME) {
            return APP_SORT_RECENT;
        }
        return mode;
    }

    static void setAppSortMode(Context context, int sortMode) {
        prefs(context).edit().putInt(KEY_APP_SORT_MODE, sortMode).apply();
    }

    static int nextAppSortMode(int current) {
        return (current + 1) % 3;
    }

    static String getAppSortLabel(int sortMode) {
        switch (sortMode) {
            case APP_SORT_INSTALL_TIME:
                return "Install time";
            case APP_SORT_NAME:
                return "Name";
            case APP_SORT_RECENT:
            default:
                return "Recently used";
        }
    }
}
