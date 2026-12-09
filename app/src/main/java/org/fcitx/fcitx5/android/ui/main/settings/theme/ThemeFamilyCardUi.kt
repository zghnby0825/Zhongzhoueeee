/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeFamily
import splitties.dimensions.dp
import org.fcitx.fcitx5.android.utils.settingsColor
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import java.io.File

/**
 * 统一主题家族卡片：双模主题左右并排渲染亮/暗微型键盘缩略图，
 * 右上角提供圆形 `⋮` 菜单入口，下方展示统一主题名与副标题。
 */
class ThemeFamilyCardUi(
    override val ctx: Context,
    private val horizontal: Boolean,
) : Ui {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loadJob: Job? = null
    private var bindGeneration = 0L

    private val lightPane = MiniKeyboardThumbView(ctx)
    private val darkPane = MiniKeyboardThumbView(ctx)
    private val paneDivider = View(ctx)

    private val panesRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(lightPane, LinearLayout.LayoutParams(0, matchParent, 1f))
        addView(paneDivider, LinearLayout.LayoutParams(ctx.dp(3), matchParent))
        addView(darkPane, LinearLayout.LayoutParams(0, matchParent, 1f))
    }

    val moreButton = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_baseline_more_horiz_24)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = ctx.dp(4)
        setPadding(pad, pad, pad, pad)
        imageTintList = ColorStateList.valueOf(ctx.settingsColor(com.google.android.material.R.attr.colorOnSurface))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ctx.settingsColor(com.google.android.material.R.attr.colorSurface))
        }
        elevation = ctx.dp(1).toFloat()
        contentDescription = "更多操作"
    }

    private val selectionIndicator = MaterialCheckBox(ctx).apply {
        minWidth = 0
        minHeight = 0
        setPadding(ctx.dp(3), 0, 0, 0)
        isFocusable = false
        isClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ctx.settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHighest))
        }
        isVisible = false
    }

    private val previewFrame = FrameLayout(ctx).apply {
        addView(panesRow, FrameLayout.LayoutParams(matchParent, matchParent))
        addView(moreButton, FrameLayout.LayoutParams(ctx.dp(26), ctx.dp(26)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = ctx.dp(4)
            marginEnd = ctx.dp(4)
        })
        addView(selectionIndicator, FrameLayout.LayoutParams(ctx.dp(28), ctx.dp(28)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = ctx.dp(4)
            marginEnd = ctx.dp(4)
        })
    }

    val card = MaterialCardView(ctx).apply {
        radius = ctx.dp(14).toFloat()
        cardElevation = 0f
        setCardBackgroundColor(ctx.settingsColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
        strokeWidth = ctx.dp(1)
        strokeColor = ctx.settingsColor(com.google.android.material.R.attr.colorOutlineVariant)
        addView(previewFrame, FrameLayout.LayoutParams(matchParent, matchParent).apply {
            val pad = ctx.dp(7)
            setMargins(pad, pad, pad, pad)
        })
    }

    val titleView = TextView(ctx).apply {
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(ctx.settingsColor(com.google.android.material.R.attr.colorOnSurface))
    }

    val subtitleView = TextView(ctx).apply {
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(ctx.settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
    }

    override val root: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val widthPx = if (horizontal) ctx.dp(168) else matchParent
        layoutParams = LinearLayout.LayoutParams(widthPx, wrapContent)
        val previewHeight = if (horizontal) ctx.dp(100) else ctx.dp(106)
        addView(card, LinearLayout.LayoutParams(matchParent, previewHeight))
        addView(titleView, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
            topMargin = ctx.dp(6)
            marginStart = ctx.dp(2)
            marginEnd = ctx.dp(2)
        })
        addView(subtitleView, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
            topMargin = ctx.dp(1)
            marginStart = ctx.dp(2)
            marginEnd = ctx.dp(2)
        })
    }

    fun bind(
        family: ThemeFamily,
        selected: Boolean,
        deletionMode: Boolean,
        onClick: () -> Unit,
        onMoreClick: (View) -> Unit,
    ) {
        val gen = ++bindGeneration
        loadJob?.cancel()

        titleView.text = family.displayName
        subtitleView.text = family.subtitle()

        val accent = ctx.settingsColor(android.R.attr.colorAccent)
        val outline = ctx.settingsColor(com.google.android.material.R.attr.colorOutlineVariant)
        card.strokeWidth = if (selected) ctx.dp(2) else ctx.dp(1)
        card.strokeColor = if (selected) accent else outline
        val enabled = !deletionMode || family.deletableThemes.isNotEmpty()
        root.alpha = if (enabled) 1f else 0.48f
        root.isEnabled = enabled
        root.isSelected = selected
        card.isEnabled = enabled
        moreButton.isVisible = !deletionMode
        selectionIndicator.isVisible = deletionMode && enabled
        selectionIndicator.isChecked = selected
        ViewCompat.setStateDescription(root, if (deletionMode && !enabled) {
            ctx.getString(R.string.theme_batch_delete_unavailable)
        } else null)

        if (family.isDualMode) {
            lightPane.isVisible = true
            paneDivider.isVisible = true
            darkPane.isVisible = true
            lightPane.setTheme(family.light!!, null)
            darkPane.setTheme(family.dark!!, null)
        } else {
            lightPane.isVisible = true
            paneDivider.isVisible = false
            darkPane.isVisible = false
            lightPane.setTheme(family.primaryTheme, null)
        }

        val lightBgFile = (family.light as? Theme.Custom)?.backgroundImage?.croppedFilePath
        val darkBgFile = (family.dark as? Theme.Custom)?.backgroundImage?.croppedFilePath
        val singleBgFile = if (!family.isDualMode) {
            (family.primaryTheme as? Theme.Custom)?.backgroundImage?.croppedFilePath
        } else null

        if (lightBgFile != null || darkBgFile != null || singleBgFile != null) {
            loadJob = scope.launch {
                val (bmp1, bmp2) = withContext(Dispatchers.IO) {
                    if (family.isDualMode) {
                        loadCachedThumb(lightBgFile) to loadCachedThumb(darkBgFile)
                    } else {
                        loadCachedThumb(singleBgFile) to null
                    }
                }
                if (gen != bindGeneration) return@launch
                if (family.isDualMode) {
                    if (bmp1 != null) lightPane.setTheme(family.light!!, bmp1)
                    if (bmp2 != null) darkPane.setTheme(family.dark!!, bmp2)
                } else if (bmp1 != null) {
                    lightPane.setTheme(family.primaryTheme, bmp1)
                }
            }
        }

        root.setOnClickListener { onClick() }
        card.setOnClickListener { onClick() }
        moreButton.setOnClickListener { onMoreClick(it) }
    }

    fun cleanup() {
        loadJob?.cancel()
        loadJob = null
    }

    companion object {
        private val bitmapCache = object : LruCache<String, Bitmap>(24) {}

        private fun loadCachedThumb(path: String?): Bitmap? {
            if (path.isNullOrBlank()) return null
            bitmapCache.get(path)?.let { if (!it.isRecycled) return it }
            val file = File(path)
            if (!file.isFile) return null
            return runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                val maxDim = maxOf(opts.outWidth, opts.outHeight)
                val sample = if (maxDim > 320) (maxDim / 160).coerceAtLeast(1) else 1
                val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                    inSampleSize = sample
                })
                if (decoded != null) bitmapCache.put(path, decoded)
                decoded
            }.getOrNull()
        }
    }
}

/**
 * 轻量高性能微型键盘缩略图画布：直接绘制背景、工具栏、三排按键、空格与高亮回车键，
 * 保证横向快速滑动和双拼缩略图 60fps 零卡顿。
 */
private class MiniKeyboardThumbView(context: Context) : View(context) {
    private var theme: Theme? = null
    private var bgBitmap: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val bounds = RectF()
    private val cell = RectF()
    private val cornerRadius = context.dp(8).toFloat()

    fun setTheme(newTheme: Theme, bitmap: Bitmap?) {
        theme = newTheme
        bgBitmap = bitmap
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val t = theme ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bounds.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(bounds, cornerRadius, cornerRadius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)

        // 1. 背景色或背景图
        paint.color = t.keyboardColor
        canvas.drawRect(bounds, paint)
        val bmp = bgBitmap
        if (bmp != null && !bmp.isRecycled) {
            val scale = maxOf(w / bmp.width, h / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val dx = (w - dw) / 2f
            val dy = (h - dh) / 2f
            cell.set(dx, dy, dx + dw, dy + dh)
            canvas.drawBitmap(bmp, null, cell, paint)
        }

        // 2. 顶部候选/工具栏条
        val barH = h * 0.16f
        paint.color = t.barColor
        canvas.drawRect(0f, 0f, w, barH, paint)

        // 3. 三排圆角按键 + 底排（功能键 / 空格 / 高亮回车）
        val padX = w * 0.045f
        val padTop = barH + h * 0.055f
        val padBottom = h * 0.06f
        val gapX = w * 0.025f
        val gapY = h * 0.045f
        val rows = 4
        val usableH = h - padTop - padBottom - gapY * (rows - 1)
        val rowH = (usableH / rows).coerceAtLeast(2f)
        val keyR = (rowH * 0.25f).coerceAtLeast(2f)

        // 前 3 排字母键
        val rowCounts = intArrayOf(7, 6, 7)
        for (r in 0..2) {
            val cols = rowCounts[r]
            val y = padTop + r * (rowH + gapY)
            val rowInset = if (r == 1) padX * 1.4f else padX
            val totalW = w - rowInset * 2 - gapX * (cols - 1)
            val kw = totalW / cols
            for (c in 0 until cols) {
                val x = rowInset + c * (kw + gapX)
                paint.color = if (r == 2 && (c == 0 || c == cols - 1)) t.altKeyBackgroundColor else t.keyBackgroundColor
                cell.set(x, y, x + kw, y + rowH)
                canvas.drawRoundRect(cell, keyR, keyR, paint)
            }
        }

        // 第 4 排：123 + 空格 + 回车
        val y4 = padTop + 3 * (rowH + gapY)
        val availW = w - padX * 2 - gapX * 2
        val leftW = availW * 0.22f
        val enterW = availW * 0.24f
        val spaceW = availW - leftW - enterW

        paint.color = t.altKeyBackgroundColor
        cell.set(padX, y4, padX + leftW, y4 + rowH)
        canvas.drawRoundRect(cell, keyR, keyR, paint)

        paint.color = if (Color.alpha(t.spaceBarColor) > 0) t.spaceBarColor else t.keyBackgroundColor
        val sx = padX + leftW + gapX
        cell.set(sx, y4, sx + spaceW, y4 + rowH)
        canvas.drawRoundRect(cell, keyR, keyR, paint)

        paint.color = t.accentKeyBackgroundColor
        val ex = sx + spaceW + gapX
        cell.set(ex, y4, ex + enterW, y4 + rowH)
        canvas.drawRoundRect(cell, keyR, keyR, paint)

        canvas.restoreToCount(save)
    }
}
