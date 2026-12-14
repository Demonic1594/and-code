package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class ReopenablePreviewTargetsTest {
    private val site = PreviewTarget.Static("/data/user/0/app/files/runtime/rootfs/workspace/shop", "web/index.html")
    private val devServer = PreviewTarget.Url("http://127.0.0.1:5173/")

    private fun wrote(vararg paths: String) =
        listOf(
            ChatMessage(
                isUser = false,
                parts = listOf(ChatPart.Tool("t", "write", ToolStatus.COMPLETED, filePaths = paths.toList())),
            ),
        )

    @Test
    fun `a project index page is not offered in a chat that never touched it`() {
        assertEquals(emptyList<PreviewTarget>(), reopenablePreviewTargets(null, site, emptyList(), emptyList()))
        assertEquals(emptyList<PreviewTarget>(), reopenablePreviewTargets(null, site, emptyList(), wrote("README.md")))
    }

    @Test
    fun `the site is offered once this chat wrote into its folder`() {
        assertEquals(listOf(site), reopenablePreviewTargets(null, site, emptyList(), wrote("web/style.css")))
        assertEquals(listOf(site), reopenablePreviewTargets(null, site, emptyList(), wrote("/workspace/shop/web/index.html")))
        val patch = listOf(ChatMessage(isUser = false, parts = listOf(ChatPart.Patch("p", listOf("./web/app.js"), "m"))))
        assertEquals(listOf(site), reopenablePreviewTargets(null, site, emptyList(), patch))
    }

    @Test
    fun `a file elsewhere in the project or in another project does not count`() {
        assertEquals(emptyList<PreviewTarget>(), reopenablePreviewTargets(null, site, emptyList(), wrote("web/js/app.js")))
        assertEquals(
            emptyList<PreviewTarget>(),
            reopenablePreviewTargets(null, site, emptyList(), wrote("/workspace/other/web/index.html")),
        )
    }

    @Test
    fun `a dev server page is offered only while it answers`() {
        assertEquals(emptyList<PreviewTarget>(), reopenablePreviewTargets(devServer, null, emptyList(), emptyList()))
        assertEquals(listOf(devServer), reopenablePreviewTargets(devServer, null, listOf(devServer), emptyList()))
    }

    @Test
    fun `the last static page opened in this chat stays offered`() {
        assertEquals(listOf(site), reopenablePreviewTargets(site, site, emptyList(), emptyList()))
    }

    @Test
    fun `a subfolder named like the project does not move the match`() {
        val rootSite = PreviewTarget.Static("/data/x/workspace/shop", "index.html")
        assertEquals(emptyList<PreviewTarget>(), reopenablePreviewTargets(null, rootSite, emptyList(), wrote("/workspace/shop/shop/x.js")))
        assertEquals(listOf(rootSite), reopenablePreviewTargets(null, rootSite, emptyList(), wrote("/workspace/shop/x.js")))
    }
}
