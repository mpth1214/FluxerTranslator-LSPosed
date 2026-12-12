package com.fluxer.translator;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Turns Fluxer's built-in "Translate" menu into an in-app, single-message
 * translation.
 *
 * On Android, Fluxer's "Translate" does not translate locally: it opens an
 * external link such as
 *   https://translate.google.com/?sl=auto&tl=auto&text=<msg>&op=translate
 * via Flutter's url_launcher (applicationContext.startActivity). We hook
 * ContextImpl.startActivity, detect that URL, pull out the text, translate it
 * with our own engine and show a native dialog. Tapping "Translate" on a
 * message therefore translates exactly that one message, with zero background
 * cost and no browser jump.
 */
public final class SingleMessageTranslate {

    private static final String TAG = "FluxerTrans";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "FluxerTrans-Single");
            t.setDaemon(true);
            return t;
        }
    });
    private static volatile boolean sInstalled = false;
    private static volatile WeakReference<Activity> sActivity = new WeakReference<>(null);

    private SingleMessageTranslate() {}

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (sInstalled) return;
        synchronized (SingleMessageTranslate.class) {
            if (sInstalled) return;
            sInstalled = true;
            try {
                // Keep a handle to the resumed Activity so we can show a dialog
                // (url_launcher uses the app context, which cannot host one).
                XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof Activity) {
                            sActivity = new WeakReference<>((Activity) param.thisObject);
                        }
                    }
                });

                XC_MethodHook intercept = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length == 0) return;
                        Object first = param.args[0];
                        if (!(first instanceof Intent)) return;
                        if (intercept((Intent) first)) param.setResult(null);
                    }
                };

                // url_launcher path: applicationContext.startActivity(intent, options)
                try {
                    Class<?> contextImpl = XposedHelpers.findClass("android.app.ContextImpl", null);
                    XposedHelpers.findAndHookMethod(contextImpl, "startActivity",
                            Intent.class, Bundle.class, intercept);
                } catch (Throwable t) {
                    Log.w(TAG, "hook ContextImpl.startActivity(2): " + t);
                }
                try {
                    Class<?> contextImpl = XposedHelpers.findClass("android.app.ContextImpl", null);
                    XposedHelpers.findAndHookMethod(contextImpl, "startActivity",
                            Intent.class, intercept);
                } catch (Throwable t) {
                    Log.w(TAG, "hook ContextImpl.startActivity(1): " + t);
                }
                // Fallback in case an Activity context is used.
                try {
                    XposedHelpers.findAndHookMethod(Activity.class, "startActivity",
                            Intent.class, intercept);
                } catch (Throwable t) {
                    Log.w(TAG, "hook Activity.startActivity: " + t);
                }
                Log.i(TAG, "single-message translate hook installed");
            } catch (Throwable t) {
                Log.w(TAG, "single-message hook install failed: " + t);
            }
        }
    }

    /** @return true if we consumed this intent (caller must cancel it). */
    private static boolean intercept(Intent intent) {
        try {
            // Master switch off -> don't hijack Fluxer's own translate link at all.
            if (!Config.enabled()) return false;
            if (intent == null) return false;

            // url_launcher (or the system resolver) may wrap the real VIEW
            // intent in ACTION_CHOOSER; unwrap it before inspecting.
            if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
                Intent inner = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner != null) return intercept(inner);
                return false;
            }
            if (!Intent.ACTION_VIEW.equals(intent.getAction())) return false;
            Uri data = intent.getData();
            if (data == null) return false;
            String scheme = data.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            String host = data.getHost();
            if (host == null) return false;
            host = host.toLowerCase();
            boolean isTranslator =
                    host.endsWith("translate.google.com")
                    || host.endsWith("translate.googleapis.com")
                    || host.endsWith("translate.google.cn")
                    || host.endsWith("translate.google.com.hk")
                    || host.endsWith("bing.com")
                    || host.endsWith("microsofttranslator.com")
                    || host.endsWith("translate.yandex.com")
                    || host.endsWith("yandex.ru")
                    || host.contains("translate")
                    || host.contains("fanyi");
            if (!isTranslator) return false;

            String text = data.getQueryParameter("text");
            if (text == null || text.isEmpty()) text = data.getQueryParameter("q");
            if (text == null || text.isEmpty()) {
                // Some launchers put the source text on the last path segment.
                String path = data.getPath();
                if (path != null && !path.isEmpty()) {
                    String seg = path.substring(path.lastIndexOf('/') + 1);
                    if (!seg.isEmpty()) text = seg;
                }
            }
            if (text == null || text.isEmpty()) return false;

            Log.i(TAG, "single-translate intercept host=" + host + " len=" + text.length());
            final String src = text;
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    String out;
                    try {
                        out = TranslationBridge.translate(src, "", "");
                    } catch (Throwable t) {
                        Log.w(TAG, "single-translate failed: " + t);
                        out = null;
                    }
                    int idx = out == null ? -1 : out.indexOf("\n〔原文〕");
                    final String zh = (out == null || idx < 0) ? out : out.substring(0, idx);
                    final boolean ok = zh != null && !zh.isEmpty() && !zh.equals(src);
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            show(src, zh, ok);
                        }
                    });
                }
            });
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "intercept: " + t);
            return false;
        }
    }

    private static void show(String original, String translated, boolean ok) {
        Activity act = sActivity != null ? sActivity.get() : null;
        if (act == null || act.isFinishing()) {
            Log.w(TAG, "no resumed activity to host translation dialog");
            return;
        }
        TranslateDialog.show(act, original, translated, ok, null, false);
    }
}
