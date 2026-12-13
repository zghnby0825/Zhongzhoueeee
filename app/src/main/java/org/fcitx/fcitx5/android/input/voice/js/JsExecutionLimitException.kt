/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

/** Forced interruption invalidates the engine's shared Promise queue, not just one callback. */
internal class JsExecutionLimitException(cause: Throwable? = null) : IllegalStateException(
    "JavaScript execution was interrupted; close and reopen the App",
    cause,
)
