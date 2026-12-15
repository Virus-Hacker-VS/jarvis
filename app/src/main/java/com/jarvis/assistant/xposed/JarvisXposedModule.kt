package com.jarvis.assistant.xposed

import android.annotation.SuppressLint
import android.view.SurfaceView
import android.view.Window
import android.view.WindowManager
import androidx.annotation.Keep
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Modern LibXposed API 102 module entry point for JARVIS.
 * When enabled in LSPosed for scoped system/app targets, removes FLAG_SECURE restrictions on
 * windows and SurfaceViews so Accessibility Screen Capture & ML Kit OCR can read protected UI
 * cleanly on the user's own rooted/LSPosed device.
 */
@Keep
class JarvisXposedModule : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        runCatching {
            log(android.util.Log.INFO, "JarvisXposed", "Loaded in ${param.processName}")
        }
    }

    @SuppressLint("PrivateApi")
    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (!param.isFirstPackage) return
        val pkg = param.packageName
        if (pkg == "com.jarvis.assistant") return

        // Strip FLAG_SECURE on Window.setFlags(flags, mask)
        runCatching {
            val setFlagsMethod = Window::class.java.getDeclaredMethod(
                "setFlags",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            hook(setFlagsMethod).intercept { chain ->
                val args = chain.args.toTypedArray()
                if (args.size >= 2) {
                    val flags = (args[0] as? Int) ?: 0
                    val mask = (args[1] as? Int) ?: 0
                    val secureFlag = WindowManager.LayoutParams.FLAG_SECURE
                    args[0] = flags and secureFlag.inv()
                    args[1] = mask and secureFlag.inv()
                    return@intercept chain.proceed(args)
                }
                chain.proceed()
            }
        }

        // Disable SurfaceView.setSecure(true)
        runCatching {
            val setSecureMethod = SurfaceView::class.java.getDeclaredMethod(
                "setSecure",
                Boolean::class.javaPrimitiveType
            )
            hook(setSecureMethod).intercept { chain ->
                val args = chain.args.toTypedArray()
                if (args.isNotEmpty() && args[0] == true) {
                    args[0] = false
                    return@intercept chain.proceed(args)
                }
                chain.proceed()
            }
        }
    }
}
