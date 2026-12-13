/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.widget.CompoundButton
import java.io.File
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.CustomThemeSerializer
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundKeyVariantTest {
    @Test fun keyColorSwitchReflectsPersistedPaletteOnReopen() {
        val context = RuntimeEnvironment.getApplication()
        SplitKeyboardStateManager.init(context)
        val picture = File(context.cacheDir, "key-variant.png")
        picture.outputStream().use { assertTrue(Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG,100,it)) }
        val original = ThemePreset.TransparentLight.deriveCustomBackground("编辑器测试·浅色", picture.path, picture.path).copy(pairedFrom = "source")
        fun open(theme: Theme.Custom) = Robolectric.buildActivity(CustomThemeActivity::class.java,
            Intent(context, CustomThemeActivity::class.java).putExtra(CustomThemeActivity.ORIGIN_THEME,theme)).setup()
        fun switch(activity: CustomThemeActivity) = ReflectionHelpers.callInstanceMethod<CompoundButton>(activity,"getVariantSwitch")
        val first = open(original)
        val draft = try {
            val activity = first.get()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!ReflectionHelpers.getField<Boolean>(activity,"backgroundReady") && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5)
            }
            assertTrue(ReflectionHelpers.getField<Boolean>(activity,"backgroundReady"))
            val toggle = switch(activity)
            assertTrue(toggle.isChecked)
            toggle.isChecked = false
            val result = ReflectionHelpers.getField<Theme.Custom>(activity,"theme")
            assertEquals(original.isDark, result.isDark)
            assertEquals(original.pairedFrom, result.pairedFrom)
            assertEquals(false, result.backgroundImage?.darkKeys)
            assertEquals(original.backgroundImage?.blurRadius, result.backgroundImage?.blurRadius)
            assertEquals(ThemePreset.TransparentDark.keyTextColor, result.keyTextColor)
            result
        } finally { first.pause().stop().destroy() }
        val persisted = ThemeFilesManager.decodeDefinition(Json.encodeToString(CustomThemeSerializer,draft)).first
        val second = open(persisted)
        try {
            val toggle = switch(second.get())
            assertFalse(toggle.isChecked)
        } finally { second.pause().stop().destroy() }
    }
}
