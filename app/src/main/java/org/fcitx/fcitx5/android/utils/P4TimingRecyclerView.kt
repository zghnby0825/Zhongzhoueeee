/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.utils

import android.content.Context
import android.graphics.Canvas
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.BuildConfig

/** Measures actual callback entry, not cached View.measure calls. No additional layout requests. */
open class P4TimingRecyclerView(context: Context, private val timingName: String) : RecyclerView(context) {
    private val measureName = if (BuildConfig.INPUT_DIAGNOSTICS) "$timingName.on_measure" else ""
    private val layoutName = if (BuildConfig.INPUT_DIAGNOSTICS) "$timingName.on_layout" else ""
    private val drawName = if (BuildConfig.INPUT_DIAGNOSTICS) "$timingName.draw" else ""

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        P4ViewTiming.spanLazy(measureName, { timingName }, { P4ViewTiming.viewId(this) }) { super.onMeasure(widthSpec, heightSpec) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        P4ViewTiming.spanLazy(layoutName, { timingName }, { P4ViewTiming.viewId(this) }) { super.onLayout(changed, left, top, right, bottom) }
    }

    override fun draw(canvas: Canvas) {
        P4ViewTiming.spanLazy(drawName, { timingName }, { P4ViewTiming.viewId(this) }) { super.draw(canvas) }
    }
}
