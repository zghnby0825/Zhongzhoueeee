package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.core.FcitxKeyMapping

internal object NumericKeyIconSlots {
    private enum class Operator(val label: String, val sym: Int) {
        Add("+", FcitxKeyMapping.FcitxKey_KP_Add),
        Subtract("-", FcitxKeyMapping.FcitxKey_KP_Subtract),
        Multiply("*", FcitxKeyMapping.FcitxKey_KP_Multiply),
        Divide("/", FcitxKeyMapping.FcitxKey_KP_Divide),
        Equal("=", FcitxKeyMapping.FcitxKey_KP_Equal),
        Decimal(".", FcitxKeyMapping.FcitxKey_KP_Decimal);

        val keyName = "KP_$name"
        val slot = "keys.numpad.${name.lowercase()}"
    }

    fun labelForSlot(slot: String): String? {
        if (!slot.startsWith("keys.numpad.")) return null
        val digit = slot.removePrefix("keys.numpad.").singleOrNull()
        if (digit != null && digit in '0'..'9') return digit.toString()
        return Operator.entries.firstOrNull { it.slot == slot }?.label
    }

    fun forTap(label: String, code: String): String? {
        val digit = label.singleOrNull()?.takeIf { it in '0'..'9' }
        if (digit != null && (code == label || code == "KP_$digit")) {
            return "keys.numpad.$digit"
        }
        return Operator.entries.firstOrNull { it.label == label && it.keyName == code }?.slot
    }

    fun forSym(label: String, sym: Int): String? {
        val digit = label.singleOrNull()?.takeIf { it in '0'..'9' }
        if (digit != null && (sym == digit.code || sym == FcitxKeyMapping.FcitxKey_KP_0 + (digit - '0'))) {
            return "keys.numpad.$digit"
        }
        return Operator.entries.firstOrNull { it.label == label && it.sym == sym }?.slot
    }
}
