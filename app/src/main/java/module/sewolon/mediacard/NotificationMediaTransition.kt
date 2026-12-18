package module.sewolon.mediacard

import android.graphics.Color
import android.graphics.Outline
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/** Supplies the notification card's existing views to ColorOS's media-panel animator. */
internal class NotificationMediaTransition private constructor(
    private val card: View,
    private val cover: View,
) : InvocationHandler {
    private val ids = card.resources
    private val pkg = "com.oplus.systemui.plugins"
    private val originalCoverOutline = cover.outlineProvider
    private val originalCoverClip = cover.clipToOutline
    private var geometryAnchor: View? = null

    private fun view(name: String): View? {
        val id = ids.getIdentifier(name, "id", pkg)
        return if (id == 0) null else card.findViewById(id)
    }

    fun proxy(type: Class<*>, detail: Any?): Any = Proxy.newProxyInstance(
        type.classLoader, arrayOf(type), this,
    ).also { detailProvider = detail }

    private var detailProvider: Any? = null

    override fun invoke(proxy: Any, method: java.lang.reflect.Method, args: Array<out Any?>?): Any? =
        when (method.name) {
            "getContainer" -> card
            "getCoverImg" -> cover
            "getTitle" -> view("title_text_container")
            "getText" -> view("content_text_container")
            "getPreButton" -> view("btn_prev")
            "getPlayOrPauseButton" -> view("btn_play_pause_container") ?: view("btn_play_pause")
            "getNextButton" -> view("btn_next")
            "getMediaOutputBtn" -> view("btn_right")
            "getAppIcon", "getMediaOutputSwitchBtn" -> view("img_top_right_icon")
            "getSeekBarPlaceholder" -> view("seekbar_container")
            "getCoverImgRadius", "getCoverImgBottomRadius" -> 12f * card.resources.displayMetrics.density
            "getContainerCornerRadius" -> 28f * card.resources.displayMetrics.density
            "getToken" -> detailProvider?.let { runCatching { Reflect.call(it, "getToken") }.getOrNull() }
            "getPressScale" -> 1f
            "getOffsetPixels" -> 0
            "isMediaLoading", "isMediaPageIndicatorBesideCarousel" -> false
            "getChildViews" -> emptyList<View>()
            "setLaunchingAnimating", "updateFinishExpand", "updateBlurProgress",
            "prepareContainerMasterClip", "restoreContainerMasterClip", "restoreCarouselContainerOutline",
            "delegateCoverClipToMasterClip", "resetAppIconCornerRadius", "updateAppIconCornerRadius",
            "updateContainerMasterClip" -> null
            "updateCoverImgCornerRadius" -> {
                val top = (args?.getOrNull(0) as? Number)?.toFloat() ?: 0f
                val bottom = (args?.getOrNull(1) as? Number)?.toFloat() ?: top
                setCoverRadii(top, bottom)
                null
            }
            "updateCoverImgCornerRadii" -> {
                val top = (args?.getOrNull(1) as? Number)?.toFloat() ?: 0f
                val bottom = (args?.getOrNull(3) as? Number)?.toFloat() ?: top
                setCoverRadii(top, bottom)
                null
            }
            "resetCoverImgCornerRadius", "resetView" -> {
                restoreCoverRadius()
                null
            }
            "toString" -> "NotificationMediaTransition(${card.javaClass.simpleName})"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            else -> null
        }

    private fun setCoverRadii(top: Float, bottom: Float) {
        if (!cover.isAttachedToWindow) return
        cover.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val path = Path().apply {
                    addRoundRect(0f, 0f, view.width.toFloat(), view.height.toFloat(),
                        floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom),
                        Path.Direction.CW)
                }
                outline.setConvexPath(path)
            }
        }
        cover.clipToOutline = true
        cover.invalidateOutline()
    }

    fun restoreCoverRadius() {
        cover.outlineProvider = originalCoverOutline
        cover.clipToOutline = originalCoverClip
        cover.invalidateOutline()
    }

    companion object {
        fun fromProxy(value: Any?): NotificationMediaTransition? =
            value?.takeIf { Proxy.isProxyClass(it.javaClass) }?.let {
                runCatching { Proxy.getInvocationHandler(it) as? NotificationMediaTransition }.getOrNull()
            }

        fun fromCover(cover: View): NotificationMediaTransition? {
            val resources = cover.resources
            val previousId = resources.getIdentifier("btn_prev", "id", "com.oplus.systemui.plugins")
            val titleId = resources.getIdentifier("title_text_container", "id", "com.oplus.systemui.plugins")
            if (previousId == 0 || titleId == 0) return null
            var candidate: View? = cover
            repeat(8) {
                candidate = candidate?.parent as? View
                val card = candidate ?: return null
                if (card.findViewById<View>(previousId) != null &&
                    card.findViewById<View>(titleId) != null
                ) return NotificationMediaTransition(card, cover)
            }
            return null
        }
    }

    fun anchor(): View {
        geometryAnchor?.let { return it }
        val cardFrame = card as? FrameLayout ?: return cover
        return View(card.context).apply {
            background = ColorDrawable(Color.TRANSPARENT)
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            cardFrame.addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            geometryAnchor = this
        }
    }

    fun removeAnchor() {
        geometryAnchor?.let { (it.parent as? ViewGroup)?.removeView(it) }
        geometryAnchor = null
        restoreCoverRadius()
    }

    fun root(): ViewGroup? = card.rootView as? ViewGroup

    fun cornerRadius(): Float = 28f * card.resources.displayMetrics.density

    fun coverCornerRadius(): Float {
        val radiusId = cover.resources.getIdentifier(
            "media_card_album_art_corner_size", "dimen", "com.oplus.systemui.plugins",
        )
        return if (radiusId != 0) cover.resources.getDimension(radiusId)
        else 10f * cover.resources.displayMetrics.density
    }

    fun usesCoverAnchor(): Boolean = card !is FrameLayout
}
