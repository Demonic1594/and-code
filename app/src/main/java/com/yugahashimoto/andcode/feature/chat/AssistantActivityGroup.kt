package com.yugahashimoto.andcode.feature.chat

/**
 * A single row of the chat timeline: a user bubble, assistant body text, or a collapsed run of
 * reasoning/tool/patch parts that the user can expand to inspect.
 *
 * Ids are namespaced by kind so they stay unique as `LazyColumn` keys across the whole transcript;
 * [groupConversationTimeline] additionally suffixes any id the transcript repeats, so a stored
 * transcript that contains the same id twice can never crash the list.
 */
sealed interface TimelineEntry {
    val id: String

    data class UserMessage(
        override val id: String,
        val message: ChatMessage,
    ) : TimelineEntry

    data class Body(
        override val id: String,
        val messageId: String,
        val part: ChatPart.Text,
    ) : TimelineEntry

    data class Image(
        override val id: String,
        val messageId: String,
        val part: ChatPart.Image,
    ) : TimelineEntry

    data class Error(
        override val id: String,
        val part: ChatPart.Error,
    ) : TimelineEntry

    data class Activity(override val id: String, val parts: List<ChatPart>) : TimelineEntry

    /** An inline Claude Code `Task` / `Agent` subagent run surfaced directly in the chat timeline. */
    data class Subagent(
        override val id: String,
        val part: ChatPart.Tool,
        val meta: SubagentMeta.ClaudeRun,
    ) : TimelineEntry

    data class Todo(override val id: String, val todos: List<TodoItem>) : TimelineEntry

    /**
     * The files one finished turn changed, surfaced as a card under its answer instead of only
     * inside the collapsed activity: what an agent edited is the thing you most want to check.
     *
     * One per turn, not per message: OpenCode writes a new assistant message for every model step,
     * so the edits usually land in an earlier message than the answer. [messageId] is the first
     * editing message's; the review screen shows only [files], so a backend that answers with the
     * whole session's diff still shows this turn's files.
     */
    data class Changes(
        override val id: String,
        val messageId: String,
        val files: List<String>,
    ) : TimelineEntry {
        /** The patch the review screen loads: every file of the message, diffed against its turn. */
        val patch: ChatPart.Patch
            get() = ChatPart.Patch(id = id, files = files, messageId = messageId)
    }

    /**
     * Trailing meta row for a finished assistant turn: the clock time the reply landed plus how
     * long the user waited for it, surfaced LINE-style beneath the answer. [reply] is what the
     * reply's action row works with; null for a turn with no text of its own, or one that ended in
     * an error card.
     */
    data class Footer(
        override val id: String,
        val completedAt: Long,
        val durationMs: Long,
        val reply: ReplyContent? = null,
    ) : TimelineEntry
}

/**
 * Compose keys for the detail rows, one per part. A key follows the part's id, not its position, so
 * a row keeps its state when a part ahead of it appears (a blank reasoning part that starts
 * streaming text) (#670). The stream can repeat a part id, so a repeat gets its occurrence count.
 */
internal fun activityPartKeys(parts: List<ChatPart>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return parts.map { part ->
        val occurrence = occurrences[part.id] ?: 0
        occurrences[part.id] = occurrence + 1
        if (occurrence == 0) "activity-part:${part.id}" else "activity-part:${part.id}:$occurrence"
    }
}

/** Broad buckets used to summarise a run of tool calls in one line. */
enum class ToolCategory { COMMAND, READ, EDIT, SUBAGENT, OTHER }

/**
 * Counts per category plus the part that is currently in flight, if any.
 *
 * While a run is still executing we surface the running step by name instead of a count, so the
 * user can see what the agent is doing right now.
 */
data class ActivitySummary(
    val counts: Map<ToolCategory, Int>,
    val reasoningCount: Int,
    val running: ChatPart.Tool?,
    val hasError: Boolean,
) {
    val isEmpty: Boolean
        get() = counts.isEmpty() && reasoningCount == 0
}

/**
 * Flattens the transcript into rows, collapsing consecutive reasoning/tool/patch parts into a
 * single [TimelineEntry.Activity] and keeping body text as its own entry so the narrative order of
 * the answer is preserved.
 *
 * Grouping spans messages on purpose. OpenCode opens a new assistant message per model step, so a
 * turn that calls tools arrives as several messages — `[read, read]`, then `[reasoning, text]`.
 * Grouping inside a single message would leave those as two separate rows even though nothing
 * separates them on screen, which is exactly what a collapsed run is meant to avoid. Only a user
 * message or non-blank body text ends a run.
 *
 * Blank text parts do not split a run: the stream emits an empty text part before the assistant
 * starts writing, and treating it as a separator would break every run into single-step groups.
 *
 * A user message closes everything the previous turn had open (its run, its changes card and its
 * footer), so each turn is grouped on its own ([groupTurn]) and only the ids are made unique across
 * the whole transcript. [TimelineGrouper] relies on that to regroup only the turn that changed.
 */
fun groupConversationTimeline(messages: List<ChatMessage>): List<TimelineEntry> =
    transcriptTurns(messages)
        .flatMap { (from, to) -> groupTurn(messages.subList(from, to), closedByNextPrompt = to < messages.size) }
        .withUniqueIds()

/**
 * Where each turn of [messages] starts and ends, as `[from, to)` ranges: a turn starts at a user
 * message, and whatever comes before the first one is a turn of its own.
 */
internal fun transcriptTurns(messages: List<ChatMessage>): List<Pair<Int, Int>> {
    if (messages.isEmpty()) return emptyList()
    val turns = mutableListOf<Pair<Int, Int>>()
    var start = 0
    for (index in 1 until messages.size) {
        if (messages[index].isUser) {
            turns += start to index
            start = index
        }
    }
    turns += start to messages.size
    return turns
}

/**
 * The rows of one turn: a user message and the assistant messages that answer it, or the assistant
 * messages that come before the first user message. Ids are left as the parts give them; repeats
 * across the transcript are suffixed afterwards ([withUniqueIds]).
 *
 * [closedByNextPrompt] is whether another user message follows this turn: a turn it cut short still
 * shows the changes card it would otherwise hold back while running.
 */
internal fun groupTurn(
    messages: List<ChatMessage>,
    closedByNextPrompt: Boolean,
    /**
     * Whether this turn is still running. Its last message being done is not enough to show the
     * changes card: OpenCode writes a message per model step, so the card came up between two steps
     * and went away again as the next one started.
     */
    running: Boolean = false,
): List<TimelineEntry> {
    val entries = mutableListOf<TimelineEntry>()
    val pending = mutableListOf<ChatPart>()
    var lastUserAt: Long? = null
    var turnStartAt: Long? = null
    var turnCompletedAt: Long? = null
    var turnLastId: String? = null
    // The turn's edits, gathered across all its messages and shown once the turn is over.
    val turnFiles = linkedSetOf<String>()
    var turnPatchMessageId: String? = null
    // Claude Code, Codex and Antigravity send no patch parts: their edits are writing tools naming
    // their files. Those make the card when the turn has no patch of its own, and the review screen
    // diffs them from the turn's snapshots.
    val toolFiles = linkedSetOf<String>()
    var toolMessageId: String? = null
    // Whether the turn's latest message has finished. The turn's own completion time is the max over
    // its messages, and OpenCode completes every step message, so that reads as done after step one.
    var turnLastMessageDone = false
    // The reply the turn's footer carries for its action row.
    val reply = ReplyCollector()

    // Claude Code reuses tool_use call ids (toolu_…) across retries, so two distinct runs can both
    // begin with a part of the same id, and todowrite calls can reuse an id too. Both keep the bare
    // id here; [withUniqueIds] tags each repeat with how many came before it, so LazyColumn keys stay
    // unique, the first group keeps the bare id while its steps stream in, and a dismissed sticky
    // todo bar is not kept hidden for a new todowrite update that reused a prior call's id.
    fun flush() {
        if (pending.isEmpty()) return
        entries += TimelineEntry.Activity("activity:${pending.first().id}", pending.toList())
        pending.clear()
    }

    fun flushTurnFooter() {
        val completed = turnCompletedAt ?: return
        val lastId = turnLastId ?: return
        val start = lastUserAt ?: turnStartAt ?: completed
        entries +=
            TimelineEntry.Footer(
                id = "footer:$lastId",
                completedAt = completed,
                durationMs = (completed - start).coerceAtLeast(0L),
                reply = reply.take(),
            )
        turnStartAt = null
        turnCompletedAt = null
        turnLastId = null
    }

    // A turn still running shows no card yet: its file list would keep growing under the user.
    // A turn the next prompt cut short (no completion time) still shows what it changed.
    fun flushTurnChanges(interrupted: Boolean) {
        val fromPatches = turnPatchMessageId != null
        val messageId = turnPatchMessageId ?: toolMessageId ?: return
        if (!turnLastMessageDone && !interrupted) return
        val files = if (fromPatches) turnFiles.toList() else toolFiles.toList()
        entries += TimelineEntry.Changes("changes:$messageId", messageId, files)
        turnFiles.clear()
        turnPatchMessageId = null
        toolFiles.clear()
        toolMessageId = null
    }

    messages.forEach { message ->
        if (message.isUser) {
            flush()
            flushTurnChanges(interrupted = true)
            flushTurnFooter()
            reply.prompt(message.id)
            lastUserAt = message.timestamp
            entries += TimelineEntry.UserMessage("user:${message.id}", message)
            return@forEach
        }
        if (turnStartAt == null) turnStartAt = message.timestamp
        turnLastId = message.id
        turnLastMessageDone = message.completedAt != null
        reply.message(message)
        message.completedAt?.let { completed ->
            turnCompletedAt = maxOf(turnCompletedAt ?: 0L, completed)
        }
        message.parts.forEach { part ->
            // Blank reasoning carries nothing to expand: the server emits empty reasoning parts
            // (e.g. an initial streaming snapshot, or a reasoning_details-only part whose text
            // lives in state), and showing them produced "Thinking" cards that expanded to
            // nothing. Skip them so they never form an activity group or a detail row.
            if (part is ChatPart.Reasoning && part.text.isBlank()) return@forEach
            when {
                part is ChatPart.Tool && part.name == "todowrite" && part.todos.isNotEmpty() -> {
                    flush()
                    entries += TimelineEntry.Todo("todo:${part.id}", part.todos)
                }
                part is ChatPart.Tool && part.subagent is SubagentMeta.ClaudeRun -> {
                    flush()
                    entries += TimelineEntry.Subagent("subagent:${part.id}", part, part.subagent)
                }
                part is ChatPart.Image -> {
                    flush()
                    entries += TimelineEntry.Image("image:${part.id}", message.id, part)
                }
                part is ChatPart.Error -> {
                    flush()
                    // Footer must trail the error card the way it trails a body text entry.
                    entries += TimelineEntry.Error("error:${part.id}", part)
                    // A run that retries after the error is still going: its card waits for the end.
                    if (!running) flushTurnChanges(interrupted = false)
                    reply.error()
                    flushTurnFooter()
                }
                part !is ChatPart.Text -> {
                    pending += part
                    // The runtimes with snapshots report an edit as a writing tool naming its files.
                    if (part is ChatPart.Tool && part.filePaths.isNotEmpty()) {
                        if (toolMessageId == null) toolMessageId = message.id
                        toolFiles += part.filePaths
                        reply.changedFiles()
                    }
                    if (part is ChatPart.Patch && part.files.isNotEmpty()) {
                        if (turnPatchMessageId == null) turnPatchMessageId = part.messageId
                        turnFiles += part.files
                        reply.changedFiles()
                    }
                }
                part.text.isNotBlank() -> {
                    flush()
                    entries += TimelineEntry.Body("body:${part.id}", message.id, part)
                    reply.text(part.text)
                }
                else -> Unit
            }
        }
    }
    flush()
    if (!running) flushTurnChanges(interrupted = closedByNextPrompt)
    flushTurnFooter()
    return entries
}

/**
 * Suffixes any id the transcript repeats so `LazyColumn` keys stay unique.
 *
 * The first occurrence keeps its bare id; each later one gains `:<occurrence>`. This covers rows
 * that share a part id (retried Claude Code tool runs, reused todowrite ids) and repairs
 * transcripts that already store duplicate ids: a turn killed between persisting the user message
 * and advancing the runtime's step counter replays the same user-message id on the next send (see
 * [TimelineEntry.UserMessage]), and two rows sharing one key crashed the chat the moment it was
 * opened. (Only an original id that itself ends in `:<n>` and repeats could still collide — no
 * runtime produces that shape.)
 */
internal fun List<TimelineEntry>.withUniqueIds(): List<TimelineEntry> = withUniqueIds(mutableMapOf())

/**
 * [withUniqueIds] continuing from [seen], the number of times each id has already appeared earlier
 * in the transcript; [seen] is updated with this list's ids.
 */
internal fun List<TimelineEntry>.withUniqueIds(seen: MutableMap<String, Int>): List<TimelineEntry> =
    map { entry ->
        val occurrence = seen[entry.id] ?: 0
        seen[entry.id] = occurrence + 1
        if (occurrence == 0) entry else entry.repeated(occurrence)
    }

internal fun TimelineEntry.repeated(occurrence: Int): TimelineEntry =
    when (this) {
        is TimelineEntry.UserMessage -> copy(id = "$id:$occurrence")
        is TimelineEntry.Body -> copy(id = "$id:$occurrence")
        is TimelineEntry.Image -> copy(id = "$id:$occurrence")
        is TimelineEntry.Error -> copy(id = "$id:$occurrence")
        is TimelineEntry.Activity -> copy(id = "$id:$occurrence")
        is TimelineEntry.Subagent -> copy(id = "$id:$occurrence")
        is TimelineEntry.Todo -> copy(id = "$id:$occurrence")
        is TimelineEntry.Changes -> copy(id = "$id:$occurrence")
        is TimelineEntry.Footer -> copy(id = "$id:$occurrence")
    }

/**
 * Re-resolves an activity group by id against the current messages.
 *
 * The detail sheet holds only the group id rather than a captured list, so a run that is still
 * executing keeps streaming new steps into the open sheet. Group ids are the id of the run's first
 * part, so they stay stable as the run grows — see [groupConversationTimeline].
 */
fun findActivityParts(
    messages: List<ChatMessage>,
    groupId: String,
): List<ChatPart> =
    groupConversationTimeline(messages)
        .filterIsInstance<TimelineEntry.Activity>()
        .firstOrNull { it.id == groupId }
        ?.parts
        .orEmpty()

/** The most recent `todowrite` entry in the transcript, which both todo surfaces key off. */
fun latestTodoEntry(messages: List<ChatMessage>): TimelineEntry.Todo? =
    groupConversationTimeline(messages).filterIsInstance<TimelineEntry.Todo>().lastOrNull()

fun summarizeActivity(parts: List<ChatPart>): ActivitySummary {
    val counts = mutableMapOf<ToolCategory, Int>()
    var reasoning = 0
    var running: ChatPart.Tool? = null
    var hasError = false

    parts.forEach { part ->
        when (part) {
            is ChatPart.Reasoning -> if (part.text.isNotBlank()) reasoning++
            is ChatPart.Patch -> counts.increment(ToolCategory.EDIT)
            is ChatPart.Tool -> {
                counts.increment(part.name.toToolCategory())
                if (part.status == ToolStatus.ERROR) hasError = true
                if (running == null && (part.status == ToolStatus.RUNNING || part.status == ToolStatus.PENDING)) {
                    running = part
                }
            }
            is ChatPart.Text -> Unit
            is ChatPart.Image -> Unit
            is ChatPart.Error -> Unit
        }
    }
    return ActivitySummary(counts = counts, reasoningCount = reasoning, running = running, hasError = hasError)
}

fun String.toToolCategory(): ToolCategory =
    when (lowercase()) {
        "bash", "shell" -> ToolCategory.COMMAND
        "read", "glob", "grep", "list", "webfetch" -> ToolCategory.READ
        "edit", "write", "patch", "multiedit" -> ToolCategory.EDIT
        "task", "subagent", "agent", "subagentactivity", "collabagenttoolcall", "invoke_subagent" -> ToolCategory.SUBAGENT
        else -> ToolCategory.OTHER
    }

private fun MutableMap<ToolCategory, Int>.increment(category: ToolCategory) {
    this[category] = (this[category] ?: 0) + 1
}
