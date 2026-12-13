/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.action.ButtonAction
import org.fcitx.fcitx5.android.input.action.JsAppButtonAction
import org.fcitx.fcitx5.android.ui.main.settings.icon.getDefaultIconResForSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsAppButtonBindingTest {
    @Test fun exactPluginAndAppIdentityRoundTripsThroughTheButtonId() {
        val id = JsAppButtonBinding.encode("js:youdao-free-translate", "youdao_translate")!!
        assertEquals("js_app:js:youdao-free-translate/youdao_translate", id)
        assertEquals(
            JsAppButtonBinding.Target("js:youdao-free-translate", "youdao_translate"),
            JsAppButtonBinding.decode(id),
        )
        val action = ButtonAction.fromId(id)
        assertTrue(action is JsAppButtonAction)
        action as JsAppButtonAction
        assertEquals("js:youdao-free-translate", action.pluginId)
        assertEquals("youdao_translate", action.appId)
        assertEquals(R.drawable.ic_youdao_24, action.defaultIcon)
        assertEquals("toolbar.js_app.youdao_translate", action.iconSlot)
    }

    @Test fun bilibiliUsesItsDedicatedStableIdentitySlot() {
        val id = JsAppButtonBinding.encode("js:bilibili-translate", "bilibili_translate")!!
        val action = ButtonAction.fromId(id) as JsAppButtonAction
        assertEquals(R.drawable.ic_bilibili_24, action.defaultIcon)
        assertEquals("toolbar.js_app.bilibili_translate", action.iconSlot)
    }

    @Test fun bundledToolsUseDedicatedIconsOnlyForTheirExactPluginAndAppPair() {
        for ((pluginId, appId, icon) in listOf(
            Triple("js:zdic-foxy", "zdic_lookup", R.drawable.ic_zdic_24),
            Triple("js:baidu-baike-foxy", "baidu_baike", R.drawable.ic_baidu_baike_24),
            Triple("js:today-foxy", "today", R.drawable.ic_today_24),
        )) {
            val target = JsAppButtonBinding.Target(pluginId, appId)
            val id = requireNotNull(JsAppButtonBinding.encode(pluginId, appId))
            val action = ButtonAction.fromId(id) as JsAppButtonAction
            val slot = "toolbar.js_app.$appId"
            assertEquals(target, JsAppButtonBinding.decode(id))
            assertEquals(icon, target.icon)
            assertEquals(icon, action.defaultIcon)
            assertEquals(slot, action.iconSlot)
            assertEquals(icon, getDefaultIconResForSlot(slot))
        }
        for ((pluginId, appId) in listOf(
            "js:other-plugin" to "zdic_lookup",
            "js:other-plugin" to "baidu_baike",
            "js:zdic-foxy" to "baidu_baike",
            "js:baidu-baike-foxy" to "zdic_lookup",
            "js:other-plugin" to "today",
            "js:today-foxy" to "zdic_lookup",
        )) {
            val action = JsAppButtonAction(pluginId, appId)
            assertEquals(R.drawable.ic_baseline_code_24, action.defaultIcon)
            assertEquals("toolbar.js_tools", action.iconSlot)
        }
    }

    @Test fun malformedOrUnnamespacedIdsCannotBecomeJsAppActions() {
        listOf(
            "js_app:youdao/app",
            "js_app:js:youdao",
            "js_app:js:youdao/app/extra",
            "js_app:js:bad id/app",
            "js_app:js:youdao/bad id",
            "js_tools",
        ).forEach { assertNull(JsAppButtonBinding.decode(it)) }
        assertNull(JsAppButtonBinding.encode("youdao", "app"))
    }
}
