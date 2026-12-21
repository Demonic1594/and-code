package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import com.yugahashimoto.andcode.core.acp.AcpProtocolCodec
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.util.UnifiedDiff
import com.yugahashimoto.andcode.runtime.local.AgentMessages
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The newer of a reply as streamed here ([live]) and as the transcript has it ([snapshot]). Either
 * can be ahead: the transcript lags the stream, but a stream that died quietly lags the transcript.
 * A finished snapshot is the whole reply. Otherwise each part keeps whichever copy is further on -
 * streamed text only ever grows, so a longer snapshot that starts with the live text is newer, and
 * a tool the snapshot shows finished is done - and parts only one side has are kept.
 *
 * [begunMidway] names live parts whose streaming here began partway through, after the chat was
 * opened ([ChatStreamCache.partsBegunMidway]): their text is the part's end, which continues the
 * snapshot's rather than replacing it.
 */
internal fun fresherReply(
    live: ChatMessage,
    snapshot: ChatMessage,
    begunMidway: Set<String> = emptySet(),
): ChatMessage {
    if (snapshot.completedAt != null) return snapshot
    val livePartsById = live.parts.associateBy { it.id }
    val merged =
        snapshot.parts.map { part ->
            val livePart = livePartsById[part.id]
            when {
                livePart == null -> part
                livePart.id in begunMidway -> continuedPart(livePart, part)
                else -> fresherPart(livePart, part)
            }
        }
    val snapshotIds = snapshot.parts.map { it.id }.toSet()
    return live.copy(parts = merged + live.parts.filter { it.id !in snapshotIds })
}

/** [snapshot] continued by [live], a text or reasoning part that holds only the part's end. */
private fun continuedPart(
    live: ChatPart,
    snapshot: ChatPart,
): ChatPart {
    val liveText = (live as? ChatPart.Text)?.text ?: (live as? ChatPart.Reasoning)?.text ?: return fresherPart(live, snapshot)
    return when (snapshot) {
        is ChatPart.Text -> snapshot.copy(text = continuedText(snapshot.text, liveText))
        // An early delta is kept as text until its part says it was reasoning.
        is ChatPart.Reasoning -> snapshot.copy(text = continuedText(snapshot.text, liveText))
        else -> fresherPart(live, snapshot)
    }
}

/**
 * The text [snapshot] holds the start of and [live] the end of. The two overlap where the snapshot was
 * read after the first of the live deltas arrived. Where it was read after the last of them, the
 * snapshot holds all of [live] and more: that is taken when they barely overlap and [live] is long
 * enough not to be found by chance (repeated lines overlap, and go on from there). Where the snapshot
 * was read before them, the text between is missing until the next read.
 */
internal fun continuedText(
    snapshot: String,
    live: String,
): String {
    if (snapshot.startsWith(live)) return snapshot
    if (live.startsWith(snapshot)) return live
    val overlap = overlap(snapshot, live)
    val heldWhole = overlap < MIN_LIVE_TEXT_FOUND && live.length >= MIN_LIVE_TEXT_FOUND && live in snapshot
    return if (heldWhole) snapshot else snapshot + live.substring(overlap)
}

/** The shortest live text [continuedText] looks for inside the snapshot, and the overlap it trusts over that. */
private const val MIN_LIVE_TEXT_FOUND = 12

/** The length of the longest start of [live] that [snapshot] ends with (a prefix function, so linear). */
private fun overlap(
    snapshot: String,
    live: String,
): Int {
    val joined = live + '\u0000' + snapshot.takeLast(live.length)
    val border = IntArray(joined.length)
    for (index in 1 until joined.length) {
        var length = border[index - 1]
        while (length > 0 && joined[index] != joined[length]) length = border[length - 1]
        if (joined[index] == joined[length]) length++
        border[index] = length
    }
    return minOf(border.last(), live.length)
}

private fun fresherPart(
    live: ChatPart,
    snapshot: ChatPart,
): ChatPart {
    fun ahead(
        liveText: String,
        snapshotText: String,
    ) = snapshotText.length > liveText.length && snapshotText.startsWith(liveText)
    return when {
        live is ChatPart.Text && snapshot is ChatPart.Text -> if (ahead(live.text, snapshot.text)) snapshot else live
        live is ChatPart.Reasoning && snapshot is ChatPart.Reasoning -> if (ahead(live.text, snapshot.text)) snapshot else live
        // An early delta is kept as text until its part says it was reasoning.
        live is ChatPart.Text && snapshot is ChatPart.Reasoning ->
            if (ahead(
                    live.text,
                    snapshot.text,
                )
            ) {
                snapshot
            } else {
                snapshot.copy(text = live.text)
            }
        snapshot is ChatPart.Tool && (snapshot.status == ToolStatus.COMPLETED || snapshot.status == ToolStatus.ERROR) -> snapshot
        else -> live
    }
}

/**
 * This message with the model and agent of [previous], its copy on screen, where the runtime reported
 * none: a prompt keeps what it was sent to, which a retry sends it to again.
 */
private fun ChatMessage.withSendTargetOf(previous: ChatMessage?): ChatMessage =
    if (previous == null) this else copy(model = model ?: previous.model, agent = agent ?: previous.agent)

/**
 * Rebuilds the timeline from the runtime's persisted transcript, keeping what only this client has.
 *
 * [retainIds] names messages streamed here that the transcript may not carry yet. A turn interrupted
 * by a replacement prompt is finalized asynchronously, and some runtimes never persist its partial
 * output at all; reloading wholesale dropped the bubble the user had been reading, so anything
 * listed here survives until the transcript produces its own copy under the same id (which then
 * wins, keeping the two from doubling up).
 *
 * [retainUserIds] names the user's bubbles for prompts the runtime accepted but has not recorded yet
 * (see [ChatUndeliveredPrompts]). Matched by id rather than text, so a prompt that repeats an earlier
 * one ("continue") or carries only an image is kept too. A bubble the transcript's own copy has
 * replaced is not kept twice.
 */
internal fun mergeReloadedMessages(
    reloaded: List<ChatMessage>,
    existing: List<ChatMessage>,
    previewsByFilename: Map<String, Bitmap> = emptyMap(),
    retainIds: Set<String> = emptySet(),
    retainUserIds: Set<String> = emptySet(),
    /**
     * When true, assistant messages already on screen survive a reload that does not carry them,
     * not only those named in [retainIds]. Mid-turn polls and reconnect refetches can read a
     * transcript the runtime is still writing, where a non-empty-but-partial read would otherwise
     * drop bubbles the user has already seen until the next clean load (#652). Reconciling reloads
     * that exist to drop what the backend rejected keep the default false.
     */
    retainMissingAssistant: Boolean = false,
): List<ChatMessage> {
    // Messages carried from another agent (an in-chat agent switch) exist only on this client and
    // stay ahead of everything the new runtime's transcript holds.
    val carried = existing.filter { isCarriedMessageId(it.id) }
    if (reloaded.isEmpty() || carried.isEmpty()) {
        return mergeTranscript(reloaded, existing, previewsByFilename, retainIds, retainUserIds, retainMissingAssistant)
    }
    val rest = existing.filterNot { isCarriedMessageId(it.id) }
    return carried + mergeTranscript(reloaded, rest, previewsByFilename, retainIds, retainUserIds, retainMissingAssistant)
}

@Suppress("LongParameterList")
private fun mergeTranscript(
    reloaded: List<ChatMessage>,
    existing: List<ChatMessage>,
    previewsByFilename: Map<String, Bitmap> = emptyMap(),
    retainIds: Set<String> = emptySet(),
    retainUserIds: Set<String> = emptySet(),
    /**
     * When true, assistant messages already on screen survive a reload that does not carry them,
     * not only those named in [retainIds]. Mid-turn polls and reconnect refetches can read a
     * transcript the runtime is still writing, where a non-empty-but-partial read would otherwise
     * drop bubbles the user has already seen until the next clean load (#652). Reconciling reloads
     * that exist to drop what the backend rejected keep the default false.
     */
    retainMissingAssistant: Boolean = false,
): List<ChatMessage> {
    // Nothing persisted yet means nothing to reconcile against: keeping what is on screen is both
    // correct and what callers did with an empty result before this could ever retain anything.
    if (reloaded.isEmpty()) return existing
    val usedExisting = mutableSetOf<Int>()
    val onScreen = ExistingMessages(existing)
    val merged =
        reloaded.map { message ->
            val existingIndex =
                onScreen.firstById(message.id, usedExisting)
                    ?: if (message.isUser) onScreen.firstUserByText(message.text, usedExisting) else null
            val previous = existingIndex?.let { index -> existing[index].also { usedExisting += index } }
            val reloadedImages = message.attachments.filter { it.mime.startsWith("image/") }
            val reloadedImageNames = reloadedImages.map { it.filename }.toSet()
            // A runtime that echoes the prompt back (Codex) rebuilds the image attachment from the
            // data URL it was sent, under a filename of its own: matching by filename alone would
            // read that image as "missing from the transcript" and append the optimistic copy,
            // showing it twice. The URL is the same bytes either way, so it is the reliable key.
            val reloadedImageUrls = reloadedImages.map { it.url }.toSet()
            val missingImages =
                previous?.attachments.orEmpty().filter {
                    it.mime.startsWith("image/") &&
                        it.filename !in reloadedImageNames &&
                        it.url !in reloadedImageUrls
                }
            val attachments = message.attachments + missingImages
            val previews =
                previous?.imagePreviews.orEmpty().ifEmpty {
                    attachments.mapNotNull { previewsByFilename[it.filename] }
                }
            val updated =
                message.copy(
                    attachments = attachments,
                    imagePreviews = previews,
                    steered = message.steered || previous?.steered == true,
                ).withSendTargetOf(previous)
            // The copy on screen when nothing changed: the timeline regroups only turns whose
            // messages are new instances ([TimelineGrouper]), so a reload that changes nothing
            // regroups nothing.
            if (previous != null && updated == previous) previous else updated
        }.toMutableList()
    insertRetainedAssistantMessages(merged, existing, reloaded, retainIds, retainMissingAssistant)
    retainUnrecordedUserBubbles(merged, existing, reloaded, usedExisting, retainUserIds)
    return merged
}

/**
 * [existing] indexed for [mergeReloadedMessages], so matching a reload of a long chat against what is
 * on screen takes one pass instead of a scan of the whole screen for every reloaded message. Both
 * lookups answer what the scans did: the earliest index not in `used`.
 */
private class ExistingMessages(
    private val existing: List<ChatMessage>,
) {
    private val byId = HashMap<String, ArrayDeque<Int>>()
    private val userByText = HashMap<String, ArrayDeque<Int>>()

    init {
        existing.forEachIndexed { index, message ->
            byId.getOrPut(message.id) { ArrayDeque() }.addLast(index)
            if (message.isUser && (message.text.isNotBlank() || message.attachments.isNotEmpty())) {
                userByText.getOrPut(message.text) { ArrayDeque() }.addLast(index)
            }
        }
    }

    fun firstById(
        id: String,
        used: Set<Int>,
    ): Int? = byId[id]?.firstUnused(used)

    /** A user bubble with [text]; a blank one only when it carries attachments (an image alone). */
    fun firstUserByText(
        text: String,
        used: Set<Int>,
    ): Int? = userByText[text]?.firstUnused(used)

    // An index once used stays used, so it can be dropped for good: each is looked past only once.
    private fun ArrayDeque<Int>.firstUnused(used: Set<Int>): Int? {
        while (isNotEmpty() && first() in used) removeFirst()
        return firstOrNull()
    }
}

/**
 * Puts back the assistant bubbles the reload left out that retention covers: the ones named by
 * [retainIds], plus every missing one when [retainMissingAssistant] is set (#652).
 */
private fun insertRetainedAssistantMessages(
    merged: MutableList<ChatMessage>,
    existing: List<ChatMessage>,
    reloaded: List<ChatMessage>,
    retainIds: Set<String>,
    retainMissingAssistant: Boolean,
) {
    if (retainIds.isEmpty() && !retainMissingAssistant) return
    val reloadedIds = reloaded.map { it.id }.toSet()
    existing
        .asSequence()
        .filter { message ->
            !message.isUser && message.parts.isNotEmpty() &&
                (message.id in retainIds || retainMissingAssistant) && message.id !in reloadedIds
        }
        .forEach { message -> merged.add(retainedReplyIndex(merged, existing, message), message) }
}

/**
 * Where a kept reply goes in [merged]: in the turn of the prompt it answered on screen, ahead of
 * what in that turn came after it, and never before that prompt. Times alone could not place it:
 * a replayed transcript makes its times up, and a reloaded prompt stamped later than the reply
 * put the reply above it, under the previous turn, with the prompt looking gone. With no such
 * prompt in [merged], the reply goes ahead of everything that came after it.
 */
private fun retainedReplyIndex(
    merged: List<ChatMessage>,
    existing: List<ChatMessage>,
    reply: ChatMessage,
): Int {
    val byTime = merged.indexOfFirst { it.timestamp > reply.timestamp }.takeIf { it >= 0 } ?: merged.size
    val position = existing.indexOf(reply)
    val prompt = existing.subList(0, position.coerceAtLeast(0)).lastOrNull { it.isUser } ?: return byTime
    // The prompt's own id first: a later prompt with the same words ("continue") is another turn.
    val anchor =
        merged.indexOfLast { it.isUser && it.id == prompt.id }.takeIf { it >= 0 }
            ?: merged.indexOfLast { it.isUser && it.text == prompt.text }
    if (anchor < 0) return byTime
    val turnEnd = (anchor + 1 until merged.size).firstOrNull { merged[it].isUser } ?: merged.size
    return (anchor + 1 until turnEnd).firstOrNull { merged[it].timestamp > reply.timestamp } ?: turnEnd
}

/**
 * Puts back the user bubbles in [retainUserIds] that the reload left out: prompts sent but not
 * recorded yet. A bubble the reload matched to its own copy ([usedExisting]) is not kept again.
 */
private fun retainUnrecordedUserBubbles(
    merged: MutableList<ChatMessage>,
    existing: List<ChatMessage>,
    reloaded: List<ChatMessage>,
    usedExisting: Set<Int>,
    retainUserIds: Set<String>,
) {
    if (retainUserIds.isEmpty()) return
    val reloadedIds = reloaded.mapTo(mutableSetOf()) { it.id }
    existing
        .withIndex()
        .filter { (index, message) ->
            message.isUser && message.id in retainUserIds && index !in usedExisting && message.id !in reloadedIds
        }
        .forEach { (_, message) ->
            // Sent before the reply it is sitting behind finished, so it keeps that place rather
            // than jumping to the bottom of a timeline it did not take part in yet.
            val index = merged.indexOfFirst { it.timestamp > message.timestamp }
            if (index >= 0) {
                merged.add(index, message)
            } else {
                merged.add(message)
            }
        }
}

internal const val MAX_TOOL_OUTPUT_CHARS = 4000

internal fun OpenCodePart.toChatPart(messageId: String): ChatPart? {
    val partId = id ?: return null
    val stateMap = state.orEmpty()
    return when (type) {
        // The first prompt after an agent switch also carries the handoff block; the bubble shows the words only.
        "text" -> ChatPart.Text(partId, stripHandoffContext(text.orEmpty()), asyncQuestions)
        "reasoning" -> ChatPart.Reasoning(partId, extractReasoningText(text, stateMap))
        "file", "image" -> {
            val partUrl = url.orEmpty()
            val partMime = imageMime(mime, partUrl)
            if (partMime != null && partUrl.isNotBlank()) {
                ChatPart.Image(id = partId, mime = partMime, url = partUrl, filename = filename)
            } else {
                null
            }
        }
        "tool" -> {
            agentMessage(stateMap)?.let { return ChatPart.Text(partId, it) }
            val inputText = formatToolInput(stateMap["input"])
            val rawOutput = stateMap["output"]?.jsonPrimitiveOrNull()
            val truncated = rawOutput != null && rawOutput.length > MAX_TOOL_OUTPUT_CHARS
            val toolName = tool ?: "tool"
            val parsedTodos = if (toolName == "todowrite") parseTodosFromInput(stateMap["input"]) else emptyList()
            val status = parseToolStatus(stateMap["status"]?.jsonPrimitiveOrNull())
            // A write that failed left no file to show, so it names none for the artifact list.
            val writtenFiles = if (status != ToolStatus.ERROR) writtenFilePaths(toolName, stateMap["input"]) else emptyList()
            val boundedOutput = if (truncated) rawOutput?.takeLast(MAX_TOOL_OUTPUT_CHARS) else rawOutput
            val errorText = stateMap["error"]?.jsonPrimitiveOrNull()
            val subagent =
                parseSubagentMeta(
                    partId = partId,
                    toolName = toolName,
                    state = stateMap,
                    status = status,
                    output = boundedOutput,
                    error = errorText,
                )
            ChatPart.Tool(
                id = partId,
                name = toolName,
                status = status,
                title =
                    stateMap["title"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                        ?: subagent?.displayTitle
                        ?: inputText?.lineSequence()?.firstOrNull(),
                input = inputText,
                output = boundedOutput,
                outputTruncated = truncated,
                error = errorText,
                todos = parsedTodos,
                filePaths = writtenFiles,
                subagent = subagent,
                edits = toolEdits(status, toolName, stateMap, rawOutput),
            )
        }
        "patch" -> ChatPart.Patch(partId, extractPatchFiles(stateMap), messageId)
        else -> null
    }
}

/**
 * Reasoning text is normally the part's top-level `text`, but some servers and OpenAI-compatible
 * providers persist it under `state` instead (e.g. `state.reasoningDetails[*].text`) while leaving
 * the top level empty. Without this fallback every such part rendered as a "Thinking" card that
 * showed nothing when expanded.
 */
internal fun extractReasoningText(
    topLevelText: String?,
    state: Map<String, JsonElement>,
): String {
    if (!topLevelText.isNullOrBlank()) return topLevelText
    state["text"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    state["content"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    state["reasoning"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    for (key in listOf("reasoningDetails", "reasoning_details", "details")) {
        extractReasoningDetailsText(state[key])?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return ""
}

private fun extractReasoningDetailsText(element: JsonElement?): String? {
    val array = element as? JsonArray ?: return null
    val texts =
        array.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            obj["text"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                ?: obj["content"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                ?: obj["summary"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
        }
    return texts.joinToString("").takeIf { it.isNotBlank() }
}

/** Image-producing tools do not consistently include a MIME field in their file parts. */
internal fun imageMime(
    declaredMime: String?,
    url: String,
): String? {
    declaredMime?.takeIf { it.startsWith("image/") }?.let { return it }
    // A data URL has no file extension to read: the payload is base64, and looking for one inside it
    // copied the whole payload (see dataImageMime).
    if (url.startsWith("data:")) return dataImageMime(url)
    val extension = url.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()
    return when (extension) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        else -> null
    }
}

/**
 * Appends the message-level error reported by the runtime when the turn itself carries no error
 * part. A failed provider request is persisted with the error on the message (`info.error`) and
 * often nothing else, so without this the transcript would silently drop the failed turn.
 *
 * User-initiated aborts are excluded: OpenCode records them as `MessageAbortedError`, and stopping
 * a turn is not a failure the chat should flag red.
 */
internal fun List<ChatPart>.withMessageError(
    messageId: String,
    error: OpenCodeMessageError?,
): List<ChatPart> {
    if (error == null || error.isAbort) return this
    val message = error.message ?: return this
    if (any { it is ChatPart.Error }) return this
    return this + ChatPart.Error("$messageId-error", message)
}

private fun JsonElement.jsonPrimitiveOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull ?: (this as? JsonPrimitive)?.content

/**
 * The text of the agent's mid-turn message to the user ([AgentMessages]), shown as the agent's own
 * words where it sent them rather than as a tool card. A call that failed stays a tool card, so its
 * error shows.
 */
private fun OpenCodePart.agentMessage(state: Map<String, JsonElement>): String? {
    val message = AgentMessages.messageText(tool, state["input"]) ?: return null
    return message.takeUnless { AgentMessages.failed(state["status"]?.jsonPrimitiveOrNull()) }
}

/**
 * [toChatPart] of a part that may stand for more than one thing. Code Mode's `execute` can send the
 * user a message in the model's own code ([AgentMessages.nestedCalls]): where that is all it did, the
 * message is the agent's text in place of the card, as for a call of the message tool itself; where
 * it called other tools too, or failed after the message went, the text comes first, under an id of
 * its own, and the card stays. A call of it that failed is left to the card.
 */
internal fun OpenCodePart.toChatParts(messageId: String): List<ChatPart> {
    val card = toChatPart(messageId) ?: return emptyList()
    val calls = AgentMessages.nestedCalls(state.orEmpty()).takeIf { type == "tool" && card is ChatPart.Tool } ?: return listOf(card)
    val sent = calls.filterNot { it.failed }.mapNotNull { AgentMessages.messageText(it.tool, it.input) }
    if (sent.isEmpty()) return listOf(card)
    val onlyMessages = calls.all { AgentMessages.isMessageTool(it.tool) } && (card as ChatPart.Tool).status != ToolStatus.ERROR
    // The card's own id for the first text where the card goes: the streamed card becomes the text in its place.
    val firstId = if (onlyMessages) card.id else "${card.id}-1"
    val texts = sent.mapIndexed { index, text -> ChatPart.Text(if (index == 0) firstId else "${card.id}-${index + 1}", text) }
    return if (onlyMessages) texts else texts + card
}

internal fun parseToolStatus(value: String?): ToolStatus =
    when (value) {
        "pending" -> ToolStatus.PENDING
        "running" -> ToolStatus.RUNNING
        "completed" -> ToolStatus.COMPLETED
        "error" -> ToolStatus.ERROR
        else -> ToolStatus.UNKNOWN
    }

private fun formatToolInput(input: JsonElement?): String? {
    val obj = input as? JsonObject ?: return null
    if (obj.isEmpty()) return null
    obj["command"]?.jsonPrimitiveOrNull()?.let { return it }
    obj["filePath"]?.jsonPrimitiveOrNull()?.let { path ->
        val extra = obj.entries.filterNot { it.key == "filePath" }
        return if (extra.isEmpty()) {
            path
        } else {
            path + "\n" + extra.joinToString("\n") { (key, value) -> "$key: ${value.jsonPrimitiveOrNull() ?: value}" }
        }
    }
    return obj.entries.joinToString("\n") { (key, value) -> "$key: ${value.jsonPrimitiveOrNull() ?: value}" }
}

private fun parseTodosFromInput(input: JsonElement?): List<TodoItem> {
    val obj = input as? JsonObject ?: return emptyList()
    val todosArray = obj["todos"] as? JsonArray ?: return emptyList()
    return todosArray.mapNotNull { element ->
        val todoObj = element as? JsonObject ?: return@mapNotNull null
        TodoItem(
            content = todoObj["content"]?.jsonPrimitiveOrNull() ?: return@mapNotNull null,
            status = todoObj["status"]?.jsonPrimitiveOrNull() ?: "pending",
            priority = todoObj["priority"]?.jsonPrimitiveOrNull() ?: "medium",
        )
    }
}

private fun extractPatchFiles(state: Map<String, JsonElement>): List<String> {
    return when (val files = state["files"]) {
        is JsonArray ->
            files.mapNotNull { entry ->
                when (entry) {
                    is JsonPrimitive -> entry.content
                    is JsonObject ->
                        entry["path"]?.jsonPrimitiveOrNull()
                            ?: entry["file"]?.jsonPrimitiveOrNull()
                            ?: entry["filename"]?.jsonPrimitiveOrNull()
                    else -> null
                }
            }
        is Map<*, *> -> files.keys.mapNotNull { it?.toString() }
        else -> emptyList()
    }
}

/**
 * The chat's view of one message from the runtime's transcript: its parts, the files it carries as
 * attachments, and its times. Null when it has nothing to show. Which messages are wanted at all
 * (not those a rewind dropped) is the caller's business.
 */
internal fun toChatMessage(message: OpenCodeMessage): ChatMessage? {
    val parts = message.parts.flatMap { it.toChatParts(message.info.id) }.withMessageError(message.info.id, message.info.error)
    val attachments =
        message.parts.mapNotNull { part ->
            if (part.type != "file") return@mapNotNull null
            PromptAttachment(
                filename = part.filename ?: "attachment",
                mime = part.mime ?: "application/octet-stream",
                url = part.url ?: "",
            )
        }
    if (parts.isEmpty() && attachments.isEmpty()) return null
    return ChatMessage(
        id = message.info.id,
        isUser = message.info.role == "user",
        parts = parts,
        attachments = attachments,
        timestamp = message.info.time.created,
        completedAt = message.info.time.completed,
        isStreaming = false,
        model = message.info.effectiveModel,
        agent = message.info.agent,
        tokens = message.info.tokens,
        costUsd = message.info.cost,
    )
}

/** The edits a tool made: those it reported, else for a finished write the file it wrote. None for a failed tool. */
private fun toolEdits(
    status: ToolStatus,
    toolName: String,
    state: Map<String, JsonElement>,
    output: String?,
): List<OpenCodeFileChange> =
    when (status) {
        ToolStatus.ERROR -> emptyList()
        ToolStatus.COMPLETED -> contentEdits(state["metadata"]).ifEmpty { writtenEdits(toolName, state["input"], output) }
        else -> contentEdits(state["metadata"])
    }

/**
 * The file a write tool made, as a patch built from its input, for a write that reported no diff:
 * OpenCode 2.x sends none for its `write` tool. A file the tool says it created is all new lines.
 * One it overwrote is the file as written, all lines added, since the input has no earlier text;
 * it is marked [WRITTEN_WHOLE] so the review screen takes it only when nothing else has the file.
 */
private fun writtenEdits(
    toolName: String,
    input: JsonElement?,
    output: String?,
): List<OpenCodeFileChange> {
    val args = (input as? JsonObject)?.takeIf { toolName.lowercase() in WRITING_TOOLS }
    val content = (args?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val path = args?.let { toolFilePaths(it).singleOrNull() }
    val patch = if (content != null && path != null) UnifiedDiff.of(path, null, content) else null
    if (patch == null) return emptyList()
    // OpenCode says "Created file successfully", Claude Code "File created successfully".
    val said = output?.trimStart().orEmpty()
    val created = said.startsWith("Created file") || said.startsWith("File created")
    return listOf(
        OpenCodeFileChange(
            file = path,
            patch = patch,
            // The content's own lines: counting the patch's `+` lines would skip one starting `++`.
            added = content.orEmpty().removeSuffix("\n").split('\n').size,
            status = if (created) "added" else WRITTEN_WHOLE,
        ),
    )
}

/** The status of a change [writtenEdits] made from an overwrite: the file as written, not a diff. */
internal const val WRITTEN_WHOLE = "andcode-written-whole"

/** The edits a tool's metadata carries as patches (see [AcpProtocolCodec.KEY_CONTENT_DIFFS]). */
private fun contentEdits(metadata: JsonElement?): List<OpenCodeFileChange> =
    ((metadata as? JsonObject)?.get(AcpProtocolCodec.KEY_CONTENT_DIFFS) as? JsonArray).orEmpty().mapNotNull { item ->
        val edit = item as? JsonObject ?: return@mapNotNull null
        val path = (edit["path"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val patch = (edit["patch"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val lines = patch.lineSequence().filterNot { it.startsWith("+++") || it.startsWith("---") }.toList()
        OpenCodeFileChange(
            file = path,
            patch = patch,
            added = lines.count { it.startsWith('+') },
            removed = lines.count { it.startsWith('-') },
        )
    }
