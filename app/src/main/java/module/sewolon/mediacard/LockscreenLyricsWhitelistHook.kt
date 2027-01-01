package module.sewolon.mediacard

import android.media.MediaMetadata
import io.github.libxposed.api.XposedInterface
import java.util.AbstractList
import java.util.concurrent.atomic.AtomicLong

/** ColorOS media policy admission only. Lyric data and rendering remain owned by the player/ROM. */
internal object LockscreenLyricsWhitelistHook {
    private const val PREFIX = "systemui:lockscreen-lyrics-whitelist:"
    private val entranceLogged = AtomicLong(Long.MIN_VALUE)
    private val supportLogged = AtomicLong(Long.MIN_VALUE)
    private val rusLogged = AtomicLong(Long.MIN_VALUE)
    private val entranceCount = AtomicLong()
    private val supportCount = AtomicLong()
    private val rusCount = AtomicLong()

    fun install(loader: ClassLoader) {
        runCatching {
            val selector = loader.loadClass(
                "com.oplus.systemui.media.controls.pipeline.MediaActionPrioritySelectorImpl",
            )
            val entrance = selector.getDeclaredMethod("getLyricEntrance", String::class.java)
            HookRuntime.hook("${PREFIX}entrance", entrance, XposedInterface.Hooker { chain ->
                val original = chain.proceed()
                val packageName = chain.getArg(0) as? String
                if (original is Number && original.toInt() == 0 && !packageName.isNullOrBlank()) {
                    logAdmissionOnce(entranceLogged, entranceCount, "lyric entrance")
                    52
                } else original
            })
            runCatching {
                selector.getDeclaredMethod(
                    "resolveLyricSupport", String::class.java, MediaMetadata::class.java,
                )
            }.onSuccess { support ->
                HookRuntime.hook("${PREFIX}support", support, XposedInterface.Hooker { chain ->
                    val original = chain.proceed()
                    val packageName = chain.getArg(0) as? String
                    if (original == false && !packageName.isNullOrBlank()) {
                        logAdmissionOnce(supportLogged, supportCount, "lyric support")
                        true
                    } else original
                })
            }
        }.onFailure { HookRuntime.installWarn("ColorOS lyric entrance policy unavailable", it) }

        // ColorOS 16.0.10+ stores the RUS list in MediaRusConfig; older builds use the manager.
        val getters = listOf(
            "com.oplus.systemui.media.seedling.rus.MediaRusConfig" to "getWhiteList",
            "com.oplus.systemui.media.seedling.rus.OplusMediaRusUpdateManager" to "getRusWhiteList",
        )
        for ((className, methodName) in getters) {
            val getter = runCatching {
                loader.loadClass(className).getDeclaredMethod(methodName)
            }.getOrNull() ?: continue
            HookRuntime.hook("${PREFIX}rus-list", getter, XposedInterface.Hooker { chain ->
                val original = chain.proceed()
                if (original is List<*> && original !is AdmittedMediaList) {
                    AdmittedMediaList(original)
                } else original
            })
            break
        }
    }

    private fun logAdmissionOnce(flag: AtomicLong, count: AtomicLong, gate: String) {
        if (!HookRuntime.isLogsEnabled()) return
        val epoch = HookRuntime.currentLogsEpoch()
        if (flag.getAndSet(epoch) != epoch) {
            count.set(1)
            HookRuntime.runtimeInfo { "Lock screen lyrics admitted media policy: $gate;count=1" }
        } else {
            val current = count.incrementAndGet()
            HookRuntime.runtimeInfo { "Lock screen lyrics admission repeated: $gate;count=$current" }
        }
    }

    /** Retains OEM list contents and admits package lookups made inside its media pipeline. */
    private class AdmittedMediaList(private val source: List<*>) : AbstractList<Any?>() {
        override val size: Int get() = source.size
        override fun get(index: Int): Any? = source[index]

        override fun contains(element: Any?): Boolean {
            if (element is String && element.isNotBlank()) {
                logAdmissionOnce(rusLogged, rusCount, "RUS whitelist")
                return true
            }
            return source.contains(element)
        }
    }
}
