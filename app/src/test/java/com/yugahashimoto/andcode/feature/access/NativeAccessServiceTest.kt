package com.yugahashimoto.andcode.feature.access

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.feature.agentchat.AgentChatActivity
import com.yugahashimoto.andcode.feature.agentchat.AgentChatCatalog
import com.yugahashimoto.andcode.feature.agentchat.AppApprovals
import com.yugahashimoto.andcode.feature.agentchat.AppApprovalsGroup
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeAccessServiceTest {
    private class MemoryRules : NativeAccessRules {
        override val rules = MutableStateFlow<List<AccessRule>>(emptyList())

        override fun save(rule: AccessRule) {
            rules.value = rules.value.filterNot { it.tool == rule.tool && it.pattern == rule.pattern } + rule
        }

        override fun remove(rule: AccessRule) {
            rules.value = rules.value - rule
        }
    }

    private class FakeActivity : AgentChatActivity {
        val raised = mutableListOf<Triple<PermissionRequest, String?, String>>()
        val resolved = mutableListOf<String>()

        override suspend fun raisePermission(
            request: PermissionRequest,
            title: String?,
            runtimeId: String,
        ) {
            raised += Triple(request, title, runtimeId)
        }

        override fun resolvePermission(permissionId: String) {
            resolved += permissionId
        }

        override fun isRunning(sessionId: String) = false

        override fun markRunning(
            sessionId: String,
            runtimeId: String?,
        ) = Unit

        override fun markFinished(
            sessionId: String,
            unread: Boolean,
        ) = Unit
    }

    private class FakeCatalog : AgentChatCatalog {
        override fun sessions() =
            listOf(RuntimeSessionRef("claude-code-local", null, OpenCodeSession(id = "chat-1", title = "Build the app")))

        override fun refresh() = Unit
    }

    private object Text : NativeAccessCardText {
        override fun tag(tool: NativeTool) = tool.id

        override fun details(
            path: String,
            alwaysPattern: String,
        ) = listOf(path, alwaysPattern)
    }

    private val rules = MemoryRules()
    private val activity = FakeActivity()

    private fun TestScope.service() = NativeAccessService(rules, activity, FakeCatalog(), Text, backgroundScope, clock = { 1_000L })

    private val apk = "/sdcard/Download/app.apk"

    @Test
    fun `a path outside the workspace is asked about once, in the chat that asked`() =
        runTest {
            val access = service()
            assertTrue(access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1") is AccessCheck.Pending)
            assertTrue(access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1") is AccessCheck.Pending)
            runCurrent()
            val (card, title, runtimeId) = activity.raised.single()
            assertEquals("chat-1", card.sessionId)
            assertEquals("Build the app", title)
            assertEquals("claude-code-local", runtimeId)
            assertEquals(listOf(apk, "/sdcard/Download/**"), card.patterns)
            assertTrue(card.canAlwaysAllow && card.canDenyAlways)
            assertTrue(AppApprovals.isAppRaised(card.id) && access.owns(card.id))
        }

    @Test
    fun `without a known chat nothing is asked and the call is refused`() =
        runTest {
            val access = service()
            assertTrue(access.check(NativeTool.WATCH_FILE, apk, null) is AccessCheck.Denied)
            assertTrue(access.check(NativeTool.WATCH_FILE, apk, "chat-unknown") is AccessCheck.Denied)
            runCurrent()
            assertTrue(activity.raised.isEmpty())
        }

    @Test
    fun `allow once lets the next call through and then asks again`() =
        runTest {
            val access = service()
            access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1")
            runCurrent()
            val id = activity.raised.single().first.id
            assertTrue(access.respond(id, PermissionResponse.ONCE))
            assertEquals(listOf(id), activity.resolved)
            assertEquals(AccessCheck.Allowed, access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1"))
            assertTrue(access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1") is AccessCheck.Pending)
            assertFalse("answered once only", access.respond(id, PermissionResponse.ONCE))
        }

    @Test
    fun `always allow and deny always save rules for the folder`() =
        runTest {
            val access = service()
            access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1")
            access.check(NativeTool.WATCH_FILE, "/sdcard/DCIM/a.jpg", "chat-1")
            runCurrent()
            val (apkCard, photoCard) = activity.raised.map { it.first }
            access.respond(apkCard.id, PermissionResponse.ALWAYS)
            access.respond(photoCard.id, PermissionResponse.REJECT, remember = true)
            assertEquals(
                listOf(
                    AccessRule(NativeTool.ANDROID_INSTALL_APK.id, "/sdcard/Download/**", AccessEffect.ALLOW),
                    AccessRule(NativeTool.WATCH_FILE.id, "/sdcard/DCIM/**", AccessEffect.DENY),
                ),
                rules.rules.value,
            )
            assertEquals(AccessCheck.Allowed, access.check(NativeTool.ANDROID_INSTALL_APK, "/sdcard/Download/other.apk", "chat-1"))
            assertTrue(access.check(NativeTool.WATCH_FILE, "/sdcard/DCIM/b.jpg", "chat-1") is AccessCheck.Denied)
        }

    @Test
    fun `deny refuses the same path for a while without asking again`() =
        runTest {
            val access = service()
            access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1")
            runCurrent()
            access.respond(activity.raised.single().first.id, PermissionResponse.REJECT)
            assertTrue(access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1") is AccessCheck.Denied)
            runCurrent()
            assertEquals(1, activity.raised.size)
            assertTrue(rules.rules.value.isEmpty())
        }

    @Test
    fun `a check that may not ask shows nothing`() =
        runTest {
            val access = service()
            assertTrue(access.check(NativeTool.WATCH_FILE, apk, "chat-1", ask = false) is AccessCheck.Pending)
            runCurrent()
            assertTrue(activity.raised.isEmpty())
        }

    @Test
    fun `the group answers each approval through the service that owns it`() =
        runTest {
            val access = service()
            access.check(NativeTool.ANDROID_INSTALL_APK, apk, "chat-1")
            runCurrent()
            val other =
                object : AppApprovals {
                    override fun owns(permissionId: String) = permissionId.startsWith(AppApprovals.ID_PREFIX)

                    override suspend fun respond(
                        permissionId: String,
                        response: PermissionResponse,
                        remember: Boolean,
                    ) = error("not this one")
                }
            val group = AppApprovalsGroup(listOf(other, access))
            val id = activity.raised.single().first.id
            assertTrue(group.owns(id))
            assertTrue(group.respond(id, PermissionResponse.REJECT, remember = true))
            assertFalse(group.owns("opencode-permission"))
            assertEquals(AccessEffect.DENY, rules.rules.value.single().effect)
        }

    private val builds = listOf("a.txt", "b.txt").map { AccessTarget("/root/builds/$it") }

    @Test
    fun `the paths of one call are asked about with one card for their folder`() =
        runTest {
            val access = service()
            assertTrue(access.checkAll(NativeTool.READ_FILES, builds, "chat-1") is AccessCheck.Pending)
            assertTrue(access.checkAll(NativeTool.READ_FILES, builds.reversed(), "chat-1") is AccessCheck.Pending)
            runCurrent()
            val card = activity.raised.single().first
            assertEquals(listOf("/root/builds", "/root/builds/**"), card.patterns)
            access.respond(card.id, PermissionResponse.ONCE)
            assertEquals(AccessCheck.Allowed, access.checkAll(NativeTool.READ_FILES, builds, "chat-1"))
            assertTrue("once only", access.checkAll(NativeTool.READ_FILES, builds, "chat-1") is AccessCheck.Pending)
        }

    @Test
    fun `always on a folder's card covers what is in it and no more`() =
        runTest {
            val access = service()
            val folder = listOf(AccessTarget("/root/builds", folder = true))
            access.checkAll(NativeTool.READ_FILES, folder, "chat-1")
            runCurrent()
            access.respond(activity.raised.single().first.id, PermissionResponse.ALWAYS)
            assertEquals(listOf(AccessRule(NativeTool.READ_FILES.id, "/root/builds/**", AccessEffect.ALLOW)), rules.rules.value)
            assertEquals(AccessCheck.Allowed, access.checkAll(NativeTool.READ_FILES, folder + builds, "chat-1"))
            assertTrue(access.checkAll(NativeTool.READ_FILES, listOf(AccessTarget("/root/notes.txt")), "chat-1") is AccessCheck.Pending)
        }

    @Test
    fun `one refused path refuses the call and nothing is asked`() =
        runTest {
            val access = service()
            rules.save(AccessRule(NativeAccessPolicy.ANY_TOOL, "/root/builds/b.txt", AccessEffect.DENY))
            assertTrue(access.checkAll(NativeTool.READ_FILES, builds, "chat-1") is AccessCheck.Denied)
            // They share only a folder that also holds AndCode's own.
            val apart = listOf(AccessTarget("/root/a/x"), AccessTarget("/root/b/x"))
            assertTrue(access.checkAll(NativeTool.READ_FILES, apart, "chat-1") is AccessCheck.Denied)
            runCurrent()
            assertTrue(activity.raised.isEmpty())
        }

    @Test
    fun `without a known chat a read is sent to the agent's own tool`() =
        runTest {
            val refused = service().checkAll(NativeTool.READ_FILES, builds, null)
            assertTrue((refused as AccessCheck.Denied).message.contains("your own read tool"))
        }
}
