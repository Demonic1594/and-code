package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.theme.Spacing

/**
 * The sheet a side question (`/btw`) opens: the question, then the agent's answer once it comes.
 * Nothing in it joins the chat; Copy is the way to keep the answer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SideQuestionSheet(
    sideQuestion: SideQuestion?,
    agentName: String,
    onDismiss: () -> Unit,
) {
    if (sideQuestion == null) return
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.xxl)
                    .padding(bottom = Spacing.xxl)
                    .testTag("chat-side-question"),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text(
                stringResource(R.string.side_question_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            if (sideQuestion.question.isNotEmpty()) {
                Text(
                    sideQuestion.question,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                sideQuestion.sessionId == null ->
                    Text(stringResource(R.string.side_question_needs_chat), style = MaterialTheme.typography.bodyMedium)
                sideQuestion.question.isEmpty() ->
                    Text(stringResource(R.string.side_question_usage), style = MaterialTheme.typography.bodyMedium)
                sideQuestion.isAnswering ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.side_question_answering, agentName), style = MaterialTheme.typography.bodyMedium)
                    }
                sideQuestion.answer != null -> SideAnswer(sideQuestion.answer, onDismiss)
                else ->
                    Text(
                        sideQuestion.failure?.takeIf(String::isNotBlank)?.let { stringResource(R.string.side_question_failed, it) }
                            ?: stringResource(R.string.side_question_failed_unknown, agentName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
            }
        }
    }
}

@Composable
private fun SideAnswer(
    answer: String,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    MarkdownText(answer)
    Text(
        stringResource(R.string.side_question_not_saved),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { clipboard.setText(AnnotatedString(answer)) }) { Text(stringResource(R.string.action_copy)) }
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.close_description)) }
    }
}
