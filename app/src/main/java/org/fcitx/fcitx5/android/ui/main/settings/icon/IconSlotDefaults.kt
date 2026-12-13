/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.icon

import androidx.annotation.DrawableRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.input.keyboard.NumericKeyIconSlots

@DrawableRes
internal fun getDefaultIconResForSlot(slot: String): Int = when (slot) {
    "keys.capslock.none" -> R.drawable.ic_capslock_none
    "keys.capslock.once" -> R.drawable.ic_capslock_once
    "keys.capslock.lock" -> R.drawable.ic_capslock_lock
    "keys.backspace" -> R.drawable.ic_baseline_backspace_24
    "keys.return.default", "text_editor.return" -> R.drawable.ic_baseline_keyboard_return_24
    "keys.return.go" -> R.drawable.ic_baseline_arrow_forward_24
    "keys.return.search" -> R.drawable.ic_baseline_search_24
    "keys.return.send" -> R.drawable.ic_baseline_send_24
    "keys.return.next" -> R.drawable.ic_baseline_keyboard_tab_24
    "keys.return.previous" -> R.drawable.ic_baseline_keyboard_tab_reverse_24
    "keys.return.done" -> R.drawable.ic_baseline_done_24
    "keys.language" -> R.drawable.ic_language_switch_zh
    "keys.language_ascii" -> R.drawable.ic_language_switch_ascii
    "keys.quickphrase" -> R.drawable.ic_baseline_format_quote_24
    "keys.space", "keys.numpad.space", "text_editor.space" -> R.drawable.ic_baseline_space_bar_24
    "keys.comma" -> R.drawable.ic_baseline_tag_faces_24
    "keys.period" -> R.drawable.ic_baseline_text_format_24
    "keys.numpad" -> R.drawable.ic_number_pad
    "keys.emoji" -> R.drawable.ic_baseline_tag_faces_24
    "keys.symbols" -> R.drawable.ic_baseline_emoji_symbols_24
    "keys.unicode" -> R.drawable.ic_logo_unicode
    "keys.pageup" -> R.drawable.ic_baseline_arrow_upward_24
    "keys.pagedown" -> R.drawable.ic_baseline_arrow_downward_24
    "keys.cursor_up" -> R.drawable.ic_baseline_keyboard_arrow_up_24
    "keys.cursor_down" -> R.drawable.ic_baseline_keyboard_arrow_down_24
    "keys.cursor_left" -> R.drawable.ic_baseline_keyboard_arrow_left_24
    "keys.cursor_right" -> R.drawable.ic_baseline_keyboard_arrow_right_24
    "keys.home", "text_editor.home" -> R.drawable.ic_baseline_first_page_24
    "keys.end", "text_editor.end" -> R.drawable.ic_baseline_last_page_24
    "text_editor.select_all" -> R.drawable.ic_baseline_text_format_24
    "text_editor.cut" -> R.drawable.ic_baseline_edit_24
    "text_editor.copy" -> R.drawable.ic_baseline_content_copy_24
    "text_editor.paste" -> R.drawable.ic_baseline_content_paste_24
    "text_editor.backspace" -> R.drawable.ic_baseline_backspace_24
    "text_editor.layout" -> R.drawable.ic_baseline_keyboard_24
    "toolbar.undo" -> R.drawable.ic_baseline_undo_24
    "toolbar.redo" -> R.drawable.ic_baseline_redo_24
    "toolbar.cursor_move" -> R.drawable.ic_cursor_move
    "toolbar.floating_toggle", "toolbar.floating_toggle_active" -> R.drawable.ic_floating_toggle_24
    "toolbar.split_keyboard", "toolbar.split_keyboard_active" -> R.drawable.ic_split_keyboard_24
    "toolbar.voice_input", "toolbar.voice_input_active" -> R.drawable.ic_baseline_keyboard_voice_24
    "toolbar.ai_assistant" -> R.drawable.ic_auto_awesome_24
    "toolbar.js_tools" -> R.drawable.ic_baseline_code_24
    "toolbar.js_app.youdao_translate" -> R.drawable.ic_youdao_24
    "toolbar.js_app.bilibili_translate" -> R.drawable.ic_bilibili_24
    "toolbar.js_app.zdic_lookup" -> R.drawable.ic_zdic_24
    "toolbar.js_app.baidu_baike" -> R.drawable.ic_baidu_baike_24
    "toolbar.js_app.today" -> R.drawable.ic_today_24
    "toolbar.clipboard" -> R.drawable.ic_clipboard
    "toolbar.more" -> R.drawable.ic_baseline_more_horiz_24
    "toolbar.language_switch" -> R.drawable.ic_language_switch_zh
    "toolbar.language_switch_ascii" -> R.drawable.ic_language_switch_ascii
    "toolbar.theme" -> R.drawable.ic_baseline_palette_24
    "toolbar.theme_toggle" -> R.drawable.ic_theme_light_dark_24
    "toolbar.random_theme" -> R.drawable.ic_random_theme_24
    "toolbar.icon_theme" -> R.drawable.ic_icon_theme_24
    "toolbar.input_method_options" -> R.drawable.ic_baseline_language_24
    "toolbar.switch_input_method" -> R.drawable.ic_baseline_keyboard_24
    "toolbar.rime_schema_menu" -> R.drawable.ic_baseline_library_books_24
    "toolbar.reload_config" -> R.drawable.ic_baseline_sync_24
    "toolbar.virtual_keyboard" -> R.drawable.ic_baseline_keyboard_24
    "toolbar.one_handed_keyboard", "toolbar.one_handed_keyboard_active" -> R.drawable.ic_baseline_keyboard_tab_24
    "toolbar.browse_user_data" -> R.drawable.ic_baseline_more_horiz_24
    "toolbar.settings_global" -> R.drawable.ic_baseline_tune_24
    "toolbar.settings_ime" -> R.drawable.ic_baseline_language_24
    "toolbar.edit_layout" -> R.drawable.ic_baseline_keyboard_24
    "toolbar.edit_fontset" -> R.drawable.ic_baseline_text_format_24
    "system.toolbar_toggle" -> R.drawable.ic_baseline_more_horiz_24
    "system.hide_keyboard" -> R.drawable.ic_baseline_arrow_drop_down_24
    "system.voice_input" -> R.drawable.ic_baseline_keyboard_voice_24
    "system.back" -> R.drawable.ic_baseline_arrow_back_24
    "system.editor_info" -> R.drawable.ic_baseline_info_24
    "system.settings" -> R.drawable.ic_baseline_settings_24
    "system.clipboard_delete" -> R.drawable.ic_baseline_delete_sweep_24
    "system.clipboard_search" -> R.drawable.ic_clipboard_history_search_24
    else -> 0
}

internal fun defaultIconSlotGlyph(slot: String): String? = when (slot) {
    in IconTheme.LETTER_SLOTS -> slot.last().uppercaseChar().toString()
    "keys.semicolon" -> ";"
    "keys.slash" -> "/"
    "keys.left_bracket" -> "["
    "keys.right_bracket" -> "]"
    "keys.numpad.at" -> "@"
    "keys.numpad.percent" -> "%"
    "keys.numpad.layout" -> "ABC"
    else -> NumericKeyIconSlots.labelForSlot(slot)
}
