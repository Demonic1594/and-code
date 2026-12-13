package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeChatTest {
    @Test
    fun `a request's chat is read only when it is a plausible id`() {
        assertEquals("ses_1", BridgeChat.of(JSONObject("""{"op":"list","chat":" ses_1 "}""")))
        assertNull(BridgeChat.of(JSONObject("""{"op":"list"}""")))
        assertNull(BridgeChat.of(JSONObject("""{"chat":null}""")))
        assertNull(BridgeChat.of(JSONObject("""{"chat":42}""")))
        assertNull(BridgeChat.of(JSONObject("""{"chat":"   "}""")))
        assertNull(BridgeChat.of(JSONObject().put("chat", "a\nb")))
        assertNull(BridgeChat.of(JSONObject().put("chat", "a".repeat(BridgeChat.MAX_LENGTH + 1))))
    }

    @Test
    fun `a claimed chat counts only when it is running, and nothing is guessed`() {
        val running = setOf("ses_1", "ses_2")
        assertEquals("ses_2", BridgeChat.among(JSONObject("""{"chat":"ses_2"}"""), running))
        assertNull(BridgeChat.among(JSONObject("""{"chat":"ses_9"}"""), running))
        assertNull(BridgeChat.among(JSONObject("""{"op":"list"}"""), setOf("ses_1")))
    }
}
