/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.data.theme.IconTheme
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.keyboard.IconTextKeyView
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.ui.main.settings.icon.IconThemeEditorActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Native Android decoder, real key views and an attached editor window. No user data fixture. */
class InlinePngIconDeviceTest {
    @Test fun nativePngRendersOnKeysAndInEditor() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val bitmap = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        val raw = "data:image/png;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        val fixture = IconTheme("PNG device ${UUID.randomUUID()}", icons = mapOf(
            "keys.backspace" to raw, "keys.return.default" to raw.replace(";base64", ";tint=1;base64")))
        val previous = IconThemeManager.activeTheme
        var activity: IconThemeEditorActivity? = null
        try {
            instrumentation.runOnMainSync {
                IconThemeManager.saveTheme(fixture)
                IconThemeManager.activeTheme = fixture
                for (theme in listOf(ThemePreset.PixelLight, ThemePreset.PixelDark)) {
                    for ((slot, tinted) in listOf("keys.backspace" to false, "keys.return.default" to true)) {
                        val key = IconTextKeyView(context, theme,
                            KeyDef.Appearance.Text(displayText = "A", textSize = 16f), 1f, slot)
                        key.measure(View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY))
                        key.layout(0, 0, 160, 120)
                        assertEquals(View.GONE, key.mainText.visibility)
                        assertEquals(View.VISIBLE, key.img.visibility)
                        if (tinted) assertEquals(theme.keyTextColor, key.img.imageTintList!!.defaultColor)
                        else assertNull(key.img.imageTintList)
                        val rendered = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                        key.img.drawable.setBounds(0, 0, 32, 32)
                        key.img.drawable.draw(Canvas(rendered))
                        assertEquals(if (tinted) theme.keyTextColor else Color.RED, rendered.getPixel(16, 16))
                    }
                }
            }
            activity = instrumentation.startActivitySync(Intent(context, IconThemeEditorActivity::class.java)
                .putExtra("icon_theme_name", fixture.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as IconThemeEditorActivity
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val views = descendants(activity!!.window.decorView)
                assertTrue(views.filterIsInstance<TextView>().none { it.text.contains("data:image/png") })
                val name = views.filterIsInstance<TextView>().first { it.text.toString() == "Backspace" }
                val row = name.parent.parent as ViewGroup
                assertTrue(descendants(row).filterIsInstance<ImageView>().count { it.drawable != null } >= 2)
                assertTrue(row.isShown)
            }
            val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(context.getExternalFilesDir(null), "inline-png-editor.png").outputStream().use {
                assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            instrumentation.runOnMainSync {
                activity?.finish()
                IconThemeManager.activeTheme = previous
                IconThemeManager.deleteTheme(fixture.name)
            }
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
