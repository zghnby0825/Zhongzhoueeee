/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.popup

import android.content.Context
import android.graphics.Rect
import android.graphics.Region
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.BundledPresets
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.mechdancer.dependency.Dependent
import org.fcitx.fcitx5.android.input.dependency.InputUniqueComponent
import org.mechdancer.dependency.manager.ManagedHandler
import org.mechdancer.dependency.manager.managedHandler
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import java.util.LinkedList

class PopupComponent :
    InputUniqueComponent<PopupComponent>(PopupComponent::class), Dependent, ManagedHandler by managedHandler() {

    init {
        org.fcitx.fcitx5.android.input.config.ConfigProviders.addPopupPresetListener {
            invalidatePopupPresetCache()
        }
    }

    private val service by manager.inputMethodService()
    private val context by manager.context()
    private val theme by manager.theme()

    private val showingEntryUi = HashMap<Int, PopupEntryUi>()
    private val dismissJobs = HashMap<Int, Job>()
    private val freeEntryUi = LinkedList<PopupEntryUi>()

    private val showingContainerUi = HashMap<Int, PopupContainerUi>()

    private val previewTipHeight by lazy { context.dp(6) }
    private val popupRadius by lazy {
        context.dp(ThemeManager.prefs.keyRadius.getValue()).toFloat()
    }
    private val hideThreshold = 100L

    private val rootLocation = intArrayOf(0, 0)
    private val rootBounds: Rect = Rect()

    /** Installed only while the floating keyboard needs popup touch regions. */
    internal var onTouchableRegionChanged: (() -> Unit)? = null

    internal fun collectTouchableBounds(out: Region, scratch: Rect) {
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child.visibility != View.VISIBLE) continue
            // Pooled previews move by translation, without another layout pass.
            val left = root.left + child.left + child.translationX.toInt()
            val top = root.top + child.top + child.translationY.toInt()
            scratch.set(left, top, left + child.width, top + child.height)
            out.op(scratch, Region.Op.UNION)
        }
    }

    companion object {
        private var lastModified = 0L
        private var cachedPopupPreset: Map<String, Array<String>>? = null
        private var cachedBundledPreset: Map<String, Array<String>>? = null

        @Synchronized
        private fun invalidatePopupPresetCache() {
            cachedPopupPreset = null
            lastModified = 0L
        }

        @Synchronized
        private fun bundledPopupPreset(): Map<String, Array<String>>? {
            cachedBundledPreset?.let { return it }
            val preset = BundledPresets.readBundledPopupPreset() ?: return null
            return preset.mapValues { it.value.toTypedArray() }.also { cachedBundledPreset = it }
        }

        /**
         * 弹出候选定义：用户配置（config/PopupPreset.json）优先，缺失时回退到
         * 内置的 bundled/keyboard_layouts/PopupPreset.json（不落盘，避免覆盖用户编辑入口）。
         */
        val popupPresetJson: Map<String, Array<String>>?
            @Synchronized
            get() {
                // Compare the file stamp *before* reading: readPopupPreset() re-reads and
                // re-parses the whole preset on every call, and this getter runs on long-press
                // of every key. Skipping the read when the stamp is unchanged is what makes
                // the cache actually save the work.
                val file = org.fcitx.fcitx5.android.input.config.ConfigProviders.provider
                    .popupPresetFile()
                if (cachedPopupPreset != null && file != null && file.exists() &&
                    file.lastModified() == lastModified
                ) {
                    return cachedPopupPreset
                }
                val snapshot = org.fcitx.fcitx5.android.input.config.ConfigProviders.readPopupPreset<Map<String, List<String>>>()
                if (snapshot == null) {
                    // 用户未自定义时使用内置默认弹出定义
                    return bundledPopupPreset()
                }
                if (cachedPopupPreset == null || snapshot.lastModified != lastModified) {
                    lastModified = snapshot.lastModified
                    cachedPopupPreset = snapshot.value.mapValues { it.value.toTypedArray() }
                }
                return cachedPopupPreset
            }
    }

    internal val root: PopupLayer by lazy {
        PopupLayer(context).apply {
            // we want (0, 0) at top left
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isClickable = false
            isFocusable = false

            addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                val (x, y) = rootLocation.also { v.getLocationInWindow(it) }
                val width = right - left
                val height = bottom - top
                rootBounds.set(x, y, x + width, y + height)
            }
        }
    }

    private fun showPopup(action: PopupAction.PreviewAction) {
        val (viewId, content, bounds, horizontalInset, verticalInset) = action
        val width = (bounds.width() - 2 * horizontalInset).coerceAtLeast(1)
        val height = (bounds.height() - 2 * verticalInset).coerceAtLeast(context.dp(28)) + previewTipHeight
        dismissJobs.remove(viewId)?.cancel()
        val popup = showingEntryUi.getOrPut(viewId) {
            freeEntryUi.poll() ?: PopupEntryUi(context, theme, previewTipHeight, popupRadius).also { entry ->
                entry.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    onTouchableRegionChanged?.invoke()
                }
            }
        }.apply {
            lastShowTime = System.currentTimeMillis()
            setText(content)
        }
        root.showPreview(
            popup.root, width, height,
            bounds.left + (bounds.width() - width) / 2 - rootBounds.left,
            bounds.top + verticalInset - context.dp(4) - height - rootBounds.top,
        )
        onTouchableRegionChanged?.invoke()
    }

    private fun updatePopup(viewId: Int, content: String) {
        showingEntryUi[viewId]?.setText(content)
    }

    private fun showKeyboard(viewId: Int, keyboard: KeyDef.Popup.Keyboard, bounds: Rect) {
        val keys: Array<String>
        val labels: Array<String>
        when (keyboard) {
            is KeyDef.Popup.Keyboard.Preset -> {
                // Allow overriding via popupPresetJson, with EmojiModifier skin-tone fallback.
                val preset = popupPresetJson?.get(keyboard.label)
                    ?: PopupPreset[keyboard.label]
                    ?: EmojiModifier.produceSkinTones(keyboard.label, EmojiModifier.SkinTone.Default)
                    ?: return
                keys = preset
                labels = keys
            }
            is KeyDef.Popup.Keyboard.Explicit -> {
                keys = keyboard.items
                labels = keyboard.items
            }
        }
        if (keys.isEmpty()) {
            dismissPopup(viewId)
            return
        }
        showingEntryUi[viewId]?.let { dismissPopupEntry(viewId, it) }
        val keyboardUi = PopupKeyboardUi(
            context, theme, rootBounds, bounds, { dismissPopup(viewId) }, keys, labels
        )
        showPopupContainer(viewId, keyboardUi)
    }

    private fun showLongPressKeyboard(viewId: Int, keyboard: KeyDef.Popup.LongPressKeyboard, bounds: Rect) {
        val baseKeys = popupPresetJson?.get(keyboard.baseLabel)
            ?: PopupPreset[keyboard.baseLabel]
            ?: EmojiModifier.produceSkinTones(keyboard.baseLabel, EmojiModifier.SkinTone.Default)
            ?: emptyArray()
        val keys = arrayOf(keyboard.displayLabel) + baseKeys
        showingEntryUi[viewId]?.let { dismissPopupEntry(viewId, it) }
        val keyboardUi = PopupKeyboardUi(
            context, theme, rootBounds, bounds, { dismissPopup(viewId) }, keys, keys, keyboard.action
        )
        showPopupContainer(viewId, keyboardUi)
    }

    private fun showMenu(viewId: Int, menu: KeyDef.Popup.Menu, bounds: Rect) {
        if (menu.items.isEmpty()) {
            dismissPopup(viewId)
            return
        }
        showingEntryUi[viewId]?.let {
            dismissPopupEntry(viewId, it)
        }
        val menuUi = PopupMenuUi(
            context,
            theme,
            rootBounds,
            bounds,
            { dismissPopup(viewId) },
            menu.items,
        )
        showPopupContainer(viewId, menuUi)
    }

    private fun showPopupContainer(viewId: Int, ui: PopupContainerUi) {
        dismissPopupContainer(viewId)
        root.apply {
            add(ui.root, lParams {
                leftMargin = ui.triggerBounds.left + ui.offsetX - rootBounds.left
                topMargin = ui.triggerBounds.top + ui.offsetY - rootBounds.top
            })
            ui.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                onTouchableRegionChanged?.invoke()
            }
        }
        showingContainerUi[viewId] = ui
        onTouchableRegionChanged?.invoke()
    }

    private fun changeFocus(viewId: Int, x: Float, y: Float): Boolean {
        return showingContainerUi[viewId]?.changeFocus(x, y) ?: false
    }

    private fun triggerFocused(viewId: Int): KeyAction? {
        return showingContainerUi[viewId]?.onTrigger()
    }

    private fun dismissPopup(viewId: Int) {
        dismissPopupContainer(viewId)
        showingEntryUi[viewId]?.also {
            val timeLeft = it.lastShowTime + hideThreshold - System.currentTimeMillis()
            if (timeLeft <= 0L) {
                dismissPopupEntry(viewId, it)
            } else {
                // Cancel any pending dismiss for this key first: overwriting the map entry
                // left the previous coroutine running, and it removed the *new* entry after
                // its own delay, so a later popup for the same key was dismissed early.
                dismissJobs.remove(viewId)?.cancel()
                dismissJobs[viewId] = service.lifecycleScope.launch {
                    delay(timeLeft)
                    dismissJobs.remove(viewId)
                    dismissPopupEntry(viewId, it)
                }
            }
        }
    }

    private fun dismissPopupContainer(viewId: Int) {
        showingContainerUi[viewId]?.also {
            showingContainerUi.remove(viewId)
            root.removeView(it.root)
            onTouchableRegionChanged?.invoke()
        }
    }

    private fun dismissPopupEntry(viewId: Int, popup: PopupEntryUi) {
        dismissJobs.remove(viewId)?.cancel()
        showingEntryUi.remove(viewId)
        // Keep the pooled entry attached so the next preview can reuse it.
        popup.root.visibility = View.INVISIBLE
        freeEntryUi.add(popup)
        onTouchableRegionChanged?.invoke()
    }

    /**
     * Dismiss every popup except the one belonging to [exceptViewId], if given.
     *
     * The exception is needed for multi-touch: pressing a second key must not tear down the
     * popup keyboard of a key still held under another finger, because its pending selection
     * is lost and nothing is committed when that finger lifts.
     */
    fun dismissAll(exceptViewId: Int? = null) {
        // Snapshot the ids first: the loops below remove from the same maps.
        dismissJobs.keys.filterTo(mutableListOf()) { it != exceptViewId }.forEach { viewId ->
            dismissJobs.remove(viewId)?.cancel()
        }
        showingContainerUi.keys.filterTo(mutableListOf()) { it != exceptViewId }.forEach { viewId ->
            showingContainerUi.remove(viewId)?.let { root.removeView(it.root) }
            onTouchableRegionChanged?.invoke()
        }
        showingEntryUi.keys.filterTo(mutableListOf()) { it != exceptViewId }.forEach { viewId ->
            showingEntryUi[viewId]?.let { dismissPopupEntry(viewId, it) }
        }
    }

    val listener = PopupActionListener { action ->
        with(action) {
            when (this) {
                is PopupAction.ChangeFocusAction -> outResult = changeFocus(viewId, x, y)
                is PopupAction.DismissAction -> dismissPopup(viewId)
                is PopupAction.DismissAllAction -> dismissAll(exceptViewId)
                is PopupAction.PreviewAction -> showPopup(this)
                is PopupAction.PreviewUpdateAction -> updatePopup(viewId, content)
                is PopupAction.ShowKeyboardAction -> showKeyboard(viewId, keyboard, bounds)
                is PopupAction.ShowLongPressKeyboardAction -> showLongPressKeyboard(viewId, keyboard, bounds)
                is PopupAction.ShowMenuAction -> showMenu(viewId, menu, bounds)
                is PopupAction.TriggerAction -> outAction = triggerFocused(viewId)
            }
        }
    }
}

/** Preserve insertion order at equal elevation, including the long-press containers. */
internal class PopupLayer(context: Context) : FrameLayout(context) {
    private val order = ArrayList<View>()

    init {
        setChildrenDrawingOrderEnabled(true)
    }

    override fun onViewAdded(child: View) {
        super.onViewAdded(child)
        order.add(child)
    }

    override fun onViewRemoved(child: View) {
        order.remove(child)
        super.onViewRemoved(child)
    }

    override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int =
        indexOfChild(order[drawingPosition])

    fun showPreview(child: View, width: Int, height: Int, left: Int, top: Int) {
        if (child.parent !== this) {
            (child.parent as? ViewGroup)?.removeView(child)
            addView(child, LayoutParams(width, height))
        } else {
            val params = child.layoutParams
            if (params.width != width || params.height != height) {
                params.width = width
                params.height = height
                child.layoutParams = params
            }
        }
        child.translationX = left.toFloat()
        child.translationY = top.toFloat()
        raise(child)
        child.visibility = View.VISIBLE
    }

    fun raise(child: View) {
        if (order.lastOrNull() === child || !order.remove(child)) return
        order.add(child)
        invalidate()
    }
}
