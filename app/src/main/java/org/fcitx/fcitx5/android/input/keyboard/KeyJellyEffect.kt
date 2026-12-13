/*
 * 豆包输入法「柔性反馈」的 AOSP 等价实现。
 *
 * 原版（LSPosed 修改版 swipe.JellyHelper / JellyCurve）在 KeyboardView 绘制按键时
 * 对 Canvas 做 translate → rotate → scale 变换，按压后按阻尼正弦曲线回弹。
 * 这里把同样的变换放到 KeyView.dispatchDraw 上，不动 View 的实际布局与触摸坐标。
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.animation.Animator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.view.View
import kotlin.math.absoluteValue
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * 原版 JellyCurve：exp(-4t) * sin(11t) * amp。
 * 末端强制归零，避免动画结束时形变突然跳一下。
 */
private class JellyCurve(private val amplitude: Float) : android.animation.TimeInterpolator {
    override fun getInterpolation(input: Float): Float {
        if (input <= 0f || input >= 1f) return 0f
        return (exp(-4.0 * input) * sin(11.0 * input) * amplitude).toFloat()
    }
}

/**
 * 按键果冻形变。
 *
 * @param amplitude 柔性幅度，0.1–0.8（设置里按百分比 10–80 呈现）
 * @param durationMs 回弹时长
 * @param maxTiltDeg 柔性角度上限，0 表示不倾斜
 * @param bgSquash 背景挤压系数 0–1，越大纵向挤压越明显
 */
class KeyJellyEffect(
    private val view: View,
    amplitude: Float,
    private val durationMs: Long,
    private val maxTiltDeg: Float,
    private val bgSquash: Float
) : ValueAnimator.AnimatorUpdateListener, Animator.AnimatorListener {

    private var deformation = 0f
    val isDeformed: Boolean get() = deformation.absoluteValue >= 0.001f
    private var tilt = 0f
    private var animator: ValueAnimator? = null
    private val curve = JellyCurve(amplitude.coerceIn(0.1f, 0.8f))

    /** 按键按下：根据触点相对键心的方向决定倾斜方向。 */
    fun start(x: Float, y: Float) {
        animator?.cancel()
        val cx = view.width * 0.5f
        val cy = view.height * 0.5f
        if (maxTiltDeg > 0f) {
            var angle = Math.toDegrees(atan2((x - cx).toDouble(), (y - cy).toDouble())).toFloat()
            if (angle > 90f) angle -= 180f
            if (angle < -90f) angle += 180f
            tilt = angle.coerceIn(-maxTiltDeg, maxTiltDeg)
        } else {
            tilt = 0f
        }
        deformation = 0f
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs.coerceIn(100L, 1000L)
            interpolator = curve
            addUpdateListener(this@KeyJellyEffect)
            addListener(this@KeyJellyEffect)
            start()
        }.also { animator = it }
    }

    override fun onAnimationUpdate(animation: ValueAnimator) {
        deformation = animation.animatedValue as Float
        view.invalidate()
    }

    /** 包裹一次子 View 绘制；只有形变接近零时才绕过 Canvas 变换。 */
    fun transform(canvas: Canvas, drawChildren: (Canvas) -> Unit) {
        if (!isDeformed || view.width <= 0 || view.height <= 0) {
            drawChildren(canvas)
            return
        }
        transformAt(canvas, view.width * 0.5f, view.height * 0.5f, drawChildren)
    }

    fun transformAt(canvas: Canvas, pivotX: Float, pivotY: Float, draw: (Canvas) -> Unit) {
        if (!isDeformed) {
            draw(canvas)
            return
        }
        val scaleX = 1f + deformation * 0.5f
        val scaleY = max(0.5f, 1f - deformation * bgSquash)
        val saved = canvas.save()
        try {
            canvas.translate(pivotX, pivotY)
            canvas.rotate(tilt)
            canvas.scale(scaleX, scaleY)
            canvas.rotate(-tilt)
            canvas.translate(-pivotX, -pivotY)
            draw(canvas)
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
        deformation = 0f
    }

    override fun onAnimationStart(animation: Animator) = Unit
    override fun onAnimationEnd(animation: Animator) {
        deformation = 0f
        view.invalidate()
    }

    override fun onAnimationCancel(animation: Animator) {
        deformation = 0f
    }

    override fun onAnimationRepeat(animation: Animator) = Unit
}
