/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import splitties.dimensions.dp

/**
 * 独立圆角胶囊顶栏背景：按宿主宽高比自适应水平/垂直内缩与圆角，
 * 不重写 `getPadding`，避免挤压工具栏按钮或干扰 `InputView` 边距。
 */
private class StandaloneBarColorDrawable(
    color: Int,
    private val insetHPx: Float,
    private val insetVPx: Float,
    private val cornerRadiusPx: Float,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
    private val drawRect = RectF()
    private val baseAlpha = Color.alpha(color)
    private var drawableAlpha = 255

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty || paint.color == Color.TRANSPARENT) return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val insetH = minOf(insetHPx, w * 0.04f)
        val insetV = minOf(insetVPx, h * 0.10f)
        drawRect.set(
            bounds.left + insetH,
            bounds.top + insetV,
            bounds.right - insetH,
            bounds.bottom - insetV,
        )
        if (drawRect.isEmpty) return
        val radius = minOf(cornerRadiusPx, drawRect.height() / 2f)
        canvas.drawRoundRect(drawRect, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        paint.alpha = (baseAlpha * drawableAlpha) / 255
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 解析顶栏 / 候选栏的整条背景：
 * 1. 若启用顶栏贴图且存在 `ThemeSurface.BAR`，优先返回该独立贴图；
 * 2. 若启用独立胶囊顶栏背景，则绘制圆角纯色胶囊（`keyBorder = true` 时依然生效，支持随时换色）；
 * 3. 否则保持历史行为：`keyBorder = true` 时透明透出键盘底图，`false` 时填满 `barColor`。
 */
internal fun Theme.barBackgroundDrawable(context: Context, keyBorder: Boolean): Drawable {
    val custom = this as? Theme.Custom
    if (custom != null && custom.barUsesSurfaceImage) {
        surfaceDrawable(ThemeSurface.BAR, useNinePatch = true)?.let { return it }
    }
    if (custom != null && custom.standaloneBarBackground) {
        return StandaloneBarColorDrawable(
            color = barColor,
            insetHPx = context.dp(5f),
            insetVPx = context.dp(3f),
            cornerRadiusPx = context.dp(12f),
        )
    }
    return ColorDrawable(if (keyBorder) Color.TRANSPARENT else barColor)
}
