package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import org.fcitx.fcitx5.android.data.theme.IconThemeManager.KeyFaceIconInfo
import java.util.WeakHashMap

private val inkColumns = WeakHashMap<Bitmap, IntRange>()

private fun Bitmap.inkColumns(): IntRange = synchronized(inkColumns) {
    inkColumns.getOrPut(this) {
        var first = width
        var last = -1
        val pixels = IntArray(width)
        for (row in 0 until height) {
            getPixels(pixels, 0, width, 0, row, width, 1)
            for (column in pixels.indices) {
                if (pixels[column] ushr 24 != 0) {
                    first = minOf(first, column)
                    last = maxOf(last, column)
                }
            }
            if (first == 0 && last == width - 1) break
        }
        first..last
    }
}

internal fun keyFaceLetterGroup(
    icons: List<KeyFaceIconInfo>,
    size: Int,
    available: Int,
    inkColor: Int,
    sharedLetterSizePx: Int?
): KeyFaceIconInfo? {
    val letters = icons.map { it.drawable as? BitmapDrawable ?: return null }
    val ink = letters.map { it.bitmap.inkColumns().takeUnless(IntRange::isEmpty) ?: return null }
    val inkWidths = ink.map { it.last - it.first + 1 }
    val inkWidth = inkWidths.sum()
    val fullWidth = size * letters.size
    // Only longer groups trigger shrinking when their ink exceeds the width. A pair can
    // use the size already chosen for the keyboard if its ink fits at that size.
    val fittingSize = if (letters.size > 2 && available < inkWidth) available * size / inkWidth else size
    val height = minOf(fittingSize, sharedLetterSizePx ?: size)
    if (height <= 0) return null
    val drawingWidth = minOf(fullWidth.toLong(), available.toLong() * size / height).toInt()
    if (drawingWidth < inkWidth) return null
    val width = (drawingWidth * height + size - 1) / size
    val starts = if (drawingWidth == fullWidth) {
        List(letters.size) { it * size }
    } else {
        val gaps = ink.zipWithNext { left, right -> size - 1 - left.last + right.first }
        val fullGapWidth = gaps.sum()
        val spare = drawingWidth - inkWidth
        val gapWidth = minOf(fullGapWidth, spare)
        var inkStart = (spare - gapWidth) / 2
        var precedingGaps = 0
        List(letters.size) { index ->
            val gapBefore = if (fullGapWidth == 0) 0 else precedingGaps * gapWidth / fullGapWidth
            val start = inkStart + gapBefore - ink[index].first
            inkStart += inkWidths[index]
            precedingGaps += gaps.getOrElse(index) { 0 }
            start
        }
    }
    letters.forEachIndexed { index, drawable ->
        val start = starts[index]
        drawable.setBounds(start, 0, start + size, size)
        if (icons[index].tintWithTheme) drawable.setTint(inkColor)
    }
    val drawable = LetterGroupDrawable(letters, drawingWidth, size, width, height)
    return KeyFaceIconInfo(drawable, false, width, height, fittingSize)
}

private class LetterGroupDrawable(
    private val letters: List<Drawable>,
    private val drawingWidth: Int,
    private val size: Int,
    private val width: Int,
    private val height: Int
) : Drawable() {
    override fun getIntrinsicWidth() = width

    override fun getIntrinsicHeight() = height

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val scale = minOf(bounds.width().toFloat() / drawingWidth, bounds.height().toFloat() / size)
        val saved = canvas.save()
        canvas.clipRect(bounds)
        canvas.translate(
            bounds.exactCenterX() - drawingWidth * scale / 2,
            bounds.exactCenterY() - size * scale / 2
        )
        canvas.scale(scale, scale)
        letters.forEach { it.draw(canvas) }
        canvas.restoreToCount(saved)
    }

    override fun setAlpha(alpha: Int) {
        letters.forEach { it.alpha = alpha }
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        letters.forEach { it.colorFilter = colorFilter }
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
