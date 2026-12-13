package com.yugahashimoto.andcode.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageServersSwitchTest {
    @Test
    fun `the switch turns on only once a server is there to run`() {
        assertEquals(LanguageServersSwitch.TurnOn, languageServersSwitch(checked = true, installed = true))
        assertEquals(LanguageServersSwitch.InstallFirst, languageServersSwitch(checked = true, installed = false))
    }

    @Test
    fun `turning it off never asks for anything`() {
        assertEquals(LanguageServersSwitch.TurnOff, languageServersSwitch(checked = false, installed = false))
        assertEquals(LanguageServersSwitch.TurnOff, languageServersSwitch(checked = false, installed = true))
    }
}
