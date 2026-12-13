/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.icon

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.drawToBitmap
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.R.attr.colorOnSurface
import com.google.android.material.R.attr.colorOnSurfaceVariant
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.utils.settingsColor
import splitties.dimensions.dp
import kotlin.math.roundToInt

/** The editable dropdown still filters and inserts the original slot name. */
internal class IconSlotPreviewAdapter(context: Context, slots: List<String>) :
    ArrayAdapter<String>(context, 0, slots) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
        (convertView as? IconSlotRow ?: IconSlotRow(context)).apply { bind(getItem(position)!!) }

    override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup) =
        getView(position, convertView, parent)
}

private class IconSlotRow(context: Context) : LinearLayout(context) {
    private val ink = context.settingsColor(colorOnSurface)
    private val size = dp(32)
    private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val glyph = previewGlyph(context)
    private val name = TextView(context).apply {
        textSize = 14f
        setTextColor(ink)
    }
    private val note = TextView(context).apply {
        textSize = 12f
        setTextColor(context.settingsColor(colorOnSurfaceVariant))
    }
    private val preview = IconSlotPreview(this) { content ->
        image.imageTintList = content.tint
        image.setImageDrawable(content.drawable)
        glyph.text = content.glyph ?: if (content.drawable == null && content.note != 0) "—" else ""
        note.visibility = if (content.note == 0) GONE else VISIBLE
        if (content.note != 0) note.setText(content.note)
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPaddingRelative(dp(16), dp(6), dp(16), dp(6))
        addView(FrameLayout(context).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(image, FrameLayout.LayoutParams(-1, -1))
            addView(glyph, FrameLayout.LayoutParams(-1, -1))
        }, LayoutParams(size, size))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(name)
            addView(note)
        }, LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
    }

    fun bind(slot: String) {
        name.text = slot
        preview.bind(slot)
    }
}

internal fun TextInputLayout.bindSelectedIconSlotPreview(input: EditText) {
    val size = dp(32)
    setStartIconScaleType(ImageView.ScaleType.CENTER_INSIDE)
    setStartIconCheckable(false)
    val glyph by lazy {
        previewGlyph(context).apply { layoutParams = ViewGroup.LayoutParams(size, size) }
    }
    val preview = IconSlotPreview(this) { content ->
        setStartIconTintList(content.tint)
        startIconDrawable = content.drawable?.fitIconSlotSize(size) ?: content.glyph?.let { text ->
            glyph.text = text
            val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            glyph.measure(spec, spec)
            glyph.layout(0, 0, size, size)
            glyph.drawToBitmap().toDrawable(resources)
        }
    }
    input.doAfterTextChanged { preview.bind(it?.toString().orEmpty().trim()) }
    preview.bind(input.text.toString().trim())
}

private fun previewGlyph(context: Context) = TextView(context).apply {
    gravity = Gravity.CENTER
    textSize = 16f
    setSingleLine()
    ellipsize = TextUtils.TruncateAt.END
    setTextColor(context.settingsColor(colorOnSurface))
}

// A theme can scale its icons above 32 dp or supply a wide bitmap. Keep the field's icon box stable.
private fun Drawable.fitIconSlotSize(size: Int): Drawable {
    val width = intrinsicWidth.takeIf { it > 0 } ?: size
    val height = intrinsicHeight.takeIf { it > 0 } ?: size
    val scale = size.toFloat() / maxOf(width, height)
    return LayerDrawable(arrayOf(this)).apply {
        setLayerSize(0, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
        setLayerGravity(0, Gravity.CENTER)
    }
}

private data class IconSlotPreviewContent(
    val drawable: Drawable? = null,
    val tint: ColorStateList? = null,
    val glyph: String? = null,
    val note: Int = 0
)

private class IconSlotPreview(
    private val anchor: View,
    private val show: (IconSlotPreviewContent) -> Unit
) : View.OnAttachStateChangeListener {
    private val ink = anchor.context.settingsColor(colorOnSurface)
    private val referenceTint = ColorStateList.valueOf(anchor.context.settingsColor(colorOnSurfaceVariant))
    private val size = anchor.dp(32)
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val themeListener = IconThemeManager.OnIconThemeChangeListener { updatePreview() }
    private var load: Job? = null
    private var boundSlot = ""

    init {
        anchor.addOnAttachStateChangeListener(this)
        if (anchor.isAttachedToWindow) onViewAttachedToWindow(anchor)
    }

    fun bind(slot: String) {
        boundSlot = slot
        updatePreview()
    }

    override fun onViewAttachedToWindow(view: View) {
        IconThemeManager.addOnChangedListener(themeListener)
        updatePreview()
    }

    override fun onViewDetachedFromWindow(view: View) {
        IconThemeManager.removeOnChangedListener(themeListener)
        load?.cancel()
    }

    private fun updatePreview() {
        load?.cancel()
        val slot = boundSlot
        if (slot.isEmpty()) {
            show(IconSlotPreviewContent())
            return
        }
        val theme = IconThemeManager.activeTheme
        val enabled = theme.isCategoryEnabled(IconTheme.categoryForSlot(slot))
        val value = theme.resolveEnabledIcon(slot)
        if (value == null) {
            showReference(slot, if (enabled) 0 else R.string.layout_editor_icon_slot_disabled)
        } else if (!SlotRowUi.isGraphicContent(value)) {
            if (IconTheme.supportsTextInput(slot)) {
                show(IconSlotPreviewContent(
                    glyph = SlotRowUi.previewSummary(value), note = R.string.layout_editor_icon_slot_text
                ))
            } else {
                showReference(slot, R.string.layout_editor_icon_slot_invalid)
            }
        } else {
            show(IconSlotPreviewContent())
            // Popup measurement also requests rows. Decode only visible rows and cancel on reuse.
            if (!anchor.isAttachedToWindow) return
            load = scope.launch {
                val info = withContext(Dispatchers.IO) { IconThemeManager.resolveIconDrawableInfo(slot, size, ink) }
                if (theme !== IconThemeManager.activeTheme) {
                    updatePreview()
                } else if (info == null) {
                    showReference(slot, R.string.layout_editor_icon_slot_invalid)
                } else {
                    show(IconSlotPreviewContent(
                        drawable = info.drawable, tint = if (info.tintWithTheme) ColorStateList.valueOf(ink) else null
                    ))
                }
            }
        }
    }

    private fun showReference(slot: String, reason: Int) {
        val res = getDefaultIconResForSlot(slot)
        val drawable = if (res == 0) null else AppCompatResources.getDrawable(anchor.context, res)
        val glyph = if (drawable == null) defaultIconSlotGlyph(slot) else null
        show(IconSlotPreviewContent(
            drawable = drawable,
            tint = if (drawable == null) null else referenceTint,
            glyph = glyph,
            note = when {
                reason != 0 -> reason
                drawable != null || glyph != null -> R.string.layout_editor_icon_slot_reference
                else -> R.string.layout_editor_icon_slot_missing
            }
        ))
    }
}
