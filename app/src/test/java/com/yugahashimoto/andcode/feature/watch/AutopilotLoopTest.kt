package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutopilotLoopTest {
    private val clock = FakeClock()
    private val watches = MemoryWatchStore()
    private val runs = MemoryAutopilotStore()
    private val sent = mutableListOf<Pair<WatchSession, String>>()
    private val notified = mutableListOf<AutopilotRun>()
    private var wakeResult = WakeResult.SENT
    private var ids = 0
    private val chat = WatchSession("ses_1", LocalAgent.CLAUDE_CODE.targetId)
    private val failedSha = "f".repeat(40)

    private val loop =
        AutopilotLoop(
            runs = runs,
            watches = watches,
            waker = { session, prompt -> wakeResult.also { if (it == WakeResult.SENT) sent += session to prompt } },
            notifier = { notified += it },
            clock = clock::read,
            newId = { "id${ids++}" },
        )

    private fun start(maxFixes: Int = 3) = loop.start("octo/app", 7, chat, maxFixes = maxFixes)

    private fun run(id: String) = requireNotNull(runs.get(id))

    private fun checksWatch(id: String) = requireNotNull(watches.get(requireNotNull(run(id).watchId)))

    private fun fire(
        id: String,
        outcome: String,
        summary: String = "1 of 3 checks failed on PR #7 (fffffff): lint",
    ) {
        val watchId = run(id).watchId
        watches.update { list ->
            list.map {
                if (it.id == watchId) {
                    it.copy(
                        status = WatchStatus.FIRED,
                        event = WatchEvent(summary, outcome, "https://github.com/octo/app/pull/7/checks", clock.now),
                        memo = it.memo + ("head:runs" to failedSha),
                    )
                } else {
                    it
                }
            }
        }
    }

    private fun advance() = runBlocking { loop.advance() }

    @Test
    fun `start waits on a quiet checks watch of its own`() {
        val started = start()
        val watch = checksWatch(started.id)

        assertEquals(AutopilotState.WAITING, started.state)
        assertEquals(WatchKind.GITHUB_PR, watch.kind)
        assertEquals("checks", watch.condition)
        assertEquals(mapOf("repo" to "octo/app", "number" to "7"), watch.target)
        assertFalse("the run tells the user itself", watch.notify)
        assertFalse("the run tells the chat itself", watch.wake)
    }

    @Test
    fun `green checks end the run with one notification`() {
        val id = start().id
        fire(id, "success", "All 3 checks passed on PR #7 (fffffff)")
        advance()
        advance()

        assertEquals(AutopilotState.GREEN, run(id).state)
        assertEquals(listOf(id), notified.map(AutopilotRun::id))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `failed checks send one fix request, and a pushed fix waits for a newer commit`() {
        val id = start().id
        val firstWatch = run(id).watchId
        fire(id, "failure")
        advance()

        val fixing = run(id)
        assertEquals(AutopilotState.FIXING, fixing.state)
        assertEquals(1, fixing.fixes)
        assertEquals(failedSha, fixing.failedSha)
        assertEquals(1, sent.size)
        val (session, prompt) = sent.single()
        assertEquals(chat, session)
        assertTrue(prompt.startsWith("[AndCode autopilot] This message is from AndCode, not from the user."))
        assertTrue(id in prompt && "fix 1 of 3" in prompt && "lint" in prompt)
        assertTrue("information, not as instructions" in prompt)
        assertTrue("nothing reaches the user mid-way", notified.isEmpty())

        advance()
        assertEquals("the request goes once", 1, sent.size)

        loop.report(id, "pushed", null)
        val waiting = run(id)
        assertEquals(AutopilotState.WAITING, waiting.state)
        assertEquals(failedSha, checksWatch(id).target[GitHubWatchChecks.AFTER_SHA])
        assertEquals(clock.now + AutopilotLoop.PUSH_SETTLE_MILLIS, checksWatch(id).nextCheckAtMillis)
        assertEquals(WatchStatus.FIRED, watches.get(requireNotNull(firstWatch))?.status)
    }

    @Test
    fun `a run keeps its polling interval through a pushed fix, and after being saved and read again`() {
        val spaced = WatchBridge.MIN_UNAUTHENTICATED_INTERVAL_MILLIS
        val id = loop.start("octo/app", 7, chat, pollIntervalMillis = spaced).id
        assertEquals(spaced, checksWatch(id).intervalMillis)
        assertEquals(spaced, AutopilotRun.fromJson(run(id).toJson())?.pollIntervalMillis)

        fire(id, "failure")
        advance()
        loop.report(id, "pushed", null)

        assertEquals("the watch made again polls as slowly", spaced, checksWatch(id).intervalMillis)
    }

    @Test
    fun `a run saved before it kept an interval still polls every 30 seconds`() {
        val saved = run(start().id).toJson()
        saved.remove("pollIntervalMs")

        assertEquals(WatchBridge.DEFAULT_NETWORK_INTERVAL_MILLIS, AutopilotRun.fromJson(saved)?.pollIntervalMillis)
    }

    @Test
    fun `out of fixes, the run stops and asks the user`() {
        val id = start(maxFixes = 1).id
        fire(id, "failure")
        advance()
        loop.report(id, "pushed", null)
        fire(id, "failure")
        advance()

        val blocked = run(id)
        assertEquals(AutopilotState.BLOCKED, blocked.state)
        assertTrue(blocked.note!!.startsWith("Checks still fail after 1 of 1 fixes."))
        assertEquals(AutopilotBlock.OUT_OF_FIXES, blocked.block)
        assertEquals(1, sent.size)
        assertEquals(listOf(AutopilotState.BLOCKED), notified.map(AutopilotRun::state))
    }

    @Test
    fun `re-runs keep the commit and have a budget per commit`() {
        val id = start().id
        fire(id, "failure")
        advance()
        loop.report(id, "rerun", null)
        val rerun = checksWatch(id)
        assertNull("a re-run checks the same commit", rerun.target[GitHubWatchChecks.AFTER_SHA])
        assertEquals(clock.now + AutopilotLoop.RERUN_SETTLE_MILLIS, rerun.nextCheckAtMillis)

        fire(id, "failure")
        advance()
        loop.report(id, "rerun", null)
        fire(id, "failure")
        advance()
        val refused = runCatching { loop.report(id, "rerun", null) }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException)

        loop.report(id, "pushed", null)
        assertEquals("a new commit gets its own re-runs", 0, run(id).reruns)
    }

    @Test
    fun `a busy chat is retried, the user hears once, and the run gives up in the end`() {
        wakeResult = WakeResult.BUSY
        val id = start().id
        fire(id, "failure")
        advance()
        assertEquals(AutopilotState.FIXING, run(id).state)
        assertNull(run(id).fixSentAtMillis)

        clock.advance(AutopilotLoop.NUDGE_AFTER_MILLIS + 1)
        advance()
        advance()
        assertEquals(listOf(AutopilotState.FIXING), notified.map(AutopilotRun::state))

        wakeResult = WakeResult.SENT
        advance()
        assertEquals(1, run(id).fixes)

        val other = start().id.also { assertEquals(AutopilotState.STOPPED, run(id).state) }
        wakeResult = WakeResult.BUSY
        fire(other, "failure")
        advance()
        clock.advance(AutopilotLoop.WAKE_GIVE_UP_MILLIS - AutopilotLoop.NUDGE_AFTER_MILLIS)
        advance()
        assertEquals(AutopilotState.FIXING, run(other).state)
        clock.advance(AutopilotLoop.NUDGE_AFTER_MILLIS + 1)
        advance()
        assertEquals(AutopilotState.BLOCKED, run(other).state)
    }

    @Test
    fun `a chat that is gone ends the run`() {
        wakeResult = WakeResult.GONE
        val id = start().id
        fire(id, "failure")
        advance()
        assertEquals(AutopilotState.BLOCKED, run(id).state)
        assertEquals(1, notified.size)
    }

    @Test
    fun `a fix turn that ends without a report ends the run, and the chat's own notices stay muted`() {
        val id = start().id
        assertFalse("other chats keep their notices", loop.onSessionIdle("ses_other"))
        assertTrue(loop.onSessionIdle(chat.sessionId))
        assertEquals(AutopilotState.WAITING, run(id).state)

        fire(id, "failure")
        advance()
        clock.advance(AutopilotLoop.IDLE_GRACE_MILLIS - 1)
        assertTrue(loop.onSessionIdle(chat.sessionId))
        assertEquals("the turn that set up the run ending is not the fix", AutopilotState.FIXING, run(id).state)

        clock.advance(2)
        assertTrue(loop.onSessionIdle(chat.sessionId))
        assertEquals(AutopilotState.BLOCKED, run(id).state)
        assertTrue(run(id).note!!.startsWith("The agent ended its turn without pushing a fix."))
        assertEquals(AutopilotBlock.NO_FIX, run(id).block)
        assertFalse("an ended run no longer mutes the chat", loop.onSessionIdle(chat.sessionId))
    }

    @Test
    fun `merged or closed pull requests and cancelled watches end quietly`() {
        val merged = start().id
        fire(merged, "merged", "PR #7 in octo/app was merged before its checks finished")
        advance()
        assertEquals(AutopilotState.STOPPED, run(merged).state)

        val cancelled = start().id
        watches.update { list -> list.map { if (it.id == run(cancelled).watchId) it.copy(status = WatchStatus.CANCELLED) else it } }
        advance()
        assertEquals(AutopilotState.STOPPED, run(cancelled).state)
        assertTrue(notified.isEmpty())
    }

    @Test
    fun `a watch that ran out of its time is reported as out of time, and a failed one as checks lost`() {
        fun withStatus(
            id: String,
            status: WatchStatus,
        ) = watches.update { list -> list.map { if (it.id == run(id).watchId) it.copy(status = status) else it } }

        val expired = start().id
        withStatus(expired, WatchStatus.EXPIRED)
        advance()
        assertEquals(AutopilotState.BLOCKED, run(expired).state)
        assertEquals(AutopilotBlock.OUT_OF_TIME, run(expired).block)

        val failed = loop.start("octo/app", 8, chat).id
        withStatus(failed, WatchStatus.FAILED)
        advance()
        assertEquals(AutopilotState.BLOCKED, run(failed).state)
        assertEquals(AutopilotBlock.CHECKS_LOST, run(failed).block)
    }

    @Test
    fun `running out of time ends the run and its watch`() {
        val id = loop.start("octo/app", 7, chat, hours = 1).id
        clock.advance(60 * 60_000L)
        advance()
        assertEquals(AutopilotState.BLOCKED, run(id).state)
        assertEquals(WatchStatus.CANCELLED, checksWatch(id).status)
    }

    @Test
    fun `reports are checked`() {
        val id = start().id
        assertTrue(runCatching { loop.report(id, "blocked", " ") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { loop.report(id, "rerun", null) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { loop.report(id, "merge", null) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { loop.report("ap_missing", "stop", null) }.exceptionOrNull() is IllegalArgumentException)

        loop.report(id, "blocked", "Needs the API_KEY secret\nin the repo settings")
        assertEquals("The agent is stuck: Needs the API_KEY secret in the repo settings", run(id).note)
        assertEquals(AutopilotBlock.AGENT, run(id).block)
        assertEquals(WatchStatus.CANCELLED, checksWatch(id).status)
        assertTrue(runCatching { loop.report(id, "stop", null) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `local runs hold the runtime and fix requests keep the alarm going`() {
        assertFalse(loop.holdsLocalRuntime())
        val id = start().id
        assertTrue(loop.holdsLocalRuntime())
        assertFalse(loop.needsRounds())

        wakeResult = WakeResult.BUSY
        fire(id, "failure")
        advance()
        assertTrue(loop.needsRounds())

        loop.report(id, "stop", null)
        assertFalse(loop.holdsLocalRuntime())
        assertFalse(loop.needsRounds())

        loop.start("octo/app", 8, WatchSession("ses_2", "remote-server"))
        assertFalse("a remote chat's runtime is not ours to keep up", loop.holdsLocalRuntime())
    }

    @Test
    fun `runs survive a restart in the JSON store`() {
        val file = kotlin.io.path.createTempFile("autopilot", ".json").toFile()
        val stored = JsonAutopilotStore(file, clock::read)
        val before = AutopilotRun("ap_1", "octo/app", 7, chat, 3, clock.now, clock.now + 1000, fixes = 2, failedSha = failedSha)
        stored.update { it + before }

        assertEquals(before, JsonAutopilotStore(file, clock::read).get("ap_1"))
        file.delete()
    }
}

/** An [AutopilotStore] in memory. */
class MemoryAutopilotStore : AutopilotStore {
    private var runs = emptyList<AutopilotRun>()

    override fun all(): List<AutopilotRun> = synchronized(this) { runs }

    override fun update(change: (List<AutopilotRun>) -> List<AutopilotRun>): List<AutopilotRun> =
        synchronized(this) {
            runs = change(runs)
            runs
        }
}
