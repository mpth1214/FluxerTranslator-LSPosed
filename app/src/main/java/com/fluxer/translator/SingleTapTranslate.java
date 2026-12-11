package com.fluxer.translator;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.view.MotionEvent;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Detects a short tap anywhere in com.fluxer and broadcasts its screen
 * coordinates to FluxerA11yService (running in the module process), which uses
 * the system accessibility node tree to resolve the exact message under the
 * finger. This runs only on a real tap -- no background work, no real-time
 * translation.
 */
public final class SingleTapTranslate {

    public static final String ACTION_TAP = "com.fluxer.translator.TAP";
    public static final String EXTRA_X = "x";
    public static final String EXTRA_Y = "y";

    private static final String TAG = "FluxerTrans";
    private static final long MAX_TAP_MS = 500L;
    private static final float MAX_TAP_SLOP = 24f;

    private static volatile boolean sInstalled = false;
    private static float sDownX, sDownY;
    private static long sDownAt;

    private SingleTapTranslate() {}

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled) return;
        synchronized (SingleTapTranslate.class) {
            if (sInstalled) return;
            sInstalled = true;
            try {
                XposedHelpers.findAndHookMethod(Activity.class, "dispatchTouchEvent",
                        MotionEvent.class, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    MotionEvent ev = (MotionEvent) param.args[0];
                                    if (ev == null) return;
                                    int action = ev.getActionMasked();
                                    if (action == MotionEvent.ACTION_DOWN) {
                                        sDownX = ev.getRawX();
                                        sDownY = ev.getRawY();
                                        sDownAt = System.currentTimeMillis();
                                    } else if (action == MotionEvent.ACTION_UP) {
                                        long dt = System.currentTimeMillis() - sDownAt;
                                        float dx = ev.getRawX() - sDownX;
                                        float dy = ev.getRawY() - sDownY;
                                        if (dt <= MAX_TAP_MS
                                                && Math.hypot(dx, dy) <= MAX_TAP_SLOP) {
                                            dispatch((Context) param.thisObject,
                                                    ev.getRawX(), ev.getRawY());
                                        }
                                    }
                                } catch (Throwable t) {
                                    Log.w(TAG, "tap hook: " + t);
                                }
                            }
                        });
                Log.i(TAG, "single-tap dispatcher installed");
            } catch (Throwable t) {
                Log.w(TAG, "single-tap install failed: " + t);
            }
        }
    }

    private static void dispatch(Context ctx, float x, float y) {
        try {
            Intent i = new Intent(ACTION_TAP);
            i.setPackage("com.fluxer.translator");   // explicit -> not a hidden broadcast
            i.putExtra(EXTRA_X, x);
            i.putExtra(EXTRA_Y, y);
            ctx.sendBroadcast(i);
            Log.d(TAG, "tap broadcast (" + (int) x + "," + (int) y + ")");
        } catch (Throwable t) {
            Log.w(TAG, "tap broadcast: " + t);
        }
    }
}
