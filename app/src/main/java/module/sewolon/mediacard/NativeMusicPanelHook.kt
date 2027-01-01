package module.sewolon.mediacard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opens the OEM PhoneStyle media dialog directly from a SystemUI media-card cover. */
internal object NativeMusicPanelHook {
    private const val SEPARATE_QS_MANAGER = "com.oplus.systemui.separate.OplusSeparateQSManager"
    private const val SEPARATE_QS_PLUGIN = "com.android.systemui.plugins.qs.OplusSeparateQSPlugin"
    private const val MEDIA_DIALOG_LAUNCH_CONTROLLER =
        "com.oplusos.systemui.animation.MediaDialogLaunchAnimatorController"

    @Volatile private var separateQsManager: Any? = null
    @Volatile private var managerType: Class<*>? = null
    @Volatile private var openedController: Any? = null
    private var hiddenBackgroundBranch: WeakReference<View>? = null
    private var originalBranchAlpha = 1f
    private var branchFadeListener: ViewTreeObserver.OnPreDrawListener? = null
    private var branchFadeStart = 0L
    private var restoreAnimator: ValueAnimator? = null
    // Collapse: restore the notification branch as soon as the close animation starts.
    private var closingBranch: WeakReference<View>? = null
    private var closingBranchAlpha = 1f
    private var openingCover: WeakReference<View>? = null
    private var notificationTransition: NotificationMediaTransition? = null
    private var transitionController: Any? = null
    private var notificationMediaController: Any? = null
    private var detailCoverStartBounds: Rect? = null
    private val panelAnimationFraction = ThreadLocal<Float?>()
    @Volatile private var systemUiLoader: ClassLoader? = null
    private val transitionInstallLock = Any()
    private var transitionsInstalledFor: ClassLoader? = null
    private val settingsListener: (HookFeatureConfig.Settings) -> Unit = { settings ->
        if (settings.master && settings.mediaPanelOnCoverClick) {
            systemUiLoader?.let { loader ->
                synchronized(transitionInstallLock) {
                    if (transitionsInstalledFor !== loader) installTransitionHooks(loader)
                }
            }
        } else {
            val shouldCleanup = synchronized(transitionInstallLock) {
                val wasInstalled = transitionsInstalledFor != null
                val removed = HookRuntime.unhookPhoneStyleTransitionHooks()
                transitionsInstalledFor = null
                if (removed > 0) HookRuntime.settingsInfo("PhoneStyle cover hooks disabled; removed=$removed")
                wasInstalled || removed > 0
            }
            if (shouldCleanup) {
                if (Looper.myLooper() == Looper.getMainLooper()) prepareForHotReload()
                else Handler(Looper.getMainLooper()).post {
                    val current = HookRuntime.settingsSnapshot()
                    if (!current.master || !current.mediaPanelOnCoverClick) prepareForHotReload()
                }
            }
        }
    }

    // 1 = expanded PhoneStyle, 0 = collapsed notification card.
    private fun expandedPanelAlpha(openness: Float): Float =
        ((openness - 0.01f) / 0.20f).coerceIn(0f, 1f)

    // Collapse only: panel is opaque at CLOSE_PANEL_FADE_START and fully transparent at
    // CLOSE_PANEL_FADE_END. Raise END to make the panel vanish earlier.
    private const val CLOSE_PANEL_FADE_START = 0.30f
    private const val CLOSE_PANEL_FADE_END = 0f

    private fun closingPanelAlpha(openness: Float): Float =
        ((openness - CLOSE_PANEL_FADE_END) /
            (CLOSE_PANEL_FADE_START - CLOSE_PANEL_FADE_END)).coerceIn(0f, 1f)

    private fun smoothStep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    // Small cover fade-in: alpha 0 at openness START, alpha 1 at openness END.
    // Cubic ease-in: almost invisible at first, then accelerates, so the cover emerges
    // instead of popping in.
    private const val SMALL_COVER_FADE_START = 0.02f
    private const val SMALL_COVER_FADE_END = 0f

    private fun smallCoverAlpha(openness: Float): Float {
        val t = ((SMALL_COVER_FADE_START - openness) /
            (SMALL_COVER_FADE_START - SMALL_COVER_FADE_END)).coerceIn(0f, 1f)
        return t
    }

    private fun detailCoverCloseAlpha(openness: Float): Float = closingPanelAlpha(openness)

    private fun finishClosingBranch() {
        val branch = closingBranch?.get()
        closingBranch = null
        if (branch == null) return
        val alpha = closingBranchAlpha
        if (Looper.myLooper() == Looper.getMainLooper()) branch.alpha = alpha
        else branch.post { branch.alpha = alpha }
    }

    fun managerForHotReload(): Any? = separateQsManager

    fun prepareForHotReload() {
        val cleanup = {
            restoreBackgroundBranch()
            cleanupTransition()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup()
            return
        }
        // LSPosed calls onHotReloading on a Binder thread. ValueAnimator.cancel() and
        // transition View cleanup must run on the main Looper before the old hooks go away.
        val completed = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                cleanup()
            } catch (error: Throwable) {
                HookRuntime.hotReloadWarn("Cannot clean up PhoneStyle transition on main thread", error)
            } finally {
                completed.countDown()
            }
        }
        if (!completed.await(2, TimeUnit.SECONDS)) {
            HookRuntime.hotReloadWarn("PhoneStyle transition cleanup is still pending on main thread")
        }
    }

    fun restoreManager(manager: Any?) {
        if (manager?.javaClass?.name == SEPARATE_QS_MANAGER) separateQsManager = manager
    }

    fun install(loader: ClassLoader) {
        systemUiLoader = loader
        installManagerCapture(loader)
        HookRuntime.addSettingsListener(settingsListener)
    }

    private fun installManagerCapture(loader: ClassLoader) {
        runCatching {
            val managerType = Reflect.findClass(SEPARATE_QS_MANAGER, loader)
            this.managerType = managerType
            findExistingManager(managerType)?.let(::captureManager)
            managerType.declaredConstructors.forEachIndexed { index, constructor ->
                HookRuntime.hook("systemui:phone-style-manager:$index", constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        chain.thisObject?.let(::captureManager)
                        result
                    })
            }

            val pluginType = Reflect.findClass(SEPARATE_QS_PLUGIN, loader)
            val pluginConnected = managerType.getDeclaredMethod(
                "onPluginConnected", pluginType, Context::class.java,
            )
            HookRuntime.hook("systemui:phone-style-plugin-connected", pluginConnected,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    chain.thisObject?.let(::captureManager)
                    result
                })
            HookRuntime.installInfo("Native PhoneStyle media manager capture hooks installed")
        }.onFailure {
            HookRuntime.installWarn("Native PhoneStyle media manager capture unavailable", it)
        }
    }

    private fun installTransitionHooks(loader: ClassLoader) {
        runCatching {
            managerType?.let(::findExistingManager)?.let(::captureManager)
            val dialogType = Reflect.findClass("com.oplus.systemui.qs.media.OplusQsMediaDialogController", loader)
            val providerType = Reflect.findClass("com.android.systemui.animation.MediaViewProvider", loader)
            val panelAnimatorType = Reflect.findClass("com.android.systemui.animation.OplusMediaPanelAnimator", loader)
            val mediaLaunchType = Reflect.findClass(
                "com.oplusos.systemui.animation.MediaDialogLaunchAnimatorController", loader)
            mediaLaunchType.declaredMethods.filter {
                it.name == "onTransitionAnimationProgress" && it.parameterCount == 3
            }.forEach { method ->
                HookRuntime.hook("systemui:phone-style-notification-panel-alpha", method,
                    XposedInterface.Hooker { chain ->
                        if (chain.thisObject === notificationMediaController &&
                            notificationTransition != null
                        ) runCatching {
                            val state = chain.args.getOrNull(0) ?: return@runCatching
                            val progress = (chain.args.getOrNull(1) as? Number)?.toFloat()
                                ?.coerceIn(0f, 1f) ?: return@runCatching
                            val launching = Reflect.field(chain.thisObject!!, "isLaunching") == true
                            val openness = if (launching) progress else 1f - progress
                            Reflect.call(state, "setAlpha",
                                if (launching) expandedPanelAlpha(openness) else closingPanelAlpha(openness))
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot set PhoneStyle panel alpha" } }
                        chain.proceed()
                    })
            }
            val getGhost = runCatching {
                Class.forName("android.view.GhostView").getDeclaredMethod(
                    "getGhost", View::class.java,
                ).apply { isAccessible = true }
            }.getOrNull()
            val ghostControllerType = Reflect.findClass(
                "com.android.systemui.animation.GhostedViewTransitionAnimatorController", loader,
            )
            ghostControllerType.declaredConstructors.filter { it.parameterCount == 11 }.forEach { constructor ->
                val defaultArgs = constructor.parameterTypes.last() == Int::class.javaPrimitiveType
                val hookId = "systemui:phone-style-notification-close-radius:" +
                    if (defaultArgs) "default" else "primary"
                HookRuntime.hook(hookId, constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val cover = chain.args.getOrNull(0) as? View ?: return@runCatching
                            val transition = NotificationMediaTransition.fromCover(cover)
                                ?: return@runCatching
                            val controller = chain.thisObject ?: return@runCatching
                            val field = ghostControllerType.getDeclaredField("cornerRadius")
                            field.isAccessible = true
                            if (field.get(controller) == null) {
                                field.set(controller, transition.coverCornerRadius())
                            }
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot set PhoneStyle transition corner radius" } }
                        result
                    })
            }
            panelAnimatorType.declaredMethods.filter {
                it.name == "doAnimation" && it.parameterCount == 5
            }.forEach { method ->
                HookRuntime.hook("systemui:phone-style-notification-cover-source", method,
                    XposedInterface.Hooker { chain ->
                        runCatching {
                            val animator = chain.thisObject ?: return@runCatching
                            if (notificationTransition == null) return@runCatching
                            val launching = Reflect.field(animator, "isLaunching") == true
                            if (chain.args.getOrNull(0) == "TYPE_COVER_IMG") {
                                val progress = (chain.args.getOrNull(3) as? Number)?.toFloat()
                                    ?.coerceIn(0f, 1f) ?: return@runCatching
                                panelAnimationFraction.set(if (launching) progress else 1f - progress)
                            }
                            if (launching || chain.args.getOrNull(0) != "TYPE_COVER_IMG")
                                return@runCatching
                            val simpleInfo = chain.args.getOrNull(1) ?: return@runCatching
                            if (Reflect.call(simpleInfo, "getView") !==
                                Reflect.field(animator, "simpleCoverImg")) return@runCatching
                            val detailInfo = chain.args.getOrNull(2) ?: return@runCatching
                            val bounds = detailCoverStartBounds
                                ?: return@runCatching
                            val state = Reflect.call(detailInfo, "getLocValue") ?: return@runCatching
                            Reflect.call(state, "setLeft", bounds.left)
                            Reflect.call(state, "setTop", bounds.top)
                            Reflect.call(state, "setRight", bounds.right)
                            Reflect.call(state, "setBottom", bounds.bottom)
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot align PhoneStyle cover transition start" } }
                        try { chain.proceed() } finally { panelAnimationFraction.remove() }
                    })
            }
            panelAnimatorType.declaredMethods.filter {
                it.name == "doViewAnimation" && it.parameterCount == 5
            }.forEach { method ->
                HookRuntime.hook("systemui:phone-style-notification-panel-fade", method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (notificationTransition != null) runCatching {
                            val view = chain.args.getOrNull(1) as? View ?: return@runCatching
                            val openness = panelAnimationFraction.get() ?: return@runCatching
                            val alpha = when {
                                chain.args.getOrNull(0) == "TYPE_COVER_IMG" &&
                                    chain.args.getOrNull(4) == false &&
                                    view === chain.thisObject?.let { Reflect.field(it, "simpleCoverImg") } ->
                                    smallCoverAlpha(openness)
                                chain.args.getOrNull(0) == "TYPE_COVER_IMG" &&
                                    chain.args.getOrNull(4) == true &&
                                    view === chain.thisObject?.let { Reflect.field(it, "detailCoverImg") } -> {
                                    val closing = chain.thisObject
                                        ?.let { Reflect.field(it, "isLaunching") } != true
                                    if (closing) detailCoverCloseAlpha(openness)
                                    else {
                                        val controller = notificationMediaController ?: return@runCatching
                                        (Reflect.field(controller, "targetView") as? View)?.alpha
                                            ?: return@runCatching
                                    }
                                }
                                else -> return@runCatching
                            }
                            (getGhost?.invoke(null, view) as? View)?.alpha = alpha
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot fade PhoneStyle transition layer" } }
                        result
                    })
            }
            panelAnimatorType.declaredConstructors.filter { it.parameterCount == 2 }.forEach { constructor ->
                HookRuntime.hook("systemui:phone-style-notification-ghost-root", constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val transition = NotificationMediaTransition.fromProxy(chain.args.getOrNull(0))
                                ?: return@runCatching
                            val root = transition.root() ?: return@runCatching
                            val field = panelAnimatorType.getDeclaredField("mediaSimpleViewRootContainer")
                            field.isAccessible = true
                            field.set(chain.thisObject, root)
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot set notification media ghost root" } }
                        result
                    })
            }
            dialogType.declaredMethods.filter {
                it.name in setOf("createStartController", "createEndController") && it.parameterCount == 3
            }.forEach { method ->
                HookRuntime.hook("systemui:phone-style-notification-elements:${method.name}", method,
                    XposedInterface.Hooker { chain ->
                        val transition = notificationTransition
                        if (transition != null) ignoreFailure {
                            val pair = chain.args.getOrNull(0) ?: return@ignoreFailure
                            if (Reflect.call(pair, "getFirst") === transition.anchor()) {
                                chain.args[0] = Pair(transition.anchor(), transition.cornerRadius())
                            }
                        }
                        val result = chain.proceed()
                        if (chain.thisObject === openedController && result != null &&
                            result.javaClass.name == MEDIA_DIALOG_LAUNCH_CONTROLLER
                        ) runCatching {
                            val active = notificationTransition ?: return@runCatching
                            notificationMediaController = result
                            // This module's notification-card path needs the panel root to use
                            // the transition state's alpha instead of forcing alpha back to 1.
                            result.javaClass.getDeclaredField("needUseAlpha").apply {
                                isAccessible = true
                                setBoolean(result, true)
                            }
                            val detail = Reflect.field(result, "mediaDetail")
                            val field = result.javaClass.getDeclaredField("mediaSimple")
                            field.isAccessible = true
                            if (field.get(result) == null && detail != null) {
                                field.set(result, active.proxy(providerType, detail))
                                HookRuntime.runtimeInfo {
                                    "Notification media views connected to OEM PhoneStyle transition"
                                }
                            }
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot connect notification media transition" } }
                        result
                    })
            }
            val animationStart = dialogType.getDeclaredMethod(
                "onAnimationStart", Boolean::class.javaPrimitiveType,
            )
            HookRuntime.hook("systemui:phone-style-hide-source-at-animation-start", animationStart,
                XposedInterface.Hooker { chain ->
                    if (chain.thisObject === openedController) {
                        val launching = chain.args.getOrNull(0) == true
                        HookRuntime.runtimeInfo { "PhoneStyle animation started: launching=$launching" }
                        if (launching) hideBackgroundBranch(animate = true)
                        else restoreBackgroundBranch(animate = true)
                    }
                    chain.proceed()
                })
            val animationEnd = dialogType.getDeclaredMethod(
                "onAnimationEnd", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            )
            HookRuntime.hook("systemui:phone-style-hide-source-after-open", animationEnd,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (chain.thisObject === openedController && chain.args.getOrNull(0) == true &&
                        chain.args.getOrNull(1) == false
                    ) runCatching {
                        val dialog = Reflect.field(chain.thisObject!!, "mDialog") as? View
                            ?: return@runCatching
                        detailCoverStartBounds = findDetailCoverBounds(dialog)
                        HookRuntime.runtimeInfo {
                            "PhoneStyle cover close start: ${detailCoverStartBounds ?: "unavailable"}"
                        }
                    }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot capture PhoneStyle cover bounds" } }
                    if (chain.thisObject === openedController && chain.args.getOrNull(0) == true &&
                        chain.args.getOrNull(1) == false
                    ) hideBackgroundBranch()
                    if (chain.thisObject === transitionController && chain.args.getOrNull(0) == false) {
                        cleanupTransition()
                    }
                    HookRuntime.runtimeInfo {
                        "PhoneStyle animation ended: launching=${chain.args.getOrNull(0)}, " +
                            "cancelled=${chain.args.getOrNull(1)}, tracked=${chain.thisObject === openedController}"
                    }
                    result
                })
            val dismiss = dialogType.getDeclaredMethod("onDismiss")
            HookRuntime.hook("systemui:phone-style-restore-source-on-dismiss", dismiss,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    HookRuntime.runtimeInfo { "PhoneStyle dismissed: tracked=${chain.thisObject === openedController}" }
                    if (chain.thisObject === openedController) restoreBackgroundBranch()
                    if (chain.thisObject === transitionController) cleanupTransition()
                    result
                })
            val destroy = dialogType.getDeclaredMethod("destroy", Boolean::class.javaPrimitiveType)
            HookRuntime.hook("systemui:phone-style-destroy-diagnostics", destroy,
                XposedInterface.Hooker { chain ->
                    HookRuntime.runtimeInfo {
                        "PhoneStyle destroy requested: tracked=${chain.thisObject === openedController}, " +
                            "argument=${chain.args.getOrNull(0)}, caller=" +
                            Throwable().stackTrace.drop(2).take(7).joinToString(" <- ") {
                                "${it.className.substringAfterLast('.')}.${it.methodName}"
                            }
                    }
                    chain.proceed()
                })
            val interactorType = Reflect.findClass(
                "com.oplusos.systemui.viewdialog.domain.SysUIViewDialogInteractor", loader,
            )
            listOf(
                interactorType.getDeclaredMethod("dismissDialog", String::class.java),
                interactorType.getDeclaredMethod("cancelDetailAnimation"),
            ).forEach { method ->
                HookRuntime.hook("systemui:phone-style-${method.name}-diagnostics", method,
                    XposedInterface.Hooker { chain ->
                        if (method.name == "dismissDialog" && openedController != null &&
                            chain.args.getOrNull(0) in listOf("instant", "middle") &&
                            Throwable().stackTrace.any {
                                it.className.contains("qsClosingCallBack") &&
                                    it.methodName in listOf("onClosingBegin", "onClosingEnd")
                            }
                        ) {
                            HookRuntime.runtimeInfo {
                                "Ignored stale QS closing callback while Notification Center PhoneStyle is open"
                            }
                            return@Hooker null
                        }
                        if (openedController != null) HookRuntime.runtimeInfo {
                            "PhoneStyle interactor ${method.name}: argument=${chain.args.getOrNull(0)}, caller=" +
                                Throwable().stackTrace.drop(2).take(7).joinToString(" <- ") {
                                    "${it.className.substringAfterLast('.')}.${it.methodName}"
                                }
                        }
                        chain.proceed()
                    })
            }
            HookRuntime.installInfo("Native PhoneStyle media dialog direct hook installed")
            transitionsInstalledFor = loader
        }.onFailure {
            HookRuntime.installWarn("Native PhoneStyle media dialog hook unavailable", it)
        }
    }

    /** Resolves the OEM dialog controller from its Dagger Lazy factory without opening Quick Settings. */
    fun open(albumArtView: View): Boolean {
        val settings = HookRuntime.settingsSnapshot()
        if (!settings.master || !settings.mediaPanelOnCoverClick) return false
        val manager = separateQsManager ?: managerType?.let(::findExistingManager)?.also(::captureManager)
            ?: return unavailable("OplusSeparateQSManager was not captured")
        return runCatching {
            val factoryLazy = Reflect.field(manager, "qsMediaFactory")
                ?: error("OEM PhoneStyle media factory was unavailable")
            val factory = Reflect.call(factoryLazy, "get")
                ?: error("OEM PhoneStyle media factory returned null")
            val dialogController = Reflect.field(factory, "qsMediaDialogController")
                ?: error("OEM PhoneStyle dialog controller was unavailable")

            restoreBackgroundBranch()
            cleanupTransition()
            openedController = dialogController
            transitionController = dialogController
            openingCover = WeakReference(albumArtView)
            notificationTransition = NotificationMediaTransition.fromCover(albumArtView)

            // showPrompt stores this view as the launch-animation anchor, then asks the native
            // dialog interactor to show the full PhoneStyle media player. It does not require a
            // media tile or an attached Quick Settings media panel view.
            Reflect.call(dialogController, "showPrompt", notificationTransition?.anchor() ?: albumArtView)
            HookRuntime.runtimeInfo { "Requested native PhoneStyle media dialog directly from album art" }
            true
        }.onFailure {
            cleanupTransition()
            HookRuntime.runtimeWarn(it) { "Cannot open native PhoneStyle media dialog directly" }
        }.getOrDefault(false)
    }

    private fun hideBackgroundBranch(animate: Boolean = false) {
        val controller = openedController ?: return
        val cover = openingCover?.get() ?: return
        val dialog = runCatching { Reflect.field(controller, "mDialog") as? View }.getOrNull() ?: return
        if (!cover.isAttachedToWindow || !dialog.isAttachedToWindow) return
        fun path(view: View): List<View> = generateSequence(view) { it.parent as? View }.toList().asReversed()
        val sourcePath = path(cover)
        val dialogPath = path(dialog)
        val commonLength = sourcePath.zip(dialogPath).takeWhile { (a, b) -> a === b }.size
        // Hiding the shared root also hides PhoneStyle and its native blur. Only hide the
        // source branch when the dialog lives in a different child of that same root.
        if (commonLength == 0 || commonLength >= sourcePath.size || commonLength >= dialogPath.size) return
        val sourceBranch = sourcePath[commonLength]
        if (sourceBranch === dialogPath[commonLength]) return
        if (hiddenBackgroundBranch?.get() !== sourceBranch) {
            removeBranchFadeListener()
            originalBranchAlpha = sourceBranch.alpha
            hiddenBackgroundBranch = WeakReference(sourceBranch)
        }
        if (animate && branchFadeListener == null) {
            branchFadeStart = SystemClock.uptimeMillis()
            val listener = ViewTreeObserver.OnPreDrawListener {
                if (hiddenBackgroundBranch?.get() === sourceBranch) {
                    val fraction = ((SystemClock.uptimeMillis() - branchFadeStart) / 180f).coerceIn(0f, 1f)
                    sourceBranch.alpha = originalBranchAlpha * (1f - fraction)
                    if (fraction >= 1f) removeBranchFadeListener()
                }
                true
            }
            branchFadeListener = listener
            sourceBranch.viewTreeObserver.addOnPreDrawListener(listener)
            sourceBranch.invalidate()
            return
        }
        if (animate && branchFadeListener != null) return
        if (sourceBranch.alpha != 0f) {
            sourceBranch.alpha = 0f
            HookRuntime.runtimeInfo {
                "PhoneStyle hid source branch: ${sourceBranch.javaClass.simpleName}, " +
                    "common=${sourcePath[commonLength - 1].javaClass.simpleName}"
            }
        }
    }

    private fun restoreBackgroundBranch(animate: Boolean = false) {
        finishClosingBranch()
        removeBranchFadeListener()
        restoreAnimator?.cancel()
        restoreAnimator = null
        val branch = hiddenBackgroundBranch?.get()
        val alpha = originalBranchAlpha
        hiddenBackgroundBranch = null
        openingCover = null
        openedController = null
        if (branch != null) {
            val restore = {
                if (animate && branch.isAttachedToWindow) {
                    branch.alpha = 0f
                    closingBranch = WeakReference(branch)
                    closingBranchAlpha = alpha
                    // The notification branch fades in from the start of the close animation.
                    restoreAnimator = ValueAnimator.ofFloat(0f, alpha).apply {
                        duration = 180L
                        addUpdateListener { branch.alpha = it.animatedValue as Float }
                        start()
                    }
                } else branch.alpha = alpha
            }
            if (Looper.myLooper() == Looper.getMainLooper()) restore()
            else branch.post(restore)
        }
    }

    private fun removeBranchFadeListener() {
        val listener = branchFadeListener ?: return
        branchFadeListener = null
        hiddenBackgroundBranch?.get()?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnPreDrawListener(listener)
    }

    private fun cleanupTransition() {
        finishClosingBranch()
        notificationTransition?.removeAnchor()
        notificationTransition = null
        transitionController = null
        notificationMediaController = null
        detailCoverStartBounds = null
        panelAnimationFraction.remove()
    }

    private fun findDetailCoverBounds(detailView: View): Rect? {
        val root = detailView.rootView
        val resources = detailView.resources
        val layoutId = resources.getIdentifier(
            "oplus_media_panel_container_photo_layout", "id", "com.android.systemui")
        val photoId = resources.getIdentifier(
            "oplus_media_panel_container_photo", "id", "com.android.systemui")
        if (layoutId == 0 || photoId == 0) return null
        val layout = root.findViewById<View>(layoutId) ?: return null
        val photo = layout.findViewById<View>(photoId) ?: return null
        if (!photo.isAttachedToWindow || photo.width <= 0 || photo.height <= 0) return null
        val location = IntArray(2)
        photo.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + photo.width, location[1] + photo.height)
    }

    private fun captureManager(manager: Any) {
        separateQsManager = manager
        if (HookRuntime.isLogsEnabled()) {
            HookRuntime.info("Captured native PhoneStyle dialog factory host: ${manager.javaClass.name}")
        }
    }

    /** Recover an instance constructed before this hook generation was installed. */
    private fun findExistingManager(type: Class<*>): Any? = runCatching {
        type.declaredFields.firstNotNullOfOrNull { field ->
            if (!Modifier.isStatic(field.modifiers) || !type.isAssignableFrom(field.type)) {
                return@firstNotNullOfOrNull null
            }
            runCatching {
                if (!field.isAccessible) field.isAccessible = true
                field.get(null)
            }.getOrNull()?.takeIf(type::isInstance)
        }
    }.getOrNull()

    private fun unavailable(reason: String): Boolean {
        HookRuntime.runtimeWarn { "Native PhoneStyle media dialog unavailable: $reason" }
        return false
    }

}
