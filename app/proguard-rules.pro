# R8 / ProGuard rules for release builds.
# Applied in addition to the default "proguard-android-optimize.txt".

# ---------------------------------------------------------------------------
# Strip debug and verbose Android log calls in release — the release APK
# should be quiet. Log.i / Log.w / Log.e stay (those are meaningful and often
# surface warnings worth seeing in adb logcat on testers' devices).
# ---------------------------------------------------------------------------
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}

# ---------------------------------------------------------------------------
# Keep everything in the app's own package. R8 doesn't see the JNI bridge's
# C++-side field and method accesses, so without this it will rename things
# that the native layer calls by name. Size hit vs correctness — correctness
# wins for now. Can be tightened (keep only NativeBridge, LvglSurfaceView,
# and things callbacks land on) in a later pass.
# ---------------------------------------------------------------------------
-keep class se.petersson.hasper.** { *; }

# ---------------------------------------------------------------------------
# SnakeYAML uses reflection to instantiate types during parsing. Safest to
# keep its classes intact; we don't gain much from shrinking it anyway.
# ---------------------------------------------------------------------------
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**

# ---------------------------------------------------------------------------
# OkHttp has its own consumer ProGuard rules but warnings can leak for
# Conscrypt / BouncyCastle provider classes when those aren't on the
# classpath. Silence the warnings — they're not errors.
# ---------------------------------------------------------------------------
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---------------------------------------------------------------------------
# Keep native method signatures — R8 would otherwise rename/remove them and
# break the JNI linkage from jni_bridge.cpp.
# ---------------------------------------------------------------------------
-keepclasseswithmembernames class * {
    native <methods>;
}

# ---------------------------------------------------------------------------
# Firebase Crashlytics needs its stack-trace mapping to survive. Plugin takes
# care of uploading the ProGuard map but we also need to keep line numbers
# so the symbolicated traces are useful.
# ---------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
