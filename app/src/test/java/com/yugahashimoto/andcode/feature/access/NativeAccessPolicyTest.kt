package com.yugahashimoto.andcode.feature.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeAccessPolicyTest {
    private fun decide(
        path: String,
        vararg rules: AccessRule,
        tool: NativeTool = NativeTool.WATCH_FILE,
    ) = NativeAccessPolicy.decide(tool, path, rules.toList())

    @Test
    fun `paths are made absolute and clean, and a climb is refused`() {
        assertEquals("/sdcard/a/b.txt", NativeAccessPolicy.normalize(" /sdcard//a/./b.txt/ "))
        assertNull(NativeAccessPolicy.normalize("sdcard/a"))
        assertNull(NativeAccessPolicy.normalize("/workspace/../etc/passwd"))
        assertTrue(decide("/workspace/../etc/passwd") is AccessVerdict.Deny)
    }

    @Test
    fun `the workspace is allowed and anything else is asked`() {
        assertEquals(AccessVerdict.Allow, decide("/workspace/app/out.log"))
        assertEquals(AccessVerdict.Ask, decide("/sdcard/Download/out.log"))
        assertEquals(AccessVerdict.Ask, decide("/root/notes.txt"))
    }

    @Test
    fun `AndCode's own folders are refused whatever the rules say`() {
        val allowAll = AccessRule(NativeAccessPolicy.ANY_TOOL, "/**", AccessEffect.ALLOW)
        listOf(
            "/root/.local/share/and-code/android-bridge/pending/x.json",
            "/root/.andcode/claude-bridge/always-rules.json",
            "/workspace/.and-code/watch-bridge/x.json",
            "/proc/self/environ",
        ).forEach { path -> assertTrue(path, decide(path, allowAll) is AccessVerdict.Deny) }
    }

    @Test
    fun `a deny rule wins over an allow rule and over the workspace`() {
        val allow = AccessRule(NativeAccessPolicy.ANY_TOOL, "/sdcard/**", AccessEffect.ALLOW)
        val deny = AccessRule(NativeAccessPolicy.ANY_TOOL, "/sdcard/DCIM/**", AccessEffect.DENY)
        assertEquals(AccessVerdict.Allow, decide("/sdcard/Download/a.apk", allow, deny))
        assertTrue(decide("/sdcard/DCIM/photo.jpg", allow, deny) is AccessVerdict.Deny)
        val secrets = AccessRule(NativeAccessPolicy.ANY_TOOL, "/workspace/*/.env", AccessEffect.DENY)
        assertTrue(decide("/workspace/app/.env", secrets) is AccessVerdict.Deny)
    }

    @Test
    fun `a rule for one tool leaves the others asking`() {
        val apkOnly = AccessRule(NativeTool.ANDROID_INSTALL_APK.id, "/sdcard/Download/*.apk", AccessEffect.ALLOW)
        assertEquals(AccessVerdict.Allow, decide("/sdcard/Download/app.apk", apkOnly, tool = NativeTool.ANDROID_INSTALL_APK))
        assertEquals(AccessVerdict.Ask, decide("/sdcard/Download/app.apk", apkOnly, tool = NativeTool.WATCH_FILE))
    }

    @Test
    fun `one star stays in its folder, two stars go any depth, and a folder pattern covers the folder`() {
        assertTrue(NativeAccessPolicy.matches("/sdcard/*.apk", "/sdcard/a.apk"))
        assertFalse(NativeAccessPolicy.matches("/sdcard/*.apk", "/sdcard/sub/a.apk"))
        assertTrue(NativeAccessPolicy.matches("/sdcard/**", "/sdcard/sub/deeper/a.apk"))
        assertTrue(NativeAccessPolicy.matches("/sdcard/Download/**", "/sdcard/Download"))
        assertFalse(NativeAccessPolicy.matches("/sdcard/Download/**", "/sdcard/Downloads/a"))
        assertFalse(NativeAccessPolicy.matches("/sdcard/a.b", "/sdcard/aXb"))
    }

    @Test
    fun `always covers the folder the path is in`() {
        assertEquals("/sdcard/Download/**", NativeAccessPolicy.alwaysPattern("/sdcard/Download/app.apk"))
        assertTrue(NativeAccessPolicy.isValidPattern("/sdcard/**"))
        assertFalse(NativeAccessPolicy.isValidPattern("sdcard/**"))
        assertFalse(NativeAccessPolicy.isValidPattern("/sdcard/../etc"))
    }

    @Test
    fun `other names of shared storage are the same files for rules`() {
        val deny = AccessRule(NativeAccessPolicy.ANY_TOOL, "/sdcard/Download/**", AccessEffect.DENY)
        assertTrue(decide("/storage/emulated/0/Download/x.apk", deny) is AccessVerdict.Deny)
        assertTrue(decide("/storage/self/primary/Download/x.apk", deny) is AccessVerdict.Deny)
        val allow = AccessRule(NativeAccessPolicy.ANY_TOOL, "/storage/emulated/0/Docs/**", AccessEffect.ALLOW)
        assertEquals(AccessVerdict.Allow, decide("/sdcard/Docs/a.txt", allow))
        assertEquals("/sdcard/Download/**", NativeAccessPolicy.alwaysPattern("/storage/emulated/0/Download/x.apk"))
        assertTrue(NativeAccessPolicy.isDeviceStorage("/storage/1A2B-3C4D/a.txt"))
        assertFalse(NativeAccessPolicy.isDeviceStorage("/root/a.txt"))
        assertFalse(NativeAccessPolicy.isDeviceStorage("/storagex/a.txt"))
    }

    @Test
    fun `always on a file directly under the root or the home folder covers only that file`() {
        assertEquals("/root/.bashrc", NativeAccessPolicy.alwaysPattern("/root/.bashrc"))
        assertEquals("/root/notes/**", NativeAccessPolicy.alwaysPattern("/root/notes/a.txt"))
        assertEquals("/app.apk", NativeAccessPolicy.alwaysPattern("/app.apk"))
        val deny = AccessRule(NativeTool.WATCH_FILE.id, NativeAccessPolicy.alwaysPattern("/app.apk"), AccessEffect.DENY)
        assertEquals(AccessVerdict.Allow, decide("/workspace/a.txt", deny))
        assertTrue(decide("/app.apk", deny) is AccessVerdict.Deny)
    }

    private fun folder(
        path: String,
        vararg rules: AccessRule,
    ) = NativeAccessPolicy.decide(NativeTool.READ_FILES, AccessTarget(path, folder = true), rules.toList())

    private fun rule(
        pattern: String,
        effect: AccessEffect,
    ) = AccessRule(NativeTool.READ_FILES.id, pattern, effect)

    @Test
    fun `a folder is allowed only by a rule for all that is in it`() {
        assertEquals(AccessVerdict.Ask, folder(BUILDS))
        assertEquals(AccessVerdict.Allow, folder(BUILDS, rule(ALL_BUILDS, AccessEffect.ALLOW)))
        assertEquals(AccessVerdict.Allow, folder("/root/builds/a", rule(ALL_BUILDS, AccessEffect.ALLOW)))
        assertEquals(AccessVerdict.Ask, folder(BUILDS, rule("/root/builds/*", AccessEffect.ALLOW)))
        assertEquals(AccessVerdict.Ask, folder(BUILDS, rule("/root/*", AccessEffect.ALLOW)))
        assertEquals(AccessVerdict.Allow, folder("/workspace"))
    }

    @Test
    fun `a folder is refused when a deny rule covers something in it`() {
        val all = rule("/**", AccessEffect.ALLOW)
        listOf(ALL_BUILDS, "/root/builds/keys/**", "/root/builds/*/id.key", "/root/**/id.key", "/root/builds/a.txt").forEach {
            assertTrue(it, folder(BUILDS, all, rule(it, AccessEffect.DENY)) is AccessVerdict.Deny)
        }
        listOf("/root/other/**", "/root/*.key", "/root/builds2/**", "/sdcard/**/id.key").forEach {
            assertEquals(it, AccessVerdict.Allow, folder(BUILDS, all, rule(it, AccessEffect.DENY)))
        }
        assertTrue(folder("/sdcard", all, rule("/storage/emulated/0/DCIM/**", AccessEffect.DENY)) is AccessVerdict.Deny)
    }

    @Test
    fun `on shared storage a rule holds whatever the case, as the files do`() {
        val all = rule("/**", AccessEffect.ALLOW)
        val photos = rule("/sdcard/DCIM/**", AccessEffect.DENY)
        listOf("/sdcard/dcim", "/storage/emulated/0/Dcim/a.jpg").forEach { path ->
            assertTrue(path, NativeAccessPolicy.decide(NativeTool.READ_FILES, path, listOf(all, photos)) is AccessVerdict.Deny)
        }
        assertTrue(folder("/sdcard/dcim/2026", all, photos) is AccessVerdict.Deny)
        assertEquals(AccessVerdict.Allow, folder("/root/Builds", all, rule("/root/builds/**", AccessEffect.DENY)))
    }

    @Test
    fun `a folder that holds AndCode's own folders is refused whatever the rules say`() {
        val all = rule("/**", AccessEffect.ALLOW)
        listOf("/", "/root", "/root/.local", "/root/.andcode").forEach { assertTrue(it, folder(it, all) is AccessVerdict.Deny) }
        assertEquals(AccessVerdict.Allow, folder("/root/.gradle", all))
    }

    @Test
    fun `always covers all of a folder, and paths share their deepest folder`() {
        assertEquals(ALL_BUILDS, NativeAccessPolicy.alwaysPattern(AccessTarget(BUILDS, folder = true)))
        val file = AccessTarget("/root/builds/a/x.txt")
        assertEquals("/root/builds/a", NativeAccessPolicy.commonFolder(listOf(file, AccessTarget("/root/builds/a/y.txt"))))
        assertEquals(BUILDS, NativeAccessPolicy.commonFolder(listOf(file, AccessTarget("/root/builds/b", folder = true))))
        assertEquals("/", NativeAccessPolicy.commonFolder(listOf(file, AccessTarget("/sdcard/y.txt"))))
    }

    private companion object {
        const val BUILDS = "/root/builds"
        const val ALL_BUILDS = "/root/builds/**"
    }
}
