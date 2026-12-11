package com.fluxer.translator;

import android.util.Log;

/**
 * JNI facade. The native library is extracted from this module's APK and
 * System.load()'ed into the com.fluxer process by HookEntry *before* this
 * class is first touched, so no static initializer loads it here.
 */
public final class NativeBridge {

    private static final String TAG = "FluxerTransN";

    private NativeBridge() {}

    /** Called once after the library is loaded. Returns a diagnostic string. */
    public static String init(String modulePath) {
        try {
            return nativeInit(modulePath == null ? "" : modulePath);
        } catch (Throwable t) {
            Log.e(TAG, "nativeInit failed: " + t);
            return "nativeInit failed: " + t;
        }
    }

    public static native String nativeInit(String modulePath);

    /** Invoked by native code when the gateway connection is detected / modified. */
    public static void onNativeEvent(int code, String message) {
        Log.i(TAG, "[" + code + "] " + message);
    }

    /** Invoked by native code to translate a message content string. */
    public static String translate(String text, String authorId, String selfId) {
        return TranslationBridge.translate(text, authorId, selfId);
    }
}
