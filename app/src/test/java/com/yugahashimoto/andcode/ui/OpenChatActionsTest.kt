package com.yugahashimoto.andcode.ui

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenChatActionsTest {
    @Test
    fun `archive leaves the chat once the runtime archived it, and keeps its owner for Undo`() =
        runTest {
            val fake = Fake(openChat = "a", owners = mapOf("a" to "claude"))

            val undo = fake.actions.archive("a")

            assertEquals(mapOf("a" to "claude"), undo)
            assertEquals(listOf(mapOf("a" to "claude")), fake.archiveCalls)
            assertEquals(listOf("leave"), fake.events)
        }

    @Test
    fun `a failed archive keeps the chat open`() =
        runTest {
            val fake = Fake(openChat = "a", archiveWorks = false)

            assertNull(fake.actions.archive("a"))
            assertTrue(fake.events.isEmpty())
            assertEquals("a", fake.openChat)
        }

    @Test
    fun `archive does not pull the user out of a chat they moved to meanwhile`() =
        runTest {
            val fake = Fake(openChat = "a")
            fake.onArchive = { fake.openChat = "b" }

            fake.actions.archive("a")

            assertTrue(fake.events.isEmpty())
            assertEquals("b", fake.openChat)
        }

    @Test
    fun `delete leaves the chat before scheduling it, and gives back what Undo takes`() {
        val fake = Fake(openChat = "a")

        val scheduled = fake.actions.delete("a")

        assertEquals(setOf("a"), scheduled)
        assertEquals(listOf("leave", "schedule [a]"), fake.events)
    }

    @Test
    fun `a delete already waiting gives Undo nothing new`() {
        val fake = Fake(openChat = "a", alreadyPending = setOf("a"))

        assertTrue(fake.actions.delete("a").isEmpty())
    }

    private class Fake(
        var openChat: String?,
        val owners: Map<String, String> = emptyMap(),
        val archiveWorks: Boolean = true,
        val alreadyPending: Set<String> = emptySet(),
    ) {
        val events = mutableListOf<String>()
        val archiveCalls = mutableListOf<Map<String, String?>>()
        var onArchive: () -> Unit = {}

        val actions =
            OpenChatActions(
                ownerOf = owners::get,
                openChatId = { openChat },
                leaveChat = {
                    events += "leave"
                    openChat = null
                },
                archiveChats = { chats ->
                    archiveCalls += chats
                    onArchive()
                    if (archiveWorks) chats.keys else emptySet()
                },
                scheduleDelete = { ids ->
                    events += "schedule $ids"
                    ids - alreadyPending
                },
            )
    }
}
