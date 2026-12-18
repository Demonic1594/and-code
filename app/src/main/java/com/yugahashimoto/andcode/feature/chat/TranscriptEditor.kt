package com.yugahashimoto.andcode.feature.chat

import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yugahashimoto.andcode.R
import java.io.File

/** Where the user's edited transcripts are kept, under the app's private files. */
internal const val TRANSCRIPT_EDITS_DIRECTORY = "transcript-edits"

/** A transcript as the editor shows it: its text, and whether that is the user's edit or the chat as it is. */
data class TranscriptDraft(
    val text: String,
    val edited: Boolean,
)

/**
 * The transcript editor's three operations, for the chat on screen. Each does its file work off the
 * main thread and answers through its callback.
 *
 * [load] gives the user's edited copy, or the chat rendered afresh when there is none. [save] keeps
 * the user's text as the chat's transcript from then on. [reset] drops the edit and gives the chat
 * rendered afresh again.
 */
class TranscriptEditing(
    /** Calls back with the draft, or null when it could not be read. */
    val load: (chat: TranscriptChat, messages: List<ChatMessage>, onLoaded: (TranscriptDraft?) -> Unit) -> Unit,
    /** Calls back with whether the edit was saved. */
    val save: (chat: TranscriptChat, text: String, onSaved: (Boolean) -> Unit) -> Unit,
    /** Calls back with the rebuilt draft, or null when it could not be rebuilt. */
    val reset: (chat: TranscriptChat, messages: List<ChatMessage>, onLoaded: (TranscriptDraft?) -> Unit) -> Unit,
)

/**
 * The user's edited transcripts, one per session, in [directory]: app-private storage the agents'
 * sandbox does not reach. That is what makes an edit the user's alone: an agent only ever gets a
 * read-only copy written from this one, and whatever it does to that copy, the next save or read
 * replaces it with the user's text again.
 */
internal class TranscriptEdits(
    private val directory: File,
) {
    fun read(sessionId: String?): String? = file(sessionId)?.takeIf { it.isFile }?.readText()

    fun write(
        sessionId: String,
        text: String,
    ) {
        val target = checkNotNull(file(sessionId)) { "No session to keep the transcript for" }
        directory.mkdirs()
        // Written beside the target and renamed over it, so a crash mid-write never leaves half an edit.
        val temporary = File(directory, "${target.name}.tmp")
        temporary.writeText(text)
        check(temporary.renameTo(target)) { "Could not save the transcript" }
    }

    fun clear(sessionId: String?): Boolean = file(sessionId)?.delete() == true

    private fun file(sessionId: String?): File? =
        transcriptSessionKey(sessionId).takeIf { it.isNotEmpty() }?.let { File(directory, "$it.md") }
}

/**
 * Full-screen editor for the chat's transcript, opened from the session tools panel. Only the user
 * edits it here; the note under the bar says the agent gets a read-only copy and the chat itself is
 * left as it is. [draft] is null while the transcript loads.
 */
@Composable
internal fun TranscriptEditorDialog(
    draft: TranscriptDraft?,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize().testTag("transcript-editor"), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                // Keyed on the loaded text, so a reset or a late load replaces what the field shows.
                var text by remember(draft) { mutableStateOf(draft?.text.orEmpty()) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                    }
                    Text(
                        text = stringResource(R.string.session_tools_transcript),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onReset, enabled = draft?.edited == true) {
                        Text(stringResource(R.string.transcript_editor_reset))
                    }
                    TextButton(
                        onClick = { onSave(text) },
                        enabled = draft != null && text != draft.text,
                        modifier = Modifier.testTag("transcript-editor-save"),
                    ) {
                        Text(stringResource(R.string.save))
                    }
                }
                Text(
                    text = stringResource(R.string.transcript_editor_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                if (draft == null) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else {
                    TranscriptTextField(
                        text = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxSize().padding(12.dp).testTag("transcript-editor-text"),
                    )
                }
            }
        }
    }
}

/**
 * The transcript's text, editable. A platform [EditText] and not a Compose text field: a transcript holds
 * every tool call and its result, so a long chat is thousands of lines, and a Compose field walks all of
 * them on every scroll frame. This one lays the text out once and draws only the lines in view, however
 * long the chat is. It keeps its default key handling, so arrow keys still move the caret.
 */
@Composable
private fun TranscriptTextField(
    text: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val inset = with(density) { 12.dp.roundToPx() }
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val selectionColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f).toArgb()
    val textSize = MaterialTheme.typography.bodySmall.fontSize.value
    // Read when a change arrives, not when the field was made: the field is made once, while each recomposition
    // brings a new [onValueChange], bound to the text state of that composition.
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    AndroidView(
        modifier =
            modifier
                .clip(RoundedCornerShape(4.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp)),
        factory = { context ->
            EditText(context).apply {
                background = null
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
                typeface = Typeface.MONOSPACE
                isVerticalScrollBarEnabled = true
                setLineSpacing(0f, 1.15f)
                setPadding(inset, inset, inset, inset)

                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            start: Int,
                            count: Int,
                            after: Int,
                        ) = Unit

                        override fun onTextChanged(
                            s: CharSequence?,
                            start: Int,
                            before: Int,
                            count: Int,
                        ) = Unit

                        override fun afterTextChanged(editable: Editable?) {
                            // The text set from [text] is reported here too, but that is the text the caller already
                            // holds, so nothing is composed again for it.
                            latestOnValueChange(editable?.toString().orEmpty())
                        }
                    },
                )
            }
        },
        update = { view ->
            view.setTextColor(textColor)
            view.highlightColor = selectionColor
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
            if (view.text.toString() != text) view.setText(text)
        },
    )
}
