package com.yugahashimoto.andcode.feature.schedule

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.schedule.Schedule
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/**
 * How another app runs a schedule now: the broadcast to send, the token that authorises it, and
 * each schedule's id, all copyable. Triggers are off until the user creates a token here.
 */
@Composable
fun ScheduleAutomationDialog(
    automation: ScheduleAutomation,
    schedules: List<Schedule>,
    onDismiss: () -> Unit,
    exactAlarmsAllowed: Boolean = true,
) {
    val context = LocalContext.current
    var token by remember { mutableStateOf(automation.token()) }
    // Replacing or removing a token breaks whatever automation already uses it, so both ask first.
    var confirming by remember { mutableStateOf<TokenChange?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedule_automation_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.schedule_automation_body), style = MaterialTheme.typography.bodyMedium)
                CopyableValue(
                    label = stringResource(R.string.schedule_automation_package),
                    value = context.packageName,
                    onCopy = { context.copy(context.packageName) },
                )
                CopyableValue(
                    label = stringResource(R.string.schedule_automation_action),
                    value = ScheduleTriggerToken.ACTION,
                    onCopy = { context.copy(ScheduleTriggerToken.ACTION) },
                )
                val current = token
                if (current == null) {
                    Text(
                        stringResource(R.string.schedule_automation_off),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    if (!exactAlarmsAllowed) {
                        Text(
                            stringResource(R.string.schedule_automation_inexact),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TokenAndIds(token = current, schedules = schedules)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (token == null) token = automation.renew() else confirming = TokenChange.RENEW }) {
                Text(
                    stringResource(
                        if (token == null) R.string.schedule_automation_turn_on else R.string.schedule_automation_new_token,
                    ),
                )
            }
        },
        dismissButton = {
            Row {
                if (token != null) {
                    TextButton(
                        onClick = { confirming = TokenChange.TURN_OFF },
                    ) { Text(stringResource(R.string.schedule_automation_turn_off)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.close_description)) }
            }
        },
    )
    confirming?.let { change ->
        ConfirmTokenChange(
            change = change,
            onConfirm = {
                if (change == TokenChange.RENEW) {
                    token = automation.renew()
                } else {
                    automation.turnOff()
                    token = null
                }
                confirming = null
            },
            onDismiss = { confirming = null },
        )
    }
}

/** A change that stops the current token working. */
private enum class TokenChange { RENEW, TURN_OFF }

@Composable
private fun ConfirmTokenChange(
    change: TokenChange,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val renew = change == TokenChange.RENEW
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(if (renew) R.string.schedule_automation_confirm_renew else R.string.schedule_automation_confirm_off),
            )
        },
        text = { Text(stringResource(R.string.schedule_automation_confirm_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(if (renew) R.string.schedule_automation_new_token else R.string.schedule_automation_turn_off))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The token and every schedule's id, each copyable: what another app's broadcast carries. */
@Composable
private fun TokenAndIds(
    token: String,
    schedules: List<Schedule>,
) {
    val context = LocalContext.current
    CopyableValue(
        label = stringResource(R.string.schedule_automation_token, ScheduleTriggerToken.EXTRA_TOKEN),
        value = token,
        onCopy = { context.copy(token, sensitive = true) },
    )
    Text(
        stringResource(R.string.schedule_automation_ids, ScheduleTriggerToken.EXTRA_SCHEDULE_ID),
        style = MaterialTheme.typography.labelLarge,
    )
    if (schedules.isEmpty()) {
        Text(
            stringResource(R.string.schedule_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    schedules.forEach { schedule ->
        CopyableValue(
            label = scheduleLabel(schedule),
            value = schedule.id,
            onCopy = { context.copy(schedule.id) },
        )
    }
}

private fun scheduleLabel(schedule: Schedule): String =
    schedule.name.ifBlank { schedule.prompt.lineSequence().firstOrNull().orEmpty() }.ifBlank { schedule.id }

@Composable
private fun CopyableValue(
    label: String,
    value: String,
    onCopy: () -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = CodeFontFamily,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onCopy) { Text(stringResource(R.string.action_copy)) }
    }
}

private fun Context.copy(
    text: String,
    sensitive: Boolean = false,
) {
    val clip = ClipData.newPlainText("AndCode", text)
    // Keeps the token out of the clipboard preview Android 13 shows.
    if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    Toast.makeText(this, R.string.action_copied, Toast.LENGTH_SHORT).show()
}

/** The trigger token, as the schedules screen sees it. */
class ScheduleAutomation(
    val token: () -> String?,
    val renew: () -> String,
    val turnOff: () -> Unit,
)
