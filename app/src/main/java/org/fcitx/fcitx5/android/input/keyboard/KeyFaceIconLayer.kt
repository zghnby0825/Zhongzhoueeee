package org.fcitx.fcitx5.android.input.keyboard

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import kotlin.math.min
import kotlin.math.roundToInt

internal class KeyFaceIconLayer(private val key: TextKeyView, private val image: ImageView) {
    private var sizePx = 0
    private var availableWidthPx = 0
    private var lastInk = 0
    private var lastAllowWide = false
    private var lastIconRevision = -1
    private var sharedLetterSizePx: Int? = null

    val isLetterIcon = key.themedLetterIconSlots != null || key.themedIconSlot in IconTheme.LETTER_SLOTS
    val preferredVisibleLetterSizePx: Int?
        get() = sizePx.takeIf { image.visibility == View.VISIBLE }
    var shrinkToFitSizePx: Int? = null
        private set

    fun applySharedLetterSize(size: Int?): Boolean {
        if (size == sharedLetterSizePx) return false
        sharedLetterSizePx = size
        return refresh()
    }

    private fun bucket(size: Int) = (size / SIZE_BUCKET_PX * SIZE_BUCKET_PX).coerceAtLeast(SIZE_BUCKET_PX)

    private fun fixedSize() = (DEFAULT_SIZE_DP * key.resources.displayMetrics.density).roundToInt()

    fun measure(width: Int, height: Int): Boolean {
        if (height <= 0) return false
        val size = bucket(min(fixedSize(), (height * MAX_HEIGHT_RATIO).roundToInt()))
        return bind(size, (width - 2 * key.keyFaceHorizontalInset).coerceAtLeast(0))
    }

    fun refresh(force: Boolean = true, beforeMeasurement: Boolean = false): Boolean {
        if (sizePx > 0) return bind(sizePx, availableWidthPx, force)
        if (!beforeMeasurement) return false
        val fallback = bucket(fixedSize())
        return bind(fallback, fallback, force)
    }

    private fun bind(size: Int, availableWidth: Int, force: Boolean = false): Boolean {
        val ink = key.resolveKeyFaceIconColor()
        val revision = IconThemeManager.iconRevision
        val allowWide = key.canWidenIconSlot && ThemeManager.prefs.wideKeyFaceIcons.getValue()
        val widthChanged = availableWidth != availableWidthPx && (allowWide || key.themedLetterIconSlots != null)
        availableWidthPx = availableWidth
        if (!force && size == sizePx && !widthChanged &&
            ink == lastInk && allowWide == lastAllowWide && revision == lastIconRevision
        ) {
            updateDescription()
            return false
        }
        sizePx = size
        lastInk = ink
        lastAllowWide = allowWide
        lastIconRevision = revision
        val info = IconThemeManager.resolveKeyFaceIcon(
            key.themedIconSlot, key.themedLetterIconSlots, size, availableWidth, ink, allowWide, sharedLetterSizePx
        )
        shrinkToFitSizePx = info?.fittingLetterSizePx?.takeIf { it < size }
        val params = image.layoutParams
        val resized = info != null && (params.width != info.widthPx || params.height != info.heightPx)
        if (info != null && resized) {
            params.width = info.widthPx
            params.height = info.heightPx
            image.layoutParams = params
        }
        val visibility = if (info == null) View.GONE else View.VISIBLE
        val visibilityChanged = image.visibility != visibility
        image.setImageDrawable(info?.drawable)
        image.imageTintList = if (info?.tintWithTheme == true) ColorStateList.valueOf(ink) else null
        if (info?.tintWithTheme == false) image.drawable?.setTintList(null)
        image.visibility = visibility
        key.mainText.visibility = if (info == null) View.VISIBLE else View.GONE
        updateDescription()
        return resized || visibilityChanged
    }

    fun updateDescription() {
        val label = if (image.visibility == View.VISIBLE) key.mainText.text.takeUnless { it.isNullOrBlank() }
        else null
        if (!TextUtils.equals(label, key.contentDescription)) key.contentDescription = label?.toString()
    }

    private companion object {
        const val DEFAULT_SIZE_DP = 24
        const val MAX_HEIGHT_RATIO = 0.68f
        const val SIZE_BUCKET_PX = 8
    }
}
