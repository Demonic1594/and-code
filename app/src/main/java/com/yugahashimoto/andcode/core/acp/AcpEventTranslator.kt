package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionOption
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Translates ACP `session/update` notifications, `session/request_permission` frames, and
 * `elicitation/create` form requests into AndCode's native [OpenCodeEvent] stream so any ACP agent
 * renders identically in `ChatViewModel`.
 */
@Suppress("TooManyFunctions")
class AcpEventTranslator(
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val turns = mutableMapOf<String, TurnBuffer>()
    private val permissionIds = mutableMapOf<String, PendingPermission>()
    private val elicitationRequests = mutableMapOf<String, PendingElicitation>()

    /** Subagent sessions seen so far, with the title last announced for each. */
    private val childSessions = mutableMapOf<String, String?>()

    fun beginTurn(sessionId: String): List<OpenCodeEvent> {
        val messageId =
            synchronized(lock) {
                val id = idGenerator()
                turns[sessionId] = TurnBuffer(messageId = id)
                id
            }
        return listOf(assistantMessageEvent(messageId, sessionId))
    }

    fun translateUpdate(update: AcpSessionUpdate): List<OpenCodeEvent> =
        synchronized(lock) {
            when (update) {
                is AcpSessionUpdate.SessionInfoUpdate -> return translateSessionInfoUpdate(update)
                is AcpSessionUpdate.ChildSession -> return translateChildSession(update)
                is AcpSessionUpdate.UserMessageChunk,
                is AcpSessionUpdate.ModeChanged,
                is AcpSessionUpdate.ConfigOptionUpdate,
                is AcpSessionUpdate.AvailableCommandsUpdate,
                is AcpSessionUpdate.Plan,
                is AcpSessionUpdate.UsageUpdate,
                is AcpSessionUpdate.Unknown,
                -> return emptyList()
                else -> Unit
            }
            val prefix = mutableListOf<OpenCodeEvent>()
            val turn =
                turns[update.sessionId] ?: TurnBuffer(messageId = idGenerator()).also { created ->
                    turns[update.sessionId] = created
                    prefix += assistantMessageEvent(created.messageId, update.sessionId)
                }
            val partEvent =
                when (update) {
                    is AcpSessionUpdate.AgentMessageChunk ->
                        chunkPartEvent(turn, turn.text, update.sessionId, update.text)

                    is AcpSessionUpdate.AgentThoughtChunk ->
                        chunkPartEvent(turn, turn.reasoning, update.sessionId, update.text)

                    is AcpSessionUpdate.ToolCall -> {
                        recordToolCall(turn, update)
                        toolPartEvent(update.sessionId, turn, update.toolCallId)
                    }

                    is AcpSessionUpdate.ToolCallUpdate -> {
                        recordToolUpdate(turn, update)
                        toolPartEvent(update.sessionId, turn, update.toolCallId)
                    }

                    else -> null
                }
            if (partEvent == null) emptyList() else prefix + partEvent
        }

    fun translatePermissionRequest(
        requestId: JsonPrimitive,
        params: JsonObject?,
        permissionId: String = requestKey(requestId),
    ): OpenCodeEvent.PermissionAsked? {
        val sessionId = (params?.get("sessionId") as? JsonPrimitive)?.contentOrNull ?: return null
        val toolCall = params["toolCall"] as? JsonObject
        val title = (toolCall?.get(KEY_TITLE) as? JsonPrimitive)?.contentOrNull ?: "Tool permission"
        val kind = (toolCall?.get("kind") as? JsonPrimitive)?.contentOrNull ?: "tool"
        val options = parsePermissionOptions(params["options"] as? JsonArray)
        synchronized(lock) {
            permissionIds[permissionId] = PendingPermission(requestId = requestId, sessionId = sessionId, options = options)
        }
        return OpenCodeEvent.PermissionAsked(
            PermissionRequest(
                id = permissionId,
                sessionId = sessionId,
                permission = kind,
                patterns = listOf(title),
                canAlwaysAllow = options.isEmpty() || options.any { it.kind == "allow_always" },
            ),
        )
    }

    /** Returns and removes the original JSON-RPC [JsonPrimitive] id for a pending permission prompt. */
    fun takePermissionRequestId(permissionId: String): JsonPrimitive? =
        synchronized(lock) {
            permissionIds.remove(permissionId)?.requestId
        }

    /**
     * Resolves and removes a pending permission prompt, returning its JSON-RPC id paired with the
     * matching ACP `optionId` (or null to cancel).
     */
    fun takePermissionResponse(
        permissionId: String,
        response: PermissionResponse,
    ): Pair<JsonPrimitive, String?>? =
        synchronized(lock) {
            val pending = permissionIds.remove(permissionId) ?: return null
            val targetKind =
                when (response) {
                    PermissionResponse.ONCE -> "allow_once"
                    PermissionResponse.ALWAYS -> "allow_always"
                    PermissionResponse.REJECT -> "reject_once"
                }
            val optionId =
                pending.options.firstOrNull { it.kind == targetKind }?.optionId
                    ?: pending.options.firstOrNull { it.optionId == response.apiValue }?.optionId
                    ?: response.apiValue
            pending.requestId to optionId
        }

    fun translateElicitationRequest(
        requestId: JsonPrimitive,
        params: JsonObject?,
    ): OpenCodeEvent.QuestionAsked? {
        val sessionId = (params?.get("sessionId") as? JsonPrimitive)?.contentOrNull
        val mode = (params?.get("mode") as? JsonPrimitive)?.contentOrNull ?: "form"
        val properties = (params?.get("requestedSchema") as? JsonObject)?.get("properties") as? JsonObject
        if (sessionId == null || mode != "form" || properties == null) return null

        val message = (params["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val fields = parseElicitationFields(properties, fallbackPrompt = message)
        if (fields.isEmpty()) return null

        val key = UUID.randomUUID().toString()
        val request =
            QuestionRequest(
                id = key,
                sessionId = sessionId,
                questions = fields.map { it.prompt },
            )
        synchronized(lock) {
            elicitationRequests[key] = PendingElicitation(requestId = requestId, fields = fields, request = request)
        }
        return OpenCodeEvent.QuestionAsked(request)
    }

    fun pendingQuestions(sessionId: String? = null): List<QuestionRequest> =
        synchronized(lock) {
            elicitationRequests.values
                .map { it.request }
                .filter { sessionId == null || it.sessionId == sessionId }
        }

    /**
     * Removes a pending elicitation request and maps the user's [answers] (one list per prompt) back
     * into the JSON object OpenCode's `requestedSchema` expects.
     */
    fun takeElicitationAnswer(
        questionId: String,
        answers: List<List<String>>,
    ): Pair<JsonPrimitive, JsonObject>? =
        synchronized(lock) {
            val pending = elicitationRequests.remove(questionId) ?: return null
            val content =
                buildJsonObject {
                    pending.fields.forEachIndexed { index, field ->
                        val selected = answers.getOrNull(index).orEmpty().map(String::trim).filter(String::isNotEmpty)
                        if (field.multiple) {
                            val knownValues = mutableListOf<String>()
                            val customValues = mutableListOf<String>()
                            selected.forEach { label ->
                                val mapped = field.labelToConst[label]
                                if (mapped != null) {
                                    knownValues += mapped
                                } else {
                                    customValues += label
                                }
                            }
                            if (knownValues.isNotEmpty() || field.customKey == null) {
                                put(
                                    field.key,
                                    buildJsonArray {
                                        (knownValues + if (field.customKey == null) customValues else emptyList())
                                            .forEach { add(JsonPrimitive(it)) }
                                    },
                                )
                            }
                            if (customValues.isNotEmpty() && field.customKey != null) {
                                put(field.customKey, customValues.joinToString(", "))
                            }
                        } else {
                            val first = selected.firstOrNull().orEmpty()
                            val mapped = field.labelToConst[first]
                            if (mapped != null) {
                                put(field.key, mapped)
                            } else if (field.customKey != null && first.isNotEmpty()) {
                                put(field.customKey, first)
                            } else if (first.isNotEmpty()) {
                                put(field.key, first)
                            }
                        }
                    }
                }
            pending.requestId to content
        }

    fun takeElicitationRejection(questionId: String): JsonPrimitive? =
        synchronized(lock) {
            elicitationRequests.remove(questionId)?.requestId
        }

    fun clearPendingForSession(sessionId: String): List<OpenCodeEvent> =
        synchronized(lock) {
            turns.remove(sessionId)
            val permissions = permissionIds.filterValues { it.sessionId == sessionId }.keys
            val questions = elicitationRequests.filterValues { it.request.sessionId == sessionId }.keys
            permissionIds.keys.removeAll(permissions)
            elicitationRequests.keys.removeAll(questions)
            permissions.map { OpenCodeEvent.PermissionReplied(sessionId, it) } +
                questions.map { OpenCodeEvent.QuestionReplied(sessionId, it) }
        }

    fun endTurn(sessionId: String): List<OpenCodeEvent> {
        synchronized(lock) {
            turns.remove(sessionId)
        }
        return listOf(OpenCodeEvent.SessionIdle(sessionId))
    }

    private fun translateSessionInfoUpdate(update: AcpSessionUpdate.SessionInfoUpdate): List<OpenCodeEvent> {
        val events = mutableListOf<OpenCodeEvent>()
        if (!update.title.isNullOrBlank()) {
            events +=
                OpenCodeEvent.SessionUpdated(
                    OpenCodeSession(
                        id = update.sessionId,
                        title = update.title,
                    ),
                    carriesParent = false,
                )
        }
        when {
            update.retry != null ->
                events +=
                    OpenCodeEvent.SessionStatusChanged(
                        sessionId = update.sessionId,
                        status = "retry",
                        retry = RunRetry(attempt = update.retry.attempt, message = update.retry.message),
                    )
            update.retryCleared ->
                events +=
                    OpenCodeEvent.SessionStatusChanged(
                        sessionId = update.sessionId,
                        status = "busy",
                        retry = null,
                    )
        }
        return events
    }

    /**
     * Appends [chunk] to the current text or reasoning part. Once another part (a tool call, or the
     * other of text and reasoning) came in between, a new part starts, so the chat keeps the order:
     * text, then the tool, then the text after it.
     */
    private fun chunkPartEvent(
        turn: TurnBuffer,
        stream: ChunkStream,
        sessionId: String,
        chunk: String,
    ): OpenCodeEvent.MessagePartUpdated {
        if (turn.lastPart !== stream && stream.builder.isNotEmpty()) {
            stream.segment++
            stream.builder.clear()
        }
        turn.lastPart = stream
        stream.builder.append(chunk)
        val suffix = if (stream.segment == 0) "" else ":${stream.segment}"
        return OpenCodeEvent.MessagePartUpdated(
            OpenCodePart(
                id = "${turn.messageId}:${stream.type}$suffix",
                sessionId = sessionId,
                messageId = turn.messageId,
                type = stream.type,
                text = stream.builder.toString(),
            ),
        )
    }

    private fun assistantMessageEvent(
        messageId: String,
        sessionId: String,
    ): OpenCodeEvent.MessageUpdated =
        OpenCodeEvent.MessageUpdated(
            OpenCodeMessageInfo(id = messageId, sessionId = sessionId, role = "assistant"),
        )

    private fun toolPartEvent(
        sessionId: String,
        turn: TurnBuffer,
        toolCallId: String,
    ): OpenCodeEvent.MessagePartUpdated {
        val title = turn.toolTitles[toolCallId].orEmpty()
        val name = turn.toolNames[toolCallId]
        val acpStatus = turn.toolStatuses[toolCallId] ?: "pending"
        val state =
            buildMap {
                put("status", JsonPrimitive(mapToolStatus(acpStatus)))
                turn.toolInputs[toolCallId]?.let { put("input", it) }
                turn.toolOutputs[toolCallId]?.let { put("output", it) }
                turn.toolMetadata[toolCallId]?.let { put("metadata", it) }
                turn.toolErrors[toolCallId]?.let { put("error", JsonPrimitive(it)) }
                // With the tool's own name known, the title (a shell tool's whole command) is the
                // card's title rather than its name.
                if (name != null && title.isNotBlank()) put(KEY_TITLE, JsonPrimitive(title))
            }
        return OpenCodeEvent.MessagePartUpdated(
            OpenCodePart(
                id = "${turn.messageId}:tool:$toolCallId",
                sessionId = sessionId,
                messageId = turn.messageId,
                type = "tool",
                tool = name ?: title.ifBlank { toolCallId },
                callID = toolCallId,
                state = state,
            ),
        )
    }

    /**
     * A subagent's session: announced once with its parent, so the chat can list and open it, then
     * kept busy while it runs and idle once it ends.
     */
    private fun translateChildSession(update: AcpSessionUpdate.ChildSession): List<OpenCodeEvent> {
        val events = mutableListOf<OpenCodeEvent>()
        val known = update.sessionId in childSessions
        val title = update.title ?: childSessions[update.sessionId]
        if (!known || (update.title != null && update.title != childSessions[update.sessionId])) {
            childSessions[update.sessionId] = title
            val session = OpenCodeSession(id = update.sessionId, parentId = update.parentSessionId, title = title.orEmpty())
            events += if (known) OpenCodeEvent.SessionUpdated(session) else OpenCodeEvent.SessionCreated(session)
        }
        when (update.status) {
            "created", "running" -> events += OpenCodeEvent.SessionStatusChanged(update.sessionId, "busy")
            "completed", "interrupted", "failed" -> {
                turns.remove(update.sessionId)
                events += OpenCodeEvent.SessionStatusChanged(update.sessionId, "idle")
            }
            null -> if (!known) events += OpenCodeEvent.SessionStatusChanged(update.sessionId, "busy")
        }
        return events
    }

    private fun mapToolStatus(acpStatus: String): String =
        when (acpStatus.lowercase()) {
            "in_progress", "running" -> "running"
            "completed", "done" -> "completed"
            "failed", "error", "cancelled" -> "error"
            else -> "pending"
        }

    private fun parsePermissionOptions(raw: JsonArray?): List<AcpPermissionOption> {
        if (raw == null) return emptyList()
        return raw.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val optionId = (obj["optionId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: optionId
            val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull ?: "allow_once"
            AcpPermissionOption(optionId = optionId, name = name, kind = kind)
        }
    }

    private fun parseElicitationFields(
        properties: JsonObject,
        fallbackPrompt: String,
    ): List<ElicitationField> {
        val customKeys =
            properties.keys
                .filter { it.endsWith(CUSTOM_SUFFIX) && it.removeSuffix(CUSTOM_SUFFIX) in properties.keys }
                .toSet()
        return properties.entries.mapNotNull { (key, rawSchema) ->
            val prop = if (key in customKeys) null else rawSchema as? JsonObject
            prop?.let { buildElicitationField(key, it, customKeys, fallbackPrompt) }
        }
    }

    private fun buildElicitationField(
        key: String,
        prop: JsonObject,
        customKeys: Set<String>,
        fallbackPrompt: String,
    ): ElicitationField {
        val type = (prop["type"] as? JsonPrimitive)?.contentOrNull ?: "string"
        val multiple = type == "array"
        val choiceContainer = if (multiple) (prop["items"] as? JsonObject ?: prop) else prop
        val parsedChoices = parseSchemaChoices(choiceContainer)
        val customKey = "${key}$CUSTOM_SUFFIX".takeIf { it in customKeys }
        val title = (prop[KEY_TITLE] as? JsonPrimitive)?.contentOrNull
        val description = (prop["description"] as? JsonPrimitive)?.contentOrNull
        val questionText =
            description?.takeIf(String::isNotBlank)
                ?: title?.takeIf(String::isNotBlank)
                ?: fallbackPrompt.ifBlank { key }
        val prompt =
            QuestionPrompt(
                question = questionText,
                header = title?.takeIf { it != questionText },
                options = parsedChoices.map { QuestionOption(label = it.second, description = it.third) },
                multiple = multiple,
                custom = customKey != null || parsedChoices.isEmpty(),
            )
        val labelToConst = parsedChoices.associate { (constVal, label, _) -> label to constVal }
        return ElicitationField(
            key = key,
            customKey = customKey,
            multiple = multiple,
            prompt = prompt,
            labelToConst = labelToConst,
        )
    }

    /** Returns triples of (constValue, displayLabel, optionalDescription). */
    private fun parseSchemaChoices(container: JsonObject): List<Triple<String, String, String?>> {
        val oneOf = (container["oneOf"] as? JsonArray) ?: (container["anyOf"] as? JsonArray)
        if (oneOf != null) {
            return oneOf.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val constVal = (obj["const"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val label = (obj[KEY_TITLE] as? JsonPrimitive)?.contentOrNull ?: constVal
                val desc = (obj["description"] as? JsonPrimitive)?.contentOrNull
                Triple(constVal, label, desc)
            }
        }
        val enumArr = container["enum"] as? JsonArray ?: return emptyList()
        return enumArr.mapNotNull { el ->
            val value = (el as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            Triple(value, value, null)
        }
    }

    private fun recordToolCall(
        turn: TurnBuffer,
        update: AcpSessionUpdate.ToolCall,
    ) {
        val id = update.toolCallId
        // Only a tool new to the turn ends the text before it; a repeated call for
        // a tool already shown updates its card, so the text keeps going.
        if (id !in turn.toolTitles) turn.lastPart = null
        turn.toolTitles[id] = update.title
        (update.name ?: acpToolNameOfKind(update.kind))?.let { turn.toolNames[id] = it }
        turn.toolStatuses[id] = update.status
        update.rawInput?.let { turn.toolInputs[id] = it }
        update.rawOutput?.let { turn.toolOutputs[id] = it }
        update.metadata?.let { turn.toolMetadata[id] = keepContentDiffs(turn.toolMetadata[id], it) }
        update.error?.let { turn.toolErrors[id] = it }
    }

    private fun recordToolUpdate(
        turn: TurnBuffer,
        update: AcpSessionUpdate.ToolCallUpdate,
    ) {
        val id = update.toolCallId
        if (id !in turn.toolTitles) {
            turn.lastPart = null
            turn.toolTitles[id] = ""
        }
        if (id !in turn.toolNames) {
            acpToolNameOfKind(update.kind)?.let { turn.toolNames[id] = it }
        }
        update.metadata?.let { turn.toolMetadata[id] = keepContentDiffs(turn.toolMetadata[id], it) }
        update.error?.let { turn.toolErrors[id] = it }
        update.title?.let { turn.toolTitles[id] = it }
        // An update may omit the status (a title-only change): keep the last one,
        // so a finished tool does not go back to running.
        turn.toolStatuses[id] = update.status ?: turn.toolStatuses[id] ?: "in_progress"
        update.rawInput?.let { turn.toolInputs[id] = it }
        update.rawOutput?.let { turn.toolOutputs[id] = it }
    }

    private fun requestKey(requestId: JsonPrimitive): String = if (requestId.isString) "s:${requestId.content}" else requestId.content

    private class ChunkStream(
        val type: String,
    ) {
        val builder = StringBuilder()
        var segment = 0
    }

    private class TurnBuffer(
        val messageId: String,
    ) {
        val text = ChunkStream("text")
        val reasoning = ChunkStream("reasoning")
        val toolTitles = mutableMapOf<String, String>()
        val toolNames = mutableMapOf<String, String>()
        val toolMetadata = mutableMapOf<String, JsonObject>()
        val toolErrors = mutableMapOf<String, String>()
        val toolStatuses = mutableMapOf<String, String>()
        val toolInputs = mutableMapOf<String, JsonElement>()
        val toolOutputs = mutableMapOf<String, JsonElement>()

        /** The text or reasoning stream that got the last update; null after a new tool call. */
        var lastPart: ChunkStream? = null
    }

    private data class PendingPermission(
        val requestId: JsonPrimitive,
        val sessionId: String,
        val options: List<AcpPermissionOption>,
    )

    private data class ElicitationField(
        val key: String,
        val customKey: String?,
        val multiple: Boolean,
        val prompt: QuestionPrompt,
        val labelToConst: Map<String, String>,
    )

    private data class PendingElicitation(
        val requestId: JsonPrimitive,
        val fields: List<ElicitationField>,
        val request: QuestionRequest,
    )

    private companion object {
        const val CUSTOM_SUFFIX = "_custom"
        const val KEY_TITLE = "title"
    }
}

/** The usual name for an ACP tool `kind`, for agents that send no tool name of their own. */
internal fun acpToolNameOfKind(kind: String?): String? =
    when (kind?.lowercase()) {
        "execute" -> "bash"
        "read" -> "read"
        "edit" -> "edit"
        "search" -> "grep"
        "fetch" -> "webfetch"
        else -> null
    }

/**
 * [next] metadata for a tool, keeping the edits [previous] recorded from its content when [next]
 * has none: OpenCode sends the before and after texts once, and a later update with fresh metadata
 * must not drop them.
 */
private fun keepContentDiffs(
    previous: JsonObject?,
    next: JsonObject,
): JsonObject {
    val key = AcpProtocolCodec.KEY_CONTENT_DIFFS
    val kept = previous?.get(key) ?: return next
    return if (key in next) next else JsonObject(next + (key to kept))
}
