package com.fluxer.translator;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import de.robv.android.xposed.XSharedPreferences;

/**
 * Runtime configuration shared between the SettingsActivity (module process)
 * and the injected code running inside com.fluxer.
 *
 * LSPosed makes the module's preferences readable from the hooked process.
 * Reads are cached for a short time so we don't hit the disk on every message.
 */
public final class Config {

    private static final String TAG = "FluxerTransCfg";
    private static final String PREF_NAME = "settings";
    private static final long CACHE_MS = 1500L;

    // In the module process we MUST use a plain SharedPreferences: XSharedPreferences
    // is only wired up by LSPosed inside hooked (target) processes, so inside our own
    // process it silently reads defaults and never sees settings saved by the UI.
    private static SharedPreferences sPrefs;
    private static boolean sUseXPrefs;
    private static long sLastReload = 0L;

    private static boolean sEnabled = true;
    private static String sTargetLang = "zh-CN";
    private static String sEngine = "index-translate";
    private static String sCustomEndpoint = "";
    private static boolean sShowOriginal = true;
    private static boolean sTranslateOwn = false;
    private static int sMinLen = 2;
    private static int sTheme = 0; // 0=system, 1=light, 2=dark
    // When the user switches theme from the result dialog we apply it in memory
    // immediately (works in every process). -1 means "follow the persisted value".
    private static volatile int sThemeOverride = -1;

    private Config() {}

    /**
     * Bind Config to the module process's own preferences. Must be called early
     * from components running in com.fluxer.translator (SettingsActivity,
     * FluxerA11yService) so reads see exactly what the settings UI writes.
     */
    public static void init(Context context) {
        if (context == null) return;
        try {
            SharedPreferences p = context.getApplicationContext()
                    .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            synchronized (Config.class) {
                sPrefs = p;
                sUseXPrefs = false;
                sLastReload = 0L;
            }
        } catch (Throwable t) {
            Log.d(TAG, "init failed: " + t.getMessage());
        }
    }

    private static synchronized void reloadIfNeeded() {
        long now = System.currentTimeMillis();
        if (sPrefs != null && now - sLastReload < CACHE_MS) return;
        sLastReload = now;
        try {
            if (sPrefs == null) {
                // Hooked process fallback: LSPosed bridges the module's prefs here.
                sPrefs = new XSharedPreferences(BuildConfig.APPLICATION_ID, PREF_NAME);
                sUseXPrefs = true;
            }
            if (sUseXPrefs) ((XSharedPreferences) sPrefs).reload();
            sEnabled = sPrefs.getBoolean("enabled", true);
            sTargetLang = sPrefs.getString("target_lang", "zh-CN");
            sEngine = sPrefs.getString("engine", "index-translate");
            sCustomEndpoint = sPrefs.getString("custom_endpoint", "");
            sShowOriginal = sPrefs.getBoolean("show_original", true);
            sTranslateOwn = sPrefs.getBoolean("translate_own", false);
            sMinLen = sPrefs.getInt("min_len", 2);
            sTheme = sPrefs.getInt("theme", 0);
        } catch (Throwable t) {
            // Running outside LSPosed / prefs not readable yet: keep defaults.
            Log.d(TAG, "config reload failed: " + t.getMessage());
        }
    }

    public static boolean enabled() { reloadIfNeeded(); return sEnabled; }

    /**
     * Toggle the whole translation feature on/off from the on-screen switch.
     *
     * The in-memory value is updated first so the change is instant in this
     * process (the accessibility service / module process). We then persist it
     * so the injected com.fluxer process sees it through XSharedPreferences on
     * its next reload (<= CACHE_MS), and so the choice survives an app restart.
     */
    public static void setEnabled(boolean enabled, Context context) {
        sEnabled = enabled;
        // Keep the cached value in sync so a reload within the cache window
        // cannot revert the just-toggled state.
        sLastReload = System.currentTimeMillis();
        if (context == null) return;
        try {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean("enabled", enabled).apply();
        } catch (Throwable t) {
            Log.d(TAG, "setEnabled persist failed: " + t.getMessage());
        }
    }

    public static String targetLang() { reloadIfNeeded(); return sTargetLang; }
    public static String engine() { reloadIfNeeded(); return sEngine; }
    public static String customEndpoint() { reloadIfNeeded(); return sCustomEndpoint; }
    public static boolean showOriginal() { reloadIfNeeded(); return sShowOriginal; }
    public static boolean translateOwn() { reloadIfNeeded(); return sTranslateOwn; }
    public static int minLen() { reloadIfNeeded(); return sMinLen; }

    public static int theme() {
        if (sThemeOverride >= 0) return sThemeOverride;
        reloadIfNeeded();
        return sTheme;
    }

    /**
     * Switch theme from the translation result dialog.
     *
     * The override makes the change instant in whichever process hosts the
     * dialog. With a module-process context we also persist it to the shared
     * settings file so the choice survives restarts and shows in Settings.
     */
    public static void setTheme(int theme, Context context) {
        sThemeOverride = theme;
        sTheme = theme;
        sLastReload = System.currentTimeMillis();
        if (context == null) return;
        try {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putInt("theme", theme).apply();
        } catch (Throwable t) {
            Log.d(TAG, "setTheme persist failed: " + t.getMessage());
        }
    }

    /** Force a fresh read on the next access (used after saving settings). */
    public static void invalidate() {
        sThemeOverride = -1;
        sLastReload = 0L;
        if (sUseXPrefs && sPrefs != null) {
            try { ((XSharedPreferences) sPrefs).reload(); } catch (Throwable ignored) {
            }
        }
    }
}
