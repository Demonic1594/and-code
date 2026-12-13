package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.ProjectLinks
import com.yugahashimoto.andcode.feature.chat.LazyMarkdownDocument
import com.yugahashimoto.andcode.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface LegalDocState {
    data object Loading : LegalDocState

    data class Loaded(val text: String) : LegalDocState

    data object Failed : LegalDocState
}

/** Renders a bundled legal/OSS document asset offline - no network request is made to show it. */
@Composable
fun LegalDocumentScreen(
    document: LegalDocument,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    // LocalConfiguration is built from this same context's configuration, so it carries the app
    // language set in attachBaseContext, and recomposes when the configuration changes.
    val languageTag = LocalConfiguration.current.locales[0].language
    val state by
        produceState<LegalDocState>(initialValue = LegalDocState.Loading, document, languageTag) {
            value =
                runCatching {
                    withContext(Dispatchers.IO) {
                        context.assets.open(document.assetPathFor(languageTag)).bufferedReader().use { it.readText() }
                    }
                }.fold(
                    onSuccess = { text -> LegalDocState.Loaded(text) },
                    onFailure = { LegalDocState.Failed },
                )
        }

    SettingsScaffold(
        title = stringResource(document.titleRes),
        onBack = onBack,
    ) { padding ->
        when (val current = state) {
            LegalDocState.Loading ->
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                }
            LegalDocState.Failed ->
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(Spacing.xl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(stringResource(R.string.legal_doc_load_error))
                }
            is LegalDocState.Loaded ->
                if (document.isMarkdown) {
                    // The chat's Markdown renderer, so tables, emphasis, code and links read as they
                    // do on GitHub. Links relative to the repository open the fork's copy of the file.
                    val systemUriHandler = LocalUriHandler.current
                    val uriHandler = remember(systemUriHandler, document) { LegalLinkHandler(systemUriHandler, document.repositoryPath) }
                    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                        SelectionContainer {
                            LazyMarkdownDocument(
                                text = current.text,
                                modifier = Modifier.fillMaxSize().padding(padding),
                                contentPadding = PaddingValues(Spacing.xl),
                            )
                        }
                    }
                } else {
                    val lines = remember(current.text) { current.text.lines() }
                    SelectionContainer {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().padding(padding),
                            contentPadding = PaddingValues(Spacing.xl),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                        ) {
                            items(lines) { line -> LegalDocLine(line) }
                        }
                    }
                }
        }
    }
}

@Composable
private fun LegalDocLine(line: String) {
    when {
        line.startsWith("# ") ->
            Text(
                line.removePrefix("# "),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.xs),
            )
        line.startsWith("## ") ->
            Text(
                line.removePrefix("## "),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.hairline),
            )
        line.startsWith("### ") ->
            Text(
                line.removePrefix("### "),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp, bottom = Spacing.hairline),
            )
        line.startsWith("- ") || line.startsWith("* ") ->
            Text("•  ${line.drop(2)}", style = MaterialTheme.typography.bodyMedium)
        line.isBlank() -> Text("", style = MaterialTheme.typography.bodySmall)
        else -> Text(line, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Opens the links of a legal document. Absolute links open as they are; one relative to the
 * document (`LICENSE`, `docs/…md#section`, `../app/…`, `#section`) opens the fork's copy of the file
 * on GitHub, resolved against [documentPath], the document's own place in the repository. A link
 * nothing on the device can open is ignored rather than crashing the screen.
 */
private class LegalLinkHandler(
    private val delegate: UriHandler,
    private val documentPath: String,
) : UriHandler {
    override fun openUri(uri: String) {
        runCatching { delegate.openUri(legalLinkTarget(uri, documentPath)) }
    }
}

/** Where [uri], written in the document at [documentPath] in the repository, points: see [LegalLinkHandler]. */
internal fun legalLinkTarget(
    uri: String,
    documentPath: String,
): String {
    val link = uri.trim()
    if (link.contains("://") || link.startsWith("mailto:")) return link
    if (link.startsWith("#")) return "${ProjectLinks.GITHUB_REPOSITORY}/blob/main/$documentPath$link"
    val segments =
        if (link.startsWith("/")) mutableListOf() else documentPath.split('/').dropLast(1).toMutableList()
    link.removePrefix("/").split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments += segment
        }
    }
    return "${ProjectLinks.GITHUB_REPOSITORY}/blob/main/${segments.joinToString("/")}"
}
