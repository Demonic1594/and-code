package com.yugahashimoto.andcode.feature.browser

import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.feature.browser.devtools.DevToolsBridge
import java.util.UUID

/**
 * The chat's pinned preview as the agent's debugging tools see it: an [id] of its own and the page
 * agent ([script]) its pages start with.
 */
internal class PreviewAgent(
    val id: String,
    pageAgent: String,
) {
    /** Names the page for the tools (`window.__andcodePreviewId`), then installs the page agent. */
    val script: String = previewIdScript(id) + "\n" + pageAgent

    /**
     * Has every page [view] loads start with [script], before the page's own scripts. A WebView too
     * old for that (before version 83) is left as it is: the tools then say the preview has no log.
     */
    fun install(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching { WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*")) }
    }
}

/** The line that tells the tools which page is the preview [id], whatever its address. */
internal fun previewIdScript(id: String): String =
    "try{Object.defineProperty(window,'__andcodePreviewId',{value:${DevToolsBridge.javascriptLiteral(id)}})}catch(e){}"

/**
 * Lets the agent read the preview on screen while "Let agents control this browser" is on:
 * browser_console, browser_network, browser_inspect and browser_check with target "preview"
 * (andcode-browser-mcp.py; browser_check also reloads it).
 * Returns the agent to install in the preview's WebView, or null with agent control off, in which case
 * the preview is as it always was: no page agent, and no DevTools socket held for it.
 *
 * While it returns one, the app's status names the preview and its address for the tools, and the
 * DevTools socket stays on while the app is on screen ([AgentDebuggingHold]). The tools only read the
 * page: nothing here lets an agent tap, type or navigate in the preview.
 */
@Composable
internal fun rememberPreviewAgent(url: String): PreviewAgent? {
    val context = LocalContext.current
    val app = context.applicationContext as? AndCodeApplication ?: return null
    val browser = app.agentBrowserOrNull ?: return null
    val preferences by app.preferences.state.collectAsState()
    val agentControl = preferences.agentBrowserControl
    AgentDebuggingHold(agentControl)
    if (!agentControl) return null
    val agent = remember { PreviewAgent(UUID.randomUUID().toString(), DevToolsBridge.loadScript(context)) }
    DisposableEffect(agent) { onDispose { browser.previewChanged(agent.id, null) } }
    LaunchedEffect(agent, url) { browser.previewChanged(agent.id, url) }
    return agent
}
