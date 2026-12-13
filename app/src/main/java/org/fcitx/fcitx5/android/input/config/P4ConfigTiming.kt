/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.config

import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.utils.P4ViewTiming

/** Synchronous diagnostic timing only; the original call and exception stay on this thread. */
@PublishedApi
internal inline fun <T> timeP4ConfigWork(
    name: String,
    subject: String? = null,
    viewId: Long? = null,
    block: () -> T,
): T {
    if (!BuildConfig.INPUT_DIAGNOSTICS) return block()
    val timing = P4ViewTiming.start(name, subject, viewId)
    var outcome = "returned"
    try {
        return block()
    } catch (failure: Throwable) {
        outcome = "threw"
        throw failure
    } finally {
        P4ViewTiming.end(timing, outcome)
    }
}
