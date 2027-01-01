package module.sewolon.mediacard

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.jvm.javaObjectType

/** Keep the exact media key in local troubleshooting logs so events can be correlated. */
internal fun mediaKeyForLog(value: String): String = value

internal inline fun ignoreFailure(block: () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // Optional OEM operations must not interrupt the host's update path.
    }
}

internal object HookRuntime {
    @Volatile private var module: XposedModule? = null
    private val installed = ConcurrentHashMap.newKeySet<String>()
    private val phoneStyleHookHandles = ConcurrentHashMap<String, XposedInterface.HookHandle>()
    private val phoneStyleHookLock = Any()
    @Volatile private var settings = HookFeatureConfig.Settings()
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var preferencesListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val settingsListeners = CopyOnWriteArrayList<(HookFeatureConfig.Settings) -> Unit>()
    private val logsEpoch = AtomicLong()
    private val repeatedDiagnostics = ConcurrentHashMap<String, AtomicLong>()

    fun attach(module: XposedModule) {
        this.module = module
    }

    fun isLogsEnabled(): Boolean = settings.logsEnabled

    fun currentLogsEpoch(): Long = logsEpoch.get()

    fun changedForLog(previous: AtomicReference<String>, message: String): Boolean {
        if (!settings.logsEnabled) return false
        val keyed = "${logsEpoch.get()}\u0000$message"
        val source = "atomic:${System.identityHashCode(previous)}"
        val changed = previous.getAndSet(keyed) != keyed
        countRepeatedDiagnostic(source, changed)
        return changed
    }

    fun changedForLog(previous: ConcurrentHashMap<String, String>, key: String, message: String): Boolean {
        if (!settings.logsEnabled) return false
        val keyed = "${logsEpoch.get()}\u0000$message"
        val source = "map:${System.identityHashCode(previous)}:$key"
        val changed = previous.put(key, keyed) != keyed
        countRepeatedDiagnostic(source, changed)
        return changed
    }

    private fun countRepeatedDiagnostic(source: String, changed: Boolean) {
        if (changed) {
            repeatedDiagnostics.remove(source)
            return
        }
        val count = repeatedDiagnostics.computeIfAbsent(source) { AtomicLong(1) }.incrementAndGet()
        runtimeInfo { "Diagnostic repeated: source=$source;count=$count" }
    }

    fun settingsSnapshot(): HookFeatureConfig.Settings = settings

    fun addSettingsListener(listener: (HookFeatureConfig.Settings) -> Unit) {
        settingsListeners.addIfAbsent(listener)
        runCatching { listener(settings) }
            .onFailure { settingsWarn("Hook settings listener failed", it) }
    }

    fun attachPreferences(preferences: SharedPreferences) {
        synchronized(this) {
            this.preferences?.let { old ->
                preferencesListener?.let { listener ->
                    ignoreFailure { old.unregisterOnSharedPreferenceChangeListener(listener) }
                }
            }
            this.preferences = preferences
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
                if (key == null || key in HookFeatureConfig.observedPreferenceKeys) {
                    val updated = HookFeatureConfig.read(changed)
                    publishSettings(updated)
                    // Keep setting refresh events visible when the log switch itself is off.
                    settingsInfo(
                        "Hook settings refreshed${key?.let { ": $it" } ?: ""}; " +
                            "logsEnabled=${updated.logsEnabled}; " +
                            "mediaPanelOnCoverClick=${updated.mediaPanelOnCoverClick}",
                    )
                }
            }
            preferencesListener = listener
            runCatching { preferences.registerOnSharedPreferenceChangeListener(listener) }
                .onFailure { installWarn("Cannot observe remote hook settings", it) }
            publishSettings(HookFeatureConfig.read(preferences))
        }
    }

    /** A reloaded module must not keep the old generation alive through Remote Preferences. */
    fun detachPreferencesForHotReload() {
        synchronized(this) {
            val current = preferences
            val listener = preferencesListener
            if (current != null && listener != null) {
                ignoreFailure { current.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            preferences = null
            preferencesListener = null
            settingsListeners.clear()
        }
    }

    private fun publishSettings(updated: HookFeatureConfig.Settings) {
        val previous = settings
        settings = updated
        if (!previous.logsEnabled && updated.logsEnabled) logsEpoch.incrementAndGet()
        settingsListeners.forEach { listener ->
            runCatching { listener(updated) }
                .onFailure { settingsWarn("Hook settings listener failed", it) }
        }
    }

    fun deoptimize(executable: Executable) {
        runCatching { requireNotNull(module).deoptimize(executable) }
            .onFailure { installWarn("Cannot deoptimize ${executable.name}", it) }
    }

    fun forgetInstalledHook(id: String) {
        installed.remove(id)
        phoneStyleHookHandles.remove(id)
    }

    fun clearInstalledHooks() {
        installed.clear()
        phoneStyleHookHandles.clear()
    }

    fun unhookPhoneStyleTransitionHooks(): Int = synchronized(phoneStyleHookLock) {
        var removed = 0
        phoneStyleHookHandles.forEach { (id, handle) ->
            runCatching { handle.unhook() }
                .onSuccess {
                    if (phoneStyleHookHandles.remove(id, handle)) {
                        installed.remove(id)
                        removed++
                    }
                }
                .onFailure { settingsWarn("Cannot disable PhoneStyle cover hook $id", it) }
        }
        removed
    }

    fun hook(key: String, executable: Executable, hooker: XposedInterface.Hooker) {
        val phoneStyleTransition = HookFeatureConfig.isPhoneStyleTransitionHook(key)
        if (phoneStyleTransition && !HookFeatureConfig.isHookEnabled(key, settings)) return
        if (!installed.add(key)) return
        runCatching {
            val handle = requireNotNull(module) { "Xposed module runtime is not attached" }
                .hook(executable)
                .setId(key)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(XposedInterface.Hooker { chain ->
                    if (HookFeatureConfig.isHookEnabled(key, settings)) hooker.intercept(chain)
                    else chain.proceed()
                })
            if (!phoneStyleTransition) true else synchronized(phoneStyleHookLock) {
                if (HookFeatureConfig.isHookEnabled(key, settings)) {
                    phoneStyleHookHandles[key] = handle
                    true
                } else {
                    handle.unhook()
                    installed.remove(key)
                    false
                }
            }
        }.onSuccess {
            if (it) installInfo("Hook installed: $key")
        }.onFailure {
            installed.remove(key)
            installWarn("Cannot install $key", it)
        }
    }

    // Legacy eager runtime APIs remain gated at the sink; prefer runtimeInfo/runtimeWarn.
    fun info(message: String) = write(ModuleLog.Category.RUNTIME, Log.INFO, message, null)
    fun warn(message: String, error: Throwable? = null) =
        write(ModuleLog.Category.RUNTIME, Log.WARN, message, error)

    /** Build runtime diagnostics only while the user-facing log switch is enabled. */
    fun runtimeInfo(message: () -> String) {
        if (!settings.logsEnabled) return
        write(ModuleLog.Category.RUNTIME, Log.INFO, message(), null)
    }

    fun runtimeWarn(error: Throwable? = null, message: () -> String) {
        if (!settings.logsEnabled) return
        write(ModuleLog.Category.RUNTIME, Log.WARN, message(), error)
    }

    // Hook installation, hot reload and settings-service events are always printed.
    fun installInfo(message: String) = write(ModuleLog.Category.INSTALL, Log.INFO, message, null)
    fun installWarn(message: String, error: Throwable? = null) =
        write(ModuleLog.Category.INSTALL, Log.WARN, message, error)

    fun hotReloadInfo(message: String) = write(ModuleLog.Category.HOT_RELOAD, Log.INFO, message, null)
    fun hotReloadWarn(message: String, error: Throwable? = null) =
        write(ModuleLog.Category.HOT_RELOAD, Log.WARN, message, error)

    fun settingsInfo(message: String) = write(ModuleLog.Category.SETTINGS_SERVICE, Log.INFO, message, null)
    fun settingsWarn(message: String, error: Throwable? = null) =
        write(ModuleLog.Category.SETTINGS_SERVICE, Log.WARN, message, error)

    private fun write(
        category: ModuleLog.Category,
        priority: Int,
        message: String,
        error: Throwable?,
    ) {
        if (category == ModuleLog.Category.RUNTIME && !settings.logsEnabled) return
        val formatted = ModuleLog.format(category, message)
        val active = module
        if (active != null) {
            runCatching { active.log(priority, ModuleLog.TAG, formatted, error) }
                .onSuccess { return }
        }
        ModuleLog.printLogcat(priority, formatted, error)
    }
}

internal object Reflect {
    private val fields = object : ClassValue<ConcurrentHashMap<String, Field>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Field> = ConcurrentHashMap()
    }
    private val methods = object : ClassValue<ConcurrentHashMap<MethodKey, Method>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<MethodKey, Method> = ConcurrentHashMap()
    }

    fun findClass(name: String, loader: ClassLoader): Class<*> = Class.forName(name, false, loader)

    fun field(target: Any, name: String): Any? = findField(target.javaClass, name).get(target)

    fun intField(target: Any, name: String): Int = findField(target.javaClass, name).getInt(target)

    fun staticField(type: Class<*>, name: String): Any? = findField(type, name).get(null)

    fun call(target: Any, name: String, vararg args: Any?): Any? =
        method(target.javaClass, name, args, static = false).invoke(target, *args)

    fun callStatic(type: Class<*>, name: String, vararg args: Any?): Any? =
        method(type, name, args, static = true).invoke(null, *args)

    private fun findField(type: Class<*>, name: String): Field =
        fields.get(type).computeIfAbsent(name) { findFieldUncached(type, it) }

    private fun findFieldUncached(type: Class<*>, name: String): Field {
        var current: Class<*>? = type
        while (current != null) {
            runCatching { current.getDeclaredField(name) }.getOrNull()?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        error("Field $name not found on ${type.name}")
    }

    private fun method(type: Class<*>, name: String, args: Array<out Any?>, static: Boolean): Method {
        val key = MethodKey(name, args.map { it?.javaClass }, static)
        return methods.get(type).computeIfAbsent(key) { findMethodUncached(type, name, args, static) }
    }

    private fun findMethodUncached(type: Class<*>, name: String, args: Array<out Any?>, static: Boolean): Method {
        val methods = generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .filter { it.name == name && Modifier.isStatic(it.modifiers) == static }
            .filter { candidate ->
                candidate.parameterCount == args.size && candidate.parameterTypes.zip(args).all { (parameter, arg) ->
                    arg == null || boxed(parameter).isAssignableFrom(arg.javaClass)
                }
            }
            .toList()
        val selected = methods.minByOrNull { candidate ->
            candidate.parameterTypes.zip(args).sumOf { (parameter, arg) ->
                if (arg == null || boxed(parameter) == arg.javaClass) 0 else 1
            }
        } ?: error("Method ${type.name}#$name/${args.size} not found")
        selected.isAccessible = true
        return selected
    }

    private data class MethodKey(
        val name: String,
        val argumentTypes: List<Class<*>?>,
        val static: Boolean,
    )

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> Boolean::class.javaObjectType
        java.lang.Byte.TYPE -> Byte::class.javaObjectType
        java.lang.Short.TYPE -> Short::class.javaObjectType
        java.lang.Integer.TYPE -> Int::class.javaObjectType
        java.lang.Long.TYPE -> Long::class.javaObjectType
        java.lang.Float.TYPE -> Float::class.javaObjectType
        java.lang.Double.TYPE -> Double::class.javaObjectType
        java.lang.Character.TYPE -> Char::class.javaObjectType
        else -> type
    }
}
