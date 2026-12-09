package org.fcitx.fcitx5.android.input

import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject

object MacroPerfShellInjector {
    @JvmStatic fun main(arguments: Array<String>) {
        val inputClass = Class.forName("android.hardware.input.InputManagerGlobal")
        val manager = inputClass.getMethod("getInstance").invoke(null)
        val inject = inputClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType!!)
        val plan = JSONArray(String(Base64.decode(arguments.single(), Base64.NO_WRAP)))
        val result = JSONArray()
        fun waitUntil(deadline: Long) {
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtimeNanos()
                if (remaining <= 0) return
                SystemClock.sleep(maxOf(1L, remaining / 1_000_000L))
            }
        }
        repeat(plan.length()) { index ->
            val item = plan.getJSONObject(index)
            waitUntil(item.getLong("planned"))
            val record = JSONObject()
            var down = 0L
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                if (action == MotionEvent.ACTION_UP) waitUntil(down + 22_000_000L)
                val event = MotionEvent.obtain(item.getLong("id"), SystemClock.uptimeMillis(), action,
                    item.getDouble("x").toFloat(), item.getDouble("y").toFloat(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                val began = SystemClock.elapsedRealtimeNanos()
                if (action == MotionEvent.ACTION_DOWN) down = began
                record.put(if (action == MotionEvent.ACTION_DOWN) "down" else "up", began)
                try { check(inject.invoke(manager, event, 0) as Boolean) } finally { event.recycle() }
            }
            result.put(record)
        }
        println(result.toString())
    }
}
