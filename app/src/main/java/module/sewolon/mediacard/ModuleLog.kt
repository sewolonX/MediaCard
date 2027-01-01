package module.sewolon.mediacard

import android.util.Log

/** Shared log format; the settings process must not load HookRuntime's Xposed API types. */
internal object ModuleLog {
    const val TAG = "MediaCard-LSP"

    enum class Category(val label: String) {
        INSTALL("install"),
        HOT_RELOAD("hot-reload"),
        SETTINGS_SERVICE("settings-service"),
        RUNTIME("runtime"),
    }

    fun format(category: Category, message: String): String = "[${category.label}] $message"

    fun printLogcat(priority: Int, message: String, error: Throwable? = null) {
        val details = error?.let { "\n${Log.getStackTraceString(it)}" }.orEmpty()
        Log.println(priority, TAG, message + details)
    }

    fun serviceInfo(message: String) {
        printLogcat(Log.INFO, format(Category.SETTINGS_SERVICE, message))
    }

    fun serviceWarn(message: String, error: Throwable? = null) {
        printLogcat(Log.WARN, format(Category.SETTINGS_SERVICE, message), error)
    }
}
