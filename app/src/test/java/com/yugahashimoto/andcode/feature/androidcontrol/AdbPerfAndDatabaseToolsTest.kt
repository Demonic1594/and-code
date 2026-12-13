package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

private val unsupportedExecutor =
    Proxy.newProxyInstance(AndroidControlExecutor::class.java.classLoader, arrayOf(AndroidControlExecutor::class.java)) { _, method, _ ->
        throw UnsupportedOperationException(method.name)
    } as AndroidControlExecutor

class AdbPerfAndDatabaseToolsTest {
    @get:Rule
    val folder = TemporaryFolder()

    /**
     * Answers each adb command with the canned output of the first matching key. A [ByteArray] answer is
     * written as raw bytes, as `adb exec-out` delivers a file; anything else as text.
     */
    private class FakeAdb(
        private val workspace: File,
        answers: List<Pair<String, *>>,
    ) : AndroidControlExecutor by unsupportedExecutor {
        private val answers: List<Pair<String, Any?>> = answers.map { it.first to it.second }
        val commands = mutableListOf<String>()

        override fun adbToFile(
            adbArgs: String,
            outputGuestPath: String,
            timeoutSeconds: Long,
        ): Int {
            commands += adbArgs
            val output = this.answers.firstOrNull { (key, _) -> key in adbArgs }?.second ?: ""
            val file = File(workspace, outputGuestPath.removePrefix("/workspace/")).apply { parentFile?.mkdirs() }
            when (output) {
                is ByteArray -> file.writeBytes(output)
                else -> file.writeText(output as String)
            }
            return 0
        }

        override fun ownPackageName(): String = "com.amatsuhara.andcode.debug"
    }

    private fun call(
        executor: AndroidControlExecutor,
        op: String,
        args: JSONObject,
    ): JSONObject {
        val bridge =
            AndroidControlBridge(
                rootfsDir = folder.root,
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                clock = { NOW },
                sleep = {},
            )
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pending, "req.json").writeText(JSONObject().put("op", op).put("args", args).toString())
        bridge.pollOnce()
        return JSONObject(File(bridge.bridgeDir, "responses/req.json").readText())
    }

    @Test
    fun `meminfo reads the app summary, totals and object counts`() {
        val memory = requireNotNull(AdbPerfParsers.meminfo(MEMINFO))
        assertEquals(12345, memory.getInt("pid"))
        assertEquals(48211L, memory.getLong("totalPssKb"))
        assertEquals(121396L, memory.getLong("totalRssKb"))
        assertEquals(5596L, memory.getLong("javaHeapKb"))
        assertEquals(10360L, memory.getLong("nativeHeapKb"))
        assertEquals(4060L, memory.getLong("graphicsKb"))
        assertEquals(5851L, memory.getLong("systemKb"))
        assertEquals(120, memory.getJSONObject("objects").getInt("views"))
        assertEquals(1, memory.getJSONObject("objects").getInt("activities"))
    }

    @Test
    fun `meminfo reads the older summary layout and nothing without a process`() {
        val older =
            " App Summary\n                       Pss(KB)\n                        ------\n" +
                "           Java Heap:     1,234\n         Native Heap:     2000\n\n" +
                "               TOTAL:     9000       TOTAL SWAP PSS:       12\n"
        val memory = requireNotNull(AdbPerfParsers.meminfo(older))
        assertEquals(9000L, memory.getLong("totalPssKb"))
        assertEquals(1234L, memory.getLong("javaHeapKb"))
        assertFalse(memory.has("totalRssKb"))
        assertNull(AdbPerfParsers.meminfo("No process found for: com.example.app\n"))
    }

    @Test
    fun `gfxinfo reads jank, percentiles, causes and the window of the first process`() {
        val frames = requireNotNull(AdbPerfParsers.gfxinfo(GFXINFO))
        assertEquals(8325L, frames.getLong("totalFrames"))
        assertEquals(729L, frames.getLong("jankyFrames"))
        assertEquals(8.76, frames.getDouble("jankyPercent"), 0.001)
        assertEquals(84.0, frames.getDouble("windowSeconds"), 0.001)
        val percentiles = frames.getJSONObject("frameTimeMs")
        assertEquals(6, percentiles.getInt("p50"))
        assertEquals(34, percentiles.getInt("p99"))
        val causes = frames.getJSONObject("jankCauses")
        assertEquals(502L, causes.getLong("slowUiThread"))
        assertEquals(726L, causes.getLong("frameDeadlineMissed"))
        assertFalse(causes.has("highInputLatencyLegacy"))
    }

    @Test
    fun `gfxinfo drops the placeholder percentiles of an empty window`() {
        val empty = "Total frames rendered: 0\nJanky frames: 0 (0.00%)\n50th percentile: 4950ms\n"
        val frames = requireNotNull(AdbPerfParsers.gfxinfo(empty))
        assertFalse(frames.has("frameTimeMs"))
        assertNull(AdbPerfParsers.gfxinfo("No process found for: com.example.app\n"))
    }

    @Test
    fun `fully drawn times keep this app's lines after the start`() {
        val log =
            "1702289000.000  1  1 I ActivityTaskManager: Fully drawn com.example.app/.MainActivity: +900ms\n" +
                "1702290001.000  1  1 I ActivityTaskManager: Fully drawn com.example.app/.MainActivity: +1s234ms\n" +
                "1702290002.000  1  1 I ActivityTaskManager: Fully drawn com.other/.Main: +50ms\n" +
                "1702290003.000  1  1 I ActivityTaskManager: Fully drawn com.example.app/.MainActivity: +880ms\n"
        assertEquals(listOf(1234L, 880L), AdbPerfParsers.fullyDrawnMillis(log, "com.example.app", NOW))
        val spread = requireNotNull(AdbPerfParsers.spread(listOf(400L, 100L, 300L, 200L)))
        assertEquals(250L, spread.getLong("medianMs"))
        assertEquals(100L, spread.getLong("minMs"))
        assertEquals(400L, spread.getLong("maxMs"))
    }

    @Test
    fun `app perf reads memory and frames in one call and can restart the frame window`() {
        val adb = FakeAdb(folder.root, listOf("dumpsys" to "4321\nANDCODE_SPLIT\n$MEMINFO\nANDCODE_SPLIT\n$GFXINFO"))
        val response = call(adb, "adbAppPerf", JSONObject().put("packageName", "com.example.app").put("resetFrames", true))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals(4321, data.getInt("pid"))
        assertEquals(48211L, data.getJSONObject("memory").getLong("totalPssKb"))
        assertEquals(8325L, data.getJSONObject("frames").getLong("totalFrames"))
        assertTrue(adb.commands.single().endsWith("dumpsys gfxinfo com.example.app reset >/dev/null'"))
        assertTrue(File(folder.root, AdbToolRunner.TMP_DIR).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `app perf says when the app is not running`() {
        val adb = FakeAdb(folder.root, listOf("dumpsys" to "\nANDCODE_SPLIT\nNo process found\nANDCODE_SPLIT\nNo process found"))
        val data = call(adb, "adbAppPerf", JSONObject().put("packageName", "com.example.app")).getJSONObject("data")
        assertFalse(data.getBoolean("running"))
        assertTrue(data.getString("note").contains("not running"))
    }

    @Test
    fun `startup resolves the launcher screen and summarizes cold launches`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "resolve-activity" to "priority=0 preferredOrder=0\ncom.example.app/.MainActivity\n",
                    "am start" to "Starting: Intent { cmp=com.example.app/.MainActivity }\nStatus: ok\nLaunchState: COLD\nTotalTime: 640\n",
                    "logcat" to "1702290003.000  1  1 I ActivityTaskManager: Fully drawn com.example.app/.MainActivity: +1s100ms\n",
                ),
            )
        val response = call(adb, "adbAppStartup", JSONObject().put("packageName", "com.example.app").put("runs", 2))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals("com.example.app/.MainActivity", data.getString("activity"))
        assertEquals(2, data.getJSONArray("runs").length())
        assertEquals("COLD", data.getJSONArray("runs").getJSONObject(0).getString("launchState"))
        assertEquals(640L, data.getJSONObject("totalTime").getLong("medianMs"))
        assertEquals(1100L, data.getJSONObject("fullyDrawn").getLong("medianMs"))
        assertEquals(
            "shell 'am force-stop com.example.app; sleep 1; am start -W -n com.example.app/.MainActivity'",
            adb.commands[1],
        )
    }

    @Test
    fun `startup refuses AndCode itself, protected apps and screens of other apps`() {
        val adb = FakeAdb(folder.root, emptyList())
        assertFalse(call(adb, "adbAppStartup", JSONObject().put("packageName", "com.amatsuhara.andcode.debug")).getBoolean("ok"))
        assertFalse(call(adb, "adbAppStartup", JSONObject().put("packageName", "com.x8bit.bitwarden")).getBoolean("ok"))
        val otherScreen = JSONObject().put("packageName", "com.example.app").put("activity", "com.other/.Main")
        assertFalse(call(adb, "adbAppStartup", otherScreen).getBoolean("ok"))
        val injected = JSONObject().put("packageName", "com.example.app").put("activity", "com.example.app/.A;reboot")
        assertFalse(call(adb, "adbAppStartup", injected).getBoolean("ok"))
        assertTrue(adb.commands.isEmpty())
    }

    @Test
    fun `db list keeps databases and leaves out their sidecar files`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "find" to
                        "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n" +
                        "36864 1702290000 ./databases/app_database\n" +
                        "8272 1702290000 ./databases/app_database-wal\n" +
                        "32768 1702290000 ./databases/app_database-shm\n" +
                        "4096 1702290000 ./files/cache.sqlite\n" +
                        "120 1702290000 ./files/settings.json\n",
                ),
            )
        val response = call(adb, "adbAppDbList", JSONObject().put("packageName", "com.example.app"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val databases = response.getJSONObject("data").getJSONArray("databases")
        assertEquals(2, databases.length())
        assertEquals("databases/app_database", databases.getJSONObject(0).getString("database"))
        assertTrue(databases.getJSONObject(0).getBoolean("wal"))
        assertEquals("files/cache.sqlite", databases.getJSONObject(1).getString("database"))
    }

    @Test
    fun `db list explains a release build`() {
        val adb = FakeAdb(folder.root, listOf("find" to "run-as: package not debuggable: com.example.app\nANDCODE_SPLIT\n"))
        val response = call(adb, "adbAppDbList", JSONObject().put("packageName", "com.example.app"))
        assertFalse(response.getBoolean("ok"))
        assertTrue(response.getString("error"), response.getString("error").contains("not debuggable"))
    }

    @Test
    fun `db copy brings the database and its wal into the workspace`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n8272 databases/app.db-wal\n",
                    "cat databases/app.db-wal" to WAL,
                    "cat databases/app.db" to SQLITE_EMPTY,
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        val path = data.getString("path")
        assertEquals("/workspace/.and-code/android-bridge/databases/com.example.app/databases_app.db", path)
        assertTrue(WAL.contentEquals(File(folder.root, path.removePrefix("/workspace/") + "-wal").readBytes()))
        assertEquals(listOf("db", "wal"), data.getJSONArray("copied").let { a -> (0 until a.length()).map(a::getString) })
        assertEquals("exec-out 'run-as com.example.app cat databases/app.db'", adb.commands[1])
    }

    @Test
    fun `db copy brings the database and its rollback journal into the workspace`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n512 databases/app.db-journal\n",
                    "cat databases/app.db-journal" to JOURNAL,
                    "cat databases/app.db" to SQLITE_EMPTY,
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val copied = response.getJSONObject("data").getJSONArray("copied").let { a -> (0 until a.length()).map(a::getString) }
        assertEquals(listOf("db", "journal"), copied)
    }

    @Test
    fun `db copy accepts a rollback journal left behind by PERSIST mode, whose header is zeroed`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n532 databases/app.db-journal\n",
                    "cat databases/app.db-journal" to COLD_JOURNAL,
                    "cat databases/app.db" to SQLITE_EMPTY,
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val copied = response.getJSONObject("data").getJSONArray("copied").let { a -> (0 until a.length()).map(a::getString) }
        assertEquals(listOf("db", "journal"), copied)
    }

    @Test
    fun `db copy of a database with no log at all succeeds`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n",
                    "cat databases/app.db" to SQLITE_EMPTY,
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val copied = response.getJSONObject("data").getJSONArray("copied").let { a -> (0 until a.length()).map(a::getString) }
        assertEquals(listOf("db"), copied)
    }

    @Test
    fun `db copy refuses a log that did not copy instead of answering from older data`() {
        // cat failed on the phone, so the "log" holds the error line adb printed.
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n8272 databases/app.db-wal\n",
                    "cat databases/app.db-wal" to "cat: databases/app.db-wal: Permission denied\n",
                    "cat databases/app.db" to "SQLite format 3\u0000rest of the file",
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertFalse(response.toString(), response.getBoolean("ok"))
        assertTrue(response.getString("error").contains("its wal could not be read"))
        val base = File(folder.root, ".and-code/android-bridge/databases/com.example.app")
        assertFalse(File(base, "databases_app.db").exists())
        assertFalse(File(base, "databases_app.db-wal").exists())
    }

    @Test
    fun `db copy removes the logs it already copied when a later one fails`() {
        // The wal copies well, the journal does not: neither the database nor the good log is left behind.
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "cat databases/app.db-journal" to "cat: databases/app.db-journal: No such file\n",
                    "cat databases/app.db-wal" to WAL,
                    "cat databases/app.db" to SQLITE_EMPTY,
                    "stat -c" to
                        "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n8272 databases/app.db-wal\n" +
                        "9 databases/app.db-journal\n",
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertFalse(response.toString(), response.getBoolean("ok"))
        val base = File(folder.root, ".and-code/android-bridge/databases/com.example.app")
        assertFalse(File(base, "databases_app.db").exists())
        assertFalse(File(base, "databases_app.db-wal").exists())
        assertFalse(File(base, "databases_app.db-journal").exists())
    }

    @Test
    fun `db copy does not mistake a non-empty database that copied back empty for an empty one`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n36864 databases/app.db\n",
                    "cat databases/app.db" to "",
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "app.db"))

        assertFalse(response.toString(), response.getBoolean("ok"))
        assertTrue(response.getString("error").contains("not an SQLite database"))
        assertFalse(File(folder.root, ".and-code/android-bridge/databases/com.example.app/databases_app.db").exists())
    }

    @Test
    fun `db copy accepts an empty database and an empty or missing log`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n0 databases/empty.db\n0 databases/empty.db-wal\n",
                    "cat databases/empty.db-wal" to "",
                    "cat databases/empty.db" to "",
                ),
            )
        val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "empty.db"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val copied = response.getJSONObject("data").getJSONArray("copied").let { a -> (0 until a.length()).map(a::getString) }
        assertEquals(listOf("db", "wal"), copied)
    }

    @Test
    fun `db copy refuses a file that is not a database and paths outside the app's folders`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "stat -c" to "ANDCODE_RUN_AS_OK\nANDCODE_SPLIT\n10 files/notes.db\n",
                    "cat files/notes.db" to "plain text",
                ),
            )
        val notDb = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", "files/notes.db"))
        assertFalse(notDb.getBoolean("ok"))
        assertTrue(notDb.getString("error").contains("not an SQLite database"))
        assertFalse(File(folder.root, ".and-code/android-bridge/databases/com.example.app/files_notes.db").exists())

        val commandsBefore = adb.commands.size
        for (bad in listOf("../../shared_prefs/x.xml", "shared_prefs/auth.xml", "app.db;reboot", "databases/a b.db", "/data/x.db")) {
            val response = call(adb, "adbAppDbCopy", JSONObject().put("packageName", "com.example.app").put("database", bad))
            assertFalse(bad, response.getBoolean("ok"))
        }
        assertFalse(call(adb, "adbAppDbList", JSONObject().put("packageName", "com.amatsuhara.andcode.debug")).getBoolean("ok"))
        assertEquals(commandsBefore, adb.commands.size)
    }

    companion object {
        private const val NOW = 1_702_290_000_000L

        /** The start of a real write-ahead log: its magic number, then the format version and page size. */
        private val WAL = AdbAppDatabaseTools.WAL_MAGICS.first() + byteArrayOf(0x00, 0x2d, 0x10, 0x00) + ByteArray(8)

        /** The start of a real rollback journal: its magic number, then the record count. */
        private val JOURNAL = AdbAppDatabaseTools.JOURNAL_MAGIC + ByteArray(8)

        /** A rollback journal in Android's default PERSIST mode between transactions: its full size, its header zeroed. */
        private val COLD_JOURNAL = ByteArray(532)

        private val SQLITE_EMPTY = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        val MEMINFO =
            """
            Applications Memory Usage (in Kilobytes):
            Uptime: 524700000 Realtime: 600000000

            ** MEMINFO in pid 12345 [com.example.app] **
                               Pss  Private  Private  SwapPss      Rss     Heap     Heap     Heap
                             Total    Dirty    Clean    Dirty    Total     Size    Alloc     Free
                            ------   ------   ------   ------   ------   ------   ------   ------
              Native Heap    10421    10360        0        0    12208    15396    11622     3773
              Dalvik Heap     5011     4972        0        0     9696    12010     6005     6005
                    TOTAL    48211    32508     9852        0   121396    27406    17627     9778

             App Summary
                                   Pss(KB)                        Rss(KB)
                                    ------                         ------
                       Java Heap:     5596                          16312
                     Native Heap:    10360                          12208
                            Code:    10208                          57312
                           Stack:     1024                           1032
                        Graphics:     4060                           4060
                   Private Other:    11112
                          System:     5851
                         Unknown:                                    3164

                       TOTAL PSS:    48211            TOTAL RSS:   121396       TOTAL SWAP PSS:        0

             Objects
                           Views:      120         ViewRootImpl:        1
                     AppContexts:        5           Activities:        1
                          Assets:       25        AssetManagers:        0
            """.trimIndent()

        val GFXINFO =
            """
            Applications Graphics Acceleration Info:
            Uptime: 524700000 Realtime: 600000000

            ** Graphics info for pid 31148 [com.example.app] **

            Stats since: 524615985046231ns
            Total frames rendered: 8325
            Janky frames: 729 (8.76%)
            Janky frames (legacy): 712 (8.55%)
            50th percentile: 6ms
            90th percentile: 9ms
            95th percentile: 13ms
            99th percentile: 34ms
            Number Missed Vsync: 293
            Number High input latency: 47
            Number Slow UI thread: 502
            Number Slow bitmap uploads: 44
            Number Slow issue draw commands: 135
            Number Frame deadline missed: 726
            Number Frame deadline missed (legacy): 700
            50th gpu percentile: 4ms

            ** Graphics info for pid 31200 [com.example.app:remote] **

            Stats since: 1ns
            Total frames rendered: 3
            Janky frames: 3 (100.00%)
            """.trimIndent()
    }
}
