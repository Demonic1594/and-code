package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import com.yugahashimoto.andcode.core.api.ContextBreakdown
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.util.pollWhileActive
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID

/**
 * Runs Claude Code inside the shared Alpine/PRoot sandbox.
 *
 * The CLI is driven in streaming-JSON mode (`--print --input-format stream-json --output-format
 * stream-json`), which keeps one process alive per chat session and exchanges structured messages
 * over stdin/stdout. Conversation state lives in Claude Code's own session store, so a process that
 * dies is relaunched with `--resume` and the history is preserved.
 */
class ClaudeCodeRuntime(
    internal val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    private val messages: ClaudeMessages = ClaudeMessages,
    /**
     * The user's GitHub token, so `gh` and git-over-HTTPS work here as they do for OpenCode.
     *
     * The OpenCode server has always been launched with it; Claude Code was not, which is why `gh`
     * reported no logged-in host inside the same sandbox where OpenCode was authenticated.
     */
    private val githubToken: () -> String? = { null },
    /** The hook script this app version ships, to bring the guest's copy up to date; see [ClaudePermissionHooks.refreshScript]. */
    private val permissionHookScript: () -> String? = { null },
    /** Ends a background guest tool update, whose apk would hold the package database this install needs. */
    private val stopGuestToolUpdate: () -> Unit = {},
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 256)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messageStore = ClaudeMessageStore(File(runtimeDirectory, "claude-messages.json"), json)
    internal var transcriptStore =
        ClaudeTranscriptStore(
            claudeHomeDir = File(runtimeDirectory, "$ACTIVE_ROOTFS/root/.claude"),
            json = json,
        )
    internal val permissionBridge =
        ClaudePermissionBridge(File(runtimeDirectory, ClaudePermissionBridge.HOST_DIR_NAME))
    private val controlRequests = ClaudeControlRequests(json)
    private var bridgeWatchJob: Job? = null

    /**
     * Whether any CLI process is registered in [sessions]; what the permission-bridge watcher polls
     * on. Kept in step by [registerSession] and [unregisterSession], under the same monitor as
     * [sessions], so the watcher can never be left parked while a process that could raise a request
     * exists.
     */
    private val hasLiveSessions = MutableStateFlow(false)

    /** One live CLI process, plus what is needed to decide whether it can be reused. */
    private class SessionProcess(
        val process: Process,
        val readerJob: Job,
        val parser: ClaudeStreamJsonParser,
        val permissionMode: ClaudePermissionMode,
        val directory: String,
        val model: String?,
        val effort: String?,
        val systemPrompt: String?,
        /** What was passed with `--settings` (ultracode, keeping edits in the project), or null. */
        val settings: String?,
    ) {
        /** Whether this process was started with these settings; each is read only at startup. */
        fun startedWith(
            permissionMode: ClaudePermissionMode,
            directory: String,
            model: String?,
            effort: String?,
            systemPrompt: String?,
            settings: String?,
        ): Boolean =
            this.permissionMode == permissionMode &&
                this.directory == directory &&
                this.model == model &&
                this.effort == effort &&
                this.systemPrompt == systemPrompt &&
                this.settings == settings
    }

    /** Mutate only through [registerSession] and [unregisterSession], which keep [hasLiveSessions] in step. */
    private val sessions = linkedMapOf<String, SessionProcess>()

    /**
     * The same processes, readable without this object's lock: [canSteer] is asked on the main thread,
     * while [send] holds the lock for as long as starting a CLI takes.
     */
    private val liveSessions = java.util.concurrent.ConcurrentHashMap<String, SessionProcess>()

    /**
     * Whether Claude Code is told to refuse writes outside the chat's folder
     * (`permissions.blockWritesOutsideWorkingDirectories`). Kept as a marker file; off by default,
     * because agents write scratch files to `/tmp` and config under the home folder.
     */
    private val keepEditsInProjectFile = File(runtimeDirectory, "claude-keep-edits-in-project")
    private val mutableKeepEditsInProject = MutableStateFlow(keepEditsInProjectFile.isFile)
    val keepEditsInProject: StateFlow<Boolean> = mutableKeepEditsInProject.asStateFlow()

    /** Turns [keepEditsInProject] on or off; each chat's next message starts its process with it. */
    fun setKeepEditsInProject(on: Boolean) {
        runCatching {
            if (on) {
                keepEditsInProjectFile.parentFile?.mkdirs()
                keepEditsInProjectFile.writeText("on")
            } else {
                keepEditsInProjectFile.delete()
            }
        }
        // The marker file is what each launch reads, so the switch shows the file, not the request.
        mutableKeepEditsInProject.value = keepEditsInProjectFile.isFile
    }

    /**
     * Claude Code's own session ids, so a relaunched process resumes rather than starts over.
     *
     * On disk, because Claude Code's session store outlives this app's process while this map used
     * not to. A first launch passes `--session-id <id>`, which *creates* that session in the CLI's
     * store; every later launch has to pass `--resume <id>` instead. After the app was restarted
     * this map was empty, so an existing chat was started with `--session-id` again and the CLI
     * refused it - "Error: Session ID ... is already in use." went to the stderr log, the process
     * exited immediately, and the chat accepted messages and never answered any of them.
     */
    private val resumeIdsFile = File(runtimeDirectory, "claude-resume-ids.json")
    private val resumeIds: MutableMap<String, String> =
        runCatching { json.decodeFromString<Map<String, String>>(resumeIdsFile.readText()).toMutableMap() }
            .getOrDefault(mutableMapOf())

    /**
     * The last running cost total Claude Code reported per session. A resumed process reports the
     * conversation's earlier spend in its first total, so the parser needs this to tell a turn's own
     * cost from what came before.
     */
    private val costTotalsFile = File(runtimeDirectory, "claude-cost-totals.json")
    private val costTotals: MutableMap<String, Double> =
        runCatching { json.decodeFromString<Map<String, Double>>(costTotalsFile.readText()).toMutableMap() }
            .getOrDefault(mutableMapOf())

    /** Told once each time a turn ends, with the app's session id. */
    @Volatile
    var onTurnFinished: ((String) -> Unit)? = null

    private fun persistCostTotals() {
        runCatching {
            costTotalsFile.parentFile?.mkdirs()
            costTotalsFile.writeText(json.encodeToString(MapSerializer(String.serializer(), Double.serializer()), costTotals.toMap()))
        }
    }

    private fun persistResumeIds() {
        runCatching {
            resumeIdsFile.parentFile?.mkdirs()
            resumeIdsFile.writeText(json.encodeToString(MapSerializer(String.serializer(), String.serializer()), resumeIds.toMap()))
        }
    }

    /**
     * The plan Claude is working to, per session.
     *
     * Claude Code has no endpoint for this, but every TodoWrite call carries the whole list, so the
     * newest one seen is the current state. Kept in memory only: a plan belongs to the turn that
     * produced it, and a restarted app has no turn in flight.
     */
    private val todos = mutableMapOf<String, List<OpenCodeTodo>>()

    /** Slash commands and skills as the CLI announced them at the last session start. */
    private var announcedCommands: List<String> = emptyList()
    private var announcedSkills: List<String> = emptyList()

    @Synchronized
    fun todos(sessionId: String): List<OpenCodeTodo> = todos[sessionId].orEmpty()

    @Synchronized
    fun announcedCommands(): List<String> = announcedCommands

    @Synchronized
    fun announcedSkills(): List<String> = announcedSkills

    /** Directories Claude Code reads commands and skills from, personal first then per-project. */
    fun catalogRoots(directory: String): List<File> {
        val rootfs = installedRuntimeProvider()?.rootfs ?: return emptyList()
        val workspaceRoot = File(runtimeDirectory, "workspace")
        val project = directory.removePrefix("/workspace").trim('/')
        return listOfNotNull(
            File(rootfs, "root/.claude"),
            File(if (project.isEmpty()) workspaceRoot else File(workspaceRoot, project), ".claude"),
        ).filter(File::isDirectory)
    }

    /**
     * Alias to the model id Claude reported for it, so the picker can name models truthfully.
     *
     * Anthropic re-points these aliases over time, so a cached name is only trustworthy for as long
     * as the alias means what it did when it was recorded. Two things keep it honest: every run
     * overwrites the entry for the alias it used, and the whole cache is dropped when the CLI
     * version changes, which is when a re-point is most likely. An alias the user has not sent to
     * since a server-side re-point can still lag until the next message on it.
     */
    private val resolvedModelsFile = File(runtimeDirectory, "claude-resolved-models.json")
    private val resolvedModels = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * Whether the CLI offered its Workflow tool at the last session start (null before any), kept
     * with the resolved models and dropped with them when the CLI version changes.
     */
    private val workflowsAvailable = MutableStateFlow<Boolean?>(null)

    /**
     * Claude Code's login inside the guest home. Its last-modified time identifies the credentials
     * a cached model list was fetched under, so a sign-in from the terminal also invalidates it.
     */
    private val credentialsFile = File(runtimeDirectory, "$ACTIVE_ROOTFS/root/.claude/.credentials.json")
    private val modelCatalog =
        ClaudeModelCatalog(
            file = File(runtimeDirectory, "claude-models.json"),
            json = json,
            scope = scope,
            fetch = { fetchModelCatalog() },
            credentialsStamp = { credentialsFile.takeIf(File::isFile)?.lastModified() },
        )
    private val mutableRateLimits = MutableStateFlow<SubscriptionRateLimit?>(null)
    val rateLimits: StateFlow<SubscriptionRateLimit?> = mutableRateLimits.asStateFlow()

    val auth =
        ClaudeAuthCoordinator(
            runtimeDirectory = runtimeDirectory,
            installedRuntimeProvider = installedRuntimeProvider,
            accessCoordinator = accessCoordinator,
            messages = messages,
            githubToken = githubToken,
            onSignedIn = { refreshModelCatalog(force = true) },
            onSignedOut = modelCatalog::clear,
        )

    fun events(): Flow<OpenCodeEvent> = events

    /**
     * Broadcasts a metadata change (such as a prompt-derived or summarized title) to observers
     * like the chat header and session drawer.
     */
    fun notifySessionUpdated(session: OpenCodeSession) {
        events.tryEmit(OpenCodeEvent.SessionUpdated(session))
    }

    /** Alias to resolved model id, learned from run output. */
    fun resolvedModels(): StateFlow<Map<String, String>> = resolvedModels.asStateFlow()

    /** Whether ultracode can run on this account, as the last session start showed; null when unknown. */
    fun workflowsAvailable(): StateFlow<Boolean?> = workflowsAvailable.asStateFlow()

    /** Cached model list from Claude Code's stream-json `initialize` and `list_models` control responses. */
    fun availableModels(): StateFlow<List<ClaudeModelInfo>> = modelCatalog.models

    /** Refreshes the cached model list in the background when it is missing or stale. */
    fun refreshModelCatalogIfStale() = modelCatalog.refresh(force = false)

    /**
     * Queries Claude Code for the account's available models in the background and caches the
     * result on disk. Never blocks the caller; failures keep the existing cache or alias fallback.
     */
    fun refreshModelCatalog(force: Boolean = false) = modelCatalog.refresh(force)

    fun isInstalled(): Boolean = installedRuntimeProvider()?.rootfs?.let(ClaudeCodeInstaller::isInstalledIn) == true

    /**
     * Cached because reading it is not cheap: it starts a ~250 MB binary under PRoot, and the UI
     * asks for it on every refresh and health check. Enough of those at once put the device under
     * memory pressure and got the OpenCode server killed alongside them. The value only changes on
     * install or update, and both clear it.
     */
    @Volatile
    private var cachedVersion: String? = null

    fun version(): String? {
        cachedVersion?.let { return it }
        if (!isInstalled()) return null
        val result = runCommand("${ClaudeCodeInstaller.CLAUDE_BINARY} --version", timeoutSeconds = 120)
        if (result.exitCode != 0) return null
        return readVersion(result.output).also { cachedVersion = it }
    }

    private fun readVersion(output: String): String? =
        output
            .lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() }
            ?.let { line -> VERSION.find(line)?.value ?: line }

    /** Installs Claude Code into the already-provisioned sandbox. */
    fun install(onStep: (ClaudeCodeInstaller.Step) -> Unit = {}) {
        val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
        cachedVersion = null
        accessCoordinator.write {
            stopGuestToolUpdate()
            ClaudeCodeInstaller.installInto(runtime.rootfs, runtime.commandSuite, runtimeDirectory, onStep)
        }
        refreshModelCatalog(force = true)
    }

    /**
     * True when the PermissionRequest hook is present in the guest rootfs.
     *
     * Feeds [ClaudeCodeTarget.capabilities], which Compose reads on the main thread, so it only looks
     * at the files. Going through [installedRuntimeProvider] instead takes the runtime write lock and
     * extracts the command suite, and the main thread then sat parked behind a running install until
     * the system raised an ANR. A hook file caught mid-write reads as not ready, never as an error.
     */
    fun permissionBridgeReady(): Boolean =
        runCatching { ClaudePermissionHooks.isInstalled(File(runtimeDirectory, ACTIVE_ROOTFS)) }
            .getOrDefault(false)

    fun respondToPermission(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = permissionBridge.respond(permissionId, response, remember)

    fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
    ): Boolean {
        val pending = permissionBridge.readPending(requestId) ?: return false
        val question = permissionBridge.toQuestionRequest(pending) ?: return false
        val mapped = linkedMapOf<String, String>()
        question.questions.forEachIndexed { index, prompt ->
            val selected = answers.getOrNull(index).orEmpty().joinToString(", ")
            if (selected.isNotBlank()) mapped[prompt.question] = selected
        }
        val questionsJson =
            runCatching {
                json.parseToJsonElement(pending.toolInputJson).jsonObject["questions"]?.toString() ?: "[]"
            }.getOrDefault("[]")
        return permissionBridge.answerQuestion(requestId, questionsJson, mapped)
    }

    /**
     * Questions still waiting for an answer, so a chat opened after the event was missed can
     * recover them.
     *
     * Only requests whose session process is alive qualify: the hook that parks a request dies
     * with the CLI process, so a file left behind by a dead session (an app restart, an aborted
     * run) can never be answered and must not be shown.
     */
    @Synchronized
    fun pendingQuestions(): List<QuestionRequest> =
        permissionBridge
            .pendingRequests()
            .filter { it.kind == ClaudePermissionBridge.Kind.QUESTION }
            .filter { sessions[it.androidSessionId]?.process?.isAlive == true }
            .mapNotNull(permissionBridge::toQuestionRequest)

    /** The only place [sessions] gains an entry, so [hasLiveSessions] can never lag behind it. */
    @Synchronized
    private fun registerSession(
        sessionId: String,
        session: SessionProcess,
    ) {
        sessions[sessionId] = session
        liveSessions[sessionId] = session
        hasLiveSessions.value = true
    }

    /**
     * The only place [sessions] loses an entry. With [onlyProcess] set, an entry that has since been
     * replaced by a newer process is left alone - the case of an old reader job finishing after its
     * session was relaunched. Returns the removed entry, or null if nothing was removed.
     */
    @Synchronized
    private fun unregisterSession(
        sessionId: String,
        onlyProcess: Process? = null,
    ): SessionProcess? {
        val session = sessions[sessionId] ?: return null
        if (onlyProcess != null && session.process !== onlyProcess) return null
        sessions.remove(sessionId)
        liveSessions.remove(sessionId, session)
        hasLiveSessions.value = sessions.isNotEmpty()
        return session
    }

    /**
     * Starts the watcher that turns permission requests parked on disk into events. It is a single
     * long-lived coroutine, but it only polls while a CLI process exists: the hook that parks a
     * request dies with its process (see [pendingQuestions]), so with none alive there is nothing
     * that could appear. Without that it kept reading the directory every [BRIDGE_POLL_INTERVAL_MILLIS]
     * for the rest of the process once any session had ever started.
     */
    private fun ensureBridgeWatcher() {
        if (bridgeWatchJob?.isActive == true) return
        bridgeWatchJob =
            scope.launch {
                hasLiveSessions.pollWhileActive(BRIDGE_POLL_INTERVAL_MILLIS) { emitPendingBridgeRequests() }
            }
    }

    private fun emitPendingBridgeRequests() {
        permissionBridge.pollPending().forEach { request ->
            // The hooks refuse a blocked command before it is asked about; this catches one that
            // passed them just before the user blocked it, if it has not reached the sheet yet.
            val blocked =
                request.takeIf { it.kind == ClaudePermissionBridge.Kind.PERMISSION }
                    ?.let { permissionBridge.blockedBy(it.toolName, it.toolInputJson) }
            if (blocked != null) {
                permissionBridge.respond(
                    request.requestId,
                    PermissionResponse.REJECT,
                    remember = false,
                    message = ClaudePermissionBridge.blockedMessage(blocked.words.orEmpty()),
                )
                return@forEach
            }
            when (request.kind) {
                ClaudePermissionBridge.Kind.QUESTION -> {
                    val question = permissionBridge.toQuestionRequest(request)
                    if (question != null) {
                        events.tryEmit(OpenCodeEvent.QuestionAsked(question))
                    } else {
                        events.tryEmit(
                            OpenCodeEvent.PermissionAsked(permissionBridge.toPermissionRequest(request)),
                        )
                    }
                }
                else ->
                    events.tryEmit(
                        OpenCodeEvent.PermissionAsked(permissionBridge.toPermissionRequest(request)),
                    )
            }
        }
    }

    fun update() {
        val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
        cachedVersion = null
        accessCoordinator.write {
            stopGuestToolUpdate()
            ClaudeCodeInstaller.updateIn(runtime.rootfs, runtime.commandSuite, runtimeDirectory)
        }
        refreshModelCatalog(force = true)
    }

    @Synchronized
    fun send(
        sessionId: String,
        directory: String,
        prompt: String,
        permissionMode: ClaudePermissionMode,
        model: String?,
        effort: String?,
        attachments: List<PromptAttachment> = emptyList(),
        systemPrompt: String? = null,
        ultracode: Boolean = false,
    ): Result<Unit> =
        runCatching {
            val session =
                ensureProcess(
                    sessionId,
                    directory.ifBlank { "/workspace" },
                    permissionMode,
                    model,
                    effort,
                    systemPrompt,
                    ultracode,
                )
            session.parser.beginTurn()
            recordUserMessage(sessionId, prompt, attachments, model)
            session.process.outputStream.apply {
                write((json.encodeToString(JsonObject.serializer(), userMessage(prompt, attachments)) + "\n").toByteArray())
                flush()
            }
            Unit
        }.onFailure { error ->
            events.tryEmit(OpenCodeEvent.SessionError(sessionId, error.message))
            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
        }

    /**
     * Whether [sessionId] has a turn running that [steer] can join. Takes no lock, so the main thread
     * never waits behind a CLI being started; [steer] checks again under the lock before writing.
     */
    fun canSteer(sessionId: String): Boolean = liveSessions[sessionId]?.let { it.process.isAlive && !it.parser.turnFinished } == true

    /**
     * Adds [prompt] to the turn [sessionId] is running, without stopping it. A user message written
     * to the CLI's stream-json input mid-turn reaches Claude as soon as the tool calls it is running
     * finish, and is answered with the rest of the turn; when no tool call is left to finish (Claude
     * is already writing its last reply), the CLI answers it in a new turn right after this one. So
     * unlike [send], no new turn begins here. False when no turn
     * is running (the caller then sends or holds the prompt as usual).
     */
    @Synchronized
    fun steer(
        sessionId: String,
        prompt: String,
        attachments: List<PromptAttachment>,
        model: String?,
    ): Boolean {
        val session =
            sessions[sessionId]?.takeIf { it.process.isAlive && !it.parser.turnFinished } ?: return false
        recordUserMessage(sessionId, prompt, attachments, model)
        session.process.outputStream.apply {
            write((json.encodeToString(JsonObject.serializer(), userMessage(prompt, attachments)) + "\n").toByteArray())
            flush()
        }
        return true
    }

    /**
     * Stops the running turn of [sessionId] while keeping its CLI process alive.
     *
     * Killing the process (what [stop] does) forces the next prompt to relaunch with `--resume`.
     * The relaunched CLI rebuilds its system prompt, including a fresh git-status snapshot, so once
     * the agent has touched the repository the prompt no longer matches what the API cached and the
     * whole conversation is re-read at full price on the next turn, after every press of the stop
     * button. The CLI's stream-json protocol has an interrupt control request for
     * exactly this, so it is tried first; an older CLI that ignores it, or one that does not finish
     * the turn within [graceMillis], is killed as before.
     *
     * Not @Synchronized: it waits for the reader, which needs this object's lock to deliver lines.
     */
    fun interrupt(
        sessionId: String,
        graceMillis: Long = INTERRUPT_GRACE_MILLIS,
    ) {
        val session = synchronized(this) { sessions[sessionId] }
        if (session == null || !session.process.isAlive) {
            stop(sessionId)
            return
        }
        // Nothing running: the warm process is worth keeping for the next prompt.
        if (session.parser.turnFinished) return
        val sent =
            synchronized(this) {
                runCatching {
                    session.parser.requestInterrupt()
                    session.process.outputStream.apply {
                        write((json.encodeToString(JsonObject.serializer(), interruptRequest()) + "\n").toByteArray())
                        flush()
                    }
                }.isSuccess
            }
        if (sent) {
            val deadline = System.currentTimeMillis() + graceMillis
            while (System.currentTimeMillis() < deadline && session.process.isAlive && !session.parser.turnFinished) {
                Thread.sleep(INTERRUPT_POLL_MILLIS)
            }
        }
        if (session.parser.turnFinished && session.process.isAlive) return
        // Only the process this call asked to stop: a send that replaced it meanwhile is left alone.
        synchronized(this) { if (sessions[sessionId] === session) stop(sessionId) }
    }

    /**
     * How the context window of [sessionId]'s running CLI is split, asked with Claude Code's
     * `get_context_usage` control request, which it answers between turns as well as during one.
     * Null when no process runs for the chat (the next prompt starts one) or no answer comes in time.
     */
    suspend fun contextBreakdown(sessionId: String): ContextBreakdown? {
        val session = synchronized(this) { sessions[sessionId] }?.takeIf { it.process.isAlive } ?: return null
        val answer =
            controlRequests.ask(ClaudeControlRequests.CONTEXT_USAGE, CONTROL_TIMEOUT_MILLIS) { line ->
                synchronized(this) {
                    runCatching {
                        session.process.outputStream.apply {
                            write((line + "\n").toByteArray())
                            flush()
                        }
                    }.isSuccess
                }
            }
        return answer?.let(ClaudeControlRequests::contextBreakdown)
    }

    private fun interruptRequest(): JsonObject =
        JsonObject(
            mapOf(
                "type" to JsonPrimitive("control_request"),
                "request_id" to JsonPrimitive("interrupt-${UUID.randomUUID()}"),
                "request" to JsonObject(mapOf("subtype" to JsonPrimitive("interrupt"))),
            ),
        )

    /** Stops the process backing [sessionId]; the next send resumes the same Claude conversation. */
    @Synchronized
    fun stop(sessionId: String) {
        unregisterSession(sessionId)?.let { session ->
            session.readerJob.cancel()
            // Not destroyForcibly alone: that ends only PRoot, and Claude Code with whatever it was
            // running would carry on detached. See [killProcessTree].
            if (session.process.isAlive) endProcessTree(session.process)
        }
        // The hook waiting on a prompt died with the process, so nothing would read an answer to it
        // or remove it, and it came back on every start (#852).
        runCatching { permissionBridge.discardSession(sessionId) }
        messageStore.flush()
    }

    @Synchronized
    fun stopAll() {
        sessions.keys.toList().forEach(::stop)
        auth.cancel()
    }

    /**
     * Stops every Claude process, then runs [removal], which takes the package out of the sandbox
     * (#602). The cached version is dropped either way, so the next read asks the sandbox again.
     */
    fun uninstall(removal: () -> Unit) {
        stopAll()
        try {
            removal()
        } finally {
            cachedVersion = null
        }
    }

    /**
     * Records [sessionId] as already created in Claude Code's own store so the first chat turn
     * passes `--resume` rather than `--session-id`.
     */
    @Synchronized
    fun registerResumeId(sessionId: String) {
        if (resumeIds[sessionId] != sessionId) {
            resumeIds[sessionId] = sessionId
            persistResumeIds()
        }
    }

    /** Already-cached messages only, without reading any on-disk transcript (for background scans). */
    fun storedMessages(sessionId: String): List<OpenCodeMessage> = messageStore.list(sessionId)

    /**
     * Messages for [sessionId], backfilling once from Claude Code's on-disk transcript when the
     * store is empty, [directory] is known and no live app process owns the session.
     */
    fun listMessages(
        sessionId: String,
        directory: String? = null,
    ): List<OpenCodeMessage> {
        val existing =
            synchronized(this) {
                if (sessions[sessionId]?.process?.isAlive == true) {
                    return messageStore.list(sessionId)
                }
                messageStore.settleRunningTools(sessionId, INTERRUPTED_TOOL_ERROR)
            }
        if (existing.isNotEmpty() || directory == null) {
            return existing
        }
        val parsed = transcriptStore.parseTranscript(sessionId, directory)
        if (parsed.isEmpty()) {
            return existing
        }
        synchronized(this) {
            // A live process may have started while we were reading disk; leave the transcript to it.
            if (sessions[sessionId]?.process?.isAlive == true) {
                return messageStore.list(sessionId)
            }
            val current = messageStore.list(sessionId)
            if (current.isNotEmpty()) {
                return current
            }
            parsed.forEach { message -> messageStore.upsert(sessionId, message) }
            messageStore.flush()
            if (resumeIds[sessionId] == null) {
                resumeIds[sessionId] = sessionId
                persistResumeIds()
            }
            return messageStore.list(sessionId)
        }
    }

    /**
     * Forgets a chat entirely: AndCode's records and the CLI's own transcript, todo and
     * file-history files in the guest's `~/.claude`. The CLI files are named after the id Claude
     * Code reported for the conversation, which is the app's session id unless it was resumed under
     * a new one.
     */
    @Synchronized
    fun deleteSessionData(sessionId: String) {
        stop(sessionId)
        val resumeId = resumeIds.remove(sessionId)
        persistResumeIds()
        synchronized(this) { if (costTotals.remove(sessionId) != null) persistCostTotals() }
        todos.remove(sessionId)
        messageStore.remove(sessionId)
        installedRuntimeProvider()?.rootfs?.let { rootfs ->
            AgentTranscriptFiles.deleteClaude(rootfs, listOfNotNull(sessionId, resumeId))
        }
    }

    /**
     * The `--settings` a process starts with. The guest's hook script is brought up to date first:
     * the checks call its check mode, which a script left from an older app version does not have,
     * so they are registered only once the script has it.
     */
    private fun processSettings(ultracode: Boolean): String? {
        val rootfs = File(runtimeDirectory, ACTIVE_ROOTFS)
        permissionHookScript()?.let { ClaudePermissionHooks.refreshScript(rootfs, it) }
        val checks = permissionBridge.checks.commands.value.keys
        return ClaudeModels.cliSettings(
            ultracode,
            keepEditsInProject = keepEditsInProject.value,
            checks = if (checks.isNotEmpty() && ClaudePermissionHooks.supportsChecks(rootfs)) checks else emptySet(),
        )
    }

    private fun ensureProcess(
        sessionId: String,
        directory: String,
        permissionMode: ClaudePermissionMode,
        model: String?,
        effort: String?,
        systemPrompt: String? = null,
        ultracode: Boolean = false,
    ): SessionProcess {
        val existing = sessions[sessionId]
        val settings = processSettings(ultracode)
        // Permission mode, working directory, model, system prompt and settings are read once at
        // startup, so a change to any of them means the process has to be replaced rather than reused.
        if (existing != null && existing.process.isAlive &&
            existing.startedWith(
                permissionMode,
                directory,
                model,
                effort,
                systemPrompt,
                settings,
            )
        ) {
            return existing
        }
        if (existing != null) stop(sessionId)

        val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
        require(ClaudeCodeInstaller.isInstalledIn(runtime.rootfs)) { "Claude Code is not installed" }
        ClaudeCodeInstaller.ensureDnsPreload(runtime.rootfs)
        ensureBridgeWatcher()

        val effectiveMode =
            if (permissionMode.requiresBridge && !ClaudePermissionHooks.isInstalled(runtime.rootfs)) {
                ClaudePermissionMode.ACCEPT_EDITS
            } else {
                permissionMode
            }

        val stderrLog = agentStderrLog(runtimeDirectory, "claude-stderr.log")
        val process =
            ProcessBuilder(
                ClaudeSandboxLauncher.command(
                    runtime = runtime,
                    workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                    workingDirectory = directory,
                    arguments = processArguments(sessionId, effectiveMode, model, effort, systemPrompt, settings),
                    pty = false,
                ),
            ).directory(runtimeDirectory)
                .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog))
                .apply {
                    environment().clear()
                    environment().putAll(
                        ClaudeSandboxLauncher.environment(runtime, File(runtimeDirectory, "proot-tmp").apply { mkdirs() }, githubToken()) +
                            mapOf(BridgeChat.SESSION_ENV to sessionId),
                    )
                }
                .start()

        // The same test the launch arguments make: a chat that has run before is resumed, and its
        // first reported total includes what it spent before.
        val resumed = resumeIds[sessionId] != null || messageStore.list(sessionId).isNotEmpty()
        val parser =
            ClaudeStreamJsonParser(
                sessionId,
                json,
                messages,
                costBaseline = if (resumed) synchronized(this) { costTotals[sessionId] } else 0.0,
                model = model,
            )
        val requestedModel = model
        val readerJob =
            scope.launch {
                val streamFailure =
                    runCatching {
                        process.inputStream.bufferedReader().forEachLine { line ->
                            handleLine(sessionId, parser, line, requestedModel)
                        }
                    }.exceptionOrNull()
                        .takeUnless { it is CancellationException }
                messageStore.flush()
                unregisterSession(sessionId, onlyProcess = process)
                // stop() cancels this job; the abort path owns the state transitions, and an idle
                // emitted here would announce the killed run as completed.
                if (!isActive) return@launch
                // A CLI that exits before its result line would otherwise leave the chat spinning
                // forever; that is a failure, not a completion. A finished turn already emitted its
                // own idle, and repeating it on process exit would re-announce the old run.
                if (!parser.turnFinished) {
                    val exitCode = runCatching { process.exitValue() }.getOrNull()
                    events.tryEmit(
                        OpenCodeEvent.SessionError(sessionId, messages.processExited(exitCode, streamFailure?.message)),
                    )
                    events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
                }
            }

        return SessionProcess(process, readerJob, parser, permissionMode, directory, model, effort, systemPrompt, settings)
            .also { registerSession(sessionId, it) }
    }

    private fun processArguments(
        sessionId: String,
        permissionMode: ClaudePermissionMode,
        model: String?,
        effort: String?,
        systemPrompt: String? = null,
        settings: String? = null,
    ): List<String> =
        buildList {
            add("--print")
            add("--input-format")
            add("stream-json")
            add("--output-format")
            add("stream-json")
            add("--verbose")
            add("--include-partial-messages")
            // Without this the stream carries only a subagent's final report, so its card and its
            // own transcript stay empty until it finishes. Older CLIs reject unknown options, hence
            // the version check.
            if (supportsForwardSubagentText(version())) add(FORWARD_SUBAGENT_TEXT)
            add("--permission-mode")
            add(permissionMode.cliValue)
            add("--allowedTools")
            addAll(permissionMode.sessionAllowedTools)
            ClaudeModels.cliModel(model)?.let {
                add("--model")
                add(it)
            }
            ClaudeModels.cliEffort(effort)?.let {
                add("--effort")
                add(it)
            }
            settings?.let {
                add("--settings")
                add(it)
            }
            // Appended to Claude's own system prompt rather than replacing it, so a preset only
            // needs to describe what makes this mode different.
            systemPrompt?.takeIf(String::isNotBlank)?.let {
                add("--append-system-prompt")
                add(it)
            }
            // `--session-id` *creates* the session in Claude Code's store, so it is only right the
            // first time; after that the CLI rejects it as already in use. A chat that already has
            // messages has been started before, and the app started it under this very id, so its
            // id in the CLI's store is the same one. That covers chats begun before these ids were
            // persisted, which would otherwise never be answerable again.
            val resumeId = resumeIds[sessionId] ?: sessionId.takeIf { messageStore.list(it).isNotEmpty() }
            if (resumeId != null) {
                add("--resume")
                add(resumeId)
            } else {
                add("--session-id")
                add(sessionId)
            }
        }

    /**
     * Builds one stream-json user turn.
     *
     * The content array follows the Anthropic Messages API shape the CLI expects on stdin: any
     * attachments become `image`/`document` blocks and the typed text follows them. Attachments the
     * model cannot ingest inline (anything that is not an image or a PDF) are dropped here rather than
     * sent as unusable blocks that would make the CLI reject the whole turn.
     */
    private fun userMessage(
        prompt: String,
        attachments: List<PromptAttachment>,
    ): JsonObject {
        val content =
            buildList {
                attachments.forEach { attachment -> attachmentBlock(attachment)?.let(::add) }
                // Keep the text block even when blank so an attachment-only turn is still well-formed.
                if (prompt.isNotEmpty() || isEmpty()) {
                    add(
                        JsonObject(
                            mapOf(
                                "type" to JsonPrimitive("text"),
                                "text" to JsonPrimitive(prompt),
                            ),
                        ),
                    )
                }
            }
        return JsonObject(
            mapOf(
                "type" to JsonPrimitive("user"),
                "message" to
                    JsonObject(
                        mapOf(
                            "role" to JsonPrimitive("user"),
                            "content" to JsonArray(content),
                        ),
                    ),
            ),
        )
    }

    /**
     * Turns a `data:` attachment URL into the block the Messages API inlines it as, or null when the
     * type cannot be inlined. [AttachmentImporter] always emits base64 data URLs, so this parses that
     * shape and reuses the recorded [PromptAttachment.mime].
     */
    private fun attachmentBlock(attachment: PromptAttachment): JsonObject? {
        val base64 = attachment.url.substringAfter("base64,", missingDelimiterValue = "")
        if (base64.isEmpty()) return null
        val kind =
            when {
                attachment.mime.startsWith("image/") -> "image"
                attachment.mime == "application/pdf" -> "document"
                else -> return null
            }
        return JsonObject(
            mapOf(
                "type" to JsonPrimitive(kind),
                "source" to
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("base64"),
                            "media_type" to JsonPrimitive(attachment.mime),
                            "data" to JsonPrimitive(base64),
                        ),
                    ),
            ),
        )
    }

    private fun handleLine(
        sessionId: String,
        parser: ClaudeStreamJsonParser,
        line: String,
        requestedModel: String?,
    ) {
        if (line.isBlank()) return
        // Answers to the app's own control requests are not part of the turn.
        if (controlRequests.answer(line)) return
        val parsed = parser.parse(line)
        parsed.claudeSessionId?.let { claudeSessionId ->
            synchronized(this) {
                if (resumeIds[sessionId] != claudeSessionId) {
                    resumeIds[sessionId] = claudeSessionId
                    persistResumeIds()
                }
            }
        }
        if (requestedModel != null) parsed.resolvedModel?.let { rememberResolvedModel(requestedModel, it) }
        parsed.workflowsAvailable?.let(::rememberWorkflowsAvailable)
        parsed.costTotal?.let { total ->
            synchronized(this) {
                if (costTotals[sessionId] != total) {
                    costTotals[sessionId] = total
                    persistCostTotals()
                }
            }
        }
        parsed.todos?.let { synchronized(this) { todos[sessionId] = it } }
        parsed.slashCommands?.let { synchronized(this) { announcedCommands = it } }
        parsed.skills?.let { synchronized(this) { announcedSkills = it } }
        parsed.rateLimit?.let { incoming ->
            mutableRateLimits.value = ClaudeRateLimits.merge(mutableRateLimits.value, incoming)
        }
        // A background subagent's card is settled before the turn's own events go out: the chat
        // marks itself running on any part update, so the idle that ends the turn must come last.
        if (parsed.turnFinished) settleFinishedBackgroundSubagents(sessionId, parser)
        parsed.messages.forEach { message -> messageStore.upsert(sessionId, message) }
        parsed.events.forEach(events::tryEmit)
        if (parsed.turnFinished) {
            messageStore.flush()
            onTurnFinished?.invoke(sessionId)
        }
    }

    /**
     * Claude Code tells the model that a background subagent finished in a user message that it
     * writes to the transcript but not to stream-json, then starts a turn to handle it. So at the
     * end of each turn, while a background subagent's card is still running, its result is looked
     * up in the transcript.
     */
    private fun settleFinishedBackgroundSubagents(
        sessionId: String,
        parser: ClaudeStreamJsonParser,
    ) {
        if (!parser.hasPendingAsyncSubagents) return
        val (directory, claudeSessionId) =
            synchronized(this) {
                val directory = sessions[sessionId]?.directory ?: return
                directory to (resumeIds[sessionId] ?: sessionId)
            }
        transcriptStore.readTaskNotifications(claudeSessionId, directory).forEach { entry ->
            val parsed = parser.applyTranscriptTaskNotification(entry)
            parsed.messages.forEach { message -> messageStore.upsert(sessionId, message) }
            parsed.events.forEach(events::tryEmit)
        }
    }

    /**
     * Loads the cache, discarding it when the CLI version has moved on.
     *
     * Deliberately not done in the constructor: the version check runs the CLI, which is far too
     * slow for whatever thread builds this object.
     */
    fun loadResolvedModels() {
        val stored = readResolvedModels()
        resolvedModels.value = stored - WORKFLOWS_KEY
        workflowsAvailable.value = stored[WORKFLOWS_KEY]?.toBooleanStrictOrNull()
    }

    private fun readResolvedModels(): Map<String, String> {
        val stored =
            runCatching {
                json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), resolvedModelsFile.readText())
            }.getOrNull() ?: return emptyMap()
        // A CLI upgrade is the most likely moment for an alias to start meaning a different model.
        return if (stored[CLI_VERSION_KEY] == version()) stored - CLI_VERSION_KEY else emptyMap()
    }

    private fun rememberResolvedModel(
        alias: String,
        resolved: String,
    ) {
        if (resolvedModels.value[alias] == resolved) return
        resolvedModels.value = resolvedModels.value + (alias to resolved)
        persistModelCache()
    }

    private fun rememberWorkflowsAvailable(available: Boolean) {
        if (workflowsAvailable.value == available) return
        workflowsAvailable.value = available
        persistModelCache()
    }

    private fun persistModelCache() {
        runCatching {
            resolvedModelsFile.parentFile?.mkdirs()
            val persisted =
                resolvedModels.value +
                    (CLI_VERSION_KEY to version().orEmpty()) +
                    listOfNotNull(workflowsAvailable.value?.let { WORKFLOWS_KEY to it.toString() })
            resolvedModelsFile.writeText(
                json.encodeToString(MapSerializer(String.serializer(), String.serializer()), persisted),
            )
        }
    }

    private fun recordUserMessage(
        sessionId: String,
        prompt: String,
        attachments: List<PromptAttachment>,
        model: String?,
    ) {
        val timestamp = System.currentTimeMillis()
        val messageId = "user-${UUID.randomUUID()}"
        val parts =
            buildList {
                add(OpenCodePart("$messageId-text", sessionId, messageId, "text", text = prompt))
                attachments.forEachIndexed { index, attachment ->
                    add(
                        OpenCodePart(
                            id = "$messageId-file-$index",
                            sessionId = sessionId,
                            messageId = messageId,
                            type = "file",
                            filename = attachment.filename,
                            mime = attachment.mime,
                            url = attachment.url,
                        ),
                    )
                }
            }
        messageStore.upsert(
            sessionId,
            OpenCodeMessage(
                info =
                    OpenCodeMessageInfo(
                        id = messageId,
                        sessionId = sessionId,
                        role = "user",
                        time = OpenCodeTime(timestamp, timestamp),
                        // The prompt names the model it was sent to, as the replies do, so a chat
                        // reopened after a turn that failed before replying still shows that model.
                        model = model?.let(ClaudeModels::reference),
                    ),
                parts = parts,
            ),
        )
    }

    /**
     * Asks Claude for a short title for a new chat.
     *
     * OpenCode's server names its own sessions from the first prompt, and Claude Code does not, so
     * this mirrors it with one cheap call on the fastest model. Arguments are passed directly rather
     * than through a shell, so the prompt needs no quoting. Returns null on any failure; the caller
     * falls back to the prompt itself.
     */
    fun summarizeTitle(prompt: String): String? {
        val instruction =
            "Reply with a title of at most 6 words for a chat that starts with the following " +
                "message. Reply with the title only, no quotes, no punctuation at the end, in the " +
                "same language as the message.\n\n" + prompt.take(TITLE_PROMPT_LIMIT)
        return askOnce(TITLE_SYSTEM_PROMPT, instruction, TITLE_TIMEOUT_SECONDS)
            ?.lineSequence()
            ?.map { it.trim().trim('"') }
            ?.firstOrNull { it.isNotEmpty() }
            ?.takeIf { it.length <= TITLE_MAX_LENGTH }
    }

    /** Whether Claude Code is installed, so [writeCommitMessage] can be offered. */
    fun canAskOnce(): Boolean = installedRuntimeProvider()?.let { ClaudeCodeInstaller.isInstalledIn(it.rootfs) } == true

    /**
     * Asks Claude for a commit message, the same way as [summarizeTitle]: one call on the fastest
     * model, with no tools and no MCP servers, so the diff in [instruction] can only be read, never
     * acted on. The raw reply, or null on any failure.
     */
    fun writeCommitMessage(
        systemPrompt: String,
        instruction: String,
    ): String? = askOnce(systemPrompt, instruction, COMMIT_MESSAGE_TIMEOUT_SECONDS)

    /**
     * One `claude --print` call in the sandbox on the fastest model, with its system prompt replaced
     * and no tools or MCP servers: none of Claude Code's agent setup is needed, which cuts the call
     * from the full agent prompt plus every MCP tool schema to a few hundred tokens. Returns the
     * output of a successful call, or null.
     */
    private fun askOnce(
        systemPrompt: String,
        instruction: String,
        timeoutSeconds: Long,
    ): String? =
        printOnce(
            arguments =
                listOf(
                    "--print",
                    "--model",
                    "haiku",
                    "--tools",
                    "",
                    "--strict-mcp-config",
                    "--system-prompt",
                    systemPrompt,
                    instruction,
                ),
            workingDirectory = "/workspace",
            timeoutSeconds = timeoutSeconds,
        ).getOrNull()

    /**
     * Answers [question] about [sessionId]'s conversation without adding to it, as Claude Code's own
     * `/btw` does: a one-off `claude --print` resumes a fork of the chat's conversation that is never
     * saved, with no tools and no MCP servers, so it can only answer from what the chat already holds
     * ([claudeSideQuestionArguments]). It runs beside the chat's own process, which goes on with its
     * turn. Claude Code keeps conversations by folder, so it runs in the chat's [directory], and on
     * the chat's [model]. A chat that has not run yet has nothing to fork and is asked fresh.
     * Cancelling the caller ends the call.
     */
    suspend fun askAside(
        sessionId: String,
        directory: String,
        model: String?,
        question: String,
    ): String {
        val resumeId = synchronized(this) { resumeIds[sessionId] ?: sessionId.takeIf { messageStore.list(it).isNotEmpty() } }
        val arguments = claudeSideQuestionArguments(resumeId, ClaudeModels.cliModel(model), question)
        return runInterruptible(Dispatchers.IO) {
            printOnce(arguments, directory.ifBlank { "/workspace" }, SIDE_QUESTION_TIMEOUT_SECONDS)
        }.getOrThrow()
    }

    /**
     * One `claude` call in the sandbox with [arguments], run from [workingDirectory], and its output
     * once it exits successfully. Arguments are passed directly rather than through a shell, so the
     * text needs no quoting. A failure carries the last line Claude Code printed on its way out, when
     * it printed one. A call that outlives [timeoutSeconds], or whose thread is interrupted (the
     * coroutine waiting on it was cancelled), has its process tree ended.
     */
    private fun printOnce(
        arguments: List<String>,
        workingDirectory: String,
        timeoutSeconds: Long,
    ): Result<String> {
        val runtime =
            installedRuntimeProvider()?.takeIf { ClaudeCodeInstaller.isInstalledIn(it.rootfs) }
                ?: return Result.failure(IllegalStateException(messages.runtimeMissing))
        // To a file, not a pipe nobody reads: a pipe that fills up stalls the CLI until the time limit.
        val errorLog =
            runCatching { File.createTempFile("claude-print-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() }) }
                .getOrElse { return Result.failure(it) }
        return try {
            val process = runCatching { startPrint(runtime, arguments, workingDirectory, errorLog) }.getOrElse { return Result.failure(it) }
            awaitPrint(process, errorLog, timeoutSeconds)
        } finally {
            errorLog.delete()
        }
    }

    private fun startPrint(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        arguments: List<String>,
        workingDirectory: String,
        errorLog: File,
    ): Process =
        ProcessBuilder(
            ClaudeSandboxLauncher.command(
                runtime = runtime,
                workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                workingDirectory = workingDirectory,
                arguments = arguments,
                pty = false,
            ),
        ).directory(runtimeDirectory)
            .redirectError(ProcessBuilder.Redirect.to(errorLog))
            .apply {
                environment().clear()
                environment().putAll(
                    ClaudeSandboxLauncher.environment(
                        runtime,
                        File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                        githubToken(),
                    ),
                )
            }
            .start()

    private fun awaitPrint(
        process: Process,
        errorLog: File,
        timeoutSeconds: Long,
    ): Result<String> {
        // Read on its own thread: reading to the end blocks until the process exits, so waiting here
        // is what lets the time limit end a call that hangs (offline, or waiting on a sign-in).
        var output: String? = null
        // A daemon, so a grandchild that keeps the pipe open past the process tree's end never keeps
        // the app's process alive.
        val reader =
            Thread { output = runCatching { process.inputStream.bufferedReader().readText() }.getOrNull() }.apply {
                isDaemon = true
                start()
            }
        val finished =
            try {
                process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            } catch (interrupted: InterruptedException) {
                endProcessTree(process)
                throw interrupted
            }
        if (!finished) endProcessTree(process)
        reader.join(READER_JOIN_MILLIS)
        if (finished && process.exitValue() == 0) return Result.success(output.orEmpty())
        val detail = if (finished) lastLine(runCatching { errorLog.readText() }.getOrNull()) ?: lastLine(output) else null
        return Result.failure(IllegalStateException(detail?.let { signInHintFor(it) ?: it }))
    }

    /** The CLI's own "please run /login", which the app cannot honour, as the sign-in hint it shows instead. */
    private fun signInHintFor(detail: String): String? =
        messages.notSignedIn.takeIf { "/login" in detail || detail.startsWith("Failed to authenticate") }

    /**
     * Runs [script] in the sandbox with the workspace mounted, and returns its output.
     *
     * The questions the explorer and the MCP screen ask have no place in Claude Code's streaming
     * protocol, but the sandbox already contains the tools that answer them. Unlike
     * [LocalRuntimeCommandRunner] this mounts `/workspace` and keeps the whole output, which a diff
     * needs. A non-zero exit yields null rather than an error: every caller has a sensible empty
     * answer, and a workspace that is not a git repository is normal, not a failure.
     */
    fun runInWorkspace(
        directory: String,
        script: String,
        timeoutSeconds: Long = WORKSPACE_COMMAND_TIMEOUT_SECONDS,
    ): String? {
        val runtime = installedRuntimeProvider() ?: return null
        val outputFile =
            runCatching {
                File.createTempFile("claude-cmd-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() })
            }.getOrNull() ?: return null
        return try {
            val process =
                runCatching {
                    ProcessBuilder(
                        ClaudeSandboxLauncher.shellCommand(
                            runtime = runtime,
                            workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                            workingDirectory = directory.ifBlank { "/workspace" },
                            script = script,
                        ),
                    ).directory(runtimeDirectory)
                        .redirectErrorStream(false)
                        .redirectOutput(ProcessBuilder.Redirect.to(outputFile))
                        .apply {
                            environment().clear()
                            environment().putAll(
                                ClaudeSandboxLauncher.environment(
                                    runtime,
                                    File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                    githubToken(),
                                ),
                            )
                        }
                        .start()
                }.getOrNull() ?: return null
            if (!process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
                endProcessTree(process)
                return null
            }
            if (process.exitValue() != 0) null else outputFile.readText()
        } catch (error: java.io.IOException) {
            null
        } finally {
            outputFile.delete()
        }
    }

    /**
     * Queries Claude Code's stream-json control requests for the models the signed-in account can
     * use.
     *
     * Runs with `--no-session-persistence`. The `initialize` answer can predate the account fetch
     * and miss account-added models, so after it arrives the process is kept alive and
     * `list_models` is polled a few times over a short settle window; the first answer that differs
     * from `initialize` wins, and if none does, `initialize` is used. Stdin is closed once that
     * window is over (or as soon as a poll settles it) so no turn or session file is created. Hooks
     * and MCP servers stay off (see [ClaudeModels.INITIALIZE_CLI_ARGS]). Returns null when
     * `initialize` fails or is never answered. Never logs raw response lines because the same
     * payload carries the account block.
     */
    private fun fetchModelCatalog(): List<ClaudeModelInfo>? {
        val runtime = installedRuntimeProvider() ?: return null
        if (!ClaudeCodeInstaller.isInstalledIn(runtime.rootfs)) return null
        ClaudeCodeInstaller.ensureDnsPreload(runtime.rootfs)
        val stderrLog = agentStderrLog(runtimeDirectory, "claude-stderr.log")
        val process =
            runCatching {
                ProcessBuilder(
                    ClaudeSandboxLauncher.command(
                        runtime = runtime,
                        workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                        workingDirectory = "/workspace",
                        arguments = ClaudeModels.INITIALIZE_CLI_ARGS,
                        pty = false,
                    ),
                ).directory(runtimeDirectory)
                    .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog))
                    .apply {
                        environment().clear()
                        environment().putAll(
                            ClaudeSandboxLauncher.environment(
                                runtime,
                                File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                githubToken(),
                            ),
                        )
                    }
                    .start()
            }.onFailure { error ->
                Log.w(TAG, "Could not start Claude Code to list models", error)
            }.getOrNull() ?: return null

        var timedOut = false
        val watchdog =
            scope.launch {
                delay(MODEL_LIST_TIMEOUT_MILLIS)
                if (process.isAlive) {
                    timedOut = true
                    // The JVM handle is only the PRoot root; killing it alone leaves the guest
                    // `claude` process alive and still contending with later fetches.
                    runCatching { killProcessTree(process) }
                    process.destroyForcibly()
                }
            }
        return try {
            runCatching {
                process.outputStream.apply {
                    write((ClaudeModels.INITIALIZE_REQUEST_JSON + "\n").toByteArray())
                    flush()
                }
            }.onFailure { error ->
                Log.w(TAG, "Could not send initialize request to Claude Code", error)
                return null
            }
            val reader = process.inputStream.bufferedReader()
            val outcome =
                ClaudeModelListExchange(json).run(
                    scope = scope,
                    readLine = { runCatching { reader.readLine() }.getOrNull() },
                    send = { request ->
                        process.outputStream.apply {
                            write((request + "\n").toByteArray())
                            flush()
                        }
                    },
                    closeInput = { process.outputStream.close() },
                )
            modelsFrom(outcome, timedOut)
        } finally {
            watchdog.cancel()
            runCatching { process.outputStream.close() }
            if (process.isAlive && !process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                runCatching { killProcessTree(process) }
                process.destroyForcibly()
            }
        }
    }

    /** Logs how a lookup ended (never the raw lines) and returns the list it settled on, if any. */
    private fun modelsFrom(
        outcome: ClaudeModelListExchange.Outcome,
        timedOut: Boolean,
    ): List<ClaudeModelInfo>? =
        when (outcome) {
            is ClaudeModelListExchange.Outcome.Models -> {
                val note = outcome.note
                when {
                    note == null -> Unit
                    timedOut -> Log.w(TAG, "Timed out after ${MODEL_LIST_TIMEOUT_MILLIS}ms: $note")
                    else -> Log.w(TAG, note)
                }
                outcome.models
            }
            is ClaudeModelListExchange.Outcome.Failed -> {
                Log.w(TAG, "Claude Code model list failed: ${outcome.reason}")
                null
            }
            ClaudeModelListExchange.Outcome.Ended -> {
                if (timedOut) {
                    Log.w(TAG, "Timed out waiting for Claude Code model list after ${MODEL_LIST_TIMEOUT_MILLIS}ms")
                } else {
                    Log.w(TAG, "Claude Code exited before answering initialize for model list")
                }
                null
            }
        }

    private fun runCommand(
        command: String,
        timeoutSeconds: Long = 30,
    ): LocalRuntimeCommandResult =
        LocalRuntimeCommandRunner(
            runtimeDirectory = runtimeDirectory,
            installedRuntimeProvider = installedRuntimeProvider,
            accessCoordinator = accessCoordinator,
            timeoutSeconds = timeoutSeconds,
        ).runShell(command, timeoutSeconds)

    private companion object {
        const val TAG = "ClaudeCodeRuntime"
        val VERSION = Regex("\\d+\\.\\d+\\.\\d+")

        /** The active sandbox's root, relative to the runtime directory (see LocalRuntimeInstaller). */
        const val ACTIVE_ROOTFS = "environment/rootfs"

        /** Reserved key; no model alias can collide with it. */
        const val CLI_VERSION_KEY = "@cliVersion"

        /** Reserved key in the same file for [workflowsAvailable]; "@" keeps it apart from any alias. */
        const val WORKFLOWS_KEY = "@workflows"
        const val TITLE_PROMPT_LIMIT = 500
        private const val TITLE_SYSTEM_PROMPT = "You name chats. Answer with the title only."
        private const val INTERRUPT_GRACE_MILLIS = 3_000L
        private const val INTERRUPT_POLL_MILLIS = 50L
        private const val CONTROL_TIMEOUT_MILLIS = 10_000L
        const val TITLE_MAX_LENGTH = 60
        const val TITLE_TIMEOUT_SECONDS = 45L

        /** A diff takes longer to read than a first message, on a phone's network. */
        const val COMMIT_MESSAGE_TIMEOUT_SECONDS = 90L

        /** The chat's own model reads the whole conversation before it answers. */
        const val SIDE_QUESTION_TIMEOUT_SECONDS = 180L

        /** How long the reader may take to hand over what the ended process wrote. */
        private const val READER_JOIN_MILLIS = 5_000L
        const val WORKSPACE_COMMAND_TIMEOUT_SECONDS = 60L

        /** As long as `auth status` is given: a slow phone starts PRoot and the CLI in its own time. */
        const val MODEL_LIST_TIMEOUT_MILLIS = 60_000L
        const val INTERRUPTED_TOOL_ERROR = "Claude Code session ended before the tool result was received"

        /** How often a live session's parked permission requests are looked for. */
        const val BRIDGE_POLL_INTERVAL_MILLIS = 250L
    }
}

/**
 * What a side question's model is told on top of Claude Code's own system prompt: the reply is not a
 * step of the task, and it has no tools to take one with.
 */
internal const val SIDE_QUESTION_PROMPT =
    "The user is asking a side question while you work on the task in this conversation. Answer it " +
        "directly and briefly from what the conversation already holds. You have no tools in this " +
        "reply: do not offer to run commands, read files or make changes, and do not carry on with " +
        "the task. If the conversation does not hold the answer, say so."

/**
 * The arguments of a side question: `--fork-session` resumes a copy of the chat's conversation
 * [resumeId] under a new id, and `--no-session-persistence` keeps even that copy off the disk, so
 * the chat's own transcript is never touched. No tools and no MCP servers, so the question can be
 * answered but nothing can be done. [model] is the CLI's name for the chat's model; null leaves the
 * CLI's default. The question comes after `--`, so one that starts with a dash is not read as an
 * option.
 */
internal fun claudeSideQuestionArguments(
    resumeId: String?,
    model: String?,
    question: String,
): List<String> =
    buildList {
        add("--print")
        if (resumeId != null) {
            add("--resume")
            add(resumeId)
            add("--fork-session")
        }
        add("--no-session-persistence")
        add("--tools")
        add("")
        add("--strict-mcp-config")
        model?.let {
            add("--model")
            add(it)
        }
        add("--append-system-prompt")
        add(SIDE_QUESTION_PROMPT)
        add("--")
        add(question)
    }

/** The last line of [text] with something on it, at most [SIDE_DETAIL_LIMIT] characters. */
private fun lastLine(text: String?): String? =
    text?.lineSequence()?.map(String::trim)?.lastOrNull(String::isNotEmpty)?.take(SIDE_DETAIL_LIMIT)

private const val SIDE_DETAIL_LIMIT = 300

/** Streams a subagent's own text and thinking with its `parent_tool_use_id` set. */
internal const val FORWARD_SUBAGENT_TEXT = "--forward-subagent-text"

/** The oldest Claude Code release this app has seen accept [FORWARD_SUBAGENT_TEXT]. */
private val FORWARD_SUBAGENT_TEXT_SINCE = listOf(2, 1, 332)

private val SEMVER = Regex("\\d+\\.\\d+\\.\\d+")

/** True when [version] (as `claude --version` prints it) is known to accept [FORWARD_SUBAGENT_TEXT]. */
internal fun supportsForwardSubagentText(version: String?): Boolean {
    val parts = version?.let { SEMVER.find(it)?.value }?.split('.')?.map(String::toInt) ?: return false
    for (i in FORWARD_SUBAGENT_TEXT_SINCE.indices) {
        if (parts[i] != FORWARD_SUBAGENT_TEXT_SINCE[i]) return parts[i] > FORWARD_SUBAGENT_TEXT_SINCE[i]
    }
    return true
}
