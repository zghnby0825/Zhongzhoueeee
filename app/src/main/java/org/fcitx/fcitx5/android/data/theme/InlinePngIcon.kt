/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.util.Base64
import kotlin.math.roundToInt

/** Tigcitr's portable PNG icon value. Decode only on a drawable-cache miss. */
internal object InlinePngIcon {
    private const val MAX_BASE64_CHARS = 2 * 1024 * 1024
    private const val MAX_PIXELS = 1024 * 1024
    private val prefix = Regex("^\\s*data:image/png;(?:([^,]*);)?base64,", RegexOption.IGNORE_CASE)
    private val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    // Keep malformed PNG data out of emoji/text fields, too.
    fun isPngData(value: String): Boolean =
        value.trimStart().startsWith("data:image/png;", ignoreCase = true)

    fun shouldTint(value: String): Boolean = prefix.find(value)?.groupValues?.get(1)
        ?.split(';')?.any { it.trim().lowercase() in setOf("tint=1", "tint=true") } == true

    fun load(value: String, resources: Resources, sizePx: Int? = null): BitmapDrawable? {
        if (sizePx != null && (sizePx <= 0 || sizePx.toLong() * sizePx > MAX_PIXELS)) return null
        val match = prefix.find(value) ?: return null
        val payload = value.substring(match.range.last + 1).trim()
        if (payload.isEmpty() || payload.length > MAX_BASE64_CHARS) return null
        return runCatching {
            val bytes = Base64.decode(payload, Base64.DEFAULT)
            if (bytes.size < signature.size || signature.indices.any { bytes[it] != signature[it] }) return null
            // A small compressed file can declare an enormous bitmap. Check before allocating.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) return null
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            if (sizePx != null) {
                // Letter groups measure bitmap ink columns in display pixels, as for SVGs.
                val scaled = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val scale = minOf(sizePx.toFloat() / bitmap.width, sizePx.toFloat() / bitmap.height)
                val left = (sizePx - bitmap.width * scale) / 2
                val top = (sizePx - bitmap.height * scale) / 2
                Canvas(scaled).drawBitmap(bitmap, null,
                    RectF(left, top, sizePx - left, sizePx - top), Paint(Paint.FILTER_BITMAP_FLAG))
                bitmap.recycle()
                return BitmapDrawable(resources, scaled)
            }
            val metrics = resources.displayMetrics
            bitmap.density = (metrics.densityDpi * bitmap.height / (24f * metrics.density))
                .roundToInt().coerceAtLeast(160)
            BitmapDrawable(resources, bitmap)
        }.getOrNull()
    }
}
