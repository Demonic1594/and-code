package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.InputStream

/**
 * Puts [content] at [relativePath] in the guest [rootfs] as an executable script, through
 * [GuestFiles.write]: written to a temporary file beside it, then renamed over it. The rename
 * replaces whatever is there, so a link the guest made to one of this app's own files is replaced,
 * never written through, and a linked folder on the way is refused; and a script that is running
 * keeps reading the file it opened, never one cut short mid-write.
 */
internal fun replaceGuestScript(
    rootfs: File,
    relativePath: String,
    content: InputStream,
) {
    GuestFiles.write(rootfs, relativePath, GuestFiles.EXECUTABLE) { output -> content.copyTo(output) }
}

/**
 * Deletes the compiled code Python keeps for the guest scripts in `usr/local/bin`, to be called once they
 * have been replaced. Python runs what it finds there, and a file can be marked as never compared with
 * its source, so one the guest put there would outlive the script it stands for. The files server kept
 * its own under `/root/.cache` before, where nothing reads it any more; that goes too. A link is
 * removed itself, never followed.
 */
internal fun deleteCompiledGuestScripts(rootfs: File) {
    COMPILED_SCRIPT_FOLDERS.forEach { GuestFiles.deleteTree(rootfs, it) }
}

private val COMPILED_SCRIPT_FOLDERS = listOf("usr/local/bin/__pycache__", "root/.cache/and-code/pycache")
