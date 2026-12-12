package com.fluxer.translator;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Watches Fluxer's Activity lifecycle and broadcasts foreground/background
 * state to FluxerA11yService, so the floating translation switch is shown only
 * while the user is actually inside Fluxer (never on the home screen or in
 * another app).
 *
 * Runs in the injected com.fluxer process; the a11y service runs in the module
 * process, so they communicate via an explicit broadcast (same pattern as the
 * tap dispatcher).
 */
public final class ForegroundWatcher {

    public static final String ACTION_FOREGROUND = "com.fluxer.translator.FOREGROUND";
    public static final String EXTRA_FOREGROUND = "fg";

    private static final String TAG = "FluxerTrans";
    private static final String TARGET = "com.fluxer";
    private static volatile boolean sInstalled = false;

    private ForegroundWatcher() {}

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled) return;
        synchronized (ForegroundWatcher.class) {
            if (sInstalled) return;
            sInstalled = true;
            try {
                XC_MethodHook lifecycle = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof Activity)) return;
                            Context ctx = (Context) param.thisObject;
                            // Only Fluxer's own activities drive the switch.
                            if (!TARGET.equals(ctx.getPackageName())) return;
                            boolean foreground = "onResume".equals(param.method.getName());
                            broadcast(ctx, foreground);
                        } catch (Throwable ignored) {
                        }
                    }
                };
                XposedHelpers.findAndHookMethod(Activity.class, "onResume", lifecycle);
                XposedHelpers.findAndHookMethod(Activity.class, "onPause", lifecycle);
                Log.i(TAG, "foreground watcher installed");
            } catch (Throwable t) {
                Log.w(TAG, "foreground watcher install failed: " + t);
            }
        }
    }

    private static void broadcast(Context ctx, boolean foreground) {
        try {
            Intent i = new Intent(ACTION_FOREGROUND);
            i.setPackage("com.fluxer.translator"); // explicit -> not a hidden broadcast
            i.putExtra(EXTRA_FOREGROUND, foreground);
            ctx.sendBroadcast(i);
            Log.d(TAG, "fluxer foreground=" + foreground);
        } catch (Throwable t) {
            Log.w(TAG, "foreground broadcast: " + t);
        }
    }
}
