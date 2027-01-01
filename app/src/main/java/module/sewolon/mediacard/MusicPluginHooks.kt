package module.sewolon.mediacard

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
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
        val settings = HookRuntime.settingsSnapshot()
        if (settings.master && settings.mediaPanelOnCoverClick &&
            MusicPluginHooks.routeAlbumArtClick(view, original)
        ) return
        if (settings.master && !settings.mediaPanelOnCoverClick) {
            if (MusicPluginHooks.routeNotificationCenterCoverToCardClick(view)) return
        }
        original?.onClick(view)
    }
}

internal object MusicPluginHooks {
    private const val PARSER = "com.oplus.systemui.plugins.shared.data.parse.r"
    private const val ALBUM_ART_RESOURCE_NAME = "com.oplus.systemui.plugins:id/img_album_art"
    private const val ALBUM_ART_CLICK_LISTENER_CLASS = "module.sewolon.mediacard.AlbumArtClickListener"
    private const val SEEK_ANIMATION_WINDOW_MS = 200L
    private const val SEEK_POSITION_SETTLE_MS = 5_000L
    private const val SEEK_TARGET_TOLERANCE_MS = 2_000L
    private const val NORMAL_TICK_MIN_MS = 500L
    private const val NORMAL_TICK_MAX_MS = 2_000L
    private class AlbumArtClickState {
        @Volatile var nativeListener: View.OnClickListener? = null
        @Volatile var wrapper: AlbumArtClickListener? = null
    }

    private val albumArtClickStates = Collections.synchronizedMap(WeakHashMap<View, AlbumArtClickState>())
    private val lastParserDiagnostic = AtomicReference<String>()
    private val lastMediaFlowDiagnostic = AtomicReference<String>()
    private val mediaModelRefreshLock = Any()
    private var pendingMediaModelRefresh: Runnable? = null
    private var pendingParsedMediaModel: Any? = null
    private val lastConsumerDiagnostics = ConcurrentHashMap<String, String>()
    private class LyricTickState(
        var section: WeakReference<Any>,
        var card: Any,
        var positionSeconds: Long,
        var lastTickUptime: Long,
        var lastPositionChangeUptime: Long = lastTickUptime,
        var syncedMetadata: Any? = null,
        var syncedTitle: String? = null,
        var syncedArtist: String? = null,
        var syncedLyricModel: Any? = null,
        var syncedLyricLines: List<*>? = null,
        var syncedLyricLineCount: Int = -1,
        var syncedSingleLineTime: Long? = null,
        var syncedSingleLineText: String? = null,
        var nextLyricAt: Long? = null,
        var textSyncValid: Boolean = false,
        var refreshAfterSeek: Boolean = false,
        var pendingSeekPositionMillis: Long? = null,
        var pendingSeekUptime: Long = 0L,
    )
    private class MediaTextSignature(
        val title: String?,
        val artist: String?,
        val lyricModel: Any?,
        val lyricLines: List<*>?,
        val lyricLineCount: Int,
        val singleLineTime: Long?,
        val singleLineText: String?,
    ) {
        fun matches(other: MediaTextSignature): Boolean =
            title == other.title && artist == other.artist &&
                lyricModel === other.lyricModel && lyricLines === other.lyricLines &&
                lyricLineCount == other.lyricLineCount &&
                singleLineTime == other.singleLineTime && singleLineText == other.singleLineText
    }
    private val lyricTickStates = WeakHashMap<View, LyricTickState>()
    private val boundSections = WeakHashMap<View, WeakReference<Any>>()
    private val boundMediaTextSignatures = WeakHashMap<View, MediaTextSignature>()
    private val moduleSwitcherCall = ThreadLocal.withInitial { false }
    private val notificationSwitcherAnimations = Collections.synchronizedMap(WeakHashMap<Any, ValueAnimator>())
    private val pendingLyricTransitions = WeakHashMap<View, Runnable>()
    private val lyricHandler = Handler(Looper.getMainLooper())

    internal fun onNotificationCenterHidden() {
        synchronized(pendingLyricTransitions) {
            pendingLyricTransitions.values.forEach(lyricHandler::removeCallbacks)
            pendingLyricTransitions.clear()
        }
        synchronized(lyricTickStates) {
            lyricTickStates.values.forEach { it.textSyncValid = false }
        }
        finishNotificationSwitcherAnimations()
    }

    /** Keep the OEM switchers reachable even before the first time tick after a rebind. */
    internal fun rememberNotificationCenterSection(section: Any, cover: View) {
        val root = runCatching { Reflect.field(section, "l") as? View }.getOrNull() ?: return
        if (root.findViewById<View>(cover.id) !== cover) return
        synchronized(boundSections) { boundSections[root] = WeakReference(section) }
    }

    private fun sectionFor(root: View): Any? =
        synchronized(lyricTickStates) { lyricTickStates[root]?.section?.get() }
            ?: synchronized(boundSections) { boundSections[root]?.get() }

    /** Reconcile only the visible Notification Center page, including one kept across hot reload. */
    internal fun syncNotificationCenterText() {
        if (!HookRuntime.settingsSnapshot().master || !MusicMediaRowHook.isNotificationCenterForeground()) return
        val covers = trackedAlbumArtViewsForHotReload()
        covers.forEach { cover ->
            runCatching {
                var node: View = cover
                while (node.javaClass.name !=
                    "com.oplus.systemui.plugins.shared.template.section.media.MediaPlayerCardPageRootView") {
                    node = node.parent as? View ?: return@runCatching
                }
                val card = boundCard(node) ?: return@runCatching
                syncNotificationCenterText(node, card)
            }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot sync visible Notification Center media text" } }
        }
    }

    private fun syncNotificationCenterText(root: View, card: Any) {
        val position = runCatching {
            val id = PluginResources.viewId(root.resources, "tv_time")
            val value = if (id != 0) root.findViewById<TextView>(id)?.text?.toString() else null
            value?.split(':')?.fold(0L) { total, part -> total * 60L + part.toLong() }?.times(1000L)
        }.getOrNull()
        syncNotificationCenterText(root, card, position, animate = false)
    }

    private fun isVisibleNotificationCenterCard(root: View): Boolean {
        if (!HookRuntime.settingsSnapshot().master || !MusicMediaRowHook.isNotificationCenterForeground()) return false
        if (!root.isShown || root.alpha <= 0f || root.windowVisibility != View.VISIBLE ||
            root.width <= 0 || root.height <= 0
        ) return false
        val visible = Rect()
        return root.getGlobalVisibleRect(visible) && !visible.isEmpty
    }

    private fun isVisibleUnlockedCard(root: View): Boolean =
        isVisibleNotificationCenterCard(root) &&
            root.context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun mediaMetadata(card: Any): Any? = runCatching {
        Reflect.field(Reflect.field(card, "c") ?: return@runCatching null, "a")
    }.getOrNull()

    private fun mediaTitle(metadata: Any): String? =
        runCatching { Reflect.field(metadata, "h") as? String }.getOrNull()

    private fun mediaArtist(metadata: Any): String =
        runCatching { Reflect.field(metadata, "i") as? String }.getOrNull().orEmpty()

    private fun mediaLyricModel(metadata: Any): Any? =
        runCatching { Reflect.field(metadata, "p") }.getOrNull()

    private fun mediaArtwork(metadata: Any): Bitmap? = runCatching {
        val icon = Reflect.field(metadata, "d") ?: return@runCatching null
        val staticIcon = Reflect.field(icon, "a") ?: return@runCatching null
        val cardIcon = Reflect.field(staticIcon, "d") ?: return@runCatching null
        Reflect.field(cardIcon, "a") as? Bitmap
    }.getOrNull()

    private fun mediaLyricLines(model: Any?): List<*>? =
        model?.let { runCatching { Reflect.field(it, "a") as? List<*> }.getOrNull() }

    private fun lyricLineTime(line: Any?): Long? =
        line?.let { runCatching { Reflect.field(it, "a") as? Long }.getOrNull() }

    private fun lyricLineText(line: Any?): String? =
        line?.let { runCatching { Reflect.field(it, "b") as? String }.getOrNull() }

    private fun startNotificationCenterMarquee(view: TextView?, expectedText: String) {
        if (view == null || view.isSelected) return
        // LiveAlertTextView clears selection when it attaches. Start after the visible
        // card has finished binding, including when the section switcher is unavailable.
        view.post {
            if (!HookRuntime.settingsSnapshot().master ||
                !MusicMediaRowHook.isNotificationCenterForeground() ||
                view.context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                !view.isShown || view.windowVisibility != View.VISIBLE ||
                view.text?.toString() != expectedText || view.isSelected
            ) return@post
            val visible = Rect()
            if (view.getGlobalVisibleRect(visible) && !visible.isEmpty) view.isSelected = true
        }
    }

    private fun syncNotificationCenterText(
        root: View, card: Any, positionMillis: Long?, animate: Boolean = false,
        preferPositionMillis: Boolean = false,
    ) {
        if (!isVisibleUnlockedCard(root)) return
        val metadata = mediaMetadata(card) ?: return
        val title = mediaTitle(metadata)?.takeIf(String::isNotBlank) ?: return
        val artist = mediaArtist(metadata)
        val titleLine = if (artist.isBlank()) title else "$title - $artist"
        val lyricModel = mediaLyricModel(metadata)
        val lyricLines = mediaLyricLines(lyricModel)
        val singleLine = lyricLines?.takeIf { it.size == 1 }?.firstOrNull()
        val singleLineTime = lyricLineTime(singleLine)
        val singleLineText = lyricLineText(singleLine)
        // Session lookup is only useful when this card has timed lyrics. Plain title and
        // artist updates still run immediately, including on the first visible bind.
        val sessionPosition = if (lyricLines.isNullOrEmpty()) null else precisePlaybackPosition(root, card)
        val now = SystemClock.uptimeMillis()
        val pendingSeek = synchronized(lyricTickStates) {
            lyricTickStates[root]?.takeIf { it.card === card }?.let { tick ->
                val target = tick.pendingSeekPositionMillis ?: return@let null
                val settled = sessionPosition != null &&
                    kotlin.math.abs(sessionPosition - target) <= SEEK_TARGET_TOLERANCE_MS
                if (settled || now - tick.pendingSeekUptime >= SEEK_POSITION_SETTLE_MS) {
                    tick.pendingSeekPositionMillis = null
                    null
                } else target
            }
        }
        // Immediately after seek release, MediaSession and the OEM time label can still
        // report the old position. Keep the user's target until playback catches up.
        val precisePosition = when {
            preferPositionMillis && positionMillis != null -> positionMillis
            pendingSeek != null -> pendingSeek
            else -> sessionPosition ?: positionMillis
        }
        var nextLyricAt: Long? = null
        val lyricLine = precisePosition?.let { position ->
            val lines = lyricLines ?: return@let null
            var active: String? = null
            for (line in lines) {
                if (line == null) continue
                val timestamp = Reflect.field(line, "a") as? Long ?: continue
                if (timestamp > position) {
                    nextLyricAt = timestamp
                    break
                }
                (Reflect.field(line, "b") as? String)?.takeIf(String::isNotBlank)?.let { active = it }
            }
            active
        }
        val primaryLine = lyricLine ?: title
        val secondaryLine = if (lyricLine == null) artist else titleLine
        var changed = false
        fun update(name: String, value: String): Boolean {
            val id = PluginResources.viewId(root.resources, name)
            val view = if (id != 0) root.findViewById<TextView>(id) else null
            if (view != null && view.text?.toString() != value) {
                view.text = value
                changed = true
            }
            startNotificationCenterMarquee(view, value)
            return view != null
        }
        val section = sectionFor(root)
        fun updateSwitcher(field: String, value: String): Boolean {
            val switcher = section?.let { Reflect.field(it, field) } ?: return false
            val active = (Reflect.field(switcher, "f") as? TextView)
                ?: (Reflect.field(switcher, "b") as? TextView)
            if (active?.text?.toString() == value) {
                // The OEM switcher starts its marquee when it is unblocked. Matching
                // title and artist lines still need that call after the card binds.
                if (active.isShown && !active.isSelected) {
                    if (Reflect.field(switcher, "g") == true) Reflect.call(switcher, "b", false)
                    else Reflect.call(switcher, "a")
                }
                startNotificationCenterMarquee(active, value)
                return true
            }
            changed = true
            if (animate && animateNotificationSwitcher(switcher, value)) return true
            // The OEM blocks both text switchers when it disables lyric updates on its
            // Notification Center card. Our visible card supplies those lyrics itself.
            val blocked = Reflect.field(switcher, "g") == true
            if (blocked) Reflect.call(switcher, "b", false)
            HookRuntime.runtimeInfo {
                "Notification Center switcher: field=$field, native=true, animate=$animate, " +
                    "wasBlocked=$blocked, activeShown=${active?.isShown}, " +
                    "activeParentShown=${(active?.parent as? View)?.isShown}"
            }
            moduleSwitcherCall.set(true)
            try {
                Reflect.call(switcher, "c", value, animate)
            } finally {
                moduleSwitcherCall.set(false)
            }
            if (!animate) startNotificationCenterMarquee(Reflect.field(switcher, "f") as? TextView, value)
            return true
        }
        val titleAnimated = runCatching {
            updateSwitcher("A", primaryLine)
        }.getOrElse { HookRuntime.runtimeWarn(it) { "Cannot update native title switcher" }; false }
        val contentAnimated = runCatching {
            updateSwitcher("B", secondaryLine)
        }.getOrElse { HookRuntime.runtimeWarn(it) { "Cannot update native content switcher" }; false }
        val titleA = if (titleAnimated) true else update("title_text_a", primaryLine)
        val titleB = if (titleAnimated) true else update("title_text_b", primaryLine)
        val artistA = if (contentAnimated) true else update("content_text_a", secondaryLine)
        val artistB = if (contentAnimated) true else update("content_text_b", secondaryLine)
        if (changed) HookRuntime.runtimeInfo {
            "Synced Notification Center text: title=${title.length}, artist=${artist.length}, " +
                "lyric=${lyricLine?.length ?: -1}, position=$positionMillis, " +
                "nativeTitle=$titleAnimated, nativeContent=$contentAnimated, animate=$animate, " +
                "titleA=$titleA, titleB=$titleB, artistA=$artistA, artistB=$artistB, " +
                "rootShown=${root.isShown}, parent=${(root.parent as? View)?.javaClass?.simpleName}"
        }
        scheduleNextLyric(root, card, precisePosition, nextLyricAt,
            sessionPosition != null && pendingSeek == null)
        synchronized(lyricTickStates) {
            lyricTickStates[root]?.takeIf { it.card === card }?.apply {
                syncedMetadata = metadata
                syncedTitle = title
                syncedArtist = artist
                syncedLyricModel = lyricModel
                syncedLyricLines = lyricLines
                syncedLyricLineCount = lyricLines?.size ?: -1
                syncedSingleLineTime = singleLineTime
                syncedSingleLineText = singleLineText
                this.nextLyricAt = nextLyricAt
                textSyncValid = precisePosition != null
            }
        }
    }

    private fun precisePlaybackPosition(root: View, card: Any): Long? = runCatching {
        val metadata = mediaMetadata(card) ?: return@runCatching null
        val title = mediaTitle(metadata) ?: return@runCatching null
        val manager = root.context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return@runCatching null
        val controller = manager.getActiveSessions(null).firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING &&
                it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == title
        } ?: return@runCatching null
        val state = controller.playbackState ?: return@runCatching null
        val elapsed = (SystemClock.elapsedRealtime() - state.lastPositionUpdateTime).coerceAtLeast(0L)
        (state.position + (elapsed * state.playbackSpeed).toLong()).coerceAtLeast(0L)
    }.getOrNull()

    private fun scheduleNextLyric(
        root: View, card: Any, position: Long?, nextAt: Long?, hasPrecisePosition: Boolean,
    ) {
        synchronized(pendingLyricTransitions) {
            pendingLyricTransitions.remove(root)?.let(lyricHandler::removeCallbacks)
            if (position == null || nextAt == null || nextAt <= position ||
                !isVisibleNotificationCenterCard(root)
            ) return
            // A precise MediaSession position is required; an integer-second label would
            // carry its unknown phase into every scheduled line.
            if (!hasPrecisePosition) return
            val callback = Runnable {
                synchronized(pendingLyricTransitions) { pendingLyricTransitions.remove(root) }
                if (!isVisibleNotificationCenterCard(root) || boundCard(root) !== card) return@Runnable
                val section = sectionFor(root)
                if ((section?.let { Reflect.field(it, "G") } as? View)?.isPressed == true) return@Runnable
                syncNotificationCenterText(root, card, null, animate = true)
            }
            pendingLyricTransitions[root] = callback
            if (!lyricHandler.postDelayed(callback, (nextAt - position).coerceAtLeast(1L))) {
                pendingLyricTransitions.remove(root)
            }
        }
    }

    /** OEM r.c() writes directly whenever the Notification Center parent is shown. Animate
     * its existing paired text views on this surface so the displayed lyric actually fades. */
    private fun animateNotificationSwitcher(switcher: Any, value: String): Boolean {
        val first = Reflect.field(switcher, "b") as? TextView ?: return false
        val second = Reflect.field(switcher, "c") as? TextView ?: return false
        val current = (Reflect.field(switcher, "f") as? TextView)
            ?.takeIf { it === first || it === second }
            ?: first.takeIf { it.visibility == View.VISIBLE } ?: second
        if (!current.isShown) return false
        val next = if (current === first) second else first
        notificationSwitcherAnimations.remove(switcher)?.cancel()
        next.text = value
        next.alpha = 0f
        next.visibility = View.VISIBLE
        next.isSelected = false
        current.alpha = 1f
        val currentField = switcher.javaClass.getDeclaredField("f").apply { isAccessible = true }
        // Mark the incoming line as current before frames start. A progress tick can arrive
        // during the fade; it must not restart the same transition from alpha zero.
        currentField.set(switcher, next)
        val animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            addUpdateListener {
                val fraction = it.animatedValue as Float
                current.alpha = 1f - fraction
                next.alpha = fraction
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animator: Animator) {
                    if (notificationSwitcherAnimations[switcher] !== animator) return
                    notificationSwitcherAnimations.remove(switcher)
                    current.alpha = 0f
                    current.visibility = View.INVISIBLE
                    current.isSelected = false
                    next.alpha = 1f
                    next.visibility = View.VISIBLE
                    runCatching {
                        Reflect.call(switcher, "a")
                    }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot finish Notification Center lyric fade" } }
                    startNotificationCenterMarquee(next, value)
                }
            })
        }
        notificationSwitcherAnimations[switcher] = animation
        animation.start()
        return true
    }

    private fun finishNotificationSwitcherAnimations() {
        val finish = Runnable {
            val running = synchronized(notificationSwitcherAnimations) {
                notificationSwitcherAnimations.toList().also { notificationSwitcherAnimations.clear() }
            }
            running.forEach { (switcher, animator) ->
                animator.cancel()
                val first = runCatching { Reflect.field(switcher, "b") as? TextView }.getOrNull()
                val second = runCatching { Reflect.field(switcher, "c") as? TextView }.getOrNull()
                val active = runCatching { Reflect.field(switcher, "f") as? TextView }.getOrNull()
                listOfNotNull(first, second).forEach { text ->
                    text.alpha = if (text === active) 1f else 0f
                    text.visibility = if (text === active) View.VISIBLE else View.INVISIBLE
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) finish.run() else lyricHandler.post(finish)
    }

    private fun boundCard(root: View): Any? {
        val parent = root.parent as? ViewGroup ?: return null
        if (!parent.javaClass.name.startsWith("com.oplus.systemui.plugins.")) return null
        val holder = Reflect.call(parent, "getChildViewHolder", root) ?: return null
        return Reflect.field(holder, "d")
    }

    fun install(loader: ClassLoader) {
        runCatching {
            val parser = Reflect.findClass(PARSER, loader)
            val parse = parser.getDeclaredMethod("b", StatusBarNotification::class.java)
            HookRuntime.hook("plugin:music-model-parser:${System.identityHashCode(loader)}", parse,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                    if (isMusicNotification(sbn) &&
                        (HookRuntime.isLogsEnabled() || HookRuntime.settingsSnapshot().master)
                    ) {
                        val model = runCatching { Reflect.field(requireNotNull(result), "a") }.getOrNull()
                        val card = runCatching {
                            (Reflect.field(requireNotNull(model), "a") as? Map<*, *>)?.get("card")
                        }.getOrNull()
                        val mediaCard = runCatching {
                            (model?.let { Reflect.field(it, "b") } as? Map<*, *>)?.get("oplus.mediaData")
                        }.getOrNull()
                        val title = mediaCard?.let(::mediaMetadata)?.let(::mediaTitle)
                        if (HookRuntime.isLogsEnabled()) {
                            val state = "Music plugin parsed: model=${model != null}, cardTemplate=${card != null}, " +
                                "mediaModel=${mediaCard != null}, title=${title?.length ?: -1}/${title?.hashCode()}"
                            if (HookRuntime.changedForLog(lastParserDiagnostic, state)) HookRuntime.info(state)
                        }
                        if (mediaCard != null && HookRuntime.settingsSnapshot().master &&
                            MusicMediaRowHook.isNotificationCenterForeground()
                        ) scheduleParsedMediaModelRefresh(mediaCard)
                    }
                    result
                })
        }.onFailure { HookRuntime.installWarn("Music plugin parser hook unavailable", it) }

        installConsumerDiagnostics(loader)
        installAlbumArtViewTracking(loader)
        installMediaBindingDiagnostics(loader)
        installMediaModelFlowDiagnostics(loader)
        installNotificationCenterLyricTiming(loader)
        installNotificationCenterSeekRelease(loader)
        installNativeSwitcherDiagnostics(loader)
        MediaCoverAppearanceHook.install(loader)
        MusicCarouselStabilityHook.install(loader)
    }

    /** Restore a visible page whose OEM model flow stopped emitting after a reload. */
    private fun scheduleParsedMediaModelRefresh(model: Any) {
        synchronized(mediaModelRefreshLock) {
            pendingParsedMediaModel = model
            pendingMediaModelRefresh?.let(lyricHandler::removeCallbacks)
            val callback = Runnable {
                val latest = synchronized(mediaModelRefreshLock) {
                    pendingMediaModelRefresh = null
                    pendingParsedMediaModel.also { pendingParsedMediaModel = null }
                } ?: return@Runnable
                if (!HookRuntime.settingsSnapshot().master ||
                    !MusicMediaRowHook.isNotificationCenterForeground()
                ) return@Runnable
                refreshStalledMediaModelFlow(latest)
            }
            pendingMediaModelRefresh = callback
            if (!lyricHandler.postDelayed(callback, 120L)) {
                pendingMediaModelRefresh = null
                pendingParsedMediaModel = null
            }
        }
    }

    private fun refreshStalledMediaModelFlow(model: Any) {
        val updated = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        trackedAlbumArtViewsForHotReload().forEach { cover ->
            runCatching {
                var node: View? = cover
                var page: View? = null
                var pager: View? = null
                while (node != null) {
                    if (node.javaClass.name ==
                        "com.oplus.systemui.plugins.shared.template.section.media.MediaPlayerCardPageRootView"
                    ) page = node
                    if (node.javaClass.name == "androidx.viewpager2.widget.ViewPager2") {
                        pager = node
                        break
                    }
                    node = node.parent as? View
                }
                if (page?.let(::isVisibleUnlockedCard) != true) return@runCatching
                val adapter = pager?.let { Reflect.call(it, "getAdapter") } ?: return@runCatching
                val section = Reflect.field(adapter, "a") ?: return@runCatching
                if (!updated.add(section)) return@runCatching
                val viewModel = Reflect.field(section, "l") ?: return@runCatching
                val flow = Reflect.field(viewModel, "d") ?: return@runCatching
                val current = (Reflect.call(flow, "getValue") as? List<*>)?.firstOrNull()
                val oldInfo = current?.let(::mediaMetadata)
                val newInfo = mediaMetadata(model) ?: return@runCatching
                val oldTitle = oldInfo?.let(::mediaTitle)
                val newTitle = mediaTitle(newInfo)
                val oldArtist = oldInfo?.let(::mediaArtist)
                val newArtist = mediaArtist(newInfo)
                val oldLyrics = oldInfo?.let(::mediaLyricModel)
                val newLyrics = mediaLyricModel(newInfo)
                val oldArtwork = oldInfo?.let(::mediaArtwork)
                val newArtwork = mediaArtwork(newInfo)
                if (oldTitle == newTitle && oldArtist == newArtist &&
                    (oldLyrics == null) == (newLyrics == null) &&
                    (oldArtwork == null) == (newArtwork == null)
                ) return@runCatching
                val cards = ArrayList<Any>(1)
                cards.add(model)
                (Reflect.field(model, "d") as? List<*>)?.filterNotNull()?.let(cards::addAll)
                val state = Reflect.field(flow, "b") ?: return@runCatching
                Reflect.call(state, "g", cards)
                HookRuntime.runtimeInfo {
                    "Reconciled stalled Notification Center media flow: " +
                        "oldTitle=${oldTitle?.length ?: -1}/${oldTitle?.hashCode()}, " +
                        "newTitle=${newTitle?.length ?: -1}/${newTitle?.hashCode()}, " +
                        "cards=${cards.size}"
                }
            }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot reconcile Notification Center media flow" } }
        }
    }

    private fun installNativeSwitcherDiagnostics(loader: ClassLoader) {
        runCatching {
            val type = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.component.media.view.r", loader,
            )
            val method = type.getDeclaredMethod("c", String::class.java, Boolean::class.javaPrimitiveType)
            HookRuntime.hook("plugin:notification-center-switcher-diagnostics:${System.identityHashCode(loader)}",
                method, XposedInterface.Hooker { chain ->
                    chain.thisObject?.let { notificationSwitcherAnimations.remove(it)?.cancel() }
                    val before = if (HookRuntime.isLogsEnabled()) {
                        chain.thisObject?.let { switcher ->
                            runCatching {
                                val current = Reflect.field(switcher, "f") as? TextView
                                "visible=${current?.visibility}, " +
                                    "equals=${current?.text?.toString() == chain.args.getOrNull(0)}, " +
                                    "running=${(Reflect.field(switcher, "d") as? ValueAnimator)?.isRunning}"
                            }.getOrNull()
                        }
                    } else null
                    val result = chain.proceed()
                    if (!HookRuntime.isLogsEnabled()) return@Hooker result
                    val switcher = chain.thisObject ?: return@Hooker result
                    val field = synchronized(lyricTickStates) {
                        lyricTickStates.values.firstNotNullOfOrNull { state ->
                            val section = state.section.get() ?: return@firstNotNullOfOrNull null
                            when (switcher) {
                                Reflect.field(section, "A") -> "title"
                                Reflect.field(section, "B") -> "content"
                                else -> null
                            }
                        }
                    } ?: return@Hooker result
                    val animator = Reflect.field(switcher, "d") as? ValueAnimator
                    val first = Reflect.field(switcher, "b") as? TextView
                    val second = Reflect.field(switcher, "c") as? TextView
                    val current = Reflect.field(switcher, "f") as? TextView
                    HookRuntime.runtimeInfo {
                        "Notification Center native text call: field=$field, module=${moduleSwitcherCall.get()}, " +
                            "animate=${chain.args.getOrNull(1)}, running=${animator?.isRunning}, " +
                            "blocked=${Reflect.field(switcher, "g")}, " +
                            "textLength=${(chain.args.getOrNull(0) as? String)?.length}, " +
                            "firstVisibility=${first?.visibility}, secondVisibility=${second?.visibility}, " +
                            "currentFirst=${current === first}, currentShown=${current?.isShown}, " +
                            "firstParentShown=${(first?.parent as? View)?.isShown}, " +
                            "currentEquals=${current?.text?.toString() == chain.args.getOrNull(0)}, before=[$before]"
                    }
                    result
                })
        }.onFailure { HookRuntime.installWarn("Notification Center switcher diagnostics unavailable", it) }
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
        MediaCoverAppearanceHook.restoreSeedlingNativeClickPath(view)
    }

    internal fun trackedAlbumArtViewsForHotReload(): List<View> =
        synchronized(albumArtClickStates) { albumArtClickStates.keys.toList() }

    internal fun prepareForHotReload(): android.util.Pair<List<View>, List<android.util.Pair<View, Any>>> {
        synchronized(mediaModelRefreshLock) {
            pendingMediaModelRefresh?.let(lyricHandler::removeCallbacks)
            pendingMediaModelRefresh = null
            pendingParsedMediaModel = null
        }
        val sections = LinkedHashMap<View, Any>()
        synchronized(boundSections) {
            boundSections.forEach { (root, reference) -> reference.get()?.let { sections[root] = it } }
        }
        synchronized(lyricTickStates) {
            lyricTickStates.forEach { (root, tick) -> tick.section.get()?.let { sections[root] = it } }
            lyricTickStates.clear()
        }
        synchronized(pendingLyricTransitions) {
            pendingLyricTransitions.values.forEach(lyricHandler::removeCallbacks)
            pendingLyricTransitions.clear()
        }
        synchronized(boundSections) { boundSections.clear() }
        synchronized(boundMediaTextSignatures) { boundMediaTextSignatures.clear() }
        finishNotificationSwitcherAnimations()
        MusicCarouselStabilityHook.clearPendingRestoresForHotReload()
        return android.util.Pair.create(
            trackedAlbumArtViewsForHotReload(),
            sections.map { (root, section) -> android.util.Pair.create(root, section) },
        )
    }

    internal fun restoreAlbumArtClickRoutingAfterHotReload(
        views: List<View>, sections: List<Pair<View, Any>> = emptyList(),
        artworkModels: List<Pair<View, Any>> = emptyList(),
    ) {
        if (views.isEmpty() && sections.isEmpty() && artworkModels.isEmpty()) return
        val restore = Runnable {
            sections.forEach { (root, section) ->
                synchronized(boundSections) { boundSections[root] = WeakReference(section) }
            }
            val previousLoader = views.firstNotNullOfOrNull { view ->
                val type = runCatching { readOnClickListener(view)?.javaClass }.getOrNull()
                type?.takeIf { it.name == ALBUM_ART_CLICK_LISTENER_CLASS && it != AlbumArtClickListener::class.java }
                    ?.classLoader
            }
            if (previousLoader != null) {
                MediaCoverAppearanceHook.adoptCoversAfterReload(views, previousLoader, artworkModels)
            } else {
                MediaCoverAppearanceHook.restoreArtworkModelsAfterHotReload(artworkModels)
            }
            views.forEach { cover ->
                boundMediaSection(cover)?.let { rememberNotificationCenterSection(it, cover) }
                installAlbumArtClickRouting(cover)
            }
            syncNotificationCenterText()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            restore.run()
        } else {
            Handler(Looper.getMainLooper()).post(restore)
        }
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

    /** The OEM's Notification Center app-launch listener belongs to the card page. */

    internal fun routeNotificationCenterCoverToCardClick(cover: View): Boolean {
        if (!MusicMediaRowHook.isNotificationCenterForeground() ||
            cover.context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        ) return false
        return routeCoverToCardClick(cover, "Notification Center")
    }

    private fun routeCoverToCardClick(cover: View, surface: String): Boolean = runCatching {
        var page: View = cover
        while (page.javaClass.name !=
            "com.oplus.systemui.plugins.shared.template.section.media.MediaPlayerCardPageRootView") {
            page = page.parent as? View ?: return false
        }
        val listener = readOnClickListener(page) ?: return false
        val handled = page.performClick()
        HookRuntime.runtimeInfo {
            "$surface cover forwarded to OEM card click: handled=$handled, " +
                "listener=${listener.javaClass.name}"
        }
        handled
    }.getOrElse {
        HookRuntime.runtimeWarn(it) { "Cannot forward $surface cover click to OEM card" }
        false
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
        val pagerId = PluginResources.viewId(cover.resources, "music_viewpager")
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
                                if (HookRuntime.changedForLog(lastConsumerDiagnostics, key, state)) {
                                    HookRuntime.info(state)
                                }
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
                    if (HookRuntime.changedForLog(lastConsumerDiagnostics, "input", state)) HookRuntime.info(state)
                    chain.proceed()
                })
        }.onFailure { HookRuntime.installWarn("Music consumer diagnostics partly unavailable", it) }
    }

    /** Trace the OEM model flow only while the module's detailed logs are enabled. */
    private fun installMediaModelFlowDiagnostics(loader: ClassLoader) {
        runCatching {
            val flowCollector = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.G", loader,
            )
            val emit = flowCollector.declaredMethods.first { it.name == "a" && it.parameterCount == 2 }
            HookRuntime.hook("plugin:media-model-flow:${System.identityHashCode(loader)}", emit,
                XposedInterface.Hooker { chain ->
                    if (HookRuntime.isLogsEnabled()) {
                        val model = chain.args.getOrNull(0)
                        val title = model?.let(::mediaMetadata)?.let(::mediaTitle)
                        val state = "OEM media flow: source=${chain.thisObject?.let(System::identityHashCode)}, " +
                            "title=${title?.length ?: -1}/${title?.hashCode()}"
                        if (HookRuntime.changedForLog(lastMediaFlowDiagnostic, state)) HookRuntime.info(state)
                    }
                    chain.proceed()
                })
        }.onFailure { HookRuntime.installWarn("OEM media model flow diagnostics unavailable", it) }
    }

    /** Reconcile a visible page after the OEM adapter accepts a changed media model. */
    private fun installMediaBindingDiagnostics(loader: ClassLoader) {
        runCatching {
            val adapter = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.b1", loader,
            )
            val bind = adapter.declaredMethods.first { method ->
                method.name == "onBindViewHolder" && method.parameterCount == 2
            }
            HookRuntime.hook("plugin:media-model-at-bind:${System.identityHashCode(loader)}", bind,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (MusicMediaRowHook.isNotificationCenterForeground()) {
                        runCatching {
                            val holder = chain.args.getOrNull(0) ?: return@runCatching
                            val root = Reflect.field(holder, "itemView") as? View ?: return@runCatching
                            if (!isVisibleUnlockedCard(root)) return@runCatching
                            val card = Reflect.field(holder, "d") ?: return@runCatching
                            val metadata = mediaMetadata(card) ?: return@runCatching
                            val section = Reflect.field(holder, "b")
                            if (section != null &&
                                (Reflect.field(section, "j0") as? Bitmap) !== mediaArtwork(metadata)
                            ) {
                                // The section's artwork flow can lag a RecyclerView rebind.
                                // F(y) performs the OEM image transition and updates j0.
                                Reflect.call(section, "F", Reflect.field(metadata, "d"))
                                HookRuntime.runtimeInfo { "Rebound stale Notification Center cover from current media model" }
                            }
                            val lyricModel = mediaLyricModel(metadata)
                            val lyricLines = mediaLyricLines(lyricModel)
                            val singleLine = lyricLines?.takeIf { it.size == 1 }?.firstOrNull()
                            val signature = MediaTextSignature(
                                title = mediaTitle(metadata),
                                artist = mediaArtist(metadata),
                                lyricModel = lyricModel,
                                lyricLines = lyricLines,
                                lyricLineCount = lyricLines?.size ?: -1,
                                singleLineTime = lyricLineTime(singleLine),
                                singleLineText = lyricLineText(singleLine),
                            )
                            val textChanged = synchronized(boundMediaTextSignatures) {
                                boundMediaTextSignatures.put(root, signature)?.matches(signature) != true
                            }
                            if (!textChanged) synchronized(lyricTickStates) {
                                // A same-track OEM rebind can replace its text views. Let the
                                // current bind verify the visible line instead of skipping it.
                                lyricTickStates[root]?.textSyncValid = false
                            }
                            syncNotificationCenterText(root, card)
                        }.onFailure {
                            HookRuntime.runtimeWarn(it) { "Cannot sync bound Notification Center media text" }
                        }
                    }
                    if (HookRuntime.isLogsEnabled()) {
                        runCatching {
                            val holder = chain.args.getOrNull(0)
                            val itemView = holder?.let { Reflect.field(it, "itemView") as? View }
                            val locked = itemView?.context?.getSystemService(KeyguardManager::class.java)
                                ?.isKeyguardLocked
                            val index = chain.args.getOrNull(1) as? Int ?: -1
                            val card = holder?.let { Reflect.field(it, "d") }
                            val media = card?.let { Reflect.field(it, "c") }
                            val metadata = media?.let { Reflect.field(it, "a") }
                            val title = metadata?.let { Reflect.field(it, "h") as? String }
                            val artist = metadata?.let { Reflect.field(it, "i") as? String }
                            val lyric = metadata?.let { Reflect.field(it, "p") }
                            val lyricLines = lyric?.let { Reflect.field(it, "a") as? List<*> }
                            val supported = metadata?.let { Reflect.field(it, "q") as? Boolean }
                            fun textViewState(name: String): String {
                                val root = itemView ?: return "no-root"
                                val id = PluginResources.viewId(root.resources, name)
                                val view = if (id != 0) root.findViewById<View>(id) else null
                                val text = (view as? android.widget.TextView)?.text
                                return if (view == null) "missing" else
                                    "${text?.length ?: -1}/${view.visibility}/${view.alpha}/" +
                                        "${view.width}x${view.height}"
                            }
                            val state = "locked=$locked, index=$index, card=${card != null}, " +
                                "title=${title?.length ?: -1}, artist=${artist?.length ?: -1}, " +
                                "lyricLines=${lyricLines?.size ?: -1}, lyricSupported=$supported, " +
                                "titleA=${textViewState("title_text_a")}, " +
                                "contentA=${textViewState("content_text_a")}"
                            if (HookRuntime.changedForLog(lastConsumerDiagnostics, "media-bind-$index", state)) {
                                HookRuntime.info("OEM media pager bind: $state")
                            }
                        }.onFailure {
                            HookRuntime.runtimeWarn(it) { "Cannot inspect OEM media pager model at bind" }
                        }
                    }
                    result
                })
            HookRuntime.installInfo("OEM media pager binding diagnostics installed")
        }.onFailure { HookRuntime.installWarn("OEM media pager binding diagnostics unavailable", it) }

        runCatching {
            val callback = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.a1", loader,
            )
            val compare = callback.getDeclaredMethod("areContentsTheSame", Any::class.java, Any::class.java)
            HookRuntime.hook("plugin:media-model-content-comparison:${System.identityHashCode(loader)}", compare,
                XposedInterface.Hooker { chain ->
                    val nativeResult = chain.proceed() as? Boolean ?: true
                    val fields = runCatching {
                        fun metadata(card: Any?): Any? = card?.let { Reflect.field(it, "c") }
                            ?.let { Reflect.field(it, "a") }
                        val previous = metadata(chain.args.getOrNull(0))
                        val current = metadata(chain.args.getOrNull(1))
                        val oldTitle = previous?.let { Reflect.field(it, "h") as? String }
                        val newTitle = current?.let { Reflect.field(it, "h") as? String }
                        val oldArtist = previous?.let { Reflect.field(it, "i") as? String }
                        val newArtist = current?.let { Reflect.field(it, "i") as? String }
                        val oldLyric = previous?.let(::mediaLyricModel)
                        val newLyric = current?.let(::mediaLyricModel)
                        val oldArtwork = previous?.let(::mediaArtwork)
                        val newArtwork = current?.let(::mediaArtwork)
                        arrayOf<Any?>(oldTitle, newTitle, oldArtist, newArtist,
                            oldLyric, newLyric, oldArtwork, newArtwork)
                    }.getOrNull()
                    val titleChanged = fields != null && fields[0] != fields[1]
                    val artistChanged = fields != null && fields[2] != fields[3]
                    val lyricAvailabilityChanged = fields != null && (fields[4] != null) != (fields[5] != null)
                    val artworkChanged = fields != null && fields[6] !== fields[7]
                    val result = nativeResult && !titleChanged && !artistChanged &&
                        !lyricAvailabilityChanged && !artworkChanged
                    if (HookRuntime.isLogsEnabled()) {
                        runCatching {
                            val oldTitle = fields?.get(0) as? String
                            val newTitle = fields?.get(1) as? String
                            val oldArtist = fields?.get(2) as? String
                            val newArtist = fields?.get(3) as? String
                            fun metadata(card: Any?): Any? = card?.let { Reflect.field(it, "c") }
                                ?.let { Reflect.field(it, "a") }
                            val previous = metadata(chain.args.getOrNull(0))
                            val current = metadata(chain.args.getOrNull(1))
                            val oldLyric = previous?.let(::mediaLyricModel)
                            val newLyric = current?.let(::mediaLyricModel)
                            val state = "nativeSame=$nativeResult, same=$result, " +
                                "oldTitle=${oldTitle?.length ?: -1}, newTitle=${newTitle?.length ?: -1}, " +
                                "titleChanged=$titleChanged, oldArtist=${oldArtist?.length ?: -1}, " +
                                "newArtist=${newArtist?.length ?: -1}, artistChanged=$artistChanged, " +
                                "lyricAvailabilityChanged=$lyricAvailabilityChanged, artworkChanged=$artworkChanged, " +
                                "oldLyric=${oldLyric != null}, newLyric=${newLyric != null}, " +
                                "lyricChanged=${oldLyric != newLyric}"
                            if (HookRuntime.changedForLog(lastConsumerDiagnostics, "media-content-compare", state)) {
                                HookRuntime.info("OEM media content comparison: $state")
                            }
                        }.onFailure {
                            HookRuntime.runtimeWarn(it) { "Cannot inspect OEM media content comparison" }
                        }
                    }
                    result
                })
            HookRuntime.installInfo("OEM media content comparison diagnostics installed")
        }.onFailure { HookRuntime.installWarn("OEM media content comparison diagnostics unavailable", it) }
    }

    /** Follow the OEM time tick and let its text switchers animate lyric changes. */
    private fun installNotificationCenterLyricTiming(loader: ClassLoader) {
        runCatching {
            val section = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.s1", loader,
            )
            val timeUpdate = section.getDeclaredMethod("P", TextView::class.java, Long::class.javaObjectType)
            HookRuntime.hook("plugin:notification-center-lyric-time:${System.identityHashCode(loader)}",
                timeUpdate, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (!MusicMediaRowHook.isNotificationCenterForeground()) return@Hooker result
                    val timeView = chain.args.getOrNull(0) as? TextView ?: return@Hooker result
                    val positionSeconds = chain.args.getOrNull(1) as? Long ?: return@Hooker result
                    if (runCatching { timeView.resources.getResourceEntryName(timeView.id) }.getOrNull() != "tv_time") {
                        return@Hooker result
                    }
                    runCatching {
                        var root: View = timeView
                        while (root.javaClass.name !=
                            "com.oplus.systemui.plugins.shared.template.section.media.MediaPlayerCardPageRootView") {
                            root = root.parent as? View ?: return@runCatching
                        }
                        if (!isVisibleUnlockedCard(root)) return@runCatching
                        val card = boundCard(root) ?: return@runCatching
                        val sectionInstance = chain.thisObject ?: return@runCatching
                        synchronized(boundSections) { boundSections[root] = WeakReference(sectionInstance) }
                        val seekBar = Reflect.field(sectionInstance, "G") as? View
                        if (seekBar?.isPressed == true) {
                            synchronized(lyricTickStates) {
                                lyricTickStates[root]?.refreshAfterSeek = true
                            }
                            return@runCatching
                        }
                        val now = android.os.SystemClock.uptimeMillis()
                        val metadata = mediaMetadata(card)
                        val title = metadata?.let { mediaTitle(it) }
                        val artist = metadata?.let { mediaArtist(it) }.orEmpty()
                        val lyricModel = metadata?.let { mediaLyricModel(it) }
                        val lyricLines = mediaLyricLines(lyricModel)
                        val singleLine = lyricLines?.takeIf { it.size == 1 }?.firstOrNull()
                        val singleLineTime = lyricLineTime(singleLine)
                        val singleLineText = lyricLineText(singleLine)
                        val (shouldSync, animate) = synchronized(lyricTickStates) {
                            val tick = lyricTickStates[root]
                            if (tick == null) {
                                lyricTickStates[root] = LyricTickState(
                                    WeakReference(sectionInstance), card, positionSeconds, now,
                                )
                                true to false
                            } else {
                                // The OEM animates the seek bar through many whole-song positions
                                // after a drag. Do not turn those intermediate positions into lyrics.
                                val seekingAnimation = !tick.refreshAfterSeek &&
                                    kotlin.math.abs(positionSeconds - tick.positionSeconds) > 2L &&
                                    now - tick.lastTickUptime < SEEK_ANIMATION_WINDOW_MS
                                if (seekingAnimation) {
                                    tick.positionSeconds = positionSeconds
                                    tick.lastTickUptime = now
                                    tick.lastPositionChangeUptime = now
                                    tick.refreshAfterSeek = true
                                    return@synchronized false to false
                                }
                                val cardChanged = tick.card !== card || tick.section.get() !== sectionInstance
                                val positionChanged = tick.positionSeconds != positionSeconds
                                val refreshAfterSeek = tick.refreshAfterSeek
                                val normalAdvance = positionSeconds - tick.positionSeconds == 1L &&
                                    now - tick.lastPositionChangeUptime in NORMAL_TICK_MIN_MS..NORMAL_TICK_MAX_MS
                                val mediaTextSourceStillValid = tick.textSyncValid &&
                                    metadata != null &&
                                    tick.syncedMetadata === metadata &&
                                    tick.syncedTitle == title && tick.syncedArtist == artist &&
                                    tick.syncedLyricModel === lyricModel &&
                                    tick.syncedLyricLines === lyricLines &&
                                    tick.syncedLyricLineCount == (lyricLines?.size ?: -1) &&
                                    tick.syncedSingleLineTime == singleLineTime &&
                                    tick.syncedSingleLineText == singleLineText
                                val nextLineNotDue = tick.nextLyricAt?.let {
                                    positionSeconds * 1000L < it
                                } ?: true
                                val skipRepeatedScan = positionChanged && !cardChanged &&
                                    !tick.refreshAfterSeek && normalAdvance &&
                                    mediaTextSourceStillValid && nextLineNotDue
                                if (tick.section.get() !== sectionInstance) {
                                    tick.section = WeakReference(sectionInstance)
                                }
                                tick.card = card
                                tick.positionSeconds = positionSeconds
                                tick.lastTickUptime = now
                                if (positionChanged) tick.lastPositionChangeUptime = now
                                if (cardChanged) tick.pendingSeekPositionMillis = null
                                if (cardChanged || positionChanged || refreshAfterSeek) tick.refreshAfterSeek = false
                                ((cardChanged || positionChanged || refreshAfterSeek) && !skipRepeatedScan) to true
                            }
                        }
                        if (shouldSync) syncNotificationCenterText(
                            root, card, positionSeconds * 1000L,
                            animate = animate,
                        )
                    }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot update Notification Center lyric line" } }
                    result
                })
            HookRuntime.installInfo("Notification Center lyric timing hook installed")
        }.onFailure { HookRuntime.installWarn("Notification Center lyric timing hook unavailable", it) }
    }

    /** Use the seek target before the player's MediaSession and OEM position flow catch up. */
    private fun installNotificationCenterSeekRelease(loader: ClassLoader) {
        runCatching {
            val listener = Reflect.findClass(
                "com.oplus.systemui.plugins.shared.template.section.media.m1", loader,
            )
            val release = listener.declaredMethods.single { it.name == "b" && it.parameterCount == 1 }
            HookRuntime.hook("plugin:notification-center-lyric-seek-release:${System.identityHashCode(loader)}",
                release, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (!MusicMediaRowHook.isNotificationCenterForeground()) return@Hooker result
                    runCatching {
                        val section = chain.thisObject?.let { Reflect.field(it, "a") } ?: return@runCatching
                        val root = Reflect.field(section, "l") as? View ?: return@runCatching
                        if (!isVisibleUnlockedCard(root)) return@runCatching
                        val card = boundCard(root) ?: return@runCatching
                        val seekBar = chain.args.getOrNull(0) ?: return@runCatching
                        val progress = Reflect.call(seekBar, "getProgress") as? Int ?: return@runCatching
                        val seconds = Reflect.call(section, "v", progress) as? Long ?: return@runCatching
                        val targetMillis = seconds.coerceAtLeast(0L) * 1000L
                        val now = SystemClock.uptimeMillis()
                        synchronized(boundSections) { boundSections[root] = WeakReference(section) }
                        synchronized(lyricTickStates) {
                            val tick = lyricTickStates[root]?.takeIf { it.card === card }
                                ?: LyricTickState(WeakReference(section), card, seconds, now)
                                    .also { lyricTickStates[root] = it }
                            tick.section = WeakReference(section)
                            tick.positionSeconds = seconds
                            tick.lastTickUptime = now
                            tick.lastPositionChangeUptime = now
                            tick.refreshAfterSeek = true
                            tick.pendingSeekPositionMillis = targetMillis
                            tick.pendingSeekUptime = now
                        }
                        syncNotificationCenterText(root, card, targetMillis,
                            animate = true, preferPositionMillis = true)
                        HookRuntime.runtimeInfo { "Notification Center lyric seek released: targetSeconds=$seconds" }
                    }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot refresh lyric after seek release" } }
                    result
                })
            HookRuntime.installInfo("Notification Center lyric seek release hook installed")
        }.onFailure { HookRuntime.installWarn("Notification Center lyric seek release hook unavailable", it) }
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
    private val lastSubmitDiagnostic = AtomicReference<String>()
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
            HookRuntime.hook("plugin:preserve-selected-media-on-insert:${System.identityHashCode(loader)}", submit, XposedInterface.Hooker { chain ->
                val receiver = chain.thisObject ?: return@Hooker chain.proceed()
                val sectionInstance = runCatching { Reflect.field(receiver, "a") }.getOrNull()
                    ?: return@Hooker chain.proceed()
                val oldItems = runCatching { Reflect.call(receiver, "getCurrentList") as? List<*> }
                    .getOrNull().orEmpty()
                val newItems = chain.args.getOrNull(0) as? List<*> ?: return@Hooker chain.proceed()
                if (HookRuntime.isLogsEnabled()) {
                    fun titleSignature(item: Any?): String = runCatching {
                        val media = Reflect.field(requireNotNull(item), "c")
                        val info = media?.let { Reflect.field(it, "a") }
                        val title = info?.let { Reflect.field(it, "h") as? String }
                        "${title?.length ?: -1}/${title?.hashCode()}"
                    }.getOrDefault("unavailable")
                    val state = "OEM media list submit: adapter=${System.identityHashCode(receiver)}, " +
                        "old=${oldItems.size}:${titleSignature(oldItems.firstOrNull())}, " +
                        "new=${newItems.size}:${titleSignature(newItems.firstOrNull())}, " +
                        "sameList=${oldItems === newItems}"
                    if (HookRuntime.changedForLog(lastSubmitDiagnostic, state)) HookRuntime.info(state)
                }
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
            HookRuntime.hook("plugin:preserve-selected-media-page:${System.identityHashCode(loader)}", reset, XposedInterface.Hooker { chain ->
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
            HookRuntime.hook("plugin:clear-pending-selection-on-user-swipe:${System.identityHashCode(loader)}", pageSelected,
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
            state.nativeListener = unwrapPreviousPagerTouchListener(current)
            view.setOnTouchListener(wrapper)
        }
    }

    private fun unwrapPreviousPagerTouchListener(listener: View.OnTouchListener?): View.OnTouchListener? {
        if (listener == null) return null
        val previousState = listener.javaClass.declaredFields.firstNotNullOfOrNull { field ->
            runCatching {
                field.isAccessible = true
                field.get(listener)
            }.getOrNull()?.takeIf {
                it.javaClass.name == "module.sewolon.mediacard.MusicCarouselStabilityHook\$PagerTouchState"
            }
        } ?: return listener
        return runCatching { Reflect.field(previousState, "nativeListener") as? View.OnTouchListener }
            .getOrElse { listener }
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
                    ignoreFailure { Reflect.call(pager, "setCurrentItem", index, false) }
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
