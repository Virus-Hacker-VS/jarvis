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

# Keep LibSU, HiddenApiBypass, Oboe, WorkManager & LibXposed
-keep class com.jarvis.assistant.privilege.JarvisRootService { *; }
-keep class com.jarvis.assistant.audio.OboeAudioEngine { *; }
-keep class com.jarvis.assistant.work.** { *; }
-keep class com.jarvis.assistant.xposed.** { *; }
-keep class com.topjohnwu.superuser.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn io.github.libxposed.**

# Keep ObjectBox entities and vector indexes
-keep class * extends io.objectbox.EntityInfo { *; }
-keep class com.jarvis.assistant.data.memory.** { *; }
-keepattributes *Annotation*

# Keep Kotlinx Serialization & Ktor
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}

# Keep OpenCV & MediaPipe & LiteRT JNI
-keep class org.opencv.** { *; }
-keep class com.google.mediapipe.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.genai.**
-dontwarn dev.langchain4j.**
-dontwarn org.bsc.langgraph4j.**
-dontwarn ai.koog.**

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
