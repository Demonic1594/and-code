package com.yugahashimoto.andcode.feature.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/**
 * Where AndCode's own tools may reach outside `/workspace`. Rules come from the approval cards'
 * "Allow always" and "Deny always", or are typed here; a Deny rule wins over an Allow rule. Paths
 * no rule covers are asked about each time.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeAccessRulesScreen(
    rules: List<AccessRule>,
    onSave: (AccessRule) -> Unit,
    onRemove: (AccessRule) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.native_access_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.native_access_caption),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
                )
            }
            item { AddRule(onSave) }
            ruleSection(R.string.native_access_denied, rules.filter { it.effect == AccessEffect.DENY }, onRemove)
            ruleSection(R.string.native_access_allowed, rules.filter { it.effect == AccessEffect.ALLOW }, onRemove)
            if (rules.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.native_access_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddRule(onSave: (AccessRule) -> Unit) {
    var pattern by rememberSaveable { mutableStateOf("") }
    var tool by rememberSaveable { mutableStateOf(NativeAccessPolicy.ANY_TOOL) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    val save = { effect: AccessEffect ->
        val trimmed = pattern.trim()
        invalid = !NativeAccessPolicy.isValidPattern(trimmed)
        if (!invalid) {
            onSave(AccessRule(tool, trimmed, effect))
            pattern = ""
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = pattern,
            onValueChange = {
                pattern = it
                invalid = false
            },
            isError = invalid,
            supportingText = {
                Text(
                    stringResource(if (invalid) R.string.native_access_pattern_invalid else R.string.native_access_pattern_hint),
                )
            },
            label = { Text(stringResource(R.string.native_access_pattern_label)) },
            placeholder = { Text("/sdcard/Download/**", fontFamily = CodeFontFamily) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = CodeFontFamily),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save(AccessEffect.ALLOW) }),
            modifier = Modifier.fillMaxWidth().testTag("native-access-pattern"),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (listOf(NativeAccessPolicy.ANY_TOOL) + NativeTool.entries.map { it.id }).forEach { id ->
                FilterChip(selected = tool == id, onClick = { tool = id }, label = { Text(toolLabel(id)) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { save(AccessEffect.ALLOW) }, enabled = pattern.isNotBlank()) {
                Text(stringResource(R.string.native_access_add_allow))
            }
            Button(onClick = { save(AccessEffect.DENY) }, enabled = pattern.isNotBlank()) {
                Text(stringResource(R.string.native_access_add_deny))
            }
        }
    }
}

@Composable
private fun toolLabel(id: String): String =
    when (NativeTool.fromId(id)) {
        NativeTool.ANDROID_INSTALL_APK -> stringResource(R.string.native_access_tool_install_apk)
        NativeTool.WATCH_FILE -> stringResource(R.string.native_access_tool_watch_file)
        NativeTool.READ_FILES -> stringResource(R.string.native_access_tool_read_files)
        null -> stringResource(R.string.native_access_tool_any)
    }

private fun LazyListScope.ruleSection(
    titleRes: Int,
    rules: List<AccessRule>,
    onRemove: (AccessRule) -> Unit,
) {
    if (rules.isEmpty()) return
    item {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
        )
    }
    items(rules, key = { "${it.effect}:${it.tool}:${it.pattern}" }) { rule ->
        RuleRow(rule, onRemove = { onRemove(rule) })
        HorizontalDivider()
    }
}

@Composable
private fun RuleRow(
    rule: AccessRule,
    onRemove: () -> Unit,
) {
    val denies = rule.effect == AccessEffect.DENY
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (denies) Icons.Default.Block else Icons.Default.CheckCircle,
            contentDescription = null,
            tint = if (denies) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(rule.pattern, style = MaterialTheme.typography.bodyLarge, fontFamily = CodeFontFamily)
            Text(
                toolLabel(rule.tool),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onRemove) {
            Icon(
                Icons.Default.Delete,
                contentDescription = stringResource(R.string.native_access_remove, rule.pattern),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
