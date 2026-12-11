# Keep Xposed entry and JNI bridge classes (they are reached reflectively by the framework / native code).
-keep class com.fluxer.translator.HookEntry { *; }
-keep class com.fluxer.translator.NativeBridge { *; }
-keep class com.fluxer.translator.TranslationBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
