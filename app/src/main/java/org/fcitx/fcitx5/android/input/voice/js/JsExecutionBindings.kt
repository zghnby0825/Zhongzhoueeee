/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function

/** Keep host work outside the JS clock, including blocking I/O implementations. */
internal fun <R> QuickJs.hostAsyncFunction(name: String, block: suspend (Array<Any?>) -> R) {
    asyncFunction(name) { args -> JsVoiceRuntime.hostAsyncCall(this) { block(args) } }
}

/** Repeated synchronous native calls preserve the continuation's remaining JS budget. */
internal fun <R> QuickJs.hostFunction(name: String, block: (Array<Any?>) -> R) {
    function(name) { args -> JsVoiceRuntime.hostCall(this) { block(args) } }
}
