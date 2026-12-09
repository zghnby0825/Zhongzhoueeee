/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.wm

import android.view.ContextThemeWrapper
import android.view.View
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcaster
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.wrapToUniqueComponent
import org.mechdancer.dependency.plusAssign
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class InputWindowManagerTest {
    @Test fun attachingTheCurrentWindowDoesNotDetachOrReattachIt() {
        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(application, 0)
        val broadcaster = InputBroadcaster()
        val manager = InputWindowManager()
        val scope = DynamicScope().apply {
            this += context.wrapToUniqueComponent()
            this += broadcaster
            this += manager
        }
        broadcaster.onScopeSetupFinished(scope)
        val window = EssentialTestWindow()
        try {
            manager.addEssentialWindow(window, createView = true)
            manager.attachWindow(window)
            manager.attachWindow(window)

            assertEquals(1, window.creates)
            assertEquals(1, window.beforeAttaches)
            assertEquals(1, window.attaches)
            assertEquals(0, window.detaches)
            assertSame(window, manager.currentWindowOrNull())
        } finally {
            scope.clear()
        }
    }

    private class EssentialTestWindow :
        InputWindow.SimpleInputWindow<EssentialTestWindow>(EssentialTestWindow::class),
        EssentialWindow {
        object Key : EssentialWindow.Key

        override val key = Key
        var creates = 0
        var beforeAttaches = 0
        var attaches = 0
        var detaches = 0

        override fun onCreateView(): View {
            creates++
            return View(RuntimeEnvironment.getApplication())
        }

        override fun beforeAttached() { beforeAttaches++ }
        override fun onAttached() { attaches++ }
        override fun onDetached() { detaches++ }
    }
}
