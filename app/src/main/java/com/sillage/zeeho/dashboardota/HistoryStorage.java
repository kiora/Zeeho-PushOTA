package com.sillage.zeeho.dashboardota;

import android.content.SharedPreferences;

/** Clear operation and validation history, retaining the firmware name and connection preferences. */
public final class HistoryStorage {
    private HistoryStorage() {}
    public static boolean clear(SharedPreferences preferences) {
        try { return preferences.edit().remove("result").remove("log").remove("info").commit(); }
        catch (RuntimeException error) { return false; }
    }
}
