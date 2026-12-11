package com.yugahashimoto.andcode.feature.browser

import android.os.Build
import android.os.FileObserver
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Wakes the browser command loop the moment a guest's browser tool writes its command, rather than
 * at the loop's next poll: an inotify watch (FileObserver) on the folder of [BROWSER_COMMAND_PATH] in
 * each rootfs a local agent runs in. The tool writes the command beside it and renames it into place,
 * so the rename (or a write in place, from an older script) is what wakes it.
 *
 * The folder exists only once a tool has written there, and goes with the rootfs when the runtime is
 * set up again, so every wait first watches each folder that exists and is not watched yet; one that
 * goes away is let go and watched again once it is back. The loop's poll covers whatever a watch
 * misses meanwhile.
 */
internal class BrowserCommandObserver(
    private val runtimeDirectory: File,
) : BrowserCommandSignal {
    private val changes = Channel<Unit>(Channel.CONFLATED)

    /** By folder path; guarded by this object, since events come on FileObserver's own thread. */
    private val observers = HashMap<String, FileObserver>()

    override suspend fun awaitCommand(timeoutMillis: Long) {
        watchCommandFolders()
        withTimeoutOrNull(timeoutMillis) { changes.receive() }
    }

    @Synchronized
    override fun stop() {
        observers.values.forEach(FileObserver::stopWatching)
        observers.clear()
    }

    @Synchronized
    private fun watchCommandFolders() {
        ROOTFS_FOLDERS
            .mapNotNull { rootfs -> File(runtimeDirectory, rootfs).resolve(BROWSER_COMMAND_PATH).parentFile }
            .filter { folder -> folder.absolutePath !in observers && folder.isDirectory }
            .forEach { folder -> observers[folder.absolutePath] = observer(folder).also(FileObserver::startWatching) }
    }

    @Synchronized
    private fun forget(path: String) {
        observers.remove(path)?.stopWatching()
    }

    private fun observer(folder: File): FileObserver =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) CommandFolderObserver(folder) else CommandFolderObserver(folder.absolutePath)

    private inner class CommandFolderObserver : FileObserver {
        private val path: String

        @RequiresApi(Build.VERSION_CODES.Q)
        constructor(folder: File) : super(folder, MASK) {
            path = folder.absolutePath
        }

        @Suppress("DEPRECATION") // The File constructor needs API 29.
        constructor(path: String) : super(path, MASK) {
            this.path = path
        }

        override fun onEvent(
            event: Int,
            name: String?,
        ) {
            when {
                event and (DELETE_SELF or MOVE_SELF) != 0 -> forget(path)
                name == COMMAND_FILE_NAME -> changes.trySend(Unit)
            }
        }
    }

    private companion object {
        /** Where local agents run: the shared Alpine rootfs and Antigravity's own Debian one ([guestRootfs]). */
        val ROOTFS_FOLDERS = listOf("environment/rootfs", "environment/antigravity-rootfs")
        val COMMAND_FILE_NAME = File(BROWSER_COMMAND_PATH).name
        const val MASK = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    }
}
