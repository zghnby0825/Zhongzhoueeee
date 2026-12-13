/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior.editor

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResult
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputLayout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.keyboard.StickyModifier
import org.fcitx.fcitx5.android.ui.main.settings.behavior.dialog.KeyEditorActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.dialog.KeyEditorForm
import org.fcitx.fcitx5.android.ui.main.settings.behavior.dialog.KeyboardEditorUiBuilder
import org.fcitx.fcitx5.android.ui.main.settings.behavior.dialog.MacroEditorDialogFragment
import org.fcitx.fcitx5.android.ui.main.settings.theme.ThemeColorEditorActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.adapter.KeyboardLayoutAdapter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class KeyEditorFormTest {
    private fun page(block: (Activity) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_FcitxSettings_Base_Light)
        controller.setup()
        try { block(controller.get()) } finally { controller.pause().stop().destroy() }
    }

    private fun options(key: Map<String, Any?>) = Intent().putExtra(
        KeyEditorForm.EXTRA_KEY_DATA, KeyEditorForm.toSerializableMap(key))

    private fun field(form: KeyEditorForm, label: String): EditText {
        return (form.view as ViewGroup).descendants.filterIsInstance<TextInputLayout>()
            .first { it.hint?.toString() == label }.editText!!
    }

    /** 方向标签字段不再重复显示字段名，用无障碍描述区分上划/下划。 */
    private fun directionField(form: KeyEditorForm, event: Int) =
        (form.view as ViewGroup).descendants.filterIsInstance<EditText>()
            .first { it.contentDescription?.toString() == form.view.context.getString(event) }

    private fun modifierSpinner(form: KeyEditorForm): Spinner {
        return (form.view as ViewGroup).descendants.filterIsInstance<Spinner>().single {
            it.adapter?.count == StickyModifier.entries.size && it.adapter.getItem(0) is StickyModifier
        }
    }

    @Test fun fullFormShowsAllSectionsAndEveryEventHasItsOwnInlineEditButton() = page { activity ->
        val key = mapOf("type" to "MacroKey", "label" to "Macro", "weight" to 0.2f)
        var launched: Intent? = null
        val form = KeyEditorForm(activity, options(key), launchMacro = { launched = it })
        activity.setContentView(form.view)
        val views = (form.view as ViewGroup).descendants.toList()
        assertFalse(views.any { it is TabLayout })
        for (label in listOf(R.string.layout_editor_content, R.string.layout_editor_actions, R.string.layout_editor_appearance)) {
            assertTrue(views.filterIsInstance<TextView>().any { it.text == activity.getString(label) && it.isShown })
        }
        assertFalse(views.filterIsInstance<TextView>().any { it.text == activity.getString(R.string.layout_editor_advanced) })
        for ((slot, title) in listOf("tap" to R.string.text_keyboard_layout_macro_tap_event,
            "swipeUp" to R.string.text_keyboard_layout_macro_swipe_up_event,
            "swipeDown" to R.string.text_keyboard_layout_macro_swipe_down_event,
            "longPress" to R.string.text_keyboard_layout_macro_longpress_event)) {
            val button = editEvent(form.view as ViewGroup, activity, title)
            val row = button.parent as LinearLayout
            assertEquals(LinearLayout.HORIZONTAL, row.orientation)
            assertEquals(activity.getString(R.string.edit), button.text)
            assertSame(button, row.getChildAt(2))
            button.performClick()
            assertEquals(slot, launched?.getStringExtra(MacroEditorDialogFragment.EXTRA_TARGET_TOKEN))
        }
    }

    private fun editEvent(root: ViewGroup, activity: Activity, event: Int): TextView = root.descendants
        .filterIsInstance<TextView>().single { it.contentDescription == "${activity.getString(event)} · ${activity.getString(R.string.edit)}" }

    private fun swipeGroup(root: ViewGroup, activity: Activity, heading: Int): MaterialCardView {
        val cards = root.descendants.filterIsInstance<MaterialCardView>().toList()
        // 分组卡片嵌在分节卡片内部：外层分节卡片必然也含有方向标题，这里取最深命中层。
        return cards.filter { card ->
            card.descendants.filterIsInstance<TextView>().any {
                it.text == activity.getString(heading) && ViewCompat.isAccessibilityHeading(it)
            }
        }.minBy { card -> cards.count { it in card.descendants.filterIsInstance<MaterialCardView>() } }
    }

    @Test fun macroSwipeGroupsShowEmptyDirectionsAndRebindOnlyTheSelectedKeysValues() = page { activity ->
        val inspector = KeyboardKeyInspector(activity)
        activity.setContentView(inspector)
        inspector.bind(EditorKeyPosition(0, 0), mapOf("type" to "MacroKey", "label" to "First"))
        val up = swipeGroup(inspector, activity, R.string.swipe_up)
        val down = swipeGroup(inspector, activity, R.string.swipe_down)
        assertNotSame(up, down)
        for (group in listOf(up, down)) {
            assertTrue(group.descendants.filterIsInstance<TextInputLayout>().single().editText!!.text.isNullOrEmpty())
            assertTrue(group.descendants.filterIsInstance<TextView>().any { it.text == activity.getString(R.string.text_keyboard_layout_macro_no_event) })
        }
        editEvent(up, activity, R.string.text_keyboard_layout_macro_swipe_up_event)
        editEvent(down, activity, R.string.text_keyboard_layout_macro_swipe_down_event)

        inspector.bind(EditorKeyPosition(1, 0), mapOf("type" to "MacroKey", "label" to "Second",
            "swipeDownLabel" to "Only down", "swipeUp" to mapOf("macro" to listOf(mapOf("type" to "text", "text" to "onlyUp")))))
        val nextUp = swipeGroup(inspector, activity, R.string.swipe_up)
        val nextDown = swipeGroup(inspector, activity, R.string.swipe_down)
        assertTrue(nextUp.descendants.filterIsInstance<TextInputLayout>().single().editText!!.text.isNullOrEmpty())
        assertTrue(nextUp.descendants.filterIsInstance<TextView>().any { it.text.contains("onlyUp") })
        assertEquals("Only down", nextDown.descendants.filterIsInstance<TextInputLayout>().single().editText!!.text.toString())
        assertTrue(nextDown.descendants.filterIsInstance<TextView>().any { it.text == activity.getString(R.string.text_keyboard_layout_macro_no_event) })
        assertFalse(inspector.descendants.any { it === up || it === down })
    }

    @Test fun editingGroupedSwipeMacrosKeepsBothLabelsAndRoutesPendingResultsAfterRecreation() = page { activity ->
        fun steps(text: String) = arrayListOf<Map<*, *>>(mapOf("type" to "text", "text" to text))
        fun result(text: String) = ActivityResult(Activity.RESULT_OK, Intent().putExtra(MacroEditorDialogFragment.EXTRA_MACRO_RESULT, steps(text)))
        val args = options(mapOf("type" to "MacroKey", "label" to "M", "tap" to mapOf("macro" to steps("tap")),
            "longPress" to mapOf("macro" to steps("hold")), "swipeUp" to mapOf("macro" to steps("firstUp")),
            "swipeDown" to mapOf("macro" to steps("firstDown")), "swipeUpLabel" to "Up label", "swipeDownLabel" to "Down label"))
        var launched: Intent? = null
        val form = KeyEditorForm(activity, args, launchMacro = { launched = it })
        activity.setContentView(form.view)
        directionField(form, R.string.text_keyboard_layout_macro_swipe_up_event).setText("New up label")
        val up = swipeGroup(form.view as ViewGroup, activity, R.string.swipe_up)
        assertTrue(editEvent(up, activity, R.string.text_keyboard_layout_macro_swipe_up_event).performClick())
        assertEquals("swipeUp", launched!!.getStringExtra(MacroEditorDialogFragment.EXTRA_TARGET_TOKEN))
        form.acceptMacroResult(result("changedUp"))
        val down = swipeGroup(form.view as ViewGroup, activity, R.string.swipe_down)
        assertTrue(editEvent(down, activity, R.string.text_keyboard_layout_macro_swipe_down_event).performClick())
        assertEquals("swipeDown", launched!!.getStringExtra(MacroEditorDialogFragment.EXTRA_TARGET_TOKEN))
        val recreated = KeyEditorForm(activity, args, Bundle().also(form::saveState))
        activity.setContentView(recreated.view)
        recreated.acceptMacroResult(result("changedDn"))
        val saved = recreated.validatedDraft(false)!!
        assertEquals("New up label", saved["swipeUpLabel"])
        assertEquals("Down label", saved["swipeDownLabel"])
        for ((slot, text) in mapOf("tap" to "tap", "longPress" to "hold", "swipeUp" to "changedUp", "swipeDown" to "changedDn")) {
            assertEquals(steps(text), (saved[slot] as Map<*, *>)["macro"])
        }
        val restoredUp = swipeGroup(recreated.view as ViewGroup, activity, R.string.swipe_up)
        val restoredDown = swipeGroup(recreated.view as ViewGroup, activity, R.string.swipe_down)
        assertTrue(restoredUp.descendants.filterIsInstance<TextView>().any { it.text.contains("changedUp") })
        assertTrue(restoredDown.descendants.filterIsInstance<TextView>().any { it.text.contains("changedDn") })
    }

    @Test fun everyKeyTypeKeepsGeometryAndColorThroughTheSharedForm() = page { activity ->
        for (type in KeyboardEditorUiBuilder.KEY_TYPES) {
            val key = mutableMapOf<String, Any?>("type" to type, "weight" to 0.25f,
                "rowHeightPercent" to 22f, "splitAfter" to true, "textColor" to -16711936,
                "main" to "a", "alt" to "A", "label" to "Key")
            val form = KeyEditorForm(activity, options(key))
            val result = form.validatedDraft(false)
            assertNotNull(type, result)
            assertEquals(type, result!!["type"])
            assertEquals(type, 0.25f, result["weight"])
            assertEquals(type, 22f, result["rowHeightPercent"])
            assertEquals(type, true, result["splitAfter"])
            assertEquals(type, -16711936, result["textColor"])
        }
    }

    @Test fun liveInspectorEditsUseTheFullFormAndRejectAnInvalidWidth() = page { activity ->
        val inspector = KeyboardKeyInspector(activity)
        var emitted: Map<String, Any?>? = null
        inspector.onDraft = { emitted = it }
        inspector.bind(EditorKeyPosition(0, 0), mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A"))
        activity.setContentView(inspector)
        val fields = inspector.descendants.filterIsInstance<EditText>().toList()
        fields.first { it.text.toString() == "a" }.setText("b")
        assertEquals("b", emitted?.get("main"))
        val width = inspector.descendants.filterIsInstance<TextInputLayout>()
            .single { it.hint == activity.getString(R.string.layout_editor_width) }.editText!!
        width.setText("125")
        assertFalse(inspector.validate())
        assertFalse(emitted!!.containsKey("weight"))
        width.setText("32")
        assertTrue(inspector.validate())
        assertEquals(0.32f, emitted?.get("weight"))
    }

    @Test fun openingAKeyDoesNotPublishImplicitDefaultsAsAnEdit() = page { activity ->
        val inspector = KeyboardKeyInspector(activity)
        var changes = 0
        val drafts = mutableListOf<Map<String, Any?>>()
        inspector.onDraft = { changes++; drafts.add(it) }
        activity.setContentView(inspector)
        for (key in listOf(mapOf("type" to "NumPadKey"), mapOf("type" to "MacroKey", "label" to "M"))) {
            inspector.bind(EditorKeyPosition(0, 0), key)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(inspector.validate())
            assertEquals("Opening $key published $drafts", 0, changes)
        }
        assertEquals(0, changes)
    }

    @Test fun rowOverflowAndTitleRouteToDifferentActionsOnTheBoundRow() = page { activity ->
        val callbacks = mutableListOf<String>()
        var menuAnchor: View? = null
        val listener = object : KeyboardLayoutAdapter.Listener by NoOpListener {
            override fun onRowMenuClick(rowIndex: Int, anchor: View) {
                menuAnchor = anchor
                callbacks.add("menu:$rowIndex")
            }

            override fun onEditRowClick(rowIndex: Int) {
                callbacks.add("settings:$rowIndex")
            }
        }
        val rows = listOf("a", "b").map { mutableListOf(mutableMapOf<String, Any?>("type" to "AlphabetKey", "main" to it)) }
        val recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = KeyboardLayoutAdapter(activity, rows, listener)
        }
        activity.setContentView(recycler)
        recycler.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        recycler.layout(0, 0, 1080, 1600)
        val holder = recycler.findViewHolderForAdapterPosition(1) as KeyboardLayoutAdapter.RowViewHolder
        val rowActions = activity.getString(R.string.layout_editor_row_menu)
        assertEquals("${holder.rowLabel.text} · $rowActions", holder.editButton.contentDescription)
        holder.editButton.performClick()
        assertSame(holder.editButton, menuAnchor)
        holder.rowLabel.performClick()
        holder.dragHandle.performClick()
        assertEquals(listOf("menu:1", "settings:1", "settings:1"), callbacks)
    }

    @Test fun structureCellsKeepEqualWidthsForLettersAndLongLabelsAfterRebinding() = page { activity ->
        val row = mutableListOf(
            mutableMapOf<String, Any?>("type" to "AlphabetKey", "main" to "a"),
            mutableMapOf<String, Any?>("type" to "MacroKey", "label" to "A long action name"),
            mutableMapOf<String, Any?>("type" to "SpaceKey", "weight" to 0.6f))
        val adapter = KeyboardLayoutAdapter(activity, listOf(row), NoOpListener)
        val parent = android.widget.FrameLayout(activity)
        val holder = adapter.onCreateViewHolder(parent, 0) as KeyboardLayoutAdapter.RowViewHolder
        parent.addView(holder.itemView)
        activity.setContentView(parent)
        fun checkCells() {
            adapter.onBindViewHolder(holder, 0)
            parent.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST))
            parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
            val cells = (0 until holder.keysFlow.childCount).map(holder.keysFlow::getChildAt)
            assertEquals(1, cells.map { it.width }.distinct().size)
            assertEquals(1, cells.map { it.height }.distinct().size)
            assertTrue(cells.first().width > 0)
        }
        checkCells()
        row.removeAt(0)
        checkCells()
        row.add(mutableMapOf("type" to "ReturnKey"))
        checkCells()
    }

    @Test fun rowHeaderActionsDoNotOccupyOrHideEditableKeyCells() = page { activity ->
        val rows = MutableList(3) { mutableListOf(mutableMapOf<String, Any?>("type" to "AlphabetKey", "main" to "a")) }
        val adapter = KeyboardLayoutAdapter(activity, rows, NoOpListener)
        val holder = adapter.onCreateViewHolder(android.widget.FrameLayout(activity), 0) as KeyboardLayoutAdapter.RowViewHolder
        fun check(position: Int, up: Boolean, down: Boolean) {
            adapter.onBindViewHolder(holder, position)
            assertEquals(rows[position].size, holder.keysFlow.childCount)
            assertEquals(View.VISIBLE, holder.addKeyButton.visibility)
            assertEquals(if (up) View.VISIBLE else View.GONE, holder.moveUpButton.visibility)
            assertEquals(if (down) View.VISIBLE else View.GONE, holder.moveDownButton.visibility)
            for (i in rows[position].indices) assertEquals(View.VISIBLE, holder.keysFlow.getChildAt(i).visibility)
        }
        check(0, false, true)
        check(1, true, true)
        check(2, true, false)
        rows.removeAt(2); rows.removeAt(1)
        rows[0].clear()
        check(0, false, false)
        rows[0].add(mutableMapOf("type" to "AlphabetKey", "main" to "q"))
        check(0, false, false)
        rows.add(mutableListOf(mutableMapOf("type" to "AlphabetKey", "main" to "w")))
        check(0, false, true)
    }

    @Test fun rowDragHighlightStaysOpaqueAndRestoresItsCardSurface() = page { activity ->
        for (theme in listOf(R.style.Theme_FcitxSettings_Base_Light, R.style.Theme_FcitxSettings_Base_Dark)) {
            val context = androidx.appcompat.view.ContextThemeWrapper(activity, theme)
            val adapter = KeyboardLayoutAdapter(context, listOf(mutableListOf()), NoOpListener)
            val holder = adapter.onCreateViewHolder(android.widget.FrameLayout(context), 0) as KeyboardLayoutAdapter.RowViewHolder
            val card = holder.itemView as MaterialCardView
            val originalBackground = card.cardBackgroundColor
            val originalDrawable = card.background
            val originalRadius = card.radius

            holder.setDragging(true)
            assertNotEquals(originalBackground.defaultColor, card.cardBackgroundColor.defaultColor)
            // A translucent fill exposes the inset backing as a different-colored rectangle.
            assertEquals(255, android.graphics.Color.alpha(card.cardBackgroundColor.defaultColor))
            assertSame(originalDrawable, card.background)
            assertEquals(originalRadius, card.radius, 0f)

            holder.setDragging(false)
            assertEquals(originalBackground, card.cardBackgroundColor)
            assertSame(originalDrawable, card.background)
            assertEquals(originalRadius, card.radius, 0f)
        }
    }

    @Test fun aRecreatedFormAcceptsThePendingEventAndKeepsTypedContentAndColors() = page { activity ->
        val args = options(mapOf("type" to "MacroKey", "label" to "Before", "weight" to 0.2f))
        val form = KeyEditorForm(activity, args)
        field(form, activity.getString(R.string.text_keyboard_layout_key_label)).setText("After")
        val state = Bundle().also(form::saveState)
        val recreated = KeyEditorForm(activity, args, state)
        val steps = arrayListOf<Map<*, *>>(mapOf("type" to "text", "text" to "hello"))
        recreated.acceptMacroResult(ActivityResult(Activity.RESULT_OK, Intent()
            .putExtra(MacroEditorDialogFragment.EXTRA_TARGET_TOKEN, "swipeDown")
            .putExtra(MacroEditorDialogFragment.EXTRA_MACRO_RESULT, steps)))
        recreated.acceptColorResult(ThemeColorEditorActivity.EditorResult("textColor", -16711936))
        val saved = recreated.validatedDraft(false)!!
        assertEquals("After", saved["label"])
        assertEquals(steps, (saved["swipeDown"] as Map<*, *>)["macro"])
        assertEquals(-16711936, saved["textColor"])
        assertEquals(0.2f, saved["weight"])
    }

    @Test fun placeholderColorToggleSurvivesRecreationInBothDirections() = page { activity ->
        for (initial in listOf(false, true)) {
            val args = options(buildMap<String, Any?> {
                put("type", "PlaceholderKey")
                put("main", "Gap")
                if (initial) { put("transparent", false); put("backgroundColor", -65536) }
            })
            val form = KeyEditorForm(activity, args)
            val toggle = (form.view as ViewGroup).descendants.filterIsInstance<TextView>()
                .first { it.text == activity.getString(R.string.text_keyboard_layout_placeholder_custom_color) }
                .parent as ViewGroup
            toggle.descendants.filterIsInstance<com.google.android.material.materialswitch.MaterialSwitch>().single().isChecked = !initial
            if (!initial) form.acceptColorResult(ThemeColorEditorActivity.EditorResult("backgroundColor", -16711936))
            val recreated = KeyEditorForm(activity, args, Bundle().also(form::saveState))
            val saved = recreated.validatedDraft(false)!!
            assertEquals(!initial, saved["transparent"] == false)
            if (!initial) assertEquals(-16711936, saved["backgroundColor"])
            else assertFalse(saved.containsKey("backgroundColor"))
            assertTrue(recreated.hasChanges())
        }
    }

    @Test fun composeIndependentColorToggleSurvivesRecreationInBothDirections() = page { activity ->
        for (initial in listOf(false, true)) {
            val args = options(mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A",
                "independentColor" to initial, "backgroundColor" to -65536))
                .putExtra(KeyEditorForm.EXTRA_COMPOSE_OVERRIDE_EDITOR_MODE, true)
            val form = KeyEditorForm(activity, args)
            val row = (form.view as ViewGroup).descendants.filterIsInstance<TextView>()
                .first { it.text == activity.getString(R.string.text_keyboard_layout_compose_override_follow_base_key_colors) }
                .parent as ViewGroup
            row.descendants.filterIsInstance<com.google.android.material.materialswitch.MaterialSwitch>().single().isChecked = !initial
            if (!initial) form.acceptColorResult(ThemeColorEditorActivity.EditorResult("backgroundColor", -16711936))
            val recreated = KeyEditorForm(activity, args, Bundle().also(form::saveState))
            val saved = recreated.validatedDraft(false)!!
            assertEquals(!initial, saved["independentColor"])
            if (!initial) assertEquals(-16711936, saved["backgroundColor"])
            else assertFalse(saved.containsKey("backgroundColor"))
            assertTrue(recreated.hasChanges())
        }
    }

    private fun splitCheckbox(root: ViewGroup): CheckBox = root.descendants.filterIsInstance<CheckBox>().single {
        it.text == root.context.getString(R.string.text_keyboard_layout_key_split_after)
    }

    @Test fun splitBoundaryCanBeSetAndClearedForEveryKeyTypeAndRestoredAfterRecreation() = page { activity ->
        for (type in KeyboardEditorUiBuilder.KEY_TYPES) {
            val args = options(mapOf("type" to type, "main" to "a", "alt" to "A", "label" to "Key", "rowHeightPercent" to 22f))
            val form = KeyEditorForm(activity, args)
            activity.setContentView(form.view)
            val checkbox = splitCheckbox(form.view as ViewGroup)
            assertTrue(checkbox.isShown)
            assertFalse(checkbox.isChecked)
            assertFalse(form.hasChanges())
            checkbox.performClick()
            assertTrue(form.hasChanges())
            assertEquals(type, true, form.validatedDraft(false)!!["splitAfter"])
            val recreated = KeyEditorForm(activity, args, Bundle().also(form::saveState))
            val restoredCheckbox = splitCheckbox(recreated.view as ViewGroup)
            assertTrue(restoredCheckbox.isChecked)
            assertEquals(type, true, recreated.validatedDraft(false)!!["splitAfter"])
            restoredCheckbox.performClick()
            val result = recreated.validatedDraft(false)!!
            assertFalse(type, result.containsKey("splitAfter"))
            assertEquals(type, 22f, result["rowHeightPercent"])
        }
    }

    @Test fun inlineSplitBoundaryImmediatelyUpdatesPreviewDraftAndSurvivesATypeChange() = page { activity ->
        val inspector = KeyboardKeyInspector(activity)
        val drafts = mutableListOf<Map<String, Any?>>()
        inspector.onDraft = { drafts.add(it) }
        inspector.bind(EditorKeyPosition(0, 0), mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A", "splitAfter" to true))
        activity.setContentView(inspector)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(drafts.isEmpty())
        splitCheckbox(inspector).performClick()
        assertFalse(drafts.last().containsKey("splitAfter"))
        splitCheckbox(inspector).performClick()
        assertEquals(true, drafts.last()["splitAfter"])
        val selector = inspector.descendants.filterIsInstance<Spinner>().single {
            it.adapter.count == KeyboardEditorUiBuilder.KEY_TYPES.size
        }
        selector.setSelection(KeyboardEditorUiBuilder.KEY_TYPES.indexOf("SpaceKey"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(splitCheckbox(inspector).isChecked)
        assertTrue(inspector.validate())
        assertEquals("SpaceKey", drafts.last()["type"])
        assertEquals(true, drafts.last()["splitAfter"])
        splitCheckbox(inspector).performClick()
        assertFalse(drafts.last().containsKey("splitAfter"))
    }

    @Test fun composeOverrideCannotChangeTheBaseKeysSplitBoundary() = page { activity ->
        val args = options(mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A", "splitAfter" to true))
            .putExtra(KeyEditorForm.EXTRA_COMPOSE_OVERRIDE_EDITOR_MODE, true)
        val form = KeyEditorForm(activity, args)
        assertFalse((form.view as ViewGroup).descendants.filterIsInstance<CheckBox>().any {
            it.text == activity.getString(R.string.text_keyboard_layout_key_split_after)
        })
        assertFalse(form.validatedDraft(false)!!.containsKey("splitAfter"))
    }

    @Test fun anExplicitIconSlotSurvivesTheSharedForm() = page { activity ->
        val key = mapOf("type" to "MacroKey", "label" to "q", "weight" to 0.1f,
            "iconSlot" to "keys.letter.q")
        val result = KeyEditorForm(activity, options(key)).validatedDraft(false)
        assertNotNull(result)
        assertEquals("keys.letter.q", result!!["iconSlot"])
    }

    @Test fun everyEditableKeyCanSetAndClearAnIconSlotWithoutChangingItsDefinition() = page { activity ->
        val slotLabel = activity.getString(R.string.layout_editor_icon_slot)
        for (type in KeyboardEditorUiBuilder.KEY_TYPES) {
            val args = options(mapOf("type" to type, "main" to "a", "alt" to "1", "label" to "A"))
            val form = KeyEditorForm(activity, args)
            val original = requireNotNull(form.validatedDraft(false)) { type }
            val slot = field(form, slotLabel) as android.widget.AutoCompleteTextView
            if (type == "SpaceKey") assertEquals("keys.space", slot.adapter.getItem(0))
            slot.setText("  custom.logo  ", false)
            assertTrue(type, form.hasChanges())
            assertEquals(type, original + ("iconSlot" to "custom.logo"), form.validatedDraft(false))
            val state = Bundle().also(form::saveState)
            val restored = KeyEditorForm(activity, args, state)
            val restoredSlot = field(restored, slotLabel)
            assertEquals(type, "custom.logo", restoredSlot.text.toString())
            restoredSlot.setText("")
            assertEquals(type, original, restored.validatedDraft(false))
            assertFalse(type, restored.hasChanges())
        }
    }

    /**
     * 覆盖编辑器打开的只是「合成态覆盖」这层定义，父键的槽位根本不会传进来；
     * 因此这里读到的 iconSlot 一定是覆盖键自己的，必须原样保存。
     *
     * 旧行为按「覆盖键不能继承父键槽位」的误判把它一并删掉，用户给覆盖态单独配的
     * 图标切一次编辑器就丢。
     */
    @Test fun composeOverrideKeepsItsOwnIconSlot() = page { activity ->
        val args = options(mapOf("type" to "MacroKey", "label" to "q", "iconSlot" to "keys.letter.q"))
            .putExtra(KeyEditorForm.EXTRA_COMPOSE_OVERRIDE_EDITOR_MODE, true)
        val form = KeyEditorForm(activity, args)
        val field = field(form, activity.getString(R.string.layout_editor_icon_slot))
        assertEquals("keys.letter.q", field.text.toString())
        field.setText("keys.letter.w")
        assertEquals("keys.letter.w", form.validatedDraft(false)!!["iconSlot"])
    }

    /** 父键与它的合成态覆盖各有各的槽位：保存父键时两边都不能被改写成对方的。 */
    @Test fun composeOverrideAndParentKeyKeepTheirOwnIconSlots() = page { activity ->
        val key = mapOf(
            "type" to "MacroKey", "label" to "q", "weight" to 0.1f,
            "iconSlot" to "keys.letter.q",
            "composeOverride" to mapOf(
                "type" to "AlphabetKey", "main" to "a", "alt" to "A",
                "iconSlot" to "keys.letter.a"
            )
        )
        val result = KeyEditorForm(activity, options(key)).validatedDraft(false)
        assertNotNull(result)
        assertEquals("keys.letter.q", result!!["iconSlot"])
        val override = result["composeOverride"] as Map<*, *>
        assertEquals("keys.letter.a", override["iconSlot"])
    }

    /** 六位十六进制颜色在表单往返后仍是不透明的，不会变成 alpha=0 的透明色。 */
    @Test fun hexColorLiteralKeepsItsAlphaThroughTheForm() = page { activity ->
        val key = mapOf("type" to "MacroKey", "label" to "q", "backgroundColor" to "#5C6B89")
        val result = KeyEditorForm(activity, options(key)).validatedDraft(false)
        assertNotNull(result)
        assertEquals(0xFF5C6B89.toInt(), result!!["backgroundColor"])
    }

    @Test fun stickyModifierFormBackfillsAndSavesCommonFields() = page { activity ->
        val args = options(mapOf(
            "type" to "StickyModifierKey",
            "modifier" to "alt",
            "label" to "Option",
            "iconSlot" to "keys.modifier.alt",
            "textColor" to 0xFF112233.toInt(),
            "composeOverride" to mapOf(
                "type" to "StickyModifierKey",
                "modifier" to "shift",
                "label" to "Compose Shift",
                "iconSlot" to "keys.modifier.shift"
            )
        ))
        val form = KeyEditorForm(activity, args)
        assertEquals(StickyModifier.Alt, modifierSpinner(form).selectedItem)
        assertEquals("Option", field(form, activity.getString(R.string.text_keyboard_layout_key_label)).text.toString())
        field(form, activity.getString(R.string.layout_editor_width)).setText("20")

        val saved = form.validatedDraft(false)!!
        assertEquals("StickyModifierKey", saved["type"])
        assertEquals("alt", saved["modifier"])
        assertEquals("Option", saved["label"])
        assertEquals(0.2f, saved["weight"])
        assertEquals("keys.modifier.alt", saved["iconSlot"])
        assertEquals(0xFF112233.toInt(), saved["textColor"])
        val override = saved["composeOverride"] as Map<*, *>
        assertEquals("shift", override["modifier"])
        assertEquals("Compose Shift", override["label"])
        assertEquals("keys.modifier.shift", override["iconSlot"])
    }

    /**
     * 粘滞键补齐方向滑动与长按后，编辑器要能回填、编辑并保存这些字段；
     * 同时它与合成态覆盖互斥，不再显示「合成态按键」入口。
     */
    @Test fun stickyModifierFormExposesSwipeAndLongPressActionsButNoComposeEntry() = page { activity ->
        val args = options(mapOf(
            "type" to "StickyModifierKey", "modifier" to "ctrl", "label" to "Ctrl",
            "swipeUpLabel" to "Up",
            "swipeDownLabel" to "Down",
            "swipeUp" to mapOf("macro" to listOf(mapOf("type" to "text", "text" to "u"))),
            "swipeDown" to mapOf("macro" to listOf(mapOf("type" to "text", "text" to "d"))),
            "longPress" to mapOf("macro" to listOf(mapOf("type" to "text", "text" to "l")))
        ))
        var launched: Intent? = null
        val form = KeyEditorForm(activity, args, launchMacro = { launched = it })
        activity.setContentView(form.view)
        val views = (form.view as ViewGroup).descendants.toList()

        assertEquals(
            "Up",
            directionField(form, R.string.text_keyboard_layout_macro_swipe_up_event).text.toString()
        )
        assertEquals(
            "Down",
            directionField(form, R.string.text_keyboard_layout_macro_swipe_down_event).text.toString()
        )
        for ((slot, title) in listOf(
            "swipeUp" to R.string.text_keyboard_layout_macro_swipe_up_event,
            "swipeDown" to R.string.text_keyboard_layout_macro_swipe_down_event,
            "longPress" to R.string.text_keyboard_layout_macro_longpress_event
        )) {
            editEvent(form.view as ViewGroup, activity, title).performClick()
            assertEquals(slot, launched?.getStringExtra(MacroEditorDialogFragment.EXTRA_TARGET_TOKEN))
        }
        assertFalse(
            "粘滞键与合成态覆盖互斥",
            views.filterIsInstance<TextView>().any {
                it.text == activity.getString(R.string.text_keyboard_layout_compose_override_edit_button)
            }
        )

        directionField(form, R.string.text_keyboard_layout_macro_swipe_up_event).setText("Up2")
        val saved = form.validatedDraft(false)!!
        assertEquals("StickyModifierKey", saved["type"])
        assertEquals("Up2", saved["swipeUpLabel"])
        assertNotNull(saved["swipeUp"])
        assertNotNull(saved["swipeDown"])
        assertNotNull(saved["longPress"])
    }

    @Test fun stickyModifierDraftSurvivesTypeSwitchModifierChangesAndRecreation() = page { activity ->
        val args = options(mapOf(
            "type" to "MacroKey",
            "label" to "Ctrl",
            "iconSlot" to "keys.modifier.ctrl",
            "textColor" to 0xFF445566.toInt(),
            "composeOverride" to mapOf(
                "type" to "StickyModifierKey",
                "modifier" to "ctrl",
                "label" to "Compose Ctrl"
            )
        ))
        val form = KeyEditorForm(activity, args)
        activity.setContentView(form.view)
        val typeSpinner = (form.view as ViewGroup).descendants.filterIsInstance<Spinner>().single {
            it.adapter?.count == KeyboardEditorUiBuilder.KEY_TYPES.size
        }
        typeSpinner.setSelection(KeyboardEditorUiBuilder.KEY_TYPES.indexOf("StickyModifierKey"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(StickyModifier.Ctrl, modifierSpinner(form).selectedItem)

        modifierSpinner(form).setSelection(StickyModifier.Shift.ordinal)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Shift", field(form, activity.getString(R.string.text_keyboard_layout_key_label)).text.toString())
        field(form, activity.getString(R.string.text_keyboard_layout_key_label)).setText("Custom modifier")
        modifierSpinner(form).setSelection(StickyModifier.Alt.ordinal)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Custom modifier", field(form, activity.getString(R.string.text_keyboard_layout_key_label)).text.toString())
        field(form, activity.getString(R.string.layout_editor_width)).setText("20")

        val recreated = KeyEditorForm(activity, args, Bundle().also(form::saveState))
        assertEquals(StickyModifier.Alt, modifierSpinner(recreated).selectedItem)
        val restored = recreated.validatedDraft(false)!!
        assertEquals("StickyModifierKey", restored["type"])
        assertEquals("alt", restored["modifier"])
        assertEquals("Custom modifier", restored["label"])
        assertEquals(0.2f, restored["weight"])
        assertEquals("keys.modifier.ctrl", restored["iconSlot"])
        assertEquals(0xFF445566.toInt(), restored["textColor"])
        val override = restored["composeOverride"] as Map<*, *>
        assertEquals("ctrl", override["modifier"])
        assertEquals("Compose Ctrl", override["label"])
    }

    @Test fun stickyModifierStructureLabelsUseCustomTextOrModifierDefaults() = page { activity ->
        val adapter = KeyboardLayoutAdapter(activity, emptyList(), NoOpListener)
        assertEquals("Option", adapter.buildKeyLabel(mapOf(
            "type" to "StickyModifierKey", "modifier" to "alt", "label" to "Option"
        )))
        assertEquals("Shift", adapter.buildKeyLabel(mapOf(
            "type" to "StickyModifierKey", "modifier" to "shift"
        )))
        assertEquals("StickyModifierKey", adapter.buildKeyLabel(mapOf(
            "type" to "StickyModifierKey", "modifier" to "SHIFT"
        )))
    }

    private fun typeSpinner(root: ViewGroup): Spinner = root.descendants.filterIsInstance<Spinner>().single {
        it.adapter?.getItem(0) is KeyboardEditorUiBuilder.KeyTypeOption
    }

    private fun typeOptions(spinner: Spinner) = (0 until spinner.adapter.count).map {
        spinner.adapter.getItem(it) as KeyboardEditorUiBuilder.KeyTypeOption
    }

    private fun chooseType(spinner: Spinner, type: String) {
        spinner.setSelection(typeOptions(spinner).indexOfFirst { it.type == type })
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun parcel(state: Bundle): Bundle {
        val data = Parcel.obtain()
        return try {
            data.writeBundle(state)
            data.setDataPosition(0)
            data.readBundle(javaClass.classLoader)!!
        } finally { data.recycle() }
    }

    @Test fun configuredTextEditingContextFiltersStickyKeysAndPropagatesIntoComposeEditor() = page { activity ->
        var launched: Intent? = null
        val args = options(mapOf(
            "type" to "MacroKey", "label" to "Copy",
            "composeOverride" to mapOf("type" to "StickyModifierKey", "modifier" to "ctrl", "label" to "Ctrl")
        )).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "rime")
            .putExtra(KeyEditorForm.EXTRA_IS_TEXT_EDITING_LAYOUT, true)
        val form = KeyEditorForm(activity, args, launchCompose = { launched = it })
        activity.setContentView(form.view)
        assertFalse(typeOptions(typeSpinner(form.view as ViewGroup)).any { it.type == "StickyModifierKey" })
        (form.view as ViewGroup).descendants.filterIsInstance<TextView>().single {
            it.text == activity.getString(R.string.text_keyboard_layout_compose_override_edit_button)
        }.performClick()
        assertTrue(launched?.getBooleanExtra(KeyEditorForm.EXTRA_IS_TEXT_EDITING_LAYOUT, false) == true)
    }

    @Test fun configuredEditorSelectionRetainsGridGeometryAcrossSaveAndReopen() = page { activity ->
        val args = options(mapOf(
            "type" to "AlphabetKey", "main" to "a", "alt" to "A",
            "column" to 1, "columnSpan" to 2, "rowSpan" to 2
        )).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "rime")
            .putExtra(KeyEditorForm.EXTRA_IS_TEXT_EDITING_LAYOUT, true)
        val form = KeyEditorForm(activity, args)
        activity.setContentView(form.view)
        chooseType(typeSpinner(form.view as ViewGroup), "MacroKey")
        field(form, activity.getString(R.string.text_keyboard_layout_key_label)).setText("Copy")
        val recreated = KeyEditorForm(activity, args, parcel(Bundle().also(form::saveState)))
        val saved = recreated.validatedDraft(false)!!
        assertEquals(1, saved["column"])
        assertEquals(2, saved["columnSpan"])
        assertEquals(2, saved["rowSpan"])

        val reopenedArgs = options(saved).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "rime")
            .putExtra(KeyEditorForm.EXTRA_IS_TEXT_EDITING_LAYOUT, true)
        val reopened = KeyEditorForm(activity, reopenedArgs)
        val reopenedDraft = reopened.validatedDraft(false)!!
        assertEquals(1, reopenedDraft["column"])
        assertEquals(2, reopenedDraft["columnSpan"])
        assertEquals(2, reopenedDraft["rowSpan"])
    }

    @Test fun textEditingLayoutFiltersStickyKeysAndKeepsSelectedConfigValuesAfterRecreation() = page { activity ->
        val args = options(mapOf(
            "type" to "AlphabetKey", "main" to "a", "alt" to "A",
            "weight" to 0.25f, "textColor" to 0xFF112233.toInt()
        )).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "text_editor")
        val form = KeyEditorForm(activity, args)
        activity.setContentView(form.view)
        val types = typeSpinner(form.view as ViewGroup)
        assertEquals(KeyboardEditorUiBuilder.KEY_TYPES.filterNot { it == "StickyModifierKey" },
            typeOptions(types).map { it.type })
        chooseType(types, "MacroKey")
        field(form, activity.getString(R.string.text_keyboard_layout_key_label)).setText("Copy")
        val recreated = KeyEditorForm(activity, args, parcel(Bundle().also(form::saveState)))
        val saved = recreated.validatedDraft(false)!!
        assertEquals("MacroKey", saved["type"])
        assertEquals("Copy", saved["label"])
        assertEquals(0.25f, saved["weight"])
        assertEquals(0xFF112233.toInt(), saved["textColor"])
        assertFalse(typeOptions(typeSpinner(recreated.view as ViewGroup)).any { it.type == "StickyModifierKey" })
    }

    @Test fun unsupportedTextEditingKeyStaysVisibleAndUnchangedUntilExplicitlyReplaced() = page { activity ->
        val args = options(mapOf(
            "type" to "StickyModifierKey", "modifier" to "alt", "label" to "Option",
            "weight" to 0.3f, "iconSlot" to "keys.modifier.alt", "textColor" to 0xFF445566.toInt()
        )).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "text_editor")
        var form = KeyEditorForm(activity, args)
        repeat(2) {
            activity.setContentView(form.view)
            shadowOf(Looper.getMainLooper()).idle()
            val types = typeSpinner(form.view as ViewGroup)
            val selected = types.selectedItem as KeyboardEditorUiBuilder.KeyTypeOption
            assertEquals("StickyModifierKey", selected.type)
            assertFalse(selected.enabled)
            assertFalse((types.adapter as android.widget.ListAdapter).isEnabled(types.selectedItemPosition))
            assertTrue(selected.label.contains(activity.getString(R.string.text_keyboard_layout_key_type_sticky_modifier)))
            assertEquals(StickyModifier.Alt, modifierSpinner(form).selectedItem)
            assertEquals("Option", field(form, activity.getString(R.string.text_keyboard_layout_key_label)).text.toString())
            assertFalse(form.hasChanges())
            assertNull(form.validatedDraft(false))
            form = KeyEditorForm(activity, args, parcel(Bundle().also(form::saveState)))
        }
        activity.setContentView(form.view)
        chooseType(typeSpinner(form.view as ViewGroup), "MacroKey")
        val saved = form.validatedDraft(false)!!
        assertEquals("MacroKey", saved["type"])
        assertEquals("Option", saved["label"])
        assertEquals(0.3f, saved["weight"])
        assertEquals("keys.modifier.alt", saved["iconSlot"])
        assertEquals(0xFF445566.toInt(), saved["textColor"])
        assertFalse(saved.containsKey("modifier"))
    }

    @Test fun textEditingInlineInspectorUsesTheSameKeyTypeRestriction() = page { activity ->
        val inspector = KeyboardKeyInspector(activity)
        var emitted: Map<String, Any?>? = null
        inspector.onDraft = { emitted = it }
        inspector.bind(EditorKeyPosition(0, 0), mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A"),
            Intent().putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "rime")
                .putExtra(KeyEditorForm.EXTRA_IS_TEXT_EDITING_LAYOUT, true))
        activity.setContentView(inspector)
        assertFalse(typeOptions(typeSpinner(inspector)).any { it.type == "StickyModifierKey" })
        inspector.descendants.filterIsInstance<EditText>().first { it.text.toString() == "a" }.setText("b")
        assertTrue(inspector.validate())
        assertEquals("AlphabetKey", emitted?.get("type"))
        assertEquals("b", emitted?.get("main"))
    }

    @Test fun textEditingComposeEditorInheritsTheRestriction() = page { activity ->
        var launched: Intent? = null
        val args = options(mapOf(
            "type" to "MacroKey", "label" to "Copy",
            "composeOverride" to mapOf("type" to "StickyModifierKey", "modifier" to "ctrl", "label" to "Ctrl")
        )).putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "text_editor")
        val form = KeyEditorForm(activity, args, launchCompose = { launched = it })
        activity.setContentView(form.view)
        (form.view as ViewGroup).descendants.filterIsInstance<TextView>().single {
            it.text == activity.getString(R.string.text_keyboard_layout_compose_override_edit_button)
        }.performClick()
        assertEquals("text_editor", launched?.getStringExtra(KeyEditorForm.EXTRA_LAYOUT_NAME))
        val nested = KeyEditorForm(activity, launched!!)
        val types = typeSpinner(nested.view as ViewGroup)
        assertEquals("StickyModifierKey", (types.selectedItem as KeyboardEditorUiBuilder.KeyTypeOption).type)
        assertFalse(typeOptions(types).single { it.type == "StickyModifierKey" }.enabled)
        assertNull(nested.validatedDraft(false))
    }

    @Test fun keyboardLayoutsStillAllowStickyKeysWithExplicitLayoutContext() = page { activity ->
        val form = KeyEditorForm(activity, options(mapOf("type" to "MacroKey", "label" to "Ctrl"))
            .putExtra(KeyEditorForm.EXTRA_LAYOUT_NAME, "rime"))
        activity.setContentView(form.view)
        val types = typeSpinner(form.view as ViewGroup)
        assertTrue(typeOptions(types).single { it.type == "StickyModifierKey" }.enabled)
        chooseType(types, "StickyModifierKey")
        assertEquals("StickyModifierKey", form.validatedDraft(false)!!["type"])
        assertEquals("ctrl", form.validatedDraft(false)!!["modifier"])
    }

    @Test fun standaloneTextEditingKeyEditorReturnsTheFilteredConfigType() {
        val args = options(mapOf("type" to "AlphabetKey", "main" to "a", "alt" to "A"))
            .putExtra(KeyEditorActivity.EXTRA_LAYOUT_NAME, "text_editor")
        val controller = Robolectric.buildActivity(KeyEditorActivity::class.java, args).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val types = typeSpinner(root)
            assertFalse(typeOptions(types).any { it.type == "StickyModifierKey" })
            chooseType(types, "MacroKey")
            root.descendants.filterIsInstance<TextInputLayout>().single {
                it.hint == activity.getString(R.string.text_keyboard_layout_key_label)
            }.editText!!.setText("Copy")
            activity.onOptionsItemSelected(android.widget.PopupMenu(activity, View(activity)).menu.add(0, 1, 0, "Save"))
            assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            @Suppress("DEPRECATION")
            val key = shadowOf(activity).resultIntent.getSerializableExtra(KeyEditorForm.EXTRA_RESULT_KEY_DATA) as Map<*, *>
            assertEquals("MacroKey", key["type"])
        } finally { controller.pause().stop().destroy() }
    }

    private object NoOpListener : KeyboardLayoutAdapter.Listener {
        override fun onKeyClick(rowIndex: Int, keyIndex: Int) {}
        override fun onAddKeyClick(rowIndex: Int) {}
        override fun onDeleteRowClick(rowIndex: Int) {}
        override fun onEditRowClick(rowIndex: Int) {}
        override fun onMoveRowUpClick(rowIndex: Int) {}
        override fun onMoveRowDownClick(rowIndex: Int) {}
        override fun onAddRowClick() {}
        override fun onRowPositionChanged(from: Int, to: Int) {}
        override fun onRowDragEnded() {}
        override fun onKeyPositionChanged(rowIndex: Int, from: Int, to: Int) {}
        override fun onKeyDragEnded(rowIndex: Int) {}
        override fun onKeyMovedAcrossRows(fromRow: Int, fromIndex: Int, toRow: Int, toIndex: Int) {}
    }
}
