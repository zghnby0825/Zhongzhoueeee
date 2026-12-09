/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.core.StrokeActionTarget
import org.fcitx.fcitx5.android.core.StrokeFilterState

/** Optional InputView bridge for the existing external AbovePreedit container. */
interface StrokeAuxBarHost {
    fun updateStrokeAuxBar(state: StrokeFilterState, listener: (StrokeActionTarget) -> Unit)
}
