package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.SessionApproval
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.json.JSONObject
import org.junit.Assert.assertTrue

/** Runs [block], which must be refused, and returns the reason the agent is given. */
internal suspend fun refusalOf(block: suspend () -> JSONObject): String {
    val error = runCatching { block() }.exceptionOrNull()
    assertTrue("expected a refusal but got $error", error is AgentChatRefused)
    return error?.message.orEmpty()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.fixture(): AgentChatFixture {
    val opencode = FakeTarget("local-android", LocalAgent.OPEN_CODE)
    val claude = FakeTarget("claude-code-local", LocalAgent.CLAUDE_CODE)
    val registry =
        RuntimeRegistry(
            store = FakeStore("local-android"),
            localTarget = opencode,
            additionalTargets = listOf(claude),
            remoteFactory = { error("unused") },
        )
    val access = FakeAccess()
    val activity = FakeActivity()
    val notifier = FakeNotifier()
    val listed =
        mutableListOf(
            RuntimeSessionRef("local-android", LocalAgent.OPEN_CODE, OpenCodeSession(id = "ses_a", title = "Fix login")),
            RuntimeSessionRef(
                "claude-code-local",
                LocalAgent.CLAUDE_CODE,
                OpenCodeSession(id = "c1", title = "Write docs", directory = "/workspace/app"),
            ),
            RuntimeSessionRef(
                "claude-code-local",
                LocalAgent.CLAUDE_CODE,
                OpenCodeSession(id = "c2", title = "Child", parentId = "c1"),
            ),
            RuntimeSessionRef("claude-code-local", LocalAgent.CLAUDE_CODE, OpenCodeSession(id = "c3", title = "Private")),
            RuntimeSessionRef("remote-1", null, OpenCodeSession(id = "r1", title = "On the PC")),
        )
    val fixture = AgentChatFixture(access, activity, notifier, opencode, claude, registry, FakeCatalog(listed))
    fixture.service =
        AgentChatService(
            registry = registry,
            catalog = fixture.catalog,
            activity = activity,
            access = access,
            notifier = notifier,
            card = AgentChatCardText.English,
            agentText = AgentChatAgentText.English,
            // What outlives a call (the approval's wait, the watch on a turn) must not hold the test open.
            scope = backgroundScope,
            timing = AgentChatTiming(now = { testScheduler.currentTime }),
        )
    return fixture
}

internal fun said(
    id: String,
    role: String,
    text: String,
    completed: Long? = null,
    agent: String? = null,
    model: OpenCodeModelReference? = null,
): OpenCodeMessage =
    OpenCodeMessage(
        info =
            OpenCodeMessageInfo(
                id = id,
                sessionId = "c1",
                role = role,
                time = OpenCodeTime(completed = completed),
                agent = agent,
                model = model,
            ),
        parts = listOf(OpenCodePart(type = "text", text = text)),
    )

internal class AgentChatFixture(
    val access: FakeAccess,
    val activity: FakeActivity,
    val notifier: FakeNotifier,
    val opencode: FakeTarget,
    val claude: FakeTarget,
    val registry: RuntimeRegistry,
    val catalog: FakeCatalog,
) {
    lateinit var service: AgentChatService

    /** How often the service found the list behind and asked for a new one. */
    val refreshes: Int get() = catalog.refreshes

    /** The one approval waiting for the user. */
    val raised: PermissionRequest get() = activity.raised.values.single()

    fun call(
        op: String,
        args: JSONObject = JSONObject(),
        chat: String? = "ses_a",
        caller: String? = null,
    ): JSONObject =
        JSONObject()
            .put("op", op)
            .put("args", args)
            .put("chat", chat ?: JSONObject.NULL)
            .put("caller", caller ?: JSONObject.NULL)

    fun read(
        sessionId: String = "c1",
        runtimeId: String = "claude-code-local",
    ): JSONObject = call("read", JSONObject().put("runtimeId", runtimeId).put("sessionId", sessionId))

    fun send(
        text: String = "Which file holds the parser?",
        waitForReply: Boolean? = null,
        timeoutSeconds: Int? = null,
        whenBusy: String? = null,
    ): JSONObject = call("send", sendArgs(text, waitForReply, timeoutSeconds, whenBusy))

    fun sendArgs(
        text: String = "Which file holds the parser?",
        waitForReply: Boolean? = null,
        timeoutSeconds: Int? = null,
        whenBusy: String? = null,
    ): JSONObject =
        JSONObject()
            .put("runtimeId", "claude-code-local")
            .put("sessionId", "c1")
            .put("message", text)
            .apply {
                if (waitForReply != null) put("waitForReply", waitForReply)
                if (timeoutSeconds != null) put("timeoutSeconds", timeoutSeconds)
                if (whenBusy != null) put("whenBusy", whenBusy)
            }

    fun waitFor(sessionId: String): JSONObject =
        call("wait", JSONObject().put("runtimeId", "claude-code-local").put("sessionId", sessionId))

    /** `session_ask`, about Claude Code's chat `c1` unless [args] says another chat ([askArgs]). */
    fun ask(
        question: String = "Where is the parser?",
        args: JSONObject = askArgs(question),
    ): JSONObject = call("ask", args.put("timeoutSeconds", 5))

    fun askArgs(
        question: String,
        on: String = "claude-code-local",
        chat: String = "c1",
    ): JSONObject =
        JSONObject()
            .put("runtimeId", on)
            .put("sessionId", chat)
            .put("question", question)

    fun waitForApproval(approvalId: String): JSONObject = call("wait", JSONObject().put("approvalId", approvalId))

    fun waitArgs(
        sessionId: String,
        ticket: String? = null,
    ): JSONObject =
        JSONObject()
            .put("runtimeId", "claude-code-local")
            .put("sessionId", sessionId)
            .put("ticket", ticket ?: JSONObject.NULL)
}

/** The chats the app lists, and a count of the times the service asked for them again. */
internal class FakeCatalog(
    val listed: MutableList<RuntimeSessionRef>,
) : AgentChatCatalog {
    var refreshes = 0

    override fun sessions(): List<RuntimeSessionRef> = listed.toList()

    override fun refresh() {
        refreshes++
    }
}

internal class FakeStore(
    override var selectedRuntimeId: String?,
) : RuntimeConnectionStore {
    override fun connections(): List<ConnectionProfile> = emptyList()

    override fun upsertConnection(profile: ConnectionProfile) = Unit

    override fun deleteConnection(id: String) = Unit
}

internal class FakeAccess(
    override var enabled: Boolean = true,
    override var maxHops: Int = AgentChatLimits.DEFAULT_MAX_HOPS,
) : AgentChatAccessStore {
    val stored = mutableMapOf<String, AgentChatGrants>()

    override fun grants(
        runtimeId: String,
        sessionId: String,
    ): AgentChatGrants = stored["$runtimeId/$sessionId"] ?: AgentChatGrants.ASKING

    override fun grant(
        runtimeId: String,
        sessionId: String,
        grant: AgentChatGrant,
    ) {
        val current = grants(runtimeId, sessionId)
        stored["$runtimeId/$sessionId"] =
            current.copy(read = current.read || grant == AgentChatGrant.READ, send = current.send || grant == AgentChatGrant.SEND)
    }

    /** The user's own choice from the Tools panel, by default for Claude Code's chat `c1`. */
    fun allow(
        vararg grants: AgentChatGrant,
        on: String = "claude-code-local",
        chat: String = "c1",
    ) {
        stored["$on/$chat"] = AgentChatGrants(read = AgentChatGrant.READ in grants, send = AgentChatGrant.SEND in grants)
    }

    fun block(
        runtimeId: String,
        sessionId: String,
    ) {
        stored["$runtimeId/$sessionId"] = AgentChatGrants(blocked = true)
    }
}

internal class FakeActivity : AgentChatActivity {
    val raised = LinkedHashMap<String, PermissionRequest>()
    val raisedWith = mutableListOf<Pair<String?, String>>()
    val running = mutableSetOf<String>()
    val finished = mutableListOf<Pair<String, Boolean>>()

    /** Each turn recorded as running, with the runtime it was recorded on. */
    val runningOn = mutableListOf<Pair<String, String?>>()

    override suspend fun raisePermission(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    ) {
        raised[request.id] = request
        raisedWith += title to runtimeId
    }

    override fun resolvePermission(permissionId: String) {
        raised.remove(permissionId)
    }

    override fun isRunning(sessionId: String): Boolean = sessionId in running

    override fun markRunning(
        sessionId: String,
        runtimeId: String?,
    ) {
        running += sessionId
        runningOn += sessionId to runtimeId
    }

    override fun markFinished(
        sessionId: String,
        unread: Boolean,
    ) {
        running -= sessionId
        finished += sessionId to unread
    }
}

internal class FakeNotifier : AgentChatNotifier {
    val permissions = mutableListOf<String>()
    val questions = mutableListOf<String>()

    /** Each session whose turn ended, to whether it ended well. */
    val finishes = mutableListOf<Pair<String, Boolean>>()

    override fun asked(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    ) {
        permissions += request.id
    }

    override fun asked(
        request: QuestionRequest,
        title: String?,
        runtimeId: String,
    ) {
        questions += request.id
    }

    override fun finished(
        sessionId: String,
        title: String?,
        runtimeId: String,
    ) {
        finishes += sessionId to true
    }

    override fun failed(
        sessionId: String,
        message: String?,
        runtimeId: String,
    ) {
        finishes += sessionId to false
    }
}

internal class FakeTarget(
    override val id: String,
    override val agent: LocalAgent?,
) : RuntimeTarget {
    override val type: RuntimeType = RuntimeType.LOCAL
    override val displayName: String = id
    override val kind: BackendKind = BackendKind.LOCAL
    override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected("1.0"))
    override var sessionApproval: SessionApproval = SessionApproval.ASKS
    override var capabilities: RuntimeCapabilities = RuntimeCapabilities()

    val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 64)
    val prompts = mutableListOf<Pair<String, PromptRequest>>()
    val created = mutableListOf<Pair<String?, String?>>()
    var messages: List<OpenCodeMessage> = emptyList()
    var busy: Set<String>? = null
    var failSends = false

    /** A send cancelled from within the runtime's call, as a call's timeout does; the watcher that sent it lives on. */
    var cancelSends = false

    /** Called each time the runtime is asked which of its chats are running, as the app reads whether a chat is free. */
    var onBusyRead: () -> Unit = {}

    /** What a side question about a session answers; a gate holds the answer, as one still coming would. */
    var asideAnswer = "The parser is in Parser.kt"
    var asideFailure: Exception? = null
    var asideGate: CompletableDeferred<Unit>? = null
    val asides = mutableListOf<Pair<String, String>>()

    /** What connecting ends in where it fails; success otherwise. */
    var connectionFailure: Exception? = null

    override suspend fun connect(): Result<OpenCodeHealth> =
        connectionFailure?.let { Result.failure(it) } ?: Result.success(OpenCodeHealth(true, "1.0"))

    override fun disconnect() = Unit

    override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

    /** As the on-device OpenCode: says it can be asked beside a chat only once a listing has brought it up. */
    var asksAsideOnceListed = false

    /** What a listing ends in where it fails, as one does of an agent that is not there. */
    var listingFailure: Exception? = null

    /** Where set, a listing waits for it, as one does of an agent that is still starting. */
    var listingGate: CompletableDeferred<Unit>? = null

    /** How many times the app asked it for its chats. */
    var listings = 0

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> {
        listings += 1
        listingFailure?.let { throw it }
        listingGate?.await()
        if (asksAsideOnceListed) capabilities = capabilities.copy(sideQuestions = true)
        return emptyList()
    }

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        created += title to directory
        return OpenCodeSession(id = "new-${created.size}", title = title.orEmpty(), directory = directory)
    }

    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = messages

    override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

    override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

    override suspend fun listWorkspaces(): List<WorkspaceRef> = listOf(WorkspaceRef("/workspace/app", "app", "/workspace/app"))

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        prompts += sessionId to request
        if (failSends) error("send failed")
        if (cancelSends) throw CancellationException("the call timed out")
    }

    /** Whether a running turn takes a steered message now; false stands for the moment such a turn is ending. */
    var takesSteers = true

    override fun prepareSteer(
        sessionId: String,
        request: PromptRequest,
    ): (suspend () -> Unit)? = if (takesSteers) super.prepareSteer(sessionId, request) else null

    override suspend fun askAside(
        sessionId: String,
        question: String,
    ): String {
        asides += sessionId to question
        asideGate?.await()
        asideFailure?.let { throw it }
        return asideAnswer
    }

    override suspend fun abortSession(sessionId: String): Boolean = true

    override suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = true

    override suspend fun busySessionIds(directory: String?): Set<String>? {
        onBusyRead()
        return busy
    }

    override fun events(): Flow<OpenCodeEvent> = events
}
