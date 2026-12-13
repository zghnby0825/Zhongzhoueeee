/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.common.WrappingActionRow
import org.fcitx.fcitx5.android.utils.settingsColor
import kotlin.math.roundToInt

/** Presentation only: filtering, editor leases and save/execute semantics stay with the caller. */
internal object JsServiceModePicker {
    fun create(
        context: Context,
        choices: List<JsServiceModeBinding.Choice>,
        selectedTarget: JsServiceModeBinding.Target? = null,
        includeDefault: Boolean = false,
        onSelected: (JsServiceModeBinding.Choice?) -> Unit,
    ): AlertDialog {
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    dp(280) else View.MeasureSpec.getSize(heightMeasureSpec).coerceAtMost(dp(280))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFocusable = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        ViewCompat.setAccessibilityPaneTitle(scroll, context.getString(R.string.js_text_service_choose))
        lateinit var dialog: AlertDialog
        var accepted = false
        fun button(label: String, choice: JsServiceModeBinding.Choice?, description: String = label): MaterialButton = MaterialButton(context).apply {
            text = label
            tag = choice?.target ?: "text_processing"
            isAllCaps = false
            textSize = 16f
            letterSpacing = 0f
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            strokeWidth = 0
            isCheckable = true
            isChecked = choice != null && choice.target == selectedTarget
            setTextColor(context.settingsColor(if (isChecked) androidx.appcompat.R.attr.colorPrimary
                else com.google.android.material.R.attr.colorOnSurface))
            setTypeface(typeface, if (isChecked) Typeface.BOLD else Typeface.NORMAL)
            contentDescription = description
            setOnClickListener {
                if (!accepted && dialog.isShowing) {
                    accepted = true
                    dialog.dismiss()
                    onSelected(choice)
                }
            }
        }
        fun row() = WrappingActionRow(context).apply {
            gravity = Gravity.START
            content.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun heading(label: String, service: Boolean = false) {
            content.addView(TextView(context).apply {
                text = label
                textSize = if (service) 12f else 14f
                setTextColor(context.settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setTypeface(typeface, Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
                setPaddingRelative(dp(8), 0, dp(8), dp(4))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (content.childCount == 0) 0 else dp(if (service) 8 else 16)
            })
        }
        if (includeDefault) row().addView(button(context.getString(R.string.js_text_service_default), null))
        val providers = choices.distinctBy { it.target }.groupBy { it.target.pluginId }
        val repeatedProviders = providers.values.groupingBy { it.first().pluginLabel }.eachCount()
        for ((pluginId, modes) in providers) {
            val providerLabel = modes.first().pluginLabel
            val providerTitle = if (repeatedProviders.getValue(providerLabel) > 1)
                "$providerLabel · ${pluginId.removePrefix("js:")}" else providerLabel
            heading(providerTitle)
            val services = modes.groupBy { it.target.serviceId }
            val repeatedServices = services.values.groupingBy { it.first().serviceLabel }.eachCount()
            for ((serviceId, serviceModes) in services) {
                val label = serviceModes.first().serviceLabel
                val serviceTitle = if (repeatedServices.getValue(label) > 1) "$label · $serviceId" else label
                if (services.size > 1) heading(serviceTitle, service = true)
                val options = row()
                serviceModes.forEach {
                    options.addView(button(it.modeLabel, it, "${it.modeLabel} · $providerTitle · $serviceTitle"))
                }
            }
        }
        dialog = MaterialAlertDialogBuilder(context)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        return dialog
    }
}
