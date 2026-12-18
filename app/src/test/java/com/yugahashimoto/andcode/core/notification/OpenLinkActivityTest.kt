package com.yugahashimoto.andcode.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenLinkActivityTest {
    private val link = "https://github.com/octocat/and-code/pull/296"

    @Test
    fun `an Open link button opens the notice's own http or https link`() {
        assertEquals(link, OpenLinkActivity.linkToOpen(link))
        assertEquals(link, OpenLinkActivity.linkToOpen("  $link\n"))
        assertEquals("http://github.com/octocat/and-code", OpenLinkActivity.linkToOpen("http://github.com/octocat/and-code"))
    }

    @Test
    fun `no other URL is handed to another app, whatever a notice was made to carry`() {
        val refused =
            listOf(
                "file:///data/data/com.yugahashimoto.andcode/files/a",
                "content://sms/inbox",
                "intent://host/#Intent;end",
                "javascript:alert(1)",
                "data:text/html,hello",
                "market://details?id=x",
                "github.com/octocat/and-code/pull/296",
                "https:github.com",
                "  ",
                "",
                null,
            )
        refused.forEach { assertNull(it, OpenLinkActivity.linkToOpen(it)) }
    }
}
