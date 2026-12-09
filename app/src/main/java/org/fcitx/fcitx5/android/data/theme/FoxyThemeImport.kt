/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Color
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.fcitx.fcitx5.android.data.theme.ThemeSurface.*

internal object FoxyThemeImport {
    fun decode(root: JsonObject): Theme.Custom? {
        if ((root["type"] as? JsonPrimitive)?.content != "foxy.keyboard-theme") return null
        val name = (root["name"] as? JsonPrimitive)?.content ?: error("Missing Foxy theme name")
        val light = root["light"] as? JsonObject
        val dark = root["dark"] as? JsonObject
        // The current importer creates one theme per ZIP. Prefer the palette carrying the artwork.
        val useDark = light == null || (images(light).isEmpty() && dark != null && images(dark).isNotEmpty())
        val palette = (if (useDark) dark else light) ?: error("Missing Foxy theme palette")
        val default = (if (useDark) ThemePreset.PixelDark else ThemePreset.PixelLight).deriveCustomNoBackground(name)
        val types = palette["keyTypes"] as? JsonObject
        val function = types?.get("FUNCTION") as? JsonObject
        val action = types?.get("ACTION") as? JsonObject
        fun color(key: String, fallback: Int, obj: JsonObject? = palette): Int =
            (obj?.get(key) as? JsonPrimitive)?.content?.let {
                runCatching { Color.parseColor(it) }.getOrNull()
            } ?: fallback
        return default.copy(
            backgroundColor = color("keyboardColor", default.backgroundColor),
            keyboardColor = color("keyboardColor", default.keyboardColor),
            barColor = color("candidateBarColor", default.barColor),
            keyBackgroundColor = color("keyBackgroundColor", default.keyBackgroundColor),
            keyTextColor = color("keyTextColor", default.keyTextColor),
            altKeyBackgroundColor = color("background", default.altKeyBackgroundColor, function),
            altKeyTextColor = color("text", color("toolTextColor", default.altKeyTextColor), function),
            accentKeyBackgroundColor = color("background", default.accentKeyBackgroundColor, action),
            accentKeyTextColor = color("text", default.accentKeyTextColor, action),
            candidateTextColor = color("candidateTextColor", default.candidateTextColor),
            candidateLabelColor = color("candidateLabelColor", default.candidateLabelColor),
            candidateCommentColor = color("candidateCommentColor", default.candidateCommentColor),
            keyPressHighlightColor = color("keyPressedColor", default.keyPressHighlightColor),
            keyShadowColor = color("keyShadowColor", default.keyShadowColor),
            waterRippleColor = color("waterRippleColor", default.keyPressHighlightColor),
            popupBackgroundColor = color("popupBackgroundColor", default.popupBackgroundColor),
            popupTextColor = color("popupTextColor", default.popupTextColor),
            genericActiveBackgroundColor = color("candidateHighlightColor", default.genericActiveBackgroundColor),
            genericActiveForegroundColor = color("candidateHighlightTextColor", default.genericActiveForegroundColor),
            surfaceImages = images(palette)
        )
    }

    private fun images(palette: JsonObject): Map<ThemeSurface, String> = buildMap {
        fun image(slot: ThemeSurface, field: String, obj: JsonObject = palette) {
            val path = (obj[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (!path.isNullOrBlank()) put(slot, path)
        }
        image(KEY, "keyBackgroundImage")
        image(KEY_PRESSED, "keyPressedImage")
        image(CANDIDATE, "candidateBackgroundImage")
        image(CANDIDATE_PRESSED, "candidatePressedImage")
        image(CANDIDATE_HIGHLIGHT, "candidateHighlightImage")
        image(PREEDIT, "preeditBackgroundImage")
        image(TOOL, "toolBackgroundImage")
        image(TOOL_PRESSED, "toolPressedImage")
        image(SYMBOL, "symbolTabBackgroundImage")
        image(SYMBOL_HIGHLIGHT, "symbolTabHighlightImage")
        val types = palette["keyTypes"] as? JsonObject ?: return@buildMap
        fun key(type: String, normal: ThemeSurface, pressed: ThemeSurface) {
            val obj = types[type] as? JsonObject ?: return
            image(normal, "backgroundImage", obj)
            image(pressed, "pressedImage", obj)
        }
        key("LETTER", LETTER, LETTER_PRESSED)
        key("FUNCTION", FUNCTION, FUNCTION_PRESSED)
        key("ACTION", ACTION, ACTION_PRESSED)
    }
}
