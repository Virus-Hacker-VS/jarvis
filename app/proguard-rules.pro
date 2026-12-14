# Keep Gson model classes
-keep class com.jarvis.assistant.data.model.** { *; }
-keepattributes Signature
-keepattributes *Annotation*

# Keep JavascriptInterfaces for WebViews (Cyberpunk Orb & Settings Activity)
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Sherpa-ONNX native bindings & Kotlin models
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Keep Room database models
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase


# ── Tech GPTx Security Module — keep rules ───────────────────────────────────
-keep class com.jarvis.assistant.security.SecurityManager { *; }
-keep class com.jarvis.assistant.security.DeveloperInfo { *; }
-keep class com.jarvis.assistant.security.AppIdentityVerifier { *; }

# ── Shizuku privileged integration — keep rules ──────────────────────────────
-keep class com.jarvis.assistant.privilege.PrivilegedUserService { *; }
-keep class com.jarvis.assistant.privilege.PrivilegeManager { *; }
-keep class com.jarvis.assistant.privilege.IPrivilegedService { *; }
-keep class com.jarvis.assistant.privilege.IPrivilegedService$Stub { *; }
-keep class com.jarvis.assistant.privilege.IPrivilegedService$Stub$Proxy { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Obfuscate everything else aggressively
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'tgptx'

# Remove Log calls in release builds (security: don't leak internals)
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
}
