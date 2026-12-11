package com.yugahashimoto.andcode.feature.androidcontrol

import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.CHECK_TIMEOUT_SECONDS
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.SPLIT
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.ok
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.requiredString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * Reads the SQLite databases in a debuggable app's private data over Wireless ADB, the way
 * Android Studio's Device Explorer does: `run-as <package>` (which Android allows only for
 * debuggable builds) lists the files and `adb exec-out` copies one database, with its WAL or
 * rollback journal, into the workspace. The guest MCP server then opens that copy read-only, so
 * nothing on the phone is ever written.
 */
internal class AdbAppDatabaseTools(
    private val runner: AdbToolRunner,
) {
    fun execute(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "adbAppDbList" -> list(args)
            "adbAppDbCopy" -> copy(args)
            else -> null
        }

    private fun list(args: JSONObject): JSONObject {
        val packageName = runner.requireOtherApp(requiredString(args, "packageName"))
        val output =
            runner.shell(
                "${runAsCheck(packageName)}; echo $SPLIT; " +
                    "run-as $packageName find $SEARCH_DIRS -maxdepth 3 -type f -exec stat -c \"%s %Y %n\" {} + 2>/dev/null",
                CHECK_TIMEOUT_SECONDS,
                "dblist",
            )
        requireRunAs(packageName, output.substringBefore(SPLIT))
        val files =
            output.substringAfter(SPLIT).lineSequence().mapNotNull { line ->
                FILE_LINE.matchEntire(line.trim())?.destructured?.let { (size, mtime, path) ->
                    Triple(path.removePrefix("./"), size.toLong(), mtime.toLong())
                }
            }.toList()
        val names = files.map { it.first }.toSet()
        val databases =
            files.filter { (path) -> isDatabaseFile(path) }.sortedBy { it.first }.map { (path, size, mtime) ->
                JSONObject()
                    .put("database", path)
                    .put("sizeBytes", size)
                    .put("modified", Instant.ofEpochSecond(mtime).toString())
                    .put("wal", "$path-wal" in names)
            }
        val data = JSONObject().put("package", packageName).put("databases", JSONArray(databases))
        if (databases.isEmpty()) data.put("note", "No SQLite databases in $packageName's databases, files or no_backup folders yet.")
        return ok(data)
    }

    private fun copy(args: JSONObject): JSONObject {
        val packageName = runner.requireOtherApp(requiredString(args, "packageName"))
        val database = databasePath(requiredString(args, "database"))
        val sidecars = listOf("$database-wal", "$database-journal")
        val output =
            runner.shell(
                "${runAsCheck(packageName)}; echo $SPLIT; " +
                    "run-as $packageName stat -c \"%s %n\" $database ${sidecars.joinToString(" ")} 2>/dev/null",
                CHECK_TIMEOUT_SECONDS,
                "dbstat",
            )
        requireRunAs(packageName, output.substringBefore(SPLIT))
        val sizes =
            output.substringAfter(SPLIT).lineSequence().mapNotNull { line ->
                SIZE_LINE.matchEntire(line.trim())?.destructured?.let { (size, path) -> path.removePrefix("./") to size.toLong() }
            }.toMap()
        val size = requireNotNull(sizes[database]) { "$database is not in $packageName's data. List the databases first." }
        require(sizes.values.sum() <= MAX_COPY_BYTES) { "$database is over ${MAX_COPY_BYTES / BYTES_PER_MB} MB, too large to copy" }

        val guestBase = "/workspace/$DATABASES_DIR/$packageName/${database.replace('/', '_')}"
        (listOf("", "-wal", "-journal", "-shm")).forEach { runner.hostFile(guestBase + it).delete() }
        val main = runner.execOutToFile("run-as $packageName cat $database", guestBase, COPY_TIMEOUT_SECONDS)
        if (!hasSqliteHeader(main)) {
            val detail = if (main.isFile) main.readBytes().take(MAX_ERROR_CHARS).toByteArray().decodeToString().trim() else ""
            main.delete()
            error("$database is not an SQLite database, or copying it failed${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
        val copiedSidecars =
            sidecars.filter { it in sizes }.map { sidecar ->
                runner.execOutToFile("run-as $packageName cat $sidecar", guestBase + sidecar.removePrefix(database), COPY_TIMEOUT_SECONDS)
                sidecar.removePrefix("$database-")
            }
        return ok(
            JSONObject()
                .put("package", packageName)
                .put("database", database)
                .put("path", guestBase)
                .put("sizeBytes", size)
                .put("copied", JSONArray(listOf("db") + copiedSidecars))
                .put("copiedAt", Instant.ofEpochMilli(runner.clock()).toString()),
        )
    }

    private fun runAsCheck(packageName: String): String = "run-as $packageName true 2>&1 && echo $RUN_AS_OK"

    private fun requireRunAs(
        packageName: String,
        output: String,
    ) {
        if (RUN_AS_OK in output) return
        val reason = output.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty().take(MAX_ERROR_CHARS)
        throw IllegalArgumentException(
            "Can't read $packageName's private data: it must be an installed debuggable (debug) build. " +
                (if (reason.isNotEmpty()) "Android said: $reason" else ""),
        )
    }

    private fun hasSqliteHeader(file: File): Boolean {
        if (!file.isFile || file.length() < SQLITE_HEADER.size) return false
        val head = ByteArray(SQLITE_HEADER.size)
        file.inputStream().use { it.read(head) }
        return head.contentEquals(SQLITE_HEADER)
    }

    companion object {
        const val DATABASES_DIR = "${AndroidControlBridge.BRIDGE_RELATIVE_PATH}/databases"
        private const val RUN_AS_OK = "ANDCODE_RUN_AS_OK"
        private const val SEARCH_DIRS = "databases files no_backup"
        private const val COPY_TIMEOUT_SECONDS = 120L
        private const val BYTES_PER_MB = 1_048_576L
        private const val MAX_COPY_BYTES = 256 * BYTES_PER_MB
        private const val MAX_ERROR_CHARS = 300
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        private val FILE_LINE = Regex("(\\d+) (\\d+) (\\S+)")
        private val SIZE_LINE = Regex("(\\d+) (\\S+)")
        private val SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal", "-lock")
        private val DATABASE_EXTENSIONS = listOf(".db", ".sqlite", ".sqlite3", ".db3")
        private const val SEGMENT = "[A-Za-z0-9_][A-Za-z0-9_.@+-]*"
        private val DATABASE_PATH = Regex("(databases|files|no_backup)(/$SEGMENT){1,3}")

        /** Whether [path] (relative to the app's data folder) looks like a database file rather than a sidecar. */
        fun isDatabaseFile(path: String): Boolean {
            if (SIDECAR_SUFFIXES.any(path::endsWith)) return false
            // Room and SQLiteOpenHelper names often have no extension, so everything in databases/ counts.
            return path.startsWith("databases/") || DATABASE_EXTENSIONS.any { path.endsWith(it, ignoreCase = true) }
        }

        /** `app.db` means `databases/app.db`; anything else must stay inside databases, files or no_backup. */
        fun databasePath(value: String): String {
            val path = if ('/' in value) value.removePrefix("./") else "databases/$value"
            require(DATABASE_PATH.matches(path) && path.length <= MAX_PATH_LENGTH) {
                "database must be a name from the list, like app.db or files/cache.sqlite"
            }
            return path
        }

        private const val MAX_PATH_LENGTH = 255
    }
}
