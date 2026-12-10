# Splitting ChatViewModel.kt (2026-11-14)

Status: **done**. Steps 1 to 13 below were the first half; the pieces listed at the end followed,
one PR each: transient recovery, the subagent view, held prompts, the stream cache, the turn end,
session opening, live resume and the send path.
`ChatViewModel.kt` was 3,985 lines, more than twice the next largest file. The first half took it
to 2,319; with the features added and the pieces moved since, it is 1,719 now.
Every chat feature lands in it and most PRs conflict there. The Nov 9 checkup
(`2026-11-09-app-checkup.md`, "Left on purpose") left it until a change needed it; this is that
change. It is a refactor with no change for the user: the screens keep the same API, the state
stays the same, and the existing tests pass unchanged.

This PR aims to cut the file roughly in half, not to finish the job. What is left is listed at the
end.

## Rules for every step

- **Moves, not rewrites.** Code moves with its comments, names and statement order. A view model
  method the screens call stays on the view model, as a one-line call to the helper that now holds
  the body.
- **Plain helpers.** Each piece becomes an `internal` class, or top-level functions, in
  `feature/chat`. A class takes what it needs: the backend, the view model's own
  `MutableStateFlow<ChatUiState>`, `viewModelScope`, and the callbacks it reports through. No
  inheritance, no new framework, no new dependencies. The helpers are built inside `ChatViewModel`
  from its own constructor parameters, so `AndCodeApp` and the Koin module are untouched.
- **Same scope, same dispatcher.** A helper launches on the `viewModelScope` it is given, never a
  scope of its own. Cancelling the view model's scope still cancels everything; the stall tests
  rely on this (`stopCatchingUp()` cancels `viewModelScope`).
- **Same update order.** A helper updates the shared `MutableStateFlow` in the same places, in the
  same order, as the code it came from, and the view model calls the helper at the same point the
  code used to run. Where `init` launched a collector, `init` still launches it at the same point,
  through the helper, so collectors still start in the same order.
- **Tests are the contract.** No assertion changes. Logic that had no direct test gets a focused
  one when it is extracted.
- **detekt.** A moved finding keeps its baseline entry under its new ID. New code is written
  within the limits and adds no entries. Entries for findings that are gone are removed.
- **Each commit is green** on spotless, the unit tests, lint and the detekt CLI step.

## What is in the file

Top level, outside the class (about 770 lines):

| Piece | Lines | Notes |
| --- | --- | --- |
| State types: `ChatUiState`, `ChatMessage`, `ChatPart`, `ToolStatus`, `TodoItem`, `FileRestore`, `PatchDiffState`, `ParentSessionRef`, `QueuedPromptView`, `QueuedPromptActions` | ~280 | Used by every screen. No logic beyond `visibleMessages` and `text`. |
| Transcript mapping: `OpenCodePart.toChatPart` and its JSON helpers, `extractReasoningText`, `imageMime`, `withMessageError` | ~180 | Pure. `imageMime` is also used by the Codex parser and the message views. |
| Transcript merging: `mergeReloadedMessages`, `fresherReply` | ~110 | Pure, tested directly. |
| Attachment index helpers: `previewIndexForAttachment`, `attachmentIndexForPreview` | ~25 | Pure, tested directly. |
| Question answer helpers: `PendingQuestionUi`, `updateQuestionAnswerSelection`, `sanitizeQuestionAnswer` | ~90 | Pure. |
| `codexServiceTier`, timing constants, `QueuedPrompt`, `ContextReading` | ~100 | |

Inside `ChatViewModel` (about 3,150 lines), by responsibility:

| Responsibility | Main members | Shared state it touches |
| --- | --- | --- |
| Wiring (`init`) | event collection, health probe, foreground re-read, catch-up loop, connection monitor, stall watchdog, run-state reporting, queue view | launches everything on `viewModelScope` |
| Sending | `send`, `sendSlashCommand`, the post-send poll, `matchSlashCommand`, `turnFinished` | almost everything: `runGeneration`, `streamedParts`, `transcriptGeneration`, queues, rewind, snapshots, model selection, drafts, context usage |
| Held prompts (#114) | `messageQueue`, `offlineMessageQueue`, `drainQueue`, `drainOfflineQueue`, `adoptHeldPrompts`, `dropNewChatPrompts`, send now / edit / remove | `sessionId`, `chatGeneration`, restore and rewind in flight, `sendBehavior` |
| Streaming and events | `handleEvent`, `handleSessionIdle`, `updateStreamingMessage`, `refreshMessages`, `toUiMessage` | `streamedParts`, `messageRoles`, `pendingInterrupts`, the duplicate-idle window, `transcriptGeneration` |
| Live resume (#25), catch-up and stalls | `resyncOpenChat`, `applyResync`, `maybeCatchUp`, `recordProgress`, `checkForStall`, `diagnoseSilentRun` | progress and catch-up clocks, `streamError`, `streamedParts`, `transcriptGeneration` |
| Permissions and questions | `respondToPermission`, `allowMcpServer`, auto-accept, `submitQuestion`, `cancelQuestion`, `dismissQuestion`, `refreshPendingQuestions` | `permissions`, `pendingQuestions`, `sessionDirectory`, `dismissedQuestionIds` (cleared on a chat switch) |
| File restore points | `restoreFilesTo`, `undoFileRestore`, `canRestoreFiles`, `recordTurnSnapshot`, `snapshotChanges`, `restoreJob`, turn numbering (`offlinePlaceholders`) | `fileRestore`, `isRestoringFiles`; `restoreInFlight` holds sends and queue drains |
| Rewind | `rewindTo`, `undoRewind`, `refreshRewind`, `keepRewind`, `discardedByRewind` | `rewoundFrom`, `isRewinding`, `editDraft`; `keepRewind` runs inside the send's state update |
| Previews | `openPatchDiff`, `openArtifact`, dismiss | `patchDiff`, `artifactPreview`; the diff falls back to snapshot changes |
| Context window | `refreshContextUsage`, `showContextBreakdown`, `compactContext` | `contextTokensUsed`, `contextWindow`, `sessionUsage`, `contextBreakdown` |
| Model and thinking selection | `selectConfiguration`, fast mode, ultracode, `serviceTierForPrompt`, `shouldSummarizeBeforePrompt` | its own fields; read by the send |
| Pull request badges | `trackPullRequests`, `dismissPullRequest`, `refreshPullRequests` | `pullRequests`; dismissals cleared on a chat switch |
| Session list and opening | `openSession`, `newSession`, subagent parent, rename, system prompt preset | resets nearly every other piece's per-chat state |
| Smaller pieces | drafts, attachments, voice, edit-last-message, errors and transient recovery | |

## Seams

- **State.** Every piece reads and writes the one `MutableStateFlow<ChatUiState>`. Passing that
  flow to a helper keeps the same object and the same `update` semantics.
- **Chat switches.** `openSession` and `newSession` clear per-chat sets (dismissed questions and
  pull requests, the stream cache, roles). After a move they call the helper's `forget...` at the
  same point.
- **Calls back into the view model.** Restore points and rewinds release held prompts when they
  land (`drainHeldPrompts`), and rewinds report errors through `reportError`, which may start the
  transient recovery. These are passed in as callbacks.
- **Calls into the helpers.** The send asks model selection for the service tier, ultracode and
  whether to summarize; restore points for the turn number, the snapshot and whether a restore is
  in flight; rewind for the transcript a new message follows; context usage for a refresh.
- **Not touched here.** The send and the post-send poll, held prompts, event handling and idle
  settling, live resume and catch-up, stalls, and transient recovery stay in the view model in
  this PR. They share `runGeneration`, `streamedParts`, `transcriptGeneration`, the interrupt
  window and the duplicate-idle window, and the race fixes in them (#76, #114, the duplicated idle,
  the poll that must not settle a newer turn) depend on that sharing. Splitting them needs its own
  review.
- **`afterTurn`.** The stale-record fix after an Antigravity turn is in
  `runtime/local/AntigravityRuntime.kt`, not here. The chat side of it is only `showRenamedTitle`,
  which stays as it is.

## Order

Least entangled first. One responsibility per commit.

1. **State types** to `ChatUiState.kt`, with the attachment index helpers. Pure move.
2. **Transcript mapping and merging** to `ChatTranscript.kt`. Pure functions. The pure half of
   `toUiMessage` becomes `toChatMessage(message)`, with a focused test; the view model
   keeps the rewind filter and the role bookkeeping.
3. **Streaming part merges** to `ChatStreaming.kt`: the part and delta merges from `handleEvent`
   and `updateStreamingMessage`'s body, as pure functions, with focused tests. The stream cache
   itself stays in the view model.
4. **Pull request badges** to `PullRequestBadges.kt`. Own state; cleared on a chat switch.
5. **Model and thinking selection** to `ChatModelSelection.kt`, with `codexServiceTier`.
6. **Context window** to `ChatContextUsage.kt`.
7. **Permissions and questions** to `ChatPermissions.kt` and `ChatQuestions.kt`.
8. **File restore points** to `ChatRestorePoints.kt`, with `snapshotCall` (focused test).
9. **Previews** (patch diff and artifacts) to `ChatPreviews.kt`.
10. **Rewind** to `ChatRewind.kt`.
11. **Dictation and read-aloud** to `ChatVoice.kt`.
12. **Edit and resend** of the last message to `ChatMessageEdit.kt`.
13. **The draft system prompt preset** to `SystemPromptDraft.kt`.

Steps 11 to 13 were added once 1 to 10 left the file at 2,467 lines: small, self-contained moves
that bring it closer to half without touching the shared state below.

Each step is checked with `spotlessCheck testGithubDebugUnitTest :app:lintGithubDebug` and the
detekt CLI step from `.github/workflows/android.yml`, and the baseline is compared against a
`--create-baseline` run.

## Behaviour that must not move

- **Scope and cancellation.** See the rules above.
- **`MutableStateFlow.update` order.** Where one call made several updates (`selectConfiguration`
  then `refreshFastMode` then `refreshUltracode`), the helper makes them in that order.
- **Live resume (#25).** `resyncOpenChat`, `applyResync`, the foreground collector and the catch-up
  loop stay in the view model, unchanged. (For the first half. 6 later moved the first two to
  `ChatRunWatch`, unchanged; the collector and the loops stay in `init` and call into it.)
- **Held prompts per chat (#114, #76).** The queues and their drains stay in the view model.
  `restoreInFlight` and the rewind's `drainHeldPrompts` call keep their timing: the restore job
  still lets go of itself before it drains (`finishRestoreJob`).
- **Queued-prompt and status races.** `runGeneration`, the interrupt window and the duplicate-idle
  window stay together in the view model. (For the first half. 5b later moved the two windows to
  `ChatTurnEnd`, together and called at the same points; `runGeneration` stays with the send path,
  its only reader, and 7 moved it to `ChatSentTurn` with the poll.)
- **`keepRewind` side effect.** It records the rewound messages as discarded, including when the
  turn number is counted (`sentTurns`). It keeps doing so, from inside the same state update.

## Result

| File | Lines | Holds |
| --- | ---: | --- |
| `ChatViewModel.kt` | 2,319 | was 3,985 |
| `ChatUiState.kt` | 295 | state types, attachment index helpers |
| `ChatTranscript.kt` | 331 | transcript mapping and merging |
| `ChatStreaming.kt` | 113 | streaming part merges |
| `PullRequestBadges.kt` | 84 | pull request badges |
| `ChatModelSelection.kt` | 141 | model, fast mode, ultracode, summarize gate |
| `ChatContextUsage.kt` | 110 | context meter, sheet, compaction |
| `ChatPermissions.kt` | 111 | permission cards, auto-accept |
| `ChatQuestions.kt` | 339 | question cards and answers |
| `ChatRestorePoints.kt` | 165 | turn snapshots, restore and undo |
| `ChatPreviews.kt` | 98 | patch diff, artifact preview |
| `ChatRewind.kt` | 122 | runtime rewinds |
| `ChatVoice.kt` | 81 | dictation and read-aloud |
| `ChatMessageEdit.kt` | 97 | edit and resend |
| `SystemPromptDraft.kt` | 52 | the preset chosen before a session exists |

The tests passed unchanged after every step (2,374 before, 2,396 after with the focused tests for
`toChatMessage`, the streaming merges and `snapshotCall`). The detekt baseline went from 498 to
497 entries: five moved with their code, and `NestedBlockDepth` on `handleEvent` is gone.

## What remains

In rough order, least entangled first. Each needs its own review.

1. **Transient recovery.** Done in #156: `reportError`, `scheduleTransientRecovery` and
   `stillDisconnected` moved to `ChatTransientRecovery.kt` (91 lines), with a focused test.
   `restoreConnection` stays in the view model and is passed in as a callback, because it clears
   the stream cache and bumps `transcriptGeneration`, which move with 5. The file went from 2,792
   lines (it grew with the features added after the first half) to 2,735.
2. **The subagent view.** Done in #158: the inline subagent state, `openSubagentSession`,
   `openSubagent`, `openInlineSubagent`, `openParentSession` and `resolveParentSession` moved to
   `ChatSubagentView.kt` (197 lines), with a focused test. Opening a session stays in the view
   model and is passed in, as is settling the parent's idle held back while a subagent was shown.
   Event handling asks the helper whether a part or an idle belongs to the inline view
   (`showInlinePart`, `holdParentIdle`), at the same points as before. The file went from 2,735
   lines to 2,631.
3. **Held prompts.** Done in #159: `QueuedPrompt`, both queues, the drains, adopting and dropping
   a new chat's prompts, `holdsForRunningTurn`, send now / edit / remove and the queue view
   collector moved to `ChatHeldPrompts.kt` (207 lines), with a focused test. Sending stays in the
   view model and is passed in; the drain order and the restore and rewind gates are as they were
   (#76, #114). It went ahead of session opening, which resets it. The file went from 2,631 lines
   to 2,493.
4. **Session opening.** Done in #164: the state each one leaves the chat in (`openingChat` and
   `startingNewChat`, pure) and loading the transcript (`ChatHistory`) moved to
   `ChatSessionOpening.kt` (143 lines), with a focused test. `openSession` and `newSession` stay in
   the view model, for the same reason as `handleEvent` (5b): they reset every other piece, each
   with one call into the helper that holds it, so what is left of them is the order of those
   calls, kept as it was. After a load, checking the model against the catalogue, refreshing the
   context meter and sending the held prompts run in the same order as before, through
   `onLoaded`. The file went from 2,349 lines to 2,268.
5. **The stream cache and event handling**, in two steps:
   - **5a. The stream cache.** Done in #161: `streamedParts`, `messageRoles`,
     `transcriptGeneration`, applying a streamed part or delta, adopting the replies on screen after
     a re-read, and `toUiMessage` moved to `ChatStreamCache.kt` (108 lines), with a focused test. It
     holds data and writes streamed parts into the state; nothing in it decides when. Event
     handling keeps its guards (the session check, the user's echo, the inline subagent) and calls
     it at the same points, and every read still snapshots the streamed ids, clears and bumps the
     generation in the same order as before. The file went from 2,477 lines to 2,442.
   - **5b. The turn end.** Done in #162: `handleSessionIdle` (now `settleIdle`),
     `refreshMessages`, the interrupt window and the duplicate-idle window moved together to
     `ChatTurnEnd.kt` (145 lines), with a focused test. Sending still opens the window
     (`interruptRunningTurn`), and a busy status, a session error, the end of the post-send poll, a
     failed send and stopping by hand (`abort`) still close it, at the same points. `runGeneration`
     stays with the send path, which is the only reader; the settle never read it. `handleEvent`
     stays in the view model as the dispatcher: it routes each event to the piece that owns it (the
     stream cache, permissions, questions, the subagent view, rewind, held prompts, transient
     recovery, the turn end), so moving it would mean passing all of those in, and most branches are
     now a guard and a call. The file went from 2,442 lines to 2,349.
6. **Live resume, catch-up and stalls.** Done in #165: `resyncOpenChat`, `applyResync`,
   `maybeCatchUp`, `recordProgress`, `checkForStall` and `diagnoseSilentRun` (#25), with the
   progress, stream and catch-up clocks, `streamError` and the stall and catch-up constants, moved to
   `ChatRunWatch.kt` (298 lines), with a focused test. They share those clocks, so they moved
   together. The loops stay in `init` and call into it at the same points: the foreground collector
   (`onVisibilityChanged`, the old collector body), the catch-up loop (`maybeCatchUp`) and the stall
   watchdog (`watchForStall`, the old check before each probe). Event handling notes each event
   (`noteStreamEvent`) and progress, and sending restarts the stall clock, as before; the post-send
   poll reads `streamError` from it. `checkForStall` stays on the view model for the stall card's
   button. The file went from 2,268 lines to 2,037.
7. **The send path** (`send`, `sendSlashCommand` and the helpers they share, about 580 lines).
   Their near-identical post-send polls were folded into one in #160, ahead of the move, as a
   change of its own: `followTurn` (with `pollTurn` and `settleFromTranscript`) follows a message
   or a command, and the title refresh and the failure handling are shared too. The message's final
   settle now merges inside its state update as the command's did, and a command passes no
   previews, as before. Tests pin the poll for both: a reply completed without an idle settles the
   turn and sends the next held prompt, and one still streaming when the poll times out leaves the
   turn running. The file went from 2,493 lines to 2,477.

   The move itself is done in #166. What a turn goes through once it is on screen moved to
   `ChatSentTurn.kt` (321 lines), with `runGeneration`, the poll constants and `turnFinished`:
   taking the composer's poll and restarting the stall clock (`startTurn`, the same two statements
   both sends had), stopping the turn it replaces (`interruptRunningTurn`), showing a new chat's
   title (`refreshTitleAfterSend`), following the turn (`followTurn`) and a failed send
   (`failSend`). Matching a slash command and naming an attachment's workspace copy moved to
   `ChatPromptText.kt` (47 lines). Both have focused tests. `send` and `sendSlashCommand` stay in
   the view model, for the same reason as `openSession` (4) and `handleEvent` (5b): each consults
   most of the other pieces (side questions, rewind, restore points, model selection, held prompts,
   the context meter, the new chat's worktree and system prompt, drafts) in an order that is the
   behaviour, so what is left of them is that order and the prompt they build, unchanged. The file
   went from 2,037 lines to 1,719.

`LargeClass` and `TooManyFunctions` stay in the baseline for `ChatViewModel`: what is left is the
coordinators above and the one-line calls the screens make, which are its API. `send`'s and
`sendSlashCommand`'s `LongMethod` and `ReturnCount` and `send`'s `CyclomaticComplexMethod` stay too,
for the reason given in 7 (`sendSlashCommand`'s `CyclomaticComplexMethod` went with the folded
poll), and the poll's `ComplexCondition` moved with it to `ChatSentTurn`. `handleEvent`'s stay: it
remains the dispatcher (5b). `openSession`'s `LongMethod` and `CyclomaticComplexMethod` went with 4.
