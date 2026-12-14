package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.isLoopbackPreviewUrl
import com.yugahashimoto.andcode.feature.browser.loopbackUrlsIn
import java.net.URI

/**
 * Loopback pages mentioned across the session, newest message first, deduplicated.
 *
 * Used to rebuild the "Preview" affordance after Cancel, including after the app was restarted:
 * the chat transcript survives, so a page the agent mentioned earlier can be reopened without
 * asking the agent to request it again.
 */
fun loopbackPreviewTargets(messages: List<ChatMessage>): List<PreviewTarget.Url> =
    messages
        .asReversed()
        .asSequence()
        .flatMap { message -> loopbackUrlsIn(message.text).asSequence() }
        .map { url -> PreviewTarget.Url(url) }
        .distinctBy { target -> target.url }
        .toList()

/**
 * Filters [targets] to loopback dev-server URLs whose port is currently accepting connections.
 *
 * Only loopback URLs belong here: static workspace files have no running server, and non-loopback
 * URLs cannot be verified via local port probing. Each unique port is probed at most once.
 */
suspend fun runningSessionPreviewTargets(
    targets: List<PreviewTarget>,
    isListening: suspend (Int) -> Boolean,
): List<PreviewTarget.Url> {
    val listeningByPort = mutableMapOf<Int, Boolean>()
    val running = mutableListOf<PreviewTarget.Url>()
    for (target in targets) {
        if (target !is PreviewTarget.Url) continue
        if (!isLoopbackPreviewUrl(target.url)) continue
        val port = previewTargetPort(target.url) ?: continue
        val listening = listeningByPort.getOrPut(port) { isListening(port) }
        if (listening) running += target
    }
    return running
}

/**
 * What the "Preview" reopen chip above the composer may offer for this chat.
 *
 * Only pages that belong to this chat and can still be shown:
 * - [last]: the page opened in this chat since it was opened (cleared on a chat switch), a
 *   dev-server page only while its server still answers;
 * - [running]: loopback pages this chat mentioned whose dev server answers right now;
 * - [static]: the project's `index.html` site, only when this chat's tools wrote a file in the
 *   site's folder. Without this check, any project with an `index.html` showed the chip in every
 *   chat, and kept it after the agent was done and after a restart.
 *
 * A dead dev server's URL is no longer offered: it would only open an error page. Pages are on
 * this phone (loopback), so on a remote runtime, where nothing is probed, none is offered.
 */
fun reopenablePreviewTargets(
    last: PreviewTarget?,
    static: PreviewTarget.Static?,
    running: List<PreviewTarget.Url>,
    messages: List<ChatMessage>,
): List<PreviewTarget> =
    buildList {
        last?.takeIf { page -> page !is PreviewTarget.Url || running.any { it.key == page.key } }?.let(::add)
        addAll(running)
        static?.takeIf { site -> chatWroteInto(site, messages) }?.let(::add)
    }.distinctBy { target -> target.key }

/** Whether a writing tool in [messages] touched a file in the folder [site]'s entry page lives in. */
internal fun chatWroteInto(
    site: PreviewTarget.Static,
    messages: List<ChatMessage>,
): Boolean {
    val siteDir = site.entry.substringBeforeLast('/', missingDelimiterValue = "")
    val root = site.rootDir.trimEnd('/')
    return messages.asSequence()
        .flatMap { message -> message.parts.asSequence() }
        .flatMap { part ->
            when (part) {
                is ChatPart.Tool -> part.filePaths.asSequence()
                is ChatPart.Patch -> part.files.asSequence()
                else -> emptySequence()
            }
        }
        .map { path -> relativeToSite(path.replace('\\', '/'), root) }
        .any { relative -> relative != null && relative.substringBeforeLast('/', missingDelimiterValue = "") == siteDir }
}

/**
 * [path] relative to the project root [root], or null when it points elsewhere. A path the runtime
 * reports from inside its sandbox (`/workspace/app/index.html`) is matched by its tail.
 */
private fun relativeToSite(
    path: String,
    root: String,
): String? {
    val clean = path.removePrefix("./")
    val rootName = root.substringAfterLast('/')
    // The sandbox's own mount first; otherwise the first folder named like the project, so a
    // subfolder sharing the project's name does not move the match.
    val sandbox = if (rootName == SANDBOX_WORKSPACE.trimStart('/')) "$SANDBOX_WORKSPACE/" else "$SANDBOX_WORKSPACE/$rootName/"
    val marker = "/$rootName/"
    return when {
        !clean.startsWith("/") -> clean
        clean.startsWith("$root/") -> clean.removePrefix("$root/")
        clean.startsWith(sandbox) -> clean.removePrefix(sandbox)
        marker in clean -> clean.substring(clean.indexOf(marker) + marker.length)
        else -> null
    }
}

private fun previewTargetPort(rawUrl: String): Int? {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
    if (uri.port != -1) return uri.port.takeIf { it in 1..MAX_PORT }
    return when (uri.scheme?.lowercase()) {
        "http" -> HTTP_DEFAULT_PORT
        "https" -> HTTPS_DEFAULT_PORT
        else -> null
    }
}

private const val SANDBOX_WORKSPACE = "/workspace"
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val MAX_PORT = 65535
