package module.sewolon.mediacard

import android.content.res.Resources
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** Cache stable OEM resource IDs without retaining obsolete Resources instances. */
internal object PluginResources {
    private const val PACKAGE = "com.oplus.systemui.plugins"

    private class IdCache {
        val viewIds = ConcurrentHashMap<String, Int>()
        val dimensionIds = ConcurrentHashMap<String, Int>()
    }

    private class ActiveCache(val resources: Resources, val ids: IdCache)

    private val caches = WeakHashMap<Resources, IdCache>()
    @Volatile private var active: ActiveCache? = null

    fun viewId(resources: Resources, name: String): Int =
        resolve(resources, name, dimension = false)

    fun dimensionId(resources: Resources, name: String): Int =
        resolve(resources, name, dimension = true)

    private fun resolve(resources: Resources, name: String, dimension: Boolean): Int {
        val cache = active?.takeIf { it.resources === resources }?.ids ?: synchronized(caches) {
            caches.getOrPut(resources) { IdCache() }.also { active = ActiveCache(resources, it) }
        }
        val values = if (dimension) cache.dimensionIds else cache.viewIds
        values[name]?.let { return it }

        val id = resources.getIdentifier(name, if (dimension) "dimen" else "id", PACKAGE)
        if (id != 0) values.putIfAbsent(name, id)
        return id
    }
}
