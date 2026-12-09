/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.candidates

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeSurface
import org.fcitx.fcitx5.android.data.theme.ThemeSurfaceImage
import org.fcitx.fcitx5.android.data.theme.surfaceDrawable
import splitties.dimensions.dp

internal class CandidateSurfaceDrawable : StateListDrawable()

internal fun Theme.floatingWindowNinePatch(): Drawable? {
    val custom = this as? Theme.Custom ?: return null
    if (!custom.floatingCandidatesUseNinePatch) return null
    val slots = listOf(
        ThemeSurface.PREEDIT,
        ThemeSurface.CANDIDATE,
        ThemeSurface.TOOL,
        ThemeSurface.FUNCTION,
    )
    for (slot in slots) {
        val path = custom.surfaceImages[slot] ?: continue
        if (ThemeSurfaceImage.isNinePatch(path)) {
            return ThemeSurfaceImage.drawable(path, useNinePatch = true)
        }
    }
    return null
}

internal fun applyFloatingCandidateWindowStyle(
    view: View,
    theme: Theme,
    windowPaddingPx: Int,
    windowRadiusPx: Float,
) {
    val patch = theme.floatingWindowNinePatch()
    if (patch != null) {
        val visible = ThemeSurfaceImage.keyLabelPadding(
            patch,
            view.width.takeIf { it > 0 } ?: 320,
            view.height.takeIf { it > 0 } ?: 120,
            useVisibleEdges = true,
        )
        val leftInset = visible?.left ?: view.dp(4)
        val topInset = visible?.top ?: view.dp(4)
        val rightInset = visible?.right ?: view.dp(4)
        val bottomInset = visible?.bottom ?: view.dp(4)
        view.background = patch
        view.setPadding(
            leftInset + windowPaddingPx,
            topInset + windowPaddingPx,
            rightInset + windowPaddingPx,
            bottomInset + windowPaddingPx,
        )
        view.elevation = 0f
        view.clipToOutline = false
    } else {
        view.background = GradientDrawable().apply {
            setColor(theme.barColor)
            val strokeColor = ColorUtils.setAlphaComponent(
                if (theme.isDark) Color.WHITE else Color.BLACK,
                if (theme.isDark) 38 else 24
            )
            setStroke(view.dp(1), strokeColor)
            shape = GradientDrawable.RECTANGLE
            cornerRadius = windowRadiusPx
        }
        view.setPadding(windowPaddingPx, windowPaddingPx, windowPaddingPx, windowPaddingPx)
        view.elevation = view.dp(6).toFloat()
        view.clipToOutline = true
        view.outlineProvider = ViewOutlineProvider.BACKGROUND
    }
}

internal fun Theme.candidateSurface(radius: Float, useNinePatch: Boolean): Drawable? {
    val normal = surfaceDrawable(ThemeSurface.CANDIDATE, useNinePatch)
    val active = surfaceDrawable(ThemeSurface.CANDIDATE_HIGHLIGHT, useNinePatch)
    val pressed = surfaceDrawable(ThemeSurface.CANDIDATE_PRESSED, useNinePatch)
    if (normal == null && active == null && pressed == null) return null
    fun selected() = surfaceDrawable(ThemeSurface.CANDIDATE_HIGHLIGHT, useNinePatch) ?: GradientDrawable().apply {
        setColor(genericActiveBackgroundColor)
        cornerRadius = radius
    }
    fun overlay(base: Drawable) = LayerDrawable(arrayOf(base, ColorDrawable(keyPressHighlightColor)))
    return CandidateSurfaceDrawable().apply {
        if (pressed != null) {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
        } else {
            addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_selected), overlay(selected()))
            val pressBase = surfaceDrawable(ThemeSurface.CANDIDATE, useNinePatch) ?: ColorDrawable(Color.TRANSPARENT)
            addState(intArrayOf(android.R.attr.state_pressed), overlay(pressBase))
        }
        addState(intArrayOf(android.R.attr.state_selected), active ?: selected())
        addState(intArrayOf(), normal ?: ColorDrawable(Color.TRANSPARENT))
    }
}
