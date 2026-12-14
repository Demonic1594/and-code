package com.yugahashimoto.andcode.feature.chat

import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.browser.GuestWebContent
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.ShownPage
import com.yugahashimoto.andcode.feature.browser.StaticAssetInterceptor
import com.yugahashimoto.andcode.feature.browser.rememberPreviewAgent
import com.yugahashimoto.andcode.feature.browser.staticPreviewUrl
import com.yugahashimoto.andcode.feature.browser.watchWorkspaceChanges
import java.io.File

/**
 * The live preview card. Minimize tears the WebView down and hands control back to the caller
 * (which shows a floating restore button); Expand opens the full-screen guest browser for a dev
 * server, or a full-screen overlay for a static site; Cancel removes the preview entirely.
 *
 * The card owns the WebView and, therefore, the live-reload watcher: a target change or leaving
 * composition disposes both together, so no stale view is ever reloaded.
 *
 * The preview is the user's to look at: the agent's browser tools never drive it, and a handoff
 * (`browser_handoff`) happens in the Guest Browser, not here. With agent control on, the agent can
 * read it ([rememberPreviewAgent]): its console, requests and elements, nothing more.
 */
@Composable
fun ChatPreviewCard(
    target: PreviewTarget,
    isForeground: Boolean,
    workspaceDir: File?,
    onMinimize: () -> Unit,
    onExpand: (PreviewTarget) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var fullscreen by remember(target) { mutableStateOf(false) }
    var webView by remember(target) { mutableStateOf<WebView?>(null) }
    var currentUrl by remember(target) { mutableStateOf(initialPreviewUrl(target)) }

    val reloadRoot =
        when (target) {
            is PreviewTarget.Static -> File(target.rootDir)
            is PreviewTarget.Url -> workspaceDir
        }
    LiveReload(target, reloadRoot, isForeground) { webView?.reload() }
    LaunchedEffect(isForeground, webView) {
        if (isForeground) webView?.onResume() else webView?.onPause()
    }

    val onCreated: (WebView?) -> Unit = { webView = it }
    val onDisposed: (WebView) -> Unit = { disposed -> if (webView === disposed) webView = null }

    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Surface(modifier = Modifier.fillMaxSize().testTag("chat-preview-card")) {
                Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
                    PreviewToolbar(
                        target = target,
                        isFullscreen = true,
                        onMinimize = null,
                        onExpand = { fullscreen = false },
                        onReload = { webView?.reload() },
                        onClose = onClose,
                    )
                    PreviewBody(
                        target = target,
                        url = currentUrl,
                        modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                        onNavigationUrlChange = { currentUrl = it },
                        onWebViewCreated = onCreated,
                        onWebViewDisposed = onDisposed,
                        // A page off this device opens in the Guest Browser, not in the chat.
                        onLeavePreview = { address -> onExpand(PreviewTarget.Url(address)) },
                    )
                }
            }
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth().testTag("chat-preview-card"),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        ) {
            Column {
                PreviewToolbar(
                    target = target,
                    isFullscreen = false,
                    onMinimize = onMinimize,
                    onExpand = {
                        when (target) {
                            is PreviewTarget.Static -> fullscreen = true
                            is PreviewTarget.Url -> onExpand(PreviewTarget.Url(currentUrl))
                        }
                    },
                    onReload = { webView?.reload() },
                    onClose = onClose,
                )
                PreviewBody(
                    target = target,
                    url = currentUrl,
                    modifier = Modifier.fillMaxWidth().height(280.dp).clipToBounds(),
                    onNavigationUrlChange = { currentUrl = it },
                    onWebViewCreated = onCreated,
                    onWebViewDisposed = onDisposed,
                    // A page off this device opens in the Guest Browser, not in the chat.
                    onLeavePreview = { address -> onExpand(PreviewTarget.Url(address)) },
                )
            }
        }
    }
}

private fun initialPreviewUrl(target: PreviewTarget): String =
    when (target) {
        is PreviewTarget.Url -> target.url
        is PreviewTarget.Static -> staticPreviewUrl(target.entry)
    }

/**
 * Reloads the preview when the agent writes to the files under [reloadRoot]. Only runs while the card
 * is open and the app is visible: minimizing, cancelling or backgrounding stops it, so a hidden
 * preview does no polling at all. What the page on screen was loaded from is kept meanwhile, so
 * changes made while it was stopped reload it as soon as the app is back.
 */
@Composable
private fun LiveReload(
    target: PreviewTarget,
    reloadRoot: File?,
    isForeground: Boolean,
    reload: () -> Unit,
) {
    val shownPage = remember(target, reloadRoot) { ShownPage() }
    val currentReload by rememberUpdatedState(reload)
    LaunchedEffect(target.key, reloadRoot, isForeground) {
        if (isForeground && reloadRoot != null) {
            val run = shownPage.startRun()
            watchWorkspaceChanges(reloadRoot, shown = run.shown, onShown = run.onShown) { currentReload() }
        }
    }
}

@Composable
private fun PreviewToolbar(
    target: PreviewTarget,
    isFullscreen: Boolean,
    onMinimize: (() -> Unit)?,
    onExpand: (() -> Unit)?,
    onReload: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            Icons.Default.Language,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = target.label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onMinimize != null) {
            IconButton(onClick = onMinimize) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.chat_preview_minimize))
            }
        }
        if (onExpand != null) {
            IconButton(onClick = onExpand) {
                Icon(
                    if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.OpenInFull,
                    contentDescription =
                        stringResource(
                            if (isFullscreen) R.string.chat_preview_minimize else R.string.chat_preview_expand,
                        ),
                )
            }
        }
        IconButton(onClick = onReload) {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.guest_browser_reload))
        }
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.chat_preview_close))
        }
    }
}

@Composable
private fun PreviewBody(
    target: PreviewTarget,
    url: String,
    modifier: Modifier,
    onNavigationUrlChange: (String) -> Unit,
    onWebViewCreated: (WebView?) -> Unit,
    onWebViewDisposed: (WebView) -> Unit,
    onLeavePreview: (String) -> Unit,
) {
    var progress by remember(target) { mutableIntStateOf(0) }
    var unavailable by remember(target) { mutableStateOf(false) }

    if (unavailable) {
        Text(
            text = stringResource(R.string.chat_preview_unavailable),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
        return
    }
    if (progress in 1..99) {
        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
    }
    val agent = rememberPreviewAgent(url)
    val interceptor =
        remember(target) {
            (target as? PreviewTarget.Static)?.let { StaticAssetInterceptor(File(it.rootDir), it.entry) }
        }
    // The page agent goes in as a WebView is built, before its first load: switching agent control on
    // or off builds a fresh one.
    key(agent != null) {
        GuestWebContent(
            url = url,
            modifier = modifier,
            onWebViewCreated = { view ->
                if (view != null) agent?.install(view)
                onWebViewCreated(view)
            },
            onWebViewDisposed = onWebViewDisposed,
            interceptRequest = interceptor?.let { it::intercept },
            onProgress = { progress = it },
            onNavigationStateChange = { pageUrl, _, _ ->
                if (pageUrl.isNotBlank()) onNavigationUrlChange(pageUrl)
            },
            onUnavailable = { unavailable = true },
            onLeavePreview = onLeavePreview,
        )
    }
}

/** Opens a loopback link found in an assistant message in the pinned preview. */
@Composable
fun PreviewLinkChip(
    url: String,
    onClick: (String) -> Unit,
) {
    AssistChip(
        onClick = { onClick(url) },
        label = { Text(stringResource(R.string.chat_preview_link)) },
        leadingIcon = {
            Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
        },
    )
}

/** Compact floating button shown after Minimize; tapping it restores the live preview. */
@Composable
fun FloatingPreviewButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.testTag("chat-preview-floating-button"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shadowElevation = 4.dp,
    ) {
        // Sized like the small floating button above it, so the two read as one set of controls.
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.chat_preview_link),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Reopen chip shown after Cancel; picks among the session's known loopback/static targets. */
@Composable
fun PreviewReopenBar(
    targets: List<PreviewTarget>,
    onSelect: (PreviewTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        AssistChip(
            onClick = {
                if (targets.size == 1) onSelect(targets.first()) else menu = true
            },
            label = { Text(stringResource(R.string.chat_preview_link)) },
            leadingIcon = {
                Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
            },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            targets.forEach { target ->
                DropdownMenuItem(
                    text = { Text(target.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        menu = false
                        onSelect(target)
                    },
                )
            }
        }
    }
}
