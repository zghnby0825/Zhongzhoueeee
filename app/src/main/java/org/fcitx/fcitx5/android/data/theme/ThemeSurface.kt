/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

@Parcelize
@Serializable
data class KeySurfaceImages(
    val normal: String? = null,
    val pressed: String? = null,
    val preserveArt: Boolean = false,
    // 通用连体键开关：为 true 时对应侧去除横向键距内缩，使相邻贴图无缝拼合
    val joinLeft: Boolean = false,
    val joinRight: Boolean = false,
) : Parcelable

internal fun Theme.keySurfaceImages(key: String): KeySurfaceImages? =
    (this as? Theme.Custom)?.keySurfaceImages?.get(key)

internal fun Theme.Custom.mapSurfacePaths(transform: (String) -> String): Theme.Custom = copy(
    surfaceImages = surfaceImages.mapValues { (_, path) -> transform(path) },
    keySurfaceImages = keySurfaceImages.mapValues { (_, images) ->
        images.copy(normal = images.normal?.let(transform), pressed = images.pressed?.let(transform))
    },
)

internal fun Theme.Custom.surfacePaths(): Sequence<String> = sequence {
    yieldAll(surfaceImages.values)
    for (images in keySurfaceImages.values) {
        images.normal?.let { yield(it) }
        images.pressed?.let { yield(it) }
    }
}

enum class ThemeSurface {
    BAR,
    KEY, KEY_PRESSED,
    LETTER, LETTER_PRESSED,
    FUNCTION, FUNCTION_PRESSED,
    ACTION, ACTION_PRESSED,
    CANDIDATE, CANDIDATE_PRESSED, CANDIDATE_HIGHLIGHT,
    PREEDIT, TOOL, TOOL_PRESSED, SYMBOL, SYMBOL_HIGHLIGHT, SPACE_DECORATION,
    BACKSPACE, BACKSPACE_PRESSED, SPACE, SPACE_PRESSED
}

internal fun Theme.surfaceDrawable(surface: ThemeSurface, useNinePatch: Boolean = true): Drawable? =
    (this as? Theme.Custom)?.surfaceImages?.get(surface)?.let { path ->
        when (surface) {
            ThemeSurface.SPACE_DECORATION -> ThemeSurfaceImage.decoration(path)
            // BAR 是横向长条背景，保持贴图的原始高度可避免被键盘行高拉伸变形。
            // SPACE/SPACE_PRESSED 则必须按按键实际 bounds 拉伸：主题作者给出的空格贴图
            // （如「增高」系列 421x140）尺寸与普通键不同，若沿用 preservePatchHeight，
            // 会按贴图宽高比等比缩放并居中，在空格键上留下上下留白，看起来比相邻键矮一截。
            ThemeSurface.BAR -> ThemeSurfaceImage.drawable(path, useNinePatch, preservePatchHeight = true)
            else -> ThemeSurfaceImage.drawable(path, useNinePatch)
        }
    }

internal fun pressedSurface(pressed: Drawable, normal: Drawable? = null): Drawable =
    StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), pressed)
        if (normal != null) addState(intArrayOf(), normal)
    }
