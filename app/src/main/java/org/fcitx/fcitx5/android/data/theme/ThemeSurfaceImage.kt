/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.NinePatch
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.util.LruCache
import androidx.core.graphics.Insets
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object ThemeSurfaceImage {
    private const val MAX_DIMENSION = 2048
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val CHUNK_HEADER_BYTES = 32
    private const val NO_COLOR = 1
    private const val PATH_STAT_TTL_MS = 500L
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private data class Image(
        val bitmap: Bitmap,
        val patch: NinePatch? = null,
        val labelContent: LabelContent? = null
    )

    private data class PathCacheEntry(
        val cacheKey: String,
        val checkedAtMs: Long
    )

    /** Map the content edges through the same fixed and stretchable segments as the bitmap. */
    private class PatchAxis(size: Int, divisions: List<Int>, leading: Int, trailing: Int) {
        private fun stretchBefore(divisions: List<Int>, edge: Int) =
            (divisions.indices step 2).sumOf { index ->
                (minOf(edge, divisions[index + 1]) - divisions[index]).coerceAtLeast(0)
            }

        private val stretch = stretchBefore(divisions, size)
        private val fixed = size - stretch
        private val leadingStretch = stretchBefore(divisions, leading)
        private val trailingStretch = stretch - stretchBefore(divisions, size - trailing)
        private val leadingFixed = leading - leadingStretch
        private val trailingFixed = trailing - trailingStretch

        fun paddingAt(size: Int): Pair<Int, Int> {
            val fixedScale = if (size < fixed) size.toFloat() / fixed else 1f
            val stretchScale = (size - fixed).coerceAtLeast(0).toFloat() / stretch
            return ceil(leadingFixed * fixedScale + leadingStretch * stretchScale).toInt() to
                ceil(trailingFixed * fixedScale + trailingStretch * stretchScale).toInt()
        }
    }

    private data class LabelContent(
        val x: PatchAxis, val y: PatchAxis, val visibleX: PatchAxis, val visibleY: PatchAxis
    ) {
        fun paddingAt(width: Int, height: Int, useVisibleEdges: Boolean): Insets {
            val (left, right) = (if (useVisibleEdges) visibleX else x).paddingAt(width)
            val (top, bottom) = (if (useVisibleEdges) visibleY else y).paddingAt(height)
            return Insets.of(left, top, right, bottom)
        }
    }

    private val cache = object : LruCache<String, Image>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Image) = value.bitmap.allocationByteCount
    }

    private val pathCache = ConcurrentHashMap<String, PathCacheEntry>()
    private val decodeLocks = ConcurrentHashMap<String, Any>()

    fun validate(file: File) {
        pathCache.remove(file.path)
        val image = decode(file)
        image.bitmap.recycle()
    }

    fun prewarm(theme: Theme) {
        val custom = theme as? Theme.Custom ?: return
        custom.surfacePaths().distinct().forEach { load(it) }
    }

    private fun load(path: String): Image? = runCatching {
        val now = SystemClock.uptimeMillis()
        val cachedPath = pathCache[path]
        if (cachedPath != null && now - cachedPath.checkedAtMs < PATH_STAT_TTL_MS) {
            cache[cachedPath.cacheKey]?.let { return@runCatching it }
        }
        val file = File(path)
        val key = "$path:${file.lastModified()}:${file.length()}"
        cache[key]?.let {
            pathCache[path] = PathCacheEntry(key, now)
            return@runCatching it
        }
        val lock = decodeLocks.computeIfAbsent(key) { Any() }
        val image = try {
            synchronized(lock) {
                cache[key] ?: decode(file).also { cache.put(key, it) }
            }
        } finally {
            decodeLocks.remove(key, lock)
        }
        pathCache[path] = PathCacheEntry(key, now)
        image
    }.getOrNull()

    fun isNinePatch(path: String): Boolean = load(path)?.patch != null

    fun drawable(path: String, useNinePatch: Boolean = true, preservePatchHeight: Boolean = false): Drawable? {
        val image = load(path) ?: return null
        if (!useNinePatch && image.patch != null) return null
        return ImageDrawable(image, preservePatchHeight)
    }

    fun decoration(path: String): Drawable? = load(path)?.let { image ->
        BitmapDrawable(android.content.res.Resources.getSystem(), image.bitmap).apply {
            isFilterBitmap = true
        }
    }

    fun hasKeyLabelPadding(drawable: Drawable?): Boolean =
        (drawable as? ImageDrawable)?.image?.labelContent != null

    fun keyLabelPadding(
        drawable: Drawable?, width: Int, height: Int, useVisibleEdges: Boolean = false
    ): Insets? =
        (drawable as? ImageDrawable)?.labelPadding(width, height, useVisibleEdges)

    fun scaleKeyPatch(drawable: Drawable?, scale: Float) {
        (drawable as? ImageDrawable)?.setPatchScale(scale)
    }

    private class ImageDrawable(val image: Image, private val preservePatchHeight: Boolean) : Drawable() {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val scaledBounds = Rect()
        private val fittedBounds = android.graphics.RectF()
        private var patchScale = 1f

        fun setPatchScale(scale: Float) {
            if (image.patch == null || patchScale == scale) return
            patchScale = scale
            invalidateSelf()
        }

        private fun virtualSize(size: Int) = (size / patchScale).roundToInt().coerceAtLeast(1)

        private fun fitScale(width: Int, height: Int) =
            minOf(width.toFloat() / image.bitmap.width, height.toFloat() / image.bitmap.height)

        fun labelPadding(width: Int, height: Int, useVisibleEdges: Boolean): Insets? {
            val content = image.labelContent ?: return null
            if (preservePatchHeight && width > 0 && height > 0) {
                val scale = fitScale(width, height)
                val fittedWidth = (width / scale).roundToInt()
                val fittedHeight = image.bitmap.height
                val verticalOffset = (height - fittedHeight * scale) / 2
                val padding = content.paddingAt(fittedWidth, fittedHeight, useVisibleEdges)
                return Insets.of(
                    ceil(padding.left * width.toFloat() / fittedWidth).toInt(),
                    ceil(verticalOffset + padding.top * scale).toInt(),
                    ceil(padding.right * width.toFloat() / fittedWidth).toInt(),
                    ceil(verticalOffset + padding.bottom * scale).toInt(),
                )
            }
            if (patchScale == 1f || width <= 0 || height <= 0) {
                return content.paddingAt(width, height, useVisibleEdges)
            }
            val w = virtualSize(width)
            val h = virtualSize(height)
            val padding = content.paddingAt(w, h, useVisibleEdges)
            return Insets.of(
                ceil(padding.left * (width.toFloat() / w)).toInt(),
                ceil(padding.top * (height.toFloat() / h)).toInt(),
                ceil(padding.right * (width.toFloat() / w)).toInt(),
                ceil(padding.bottom * (height.toFloat() / h)).toInt(),
            )
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val patch = image.patch
            if (patch == null) {
                if (preservePatchHeight) {
                    val scale = fitScale(bounds.width(), bounds.height())
                    val halfWidth = image.bitmap.width * scale / 2
                    val halfHeight = image.bitmap.height * scale / 2
                    val centerX = bounds.exactCenterX()
                    val centerY = bounds.exactCenterY()
                    fittedBounds.set(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight)
                    canvas.drawBitmap(image.bitmap, null, fittedBounds, paint)
                } else {
                    canvas.drawBitmap(image.bitmap, null, bounds, paint)
                }
            } else if (preservePatchHeight) {
                // Keep the source height and stretch horizontally using the source markers.
                val scale = fitScale(bounds.width(), bounds.height())
                scaledBounds.set(0, 0, (bounds.width() / scale).roundToInt(), image.bitmap.height)
                val save = canvas.save()
                canvas.translate(bounds.left.toFloat(), bounds.top + (bounds.height() - scaledBounds.height() * scale) / 2)
                canvas.scale(bounds.width().toFloat() / scaledBounds.width(), scale)
                patch.draw(canvas, scaledBounds, paint)
                canvas.restoreToCount(save)
            } else if (patchScale == 1f) {
                patch.draw(canvas, bounds, paint)
            } else {
                scaledBounds.set(0, 0, virtualSize(bounds.width()), virtualSize(bounds.height()))
                val save = canvas.save()
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.scale(
                    bounds.width().toFloat() / scaledBounds.width(),
                    bounds.height().toFloat() / scaledBounds.height(),
                )
                patch.draw(canvas, scaledBounds, paint)
                canvas.restoreToCount(save)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Drawable")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun readPngDimensions(file: File): Pair<Int, Int>? {
        val header = ByteArray(24)
        val read = FileInputStream(file).use { stream ->
            var offset = 0
            while (offset < header.size) {
                val n = stream.read(header, offset, header.size - offset)
                if (n <= 0) break
                offset += n
            }
            offset
        }
        if (read < header.size) return null
        for (i in PNG_SIGNATURE.indices) {
            if (header[i] != PNG_SIGNATURE[i]) return null
        }
        if (header[12] != 'I'.code.toByte() ||
            header[13] != 'H'.code.toByte() ||
            header[14] != 'D'.code.toByte() ||
            header[15] != 'R'.code.toByte()
        ) return null
        val buf = ByteBuffer.wrap(header, 16, 8).order(ByteOrder.BIG_ENDIAN)
        return buf.int to buf.int
    }

    private fun decode(file: File): Image {
        require(file.isFile && file.length() in 1..MAX_BYTES.toLong()) { "Invalid PNG size" }
        val dims = readPngDimensions(file)
        require(dims != null && dims.first in 1..MAX_DIMENSION && dims.second in 1..MAX_DIMENSION) {
            "Expected a PNG with width and height at most $MAX_DIMENSION pixels"
        }
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }) ?: error("Cannot decode theme PNG")
        bitmap.density = Bitmap.DENSITY_NONE
        val chunk = bitmap.ninePatchChunk
        if (chunk != null) {
            val (horizontal, vertical) = requireNotNull(
                compiledDivisions(chunk, bitmap.width, bitmap.height)
            ) { "Invalid compiled nine-patch" }
            val header = ByteBuffer.wrap(chunk).order(ByteOrder.nativeOrder())
            val padding = Insets.of(header.getInt(12), header.getInt(20), header.getInt(16), header.getInt(24))
            return Image(bitmap, NinePatch(bitmap, chunk), labelContent(bitmap, horizontal, vertical, padding))
        }
        if (!file.name.endsWith(".9.png", ignoreCase = true)) return Image(bitmap)

        try {
            val width = bitmap.width - 2
            val height = bitmap.height - 2
            require(width > 0 && height > 0) { "Nine-patch needs a one-pixel marker border" }
            val fullW = width + 2
            val fullH = height + 2
            val topRow = IntArray(fullW).also { bitmap.getPixels(it, 0, fullW, 0, 0, fullW, 1) }
            val bottomRow = IntArray(fullW).also { bitmap.getPixels(it, 0, fullW, 0, fullH - 1, fullW, 1) }
            val leftCol = IntArray(fullH).also { bitmap.getPixels(it, 0, 1, 0, 0, 1, fullH) }
            val rightCol = IntArray(fullH).also { bitmap.getPixels(it, 0, 1, fullW - 1, 0, 1, fullH) }
            val corner = topRow[0]
            require(Color.alpha(corner) == 0 || corner == Color.WHITE) { "Invalid nine-patch border" }
            for (pixel in intArrayOf(topRow[0], topRow[fullW - 1], bottomRow[0], bottomRow[fullW - 1])) {
                require(pixel == corner || (Color.alpha(pixel) == 0 && Color.alpha(corner) == 0)) {
                    "Invalid nine-patch corner"
                }
            }
            val horizontal = markers(width, corner) { topRow[it + 1] }
            val vertical = markers(height, corner) { leftCol[it + 1] }
            require(horizontal.isNotEmpty() && vertical.isNotEmpty()) { "Nine-patch is missing stretch markers" }
            val contentX = markers(width, corner, true) { bottomRow[it + 1] }
            val contentY = markers(height, corner, true) { rightCol[it + 1] }
            require(contentX.size <= 2 && contentY.size <= 2) { "Invalid nine-patch content markers" }
            val x = contentX.ifEmpty { horizontal }
            val y = contentY.ifEmpty { vertical }
            val colors = segmentCount(horizontal, width) * segmentCount(vertical, height)
            require(horizontal.size <= 254 && vertical.size <= 254 && colors <= 255) {
                "Nine-patch has too many regions"
            }
            val serialized = ByteBuffer
                .allocate(CHUNK_HEADER_BYTES + 4 * (horizontal.size + vertical.size + colors))
                .order(ByteOrder.nativeOrder())
                .put(1).put(horizontal.size.toByte()).put(vertical.size.toByte()).put(colors.toByte())
                .putInt(0).putInt(0)
                .putInt(x.first()).putInt(width - x.last())
                .putInt(y.first()).putInt(height - y.last())
                .putInt(0)
            horizontal.forEach { serialized.putInt(it) }
            vertical.forEach { serialized.putInt(it) }
            repeat(colors) { serialized.putInt(NO_COLOR) }
            val cropped = Bitmap.createBitmap(bitmap, 1, 1, width, height)
            // Without content markers, the stretch strip alone does not describe the key face.
            val padding = Insets.of(
                contentX.firstOrNull() ?: 0, contentY.firstOrNull() ?: 0,
                contentX.lastOrNull()?.let { width - it } ?: 0,
                contentY.lastOrNull()?.let { height - it } ?: 0
            )
            return Image(
                cropped, NinePatch(cropped, serialized.array()),
                labelContent(cropped, horizontal, vertical, padding)
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun markers(size: Int, corner: Int, allowOptical: Boolean = false, pixel: (Int) -> Int): List<Int> =
        buildList {
            var previous = false
            repeat(size) { index ->
                val color = pixel(index)
                val marked = color == Color.BLACK
                require(marked || color == corner || (Color.alpha(color) == 0 && Color.alpha(corner) == 0) ||
                    (allowOptical && color == Color.RED)) { "Invalid nine-patch marker" }
                if (marked != previous) add(index)
                previous = marked
            }
            if (previous) add(size)
        }

    private fun segmentCount(divisions: List<Int>, size: Int): Int =
        divisions.size + 1 - (if (divisions.first() == 0) 1 else 0) -
            (if (divisions.last() == size) 1 else 0)

    private fun labelContent(
        bitmap: Bitmap,
        horizontal: List<Int>,
        vertical: List<Int>,
        declared: Insets
    ): LabelContent {
        val width = bitmap.width
        val height = bitmap.height
        val centerX = width / 2
        val centerY = height / 2
        // 批量读取中轴整行与整列像素，减少逐像素 getPixel 的 JNI 跨界开销。
        val midRow = IntArray(width).also { bitmap.getPixels(it, 0, width, 0, centerY, width, 1) }
        val midCol = IntArray(height).also { bitmap.getPixels(it, 0, 1, centerX, 0, 1, height) }
        val bodyAlpha = Color.alpha(midRow[centerX])
        val threshold = (bodyAlpha * 7 / 8).coerceAtLeast(1)
        fun visibleEdge(size: Int, alpha: (Int) -> Int): Int =
            if (bodyAlpha == 0) 0 else (0 until size).firstOrNull { alpha(it) >= threshold } ?: 0

        fun contentEdges(size: Int, leading: Int, trailing: Int, bodyLeading: Int, bodyTrailing: Int): Pair<Int, Int> {
            val valid = leading in 0 until size && trailing in 0 until size && leading + trailing < size
            if (!valid) return bodyLeading to bodyTrailing
            val start = maxOf(leading, bodyLeading)
            val end = maxOf(trailing, bodyTrailing)
            return if (start + end < size) start to end else leading to trailing
        }

        // Sample through the center to avoid rounded corners and detect translucent shadows.
        val visibleLeft = visibleEdge(centerX) { Color.alpha(midRow[it]) }
        val visibleRight = visibleEdge(width - centerX) { Color.alpha(midRow[width - 1 - it]) }
        val (left, right) = contentEdges(width, declared.left, declared.right, visibleLeft, visibleRight)
        val visibleTop = visibleEdge(centerY) { Color.alpha(midCol[it]) }
        val visibleBottom = visibleEdge(height - centerY) { Color.alpha(midCol[height - 1 - it]) }
        val (top, bottom) = contentEdges(height, declared.top, declared.bottom, visibleTop, visibleBottom)
        return LabelContent(
            PatchAxis(width, horizontal, left, right),
            PatchAxis(height, vertical, top, bottom),
            PatchAxis(width, horizontal, visibleLeft, visibleRight),
            PatchAxis(height, vertical, visibleTop, visibleBottom)
        )
    }

    private fun compiledDivisions(chunk: ByteArray, width: Int, height: Int): Pair<List<Int>, List<Int>>? {
        if (chunk.size < CHUNK_HEADER_BYTES || !NinePatch.isNinePatchChunk(chunk)) return null
        val xCount = chunk[1].toInt() and 0xff
        val yCount = chunk[2].toInt() and 0xff
        val colors = chunk[3].toInt() and 0xff
        if (xCount < 2 || yCount < 2 || xCount % 2 != 0 || yCount % 2 != 0 ||
            chunk.size != CHUNK_HEADER_BYTES + 4 * (xCount + yCount + colors)) return null
        val data = ByteBuffer.wrap(chunk).order(ByteOrder.nativeOrder())
        data.position(CHUNK_HEADER_BYTES)
        val x = List(xCount) { data.int }
        val y = List(yCount) { data.int }
        fun validDivisions(values: List<Int>, size: Int) =
            values.first() >= 0 && values.last() <= size && values.zipWithNext().all { (a, b) -> a < b }
        if (!validDivisions(x, width) || !validDivisions(y, height) ||
            colors != segmentCount(x, width) * segmentCount(y, height)) return null
        return x to y
    }
}
