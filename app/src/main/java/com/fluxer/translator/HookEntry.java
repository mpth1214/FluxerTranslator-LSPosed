package com.fluxer.translator;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Module entry point.
 *
 * Fluxer is a Flutter app: chat text never touches TextView, so the only
 * reliable injection point is the decrypted WebSocket traffic inside the
 * process. We extract our native .so files out of the module APK into the
 * target app's private files dir, load them, and install SSL_read/SSL_write
 * hooks against libflutter.so.
 */
public class HookEntry implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static final String TAG = "FluxerTrans";
    private static final String TARGET = "com.fluxer";

    /**
     * Real-time translation (native SSL/zstd hooks that rewrite every incoming
     * gateway message) is DISABLED by default. Translation is now strictly
     * on-demand: tapping a message's built-in "Translate" action is intercepted
     * by SingleMessageTranslate, which translates only that one message.
     *
     * Set to true to restore the old automatic, per-message real-time mode.
     */
    private static final boolean REALTIME_TRANSLATION = false;

    private static String sModulePath = "";
    private static volatile boolean sBootstrapped = false;

    @Override
    public void initZygote(IXposedHookZygoteInit.StartupParam startupParam) {
        sModulePath = startupParam.modulePath;
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET.equals(lpparam.packageName)) return;

        XposedBridge.log(TAG + " injecting into " + lpparam.packageName);

        // Reliable on-demand mode: the built-in "Translate" menu opens an
        // external translate.google.com/bing link; intercept it and translate
        // just that message in-app (original on top, translation below).
        // Pure Java, no native libs, no real-time translation, no a11y service.
        SingleMessageTranslate.install(lpparam);

        // Tap-a-bubble translation: report tap coordinates via broadcast.
        // FluxerA11yService (user enables it in system accessibility settings)
        // resolves the exact message under the finger from the node tree.
        SingleTapTranslate.install(lpparam);

        // Foreground/background state: lets the a11y service show the floating
        // switch only while Fluxer is on screen (not on the home screen).
        ForegroundWatcher.install(lpparam);

        if (!REALTIME_TRANSLATION) {
            XposedBridge.log(TAG + " realtime translation OFF (on-demand only)");
            return;
        }

        // attachBaseContext() is declared on ContextWrapper, not on Application.
        // Hooking Application.class with exact=true throws NoSuchMethodError on
        // newer Android (observed on API 36 / OnePlus 13T). Filter to Application
        // instances inside the callback so we only bootstrap for the app object.
        XposedHelpers.findAndHookMethod(
                android.content.ContextWrapper.class,
                "attachBaseContext",
                Context.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof android.app.Application) {
                            bootstrapOnce((Context) param.thisObject);
                        }
                    }
                });

        // Fallback: some apps override attachBaseContext without calling super.
        // Application.onCreate is a second, reliable point to obtain a Context.
        XposedHelpers.findAndHookMethod(
                android.app.Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        bootstrapOnce((Context) param.thisObject);
                    }
                });
    }

    private static void bootstrapOnce(Context ctx) {
        if (sBootstrapped) return;
        synchronized (HookEntry.class) {
            if (sBootstrapped) return;
            sBootstrapped = true;
            try {
                String status = bootstrap(ctx);
                XposedBridge.log(TAG + " bootstrap: " + status);
            } catch (Throwable t) {
                XposedBridge.log(TAG + " bootstrap failed: " + Log.getStackTraceString(t));
            }
        }
    }

    private static String bootstrap(Context ctx) {
        try {
            File dir = new File(ctx.getFilesDir(), "fluxer_trans_native");
            if (!dir.exists() && !dir.mkdirs()) {
                return "cannot create " + dir;
            }

            String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : Build.CPU_ABI;
            List<String> extracted = extractLibs(sModulePath, abi, dir);
            if (!extracted.isEmpty()) {
                return "no native libs extracted (abi=" + abi + ", apk=" + sModulePath + ")";
            }

            // Load dependencies first: the linker resolves DT_NEEDED by SONAME
            // once the matching library is already present in the process.
            for (String name : loadOrder()) {
                File f = new File(dir, name);
                if (f.exists()) {
                    System.load(f.getAbsolutePath());
                }
            }

            return NativeBridge.init(sModulePath);
        } catch (Throwable t) {
            return "bootstrap error: " + Log.getStackTraceString(t);
        }
    }

    /** @return list of libs that could NOT be extracted (empty means success). */
    private static List<String> extractLibs(String apkPath, String abi, File outDir) {
        List<String> failed = new ArrayList<>();
        if (apkPath == null || apkPath.isEmpty()) {
            failed.add("unknown module path");
            return failed;
        }

        String prefix = "lib/" + abi + "/";
        try (ZipFile zip = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith(prefix)) continue;
                String base = name.substring(prefix.length());
                if (base.isEmpty() || base.contains("/")) continue;

                File out = new File(outDir, base);
                try (InputStream in = zip.getInputStream(e);
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
                }
                if (!out.setReadable(true, false) || !out.setExecutable(true, false)) {
                    Log.w(TAG, "chmod failed for " + out);
                }
            }
        } catch (IOException ioe) {
            failed.add("zip: " + ioe.getMessage());
        }
        return failed;
    }

    private static List<String> loadOrder() {
        // Order matters: C++ runtime first, then the hook engine, then our lib
        // which has DT_NEEDED entries for both.
        List<String> order = new ArrayList<>();
        order.add("libc++_shared.so");
        order.add("libshadowhook_nothing.so");
        order.add("libshadowhook.so");
        order.add("libfluxer_translator.so");
        return order;
    }
}
