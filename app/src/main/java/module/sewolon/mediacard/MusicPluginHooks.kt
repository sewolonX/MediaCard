package module.sewolon.mediacard

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewConfiguration
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** Routes notification-center taps and forwards native lock-screen cover clicks. */
private class AlbumArtClickListener(
    @Volatile var nativeListener: View.OnClickListener?,
) : View.OnClickListener {
    override fun onClick(view: View) {
        val original = nativeListener
        if (HookRuntime.settingsSnapshot().master && MusicPluginHooks.routeAlbumArtClick(view, original)) return
        original?.onClick(view)
    }
}

internal object MusicPluginHooks {
    private const val PARSER = "com.oplus.systemui.plugins.shared.data.parse.r"
    private const val ALBUM_ART_RESOURCE_NAME = "com.oplus.systemui.plugins:id/img_album_art"
    private const val ALBUM_ART_CLICK_LISTENER_CLASS = "module.sewolon.mediacard.AlbumArtClickListener"
    private class AlbumArtClickState {
        @Volatile var nativeListener: View.OnClickListener? = null
        @Volatile var wrapper: AlbumArtClickListener? = null
    }

    private val albumArtClickStates = Collections.synchronizedMap(WeakHashMap<View, AlbumArtClickState>())
    private val lastParserDiagnostic = AtomicReference<String>()
    private val lastConsumerDiagnostics = ConcurrentHashMap<String, String>()

    fun install(loader: ClassLoader) {
        runCatching {
            val parser = Reflect.findClass(PARSER, loader)
            val parse = parser.getDeclaredMethod("b", StatusBarNotification::class.java)
            HookRuntime.hook("plugin:music-model-parser:${System.identityHashCode(loader)}", parse,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                    if (HookRuntime.isLogsEnabled() && isMusicNotification(sbn)) {
                        val model = runCatching { Reflect.field(requireNotNull(result), "a") }.getOrNull()
                        val cardTemplate = runCatching {
                            (Reflect.field(requireNotNull(model), "a") as? Map<*, *>)?.get("card") != null
                        }.getOrDefault(false)
                        val state = "Music plugin parsed: model=${model != null}, cardTemplate=$cardTemplate"
                        if (lastParserDiagnostic.getAndSet(state) != state) HookRuntime.info(state)
                    }
                    result
                })
        }.onFailure { HookRuntime.installWarn("Music plugin parser hook unavailable", it) }

        installConsumerDiagnostics(loader)
        installAlbumArtViewTracking(loader)
        MediaCoverAppearanceHook.install(loader)
        MusicCarouselStabilityHook.install(loader)
    }

    /** Track T0.e, the RotatableImageView that the OEM binds to the album-art region. */
    private fun installAlbumArtViewTracking(loader: ClassLoader) {
        runCatching {
            val mediaSection = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.T0", loader,
            )
            require(mediaSection.declaredConstructors.isNotEmpty()) { "No media section constructor found" }
            mediaSection.declaredConstructors.forEachIndexed { index, constructor ->
                HookRuntime.hook("plugin:track-album-art-view:${System.identityHashCode(loader)}:$index", constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val section = chain.thisObject ?: return@Hooker result
                        val view = runCatching { Reflect.field(section, "e") as? View }.getOrNull()
                            ?: return@Hooker result
                        // T0 has just installed its per-card immersive click listener on this view.
                        installAlbumArtClickRouting(view)
                        if (HookRuntime.isLogsEnabled()) {
                            HookRuntime.info(
                                "OEM media cover View bound: class=${view.javaClass.name}, " +
                                    "viewId=0x${view.id.toString(16)}, clickable=${view.isClickable}"
                            )
                        }
                        result
                    })
            }
            HookRuntime.installInfo("OEM media cover View tracking hook installed")
        }.onFailure { HookRuntime.installWarn("Media cover View tracking hook unavailable", it) }
    }

    /** Wrap only the bound media-card image's click listener, preserving the OEM callback. */
    internal fun installAlbumArtClickRouting(view: View) {
        if (!isAlbumArtView(view)) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            view.post { installAlbumArtClickRouting(view) }
            return
        }
        val nativeListener = runCatching { readOnClickListener(view) }.getOrElse {
            HookRuntime.runtimeWarn(it) { "Cannot inspect OEM media cover click listener" }
            return
        }
        val unwrappedListener = unwrapPreviousClickListener(nativeListener)
        val state = synchronized(albumArtClickStates) {
            albumArtClickStates.getOrPut(view) { AlbumArtClickState() }
        }
        val wrapper = state.wrapper ?: synchronized(state) {
            state.wrapper ?: AlbumArtClickListener(unwrappedListener).also { state.wrapper = it }
        }
        if (nativeListener !== wrapper) {
            state.nativeListener = unwrappedListener
            wrapper.nativeListener = unwrappedListener
            view.setOnClickListener(wrapper)
        }
    }

    internal fun trackedAlbumArtViewsForHotReload(): List<View> =
        synchronized(albumArtClickStates) { albumArtClickStates.keys.toList() }

    internal fun prepareForHotReload(): List<View> {
        MusicCarouselStabilityHook.clearPendingRestoresForHotReload()
        return trackedAlbumArtViewsForHotReload()
    }

    internal fun restoreAlbumArtClickRoutingAfterHotReload(views: List<View>) {
        if (views.isEmpty()) return
        val restore = Runnable {
            val previousLoader = views.firstNotNullOfOrNull { view ->
                val type = runCatching { readOnClickListener(view)?.javaClass }.getOrNull()
                type?.takeIf { it.name == ALBUM_ART_CLICK_LISTENER_CLASS && it != AlbumArtClickListener::class.java }
                    ?.classLoader
            }
            if (previousLoader != null) MediaCoverAppearanceHook.adoptCoversAfterReload(views, previousLoader)
            views.forEach(::installAlbumArtClickRouting)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) restore.run() else Handler(Looper.getMainLooper()).post(restore)
    }

    private fun unwrapPreviousClickListener(listener: View.OnClickListener?): View.OnClickListener? {
        if (listener?.javaClass?.name != ALBUM_ART_CLICK_LISTENER_CLASS) return listener
        return runCatching { Reflect.field(listener, "nativeListener") as? View.OnClickListener }
            .getOrElse { listener }
    }

    /** Route a blank background tap through the exact album-art view's normal click path. */
    internal fun routeBlankBackgroundClick(background: View): Boolean {
        val cover = MediaCoverAppearanceHook.takeBlankBackgroundClickTarget(background) ?: return false
        return cover.performClick()
    }

    private fun readOnClickListener(view: View): View.OnClickListener? {
        val listenerInfo = Reflect.field(view, "mListenerInfo") ?: return null
        return Reflect.field(listenerInfo, "mOnClickListener") as? View.OnClickListener
    }

    /** Route clicks from the exact album-art image according to the active SystemUI surface. */
    internal fun routeAlbumArtClick(view: View, original: View.OnClickListener?): Boolean {
        val keyguardLocked = runCatching {
            view.context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked
        }.getOrNull() ?: return false
        if (keyguardLocked) {
            HookRuntime.runtimeInfo { "Lock-screen media cover click: nativeListener=${original?.javaClass?.name}" }
            return original == null && openBoundLockScreenCard(view)
        }
        MediaCoverAppearanceHook.repairBackgroundMarginForCard(
            view,
            "album-art-click",
        )
        val notificationPanelExpanded = MusicMediaRowHook.isNotificationCenterForeground()
        val notificationCenterSurface = notificationPanelExpanded && !keyguardLocked
        // This cache tracks OPlus Seedling/Live Alert sources only. Standard Android media
        // sessions from other apps are owned by MediaPlayerData and must still reach the
        // native Control Center panel route.
        if (HookRuntime.isLogsEnabled()) {
            val seedlingMedia = MusicSeedlingPlayback.hasEligibleMediaSession()
            HookRuntime.info(
                "OEM media cover tapped: viewId=0x${view.id.toString(16)}, keyguard=$keyguardLocked, " +
                    "notificationPanel=$notificationPanelExpanded, " +
                    "notificationCenterSurface=$notificationCenterSurface, seedlingMedia=$seedlingMedia"
            )
        }

        // Route to PhoneStyle only when the unlocked Notification Center is foreground.
        if (notificationCenterSurface) {
            val opened = NativeMusicPanelHook.open(view)
            if (HookRuntime.isLogsEnabled()) {
                if (opened) {
                    HookRuntime.info("SystemUI album-art click routed directly to native PhoneStyle media dialog")
                } else {
                    HookRuntime.warn("SystemUI album-art click matched; native PhoneStyle media dialog was unavailable")
                }
            }
            // Keep the cover tap from falling through to the card's app-launch listener if
            // the native panel controller is temporarily unavailable.
            return true
        }

        return false
    }

    /** A card prepared without T0 still has the page listener assigned to its own bound section. */
    private fun openBoundLockScreenCard(cover: View): Boolean = runCatching {
        val section = boundMediaSection(cover) ?: return false
        if (Reflect.field(section, "i0") == true) return false
        val listener = Reflect.field(section, "b0") ?: return false

        // The stock album-art listener supplies the current artwork (241), then asks to expand (201).
        runCatching {
            val viewModel = Reflect.field(section, "k")
            val media = viewModel?.let { Reflect.field(it, "k") }
            val flow = media?.let { Reflect.field(it, "b") }
            val model = flow?.let { Reflect.call(it, "getValue") }
            val album = model?.let { Reflect.field(it, "a") }
            val artwork = album?.let { Reflect.field(it, "b") } as? Bitmap
            if (artwork != null && !artwork.isRecycled) {
                Reflect.call(listener, "onStatusChanged", "onExtensionClick", Bundle().apply {
                    putInt("from", 241)
                    putParcelable("albumArtIcon", artwork)
                })
            }
        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot supply artwork for the lock-screen transition" } }
        Reflect.call(listener, "onStatusChanged", "onExtensionClick", Bundle().apply { putInt("from", 201) })
        HookRuntime.runtimeInfo { "Requested lock-screen expansion from the tapped media page" }
        true
    }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot open the tapped lock-screen media page" } }
        .getOrDefault(false)

    private fun boundMediaSection(cover: View): Any? {
        val pagerId = cover.resources.getIdentifier("music_viewpager", "id", "com.oplus.systemui.plugins")
        if (pagerId == 0) return null
        var item: View = cover
        while (true) {
            val parent = item.parent as? View ?: return null
            if ((parent.parent as? View)?.id == pagerId) {
                val holder = Reflect.call(parent, "getChildViewHolder", item) ?: return null
                if (holder.javaClass.name != "com.oplus.systemui.plugins.shared.template.section.media.c1") return null
                return Reflect.field(holder, "b")
            }
            item = parent
        }
    }

    internal fun boundImmersiveState(cover: View): Boolean? = runCatching {
        val section = boundMediaSection(cover) ?: return null
        Reflect.field(section, "i0") as? Boolean
    }.getOrNull()

    private fun isAlbumArtView(view: View): Boolean {
        val id = view.id
        if (id == View.NO_ID) return false
        return runCatching { view.resources.getResourceName(id) == ALBUM_ART_RESOURCE_NAME }
            .getOrDefault(false)
    }

    private fun installConsumerDiagnostics(loader: ClassLoader) {
        runCatching {
            val origin = Reflect.findClass("com.oplus.systemui.livealert.classic.origin.e", loader)
            listOf("r", "s").forEach { name ->
                val method = origin.getDeclaredMethod(name)
                HookRuntime.hook("plugin:music-host-$name:${System.identityHashCode(loader)}", method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (!HookRuntime.isLogsEnabled()) return@Hooker result
                        val current = chain.thisObject
                        if (current != null && isMusicOrigin(current)) {
                            val host = runCatching {
                                Reflect.call(Reflect.call(current, "k")!!, "a") as? Int
                            }.getOrNull()
                            if (host == MediaCardModule.NOTIFICATION_CENTER_HOST) {
                                val key = "host-$name"
                                val state = "Music consumer $key allowed=${result == true}"
                                if (lastConsumerDiagnostics.put(key, state) != state) HookRuntime.info(state)
                            }
                        }
                        result
                    })
            }

            val controller = Reflect.findClass("com.oplus.systemui.plugins.seedling.notification.j", loader)
            val update = controller.getDeclaredMethod(
                "f", String::class.java, List::class.java, Boolean::class.javaPrimitiveType,
            )
            HookRuntime.hook("plugin:music-notification-input:${System.identityHashCode(loader)}", update,
                XposedInterface.Hooker { chain ->
                    if (!HookRuntime.isLogsEnabled()) return@Hooker chain.proceed()
                    val rows = chain.args.getOrNull(1) as? List<*>
                    val musicPresent = rows?.any { row -> runCatching {
                        isMusicOrigin(requireNotNull(Reflect.field(requireNotNull(row), "a")))
                    }.getOrDefault(false) } == true
                    val state = "Music notification input count=${rows?.size ?: -1}, music=$musicPresent"
                    if (lastConsumerDiagnostics.put("input", state) != state) HookRuntime.info(state)
                    chain.proceed()
                })
        }.onFailure { HookRuntime.installWarn("Music consumer diagnostics partly unavailable", it) }
    }

    private fun isMusicOrigin(origin: Any): Boolean = runCatching {
        val key = Reflect.call(origin, "q") as? String
        key?.contains(MediaCardModule.MUSIC_SERVICE_ID) == true
    }.getOrDefault(false)

    private fun isMusicNotification(sbn: StatusBarNotification?): Boolean =
        sbn?.packageName == MediaCardModule.SYSTEM_UI && sbn.id.toString() == MediaCardModule.MUSIC_SERVICE_ID
}

/** Preserve the selected media item when the OEM multi-player list inserts a newly active player. */
private object MusicCarouselStabilityHook {
    private const val PACKAGE = "com.oplus.systemui.plugins.shared.template.section.media."
    private const val MAX_RESTORE_ATTEMPTS = 8
    private class PagerTouchState(val view: WeakReference<View>, val section: WeakReference<Any>) {
        @Volatile var nativeListener: View.OnTouchListener? = null
        @Volatile var wrapper: View.OnTouchListener? = null
        var downX = 0f
        var downY = 0f
        var gestureHandled = false
    }
    private data class PendingRestore(val view: WeakReference<View>, val callback: Runnable)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingSelection = Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val pendingRestoreCallbacks =
        Collections.synchronizedMap(IdentityHashMap<Any, PendingRestore>())
    private val programmaticPageChange = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val lastPagerTouch = Collections.synchronizedMap(WeakHashMap<Any, Long>())
    private val pagerTouchStates = Collections.synchronizedMap(WeakHashMap<View, WeakReference<PagerTouchState>>())
    private val settingsListener: (HookFeatureConfig.Settings) -> Unit = { settings ->
        if (!settings.master) {
            mainHandler.post {
                if (!HookRuntime.settingsSnapshot().master) clearPendingRestores()
            }
        }
    }

    fun install(loader: ClassLoader) {
        HookRuntime.addSettingsListener(settingsListener)
        runCatching {
            val section = Reflect.findClass("${PACKAGE}e1", loader)
            val adapter = Reflect.findClass("${PACKAGE}b1", loader)
            val mediaModel = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.data.media.model.k", loader,
            )
            val callback = Reflect.findClass(
                "com.oplus.systemui.plugins.seedling.notification.surface.viewholder.e", loader,
            )
            val keyProvider = Reflect.findClass("com.heytap.log.strategy.f", loader)
            val stableKey = keyProvider.getDeclaredMethod("B", mediaModel).apply { isAccessible = true }

            val submit = adapter.getDeclaredMethod("b", List::class.java, callback)
            HookRuntime.deoptimize(submit)
            HookRuntime.hook("plugin:preserve-selected-media-on-insert", submit, XposedInterface.Hooker { chain ->
                val receiver = chain.thisObject ?: return@Hooker chain.proceed()
                val sectionInstance = runCatching { Reflect.field(receiver, "a") }.getOrNull()
                    ?: return@Hooker chain.proceed()
                val oldItems = runCatching { Reflect.call(receiver, "getCurrentList") as? List<*> }
                    .getOrNull().orEmpty()
                val newItems = chain.args.getOrNull(0) as? List<*> ?: return@Hooker chain.proceed()
                val pager = runCatching { Reflect.field(sectionInstance, "s") }.getOrNull()
                    ?: return@Hooker chain.proceed()
                ensurePagerTouchTracking(pager, sectionInstance)
                val selectedIndex = runCatching { Reflect.call(pager, "getCurrentItem") as? Int }
                    .getOrNull() ?: return@Hooker chain.proceed()
                val pendingKey = pendingSelection[sectionInstance]
                val selectedKey = pendingKey ?: oldItems.getOrNull(selectedIndex)?.let { mediaKey(stableKey, it) }
                    ?: return@Hooker chain.proceed()
                val oldKeys = oldItems.filterNotNull().mapNotNull { mediaKey(stableKey, it) }
                val newKeys = newItems.filterNotNull().mapNotNull { mediaKey(stableKey, it) }
                val newPlayerInserted = newItems.size > oldItems.size &&
                    oldKeys.all { it in newKeys }
                val selectionRetained = selectedKey in newKeys
                if (newPlayerInserted && selectionRetained) {
                    pendingSelection[sectionInstance] = selectedKey
                    if (HookRuntime.isLogsEnabled()) {
                        HookRuntime.info(
                            "Media carousel list changed: current=$selectedIndex/${oldItems.size}, " +
                                "selected=${mediaKeyForLog(selectedKey)}, " +
                                "old=[${oldKeys.joinToString(",") { mediaKeyForLog(it) }}], " +
                                "new=[${newKeys.joinToString(",") { mediaKeyForLog(it) }}]"
                        )
                    }
                } else if (pendingKey != null && !selectionRetained) {
                    pendingSelection.remove(sectionInstance)
                    if (HookRuntime.isLogsEnabled()) {
                        HookRuntime.info("Media carousel pending selection dropped: selected media was removed")
                    }
                } else if (HookRuntime.isLogsEnabled() && oldItems.size > 1) {
                    HookRuntime.info(
                        "Media carousel list updated without insertion: current=$selectedIndex, " +
                            "oldCount=${oldItems.size}, newCount=${newItems.size}, " +
                                "selectedRetained=${selectedKey in newKeys}"
                    )
                }
                val result = chain.proceed()
                if ((newPlayerInserted || pendingKey != null) && selectionRetained) {
                    // The adapter diff commits asynchronously, and some updates do not call the
                    // section reset method. Restore by media key after every retained reorder.
                    postSelectionRestore(sectionInstance, pager, receiver, selectedKey, stableKey, 0)
                }
                result
            })

            val reset = section.getDeclaredMethod("r", section, Int::class.javaPrimitiveType!!)
            HookRuntime.deoptimize(reset)
            HookRuntime.hook("plugin:preserve-selected-media-page", reset, XposedInterface.Hooker { chain ->
                val instance = chain.args.getOrNull(0) ?: return@Hooker chain.proceed()
                val requested = chain.args.getOrNull(1) as? Int ?: return@Hooker chain.proceed()
                val selectedKey = pendingSelection[instance] ?: return@Hooker chain.proceed()
                if (requested != 0) return@Hooker chain.proceed()
                val pager = runCatching { Reflect.field(instance, "s") }.getOrNull()
                    ?: return@Hooker chain.proceed()
                ensurePagerTouchTracking(pager, instance)
                val adapter = runCatching { Reflect.field(instance, "t") }.getOrNull()
                    ?: return@Hooker chain.proceed()
                val currentIndex = runCatching { Reflect.call(pager, "getCurrentItem") as? Int }
                    .getOrNull() ?: 0
                val items = runCatching { Reflect.call(adapter, "getCurrentList") as? List<*> }
                    .getOrNull().orEmpty()
                val targetIndex = items.indexOfFirst { item ->
                    item != null && mediaKey(stableKey, item) == selectedKey
                }
                val effectiveIndex = when {
                    targetIndex >= 0 -> targetIndex
                    currentIndex > 0 -> currentIndex
                    else -> requested
                }
                val args = chain.args.toTypedArray()
                args[1] = effectiveIndex
                if (effectiveIndex != currentIndex) markProgrammaticPageChange(instance, pager)
                val result = chain.proceed(args)
                if (HookRuntime.isLogsEnabled()) {
                    HookRuntime.info(
                        "Media carousel reset intercepted: requested=$requested, effective=$effectiveIndex, " +
                            "current=$currentIndex, target=$targetIndex, selected=${mediaKeyForLog(selectedKey)}"
                    )
                }
                // The ListAdapter diff and OEM active-player sorting can take longer than one
                // frame; keep the stable key until the list settles or the user swipes.
                postSelectionRestore(instance, pager, adapter, selectedKey, stableKey, 0)
                result
            })

            val pageCallback = Reflect.findClass("com.oplus.systemui.plugins.r8.Y6", loader)
            val pageSelected = pageCallback.getDeclaredMethod("a", Int::class.javaPrimitiveType!!)
            HookRuntime.deoptimize(pageSelected)
            HookRuntime.hook("plugin:clear-pending-selection-on-user-swipe", pageSelected,
                XposedInterface.Hooker { chain ->
                    val callbackObject = chain.thisObject ?: return@Hooker chain.proceed()
                    val sectionInstance = runCatching { Reflect.field(callbackObject, "b") }.getOrNull()
                    val isMediaPager = runCatching { Reflect.intField(callbackObject, "a") == 1 }
                        .getOrDefault(false)
                    if (isMediaPager && sectionInstance != null) {
                        val pager = runCatching { Reflect.field(sectionInstance, "s") }.getOrNull()
                        val touchedAt = pager?.let { lastPagerTouch[it] } ?: 0L
                        val userGesture = android.os.SystemClock.uptimeMillis() - touchedAt < 1000L
                        if (userGesture) {
                            cancelPendingSelection(sectionInstance)
                        } else {
                            programmaticPageChange.remove(sectionInstance)
                        }
                    }
                    chain.proceed()
                })
            HookRuntime.installInfo("Multi-player selection preservation hook installed")
        }.onFailure { HookRuntime.installWarn("Multi-player selection preservation unavailable", it) }
    }

    /** Track touches only on the OEM media section's pager, preserving its current listener. */
    private fun ensurePagerTouchTracking(pager: Any, section: Any) {
        val view = pager as? View ?: return
        val state = synchronized(pagerTouchStates) {
            pagerTouchStates[view]?.get() ?: PagerTouchState(WeakReference(view), WeakReference(section)).also {
                pagerTouchStates[view] = WeakReference(it)
            }
        }
        val current = runCatching {
            val listenerInfo = Reflect.field(view, "mListenerInfo") ?: return
            Reflect.field(listenerInfo, "mOnTouchListener") as? View.OnTouchListener
        }.getOrElse {
            HookRuntime.runtimeWarn(it) { "Cannot inspect media carousel touch listener" }
            return
        }
        val wrapper = state.wrapper ?: synchronized(state) {
            state.wrapper ?: View.OnTouchListener { touchedView, event ->
                if (event.actionMasked != android.view.MotionEvent.ACTION_CANCEL) {
                    state.view.get()?.let { lastPagerTouch[it] = android.os.SystemClock.uptimeMillis() }
                }
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        state.downX = event.x
                        state.downY = event.y
                        state.gestureHandled = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - state.downX
                        val dy = event.y - state.downY
                        val slop = ViewConfiguration.get(touchedView.context).scaledTouchSlop
                        if (!state.gestureHandled && kotlin.math.abs(dx) > slop &&
                            kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                            state.gestureHandled = true
                            state.section.get()?.let(::cancelPendingSelection)
                        }
                    }
                }
                state.nativeListener?.onTouch(touchedView, event) ?: false
            }.also { state.wrapper = it }
        }
        if (current !== wrapper) {
            state.nativeListener = current
            view.setOnTouchListener(wrapper)
        }
    }

    private fun cancelPendingSelection(section: Any) {
        pendingSelection.remove(section)
        programmaticPageChange.remove(section)
        synchronized(pendingRestoreCallbacks) {
            pendingRestoreCallbacks.remove(section)?.let { pending ->
                pending.view.get()?.removeCallbacks(pending.callback)
            }
        }
    }

    private fun postSelectionRestore(
        section: Any,
        pager: Any,
        adapter: Any,
        selectedKey: String,
        stableKey: java.lang.reflect.Method,
        attempt: Int,
    ) {
        if (!HookRuntime.settingsSnapshot().master) return
        val view = pager as? View ?: return
        lateinit var callback: Runnable
        callback = Runnable {
            val isCurrent = synchronized(pendingRestoreCallbacks) {
                if (pendingRestoreCallbacks[section]?.callback === callback) {
                    pendingRestoreCallbacks.remove(section)
                    true
                } else {
                    false
                }
            }
            if (!isCurrent || pendingSelection[section] != selectedKey) return@Runnable
            if (!HookRuntime.settingsSnapshot().master) {
                pendingSelection.remove(section)
                return@Runnable
            }
            val items = runCatching { Reflect.call(adapter, "getCurrentList") as? List<*> }
                .getOrNull().orEmpty()
            val index = items.indexOfFirst { item ->
                item != null && mediaKey(stableKey, item) == selectedKey
            }
            if (index >= 0) {
                val current = runCatching { Reflect.call(pager, "getCurrentItem") as? Int }.getOrNull()
                if (current != index) {
                    markProgrammaticPageChange(section, pager)
                    runCatching { Reflect.call(pager, "setCurrentItem", index, false) }
                    if (HookRuntime.isLogsEnabled()) {
                        HookRuntime.info(
                            "Media carousel selection restored after list diff: from=$current, to=$index, " +
                                "selected=${mediaKeyForLog(selectedKey)}"
                        )
                    }
                }
                if (attempt < MAX_RESTORE_ATTEMPTS) {
                    postSelectionRestore(section, pager, adapter, selectedKey, stableKey, attempt + 1)
                } else {
                    pendingSelection.remove(section)
                }
            } else if (attempt < MAX_RESTORE_ATTEMPTS) {
                postSelectionRestore(section, pager, adapter, selectedKey, stableKey, attempt + 1)
            } else {
                pendingSelection.remove(section)
                if (HookRuntime.isLogsEnabled()) {
                    HookRuntime.info("Media carousel selection not restored: selected item was removed from list")
                }
            }
        }
        synchronized(pendingRestoreCallbacks) {
            pendingRestoreCallbacks.remove(section)?.let { pending ->
                pending.view.get()?.removeCallbacks(pending.callback)
            }
            pendingRestoreCallbacks[section] = PendingRestore(WeakReference(view), callback)
        }
        view.postDelayed(callback, 16L)
    }

    fun clearPendingRestoresForHotReload() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearPendingRestores()
        } else {
            mainHandler.post(::clearPendingRestores)
        }
    }

    private fun clearPendingRestores() {
        synchronized(pendingRestoreCallbacks) {
            pendingRestoreCallbacks.values.forEach { pending ->
                pending.view.get()?.removeCallbacks(pending.callback)
            }
            pendingRestoreCallbacks.clear()
        }
        pendingSelection.clear()
        programmaticPageChange.clear()
        lastPagerTouch.clear()

        val trackedPagers = synchronized(pagerTouchStates) {
            pagerTouchStates.entries.mapNotNull { (view, reference) ->
                reference.get()?.let { state -> view to state }
            }
        }
        trackedPagers.forEach { (view, state) ->
            val wrapper = state.wrapper ?: return@forEach
            val current = runCatching {
                val listenerInfo = Reflect.field(view, "mListenerInfo") ?: return@runCatching null
                Reflect.field(listenerInfo, "mOnTouchListener") as? View.OnTouchListener
            }.getOrNull()
            if (current === wrapper) view.setOnTouchListener(state.nativeListener)
        }
    }

    private fun markProgrammaticPageChange(section: Any, pager: Any) {
        programmaticPageChange[section] = true
        (pager as? View)?.postDelayed({ programmaticPageChange.remove(section) }, 500L)
    }

    private fun mediaKey(stableKey: java.lang.reflect.Method, media: Any): String? =
        runCatching { stableKey.invoke(null, media) as? String }.getOrNull()
}
