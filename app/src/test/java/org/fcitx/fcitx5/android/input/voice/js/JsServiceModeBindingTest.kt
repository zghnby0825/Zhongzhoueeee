/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import org.fcitx.fcitx5.android.input.action.ButtonAction
import org.fcitx.fcitx5.android.input.action.JsServiceModeButtonAction
import org.fcitx.fcitx5.android.input.action.TextProcessingAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsServiceModeBindingTest {
    @Test fun fullProviderServiceAndModeIdentitySurvivesTheCommandAndAction() {
        val target = JsServiceModeBinding.Target("js:translator", "text/translate:v1", "english")
        val command = requireNotNull(JsServiceModeBinding.encode(target.pluginId, target.serviceId, target.modeId))
        assertEquals("service.js%3Atranslator/text%2Ftranslate%3Av1/english", command)
        assertEquals(target, JsServiceModeBinding.decode(command))
        val action = ButtonAction.fromId(command) as JsServiceModeButtonAction
        assertEquals(target, action.target)
        assertEquals(command, action.id)
        assertTrue(action.hasLongPress)
    }

    @Test fun noncanonicalOrMalformedCommandsCannotSelectAnotherMode() {
        listOf(
            "service.translator/text.translate/english",
            "service.js:translator/text.translate/english",
            "service.js%3atranslator/text.translate/english",
            "service.js%3Atranslator/text.translate/english/extra",
            "service.js%3Atranslator//english",
            "service.js%3Atranslator/text.translate/English",
            "service.js%3Atranslator/text.translate/%65nglish",
            "service.js%3Atranslator/text.translate/%",
            "service.js%3Atranslator/text.translate/",
            "text_processing",
        ).forEach { assertNull(it, JsServiceModeBinding.decode(it)) }
        assertNull(JsServiceModeBinding.encode("translator", "text.translate", "english"))
        assertNull(JsServiceModeBinding.encode("js:bad id", "text.translate", "english"))
        assertNull(JsServiceModeBinding.encode("js:translator", " ", "english"))
        assertNull(JsServiceModeBinding.encode("js:translator", "text.translate", "English"))
    }

    @Test fun catalogChoicesKeepEqualLabelsBoundToTheirOwnProvidersAndServices() {
        val mode = JsServiceInputMode("english", "English")
        val first = descriptor("js:first", "text.translate", listOf(mode))
        val second = descriptor("js:second", "text.translate", listOf(mode))
        val otherService = descriptor("js:first", "text.rewrite", listOf(mode))
        val choices = JsServiceModeBinding.choices(listOf(second, first, otherService, first))
        assertEquals(setOf(
            JsServiceModeBinding.Target("js:first", "text.translate", "english"),
            JsServiceModeBinding.Target("js:second", "text.translate", "english"),
            JsServiceModeBinding.Target("js:first", "text.rewrite", "english"),
        ), choices.map { it.target }.toSet())
        assertEquals(3, choices.size)
        assertTrue(choices.all { it.label == "English · Provider" })
        assertTrue(choices.all { it.detail.contains(it.target.serviceId) })
        assertEquals(choices.map { it.target }.toSet(),
            JsServiceModeBinding.choices(listOf(first, otherService, second)).map { it.target }.toSet())
        assertTrue(choices.all { it.modeLabel == "English" })
        assertTrue(choices.all { it.pluginLabel == "Provider" })
        assertTrue(choices.all { it.serviceLabel == "Translation" })
    }

    @Test fun providerServiceAndModeDeclarationOrderSurvivesEqualOrAlphabeticallyReversedLabels() {
        val declaredModes = listOf(JsServiceInputMode("zulu", "Zulu"),
            JsServiceInputMode("alpha", "Alpha"), JsServiceInputMode("middle", "Middle"))
        val first = descriptor("js:z-provider", "text.z-service", declaredModes)
            .copy(pluginLabel = "Zulu provider", label = "Zulu service")
        val second = descriptor("js:z-provider", "text.a-service", declaredModes.take(2))
            .copy(pluginLabel = "Zulu provider", label = "Alpha service")
        val third = descriptor("js:a-provider", "text.a-service", declaredModes.take(1))
            .copy(pluginLabel = "Alpha provider", label = "Alpha service")
        val choices = JsServiceModeBinding.choices(listOf(first, second, third, first))
        assertEquals(listOf(
            JsServiceModeBinding.Target("js:z-provider", "text.z-service", "zulu"),
            JsServiceModeBinding.Target("js:z-provider", "text.z-service", "alpha"),
            JsServiceModeBinding.Target("js:z-provider", "text.z-service", "middle"),
            JsServiceModeBinding.Target("js:z-provider", "text.a-service", "zulu"),
            JsServiceModeBinding.Target("js:z-provider", "text.a-service", "alpha"),
            JsServiceModeBinding.Target("js:a-provider", "text.a-service", "zulu"),
        ), choices.map { it.target })
        assertEquals(listOf("Zulu", "Alpha", "Middle", "Zulu", "Alpha", "Zulu"), choices.map { it.modeLabel })
        assertEquals("Zulu provider", choices.first().pluginLabel)
        assertEquals("Zulu service", choices.first().serviceLabel)
        choices.forEach { choice ->
            val target = choice.target
            val command = requireNotNull(JsServiceModeBinding.encode(target.pluginId, target.serviceId, target.modeId))
            assertEquals(target, JsServiceModeBinding.decode(command))
            assertEquals(target, (ButtonAction.fromId(command) as JsServiceModeButtonAction).target)
        }
    }

    @Test fun emptyProviderOrServiceLabelsFallbackWithoutChangingTheTarget() {
        val choice = JsServiceModeBinding.choices(listOf(
            descriptor("js:plain-provider", "text.assist", listOf(JsServiceInputMode("polish", "润色")))
                .copy(pluginLabel = "", label = ""),
        )).single()
        assertEquals("润色", choice.modeLabel)
        assertEquals("js:plain-provider", choice.pluginLabel)
        assertEquals("text.assist", choice.serviceLabel)
        assertEquals(JsServiceModeBinding.Target("js:plain-provider", "text.assist", "polish"), choice.target)
        assertEquals("润色 · js:plain-provider", choice.label)
        assertTrue(choice.detail.contains("js:plain-provider/text.assist/polish"))
    }

    @Test fun pickerDoesNotSynthesizeAbsentOrExplicitlyDisabledInputModes() {
        assertTrue(JsServiceModeBinding.choices(listOf(
            descriptor("js:absent", "text.translate", null),
            descriptor("js:disabled", "text.translate", emptyList()),
        )).isEmpty())
    }

    @Test fun genericEntryIsAvailableInBothSectionsAndTheActionResolver() {
        assertEquals(TextProcessingAction, ButtonAction.fromId("text_processing"))
        assertTrue(TextProcessingAction in ButtonAction.kawaiiBarActions)
        assertTrue(TextProcessingAction in ButtonAction.statusAreaActions)
        assertEquals(1, ButtonAction.allConfigurableActions.count { it.id == "text_processing" })
    }

    private fun descriptor(pluginId: String, serviceId: String, modes: List<JsServiceInputMode>?) =
        JsServiceDescriptor(pluginId, "Provider", serviceId, 1, "Translation", "", inputModes = modes)
}
