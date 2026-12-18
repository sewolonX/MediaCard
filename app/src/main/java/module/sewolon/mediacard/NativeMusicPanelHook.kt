package module.sewolon.mediacard

import android.content.Context
import android.animation.ValueAnimator
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference

/** Opens the OEM PhoneStyle media dialog directly from a SystemUI media-card cover. */
internal object NativeMusicPanelHook {
    private const val SEPARATE_QS_MANAGER = "com.oplus.systemui.separate.OplusSeparateQSManager"
    private const val SEPARATE_QS_PLUGIN = "com.android.systemui.plugins.qs.OplusSeparateQSPlugin"

    @Volatile private var separateQsManager: Any? = null
    @Volatile private var managerType: Class<*>? = null
    @Volatile private var openedController: Any? = null
    private var hiddenBackgroundBranch: WeakReference<View>? = null
    private var originalBranchAlpha = 1f
    private var branchFadeListener: ViewTreeObserver.OnPreDrawListener? = null
    private var branchFadeStart = 0L
    private var restoreAnimator: ValueAnimator? = null
    private var openingCover: WeakReference<View>? = null
    private var notificationTransition: NotificationMediaTransition? = null
    private var transitionController: Any? = null

    fun managerForHotReload(): Any? = separateQsManager

    fun prepareForHotReload() {
        restoreBackgroundBranch()
        cleanupTransition()
    }

    fun restoreManager(manager: Any?) {
        if (manager?.javaClass?.name == SEPARATE_QS_MANAGER) separateQsManager = manager
    }

    fun install(loader: ClassLoader) {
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
            val dialogType = Reflect.findClass("com.oplus.systemui.qs.media.OplusQsMediaDialogController", loader)
            val providerType = Reflect.findClass("com.android.systemui.animation.MediaViewProvider", loader)
            val panelAnimatorType = Reflect.findClass("com.android.systemui.animation.OplusMediaPanelAnimator", loader)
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
            val getGhost = runCatching {
                Class.forName("android.view.GhostView").getDeclaredMethod(
                    "getGhost", View::class.java,
                ).apply { isAccessible = true }
            }.getOrNull()
            panelAnimatorType.declaredMethods.filter {
                it.name == "doViewAnimation" && it.parameterCount == 5
            }.forEach { method ->
                HookRuntime.hook("systemui:phone-style-notification-cover-duplicate", method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val animator = chain.thisObject ?: return@runCatching
                            if (notificationTransition == null ||
                                Reflect.field(animator, "isLaunching") != false ||
                                chain.args.getOrNull(0) != "TYPE_COVER_IMG" ||
                                chain.args.getOrNull(4) != false
                            ) return@runCatching
                            val cover = chain.args.getOrNull(1) as? View ?: return@runCatching
                            if (cover !== Reflect.field(animator, "simpleCoverImg")) return@runCatching
                            val ghost = getGhost?.invoke(null, cover) as? View ?: return@runCatching
                            ghost.alpha = 0f
                        }.onFailure { HookRuntime.runtimeWarn(it) { "Cannot hide enlarged source-cover ghost" } }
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
                        if (transition != null) runCatching {
                            val pair = chain.args.getOrNull(0) ?: return@runCatching
                            if (Reflect.call(pair, "getFirst") === transition.anchor()) {
                                chain.args[0] = Pair(transition.anchor(), transition.cornerRadius())
                            }
                        }
                        val result = chain.proceed()
                        if (chain.thisObject === openedController && result != null &&
                            result.javaClass.name == "com.oplusos.systemui.animation.MediaDialogLaunchAnimatorController"
                        ) runCatching {
                            val active = notificationTransition ?: return@runCatching
                            val detail = Reflect.field(result, "mediaDetail")
                            val field = result.javaClass.getDeclaredField("mediaSimple")
                            field.isAccessible = true
                            if (field.get(result) == null && detail != null) {
                                field.set(result, active.proxy(providerType, detail))
                                HookRuntime.runtimeInfo { "Notification media views connected to OEM PhoneStyle transition" }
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
        }.onFailure {
            HookRuntime.installWarn("Native PhoneStyle media dialog hook unavailable", it)
        }
    }

    /** Resolves the OEM dialog controller from its Dagger Lazy factory without opening Quick Settings. */
    fun open(albumArtView: View): Boolean {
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
        notificationTransition?.removeAnchor()
        notificationTransition = null
        transitionController = null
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
