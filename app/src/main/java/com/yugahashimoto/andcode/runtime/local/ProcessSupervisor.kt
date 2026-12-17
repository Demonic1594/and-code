package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket

/** What to do when a supervised process exits without being stopped. */
enum class RestartPolicy {
    /** Leave it stopped; the user or the agent starts it again. */
    NEVER,

    /** Start it again after a non-zero exit, up to [ProcessSupervisor.MAX_RESTARTS] in a row (a ten-minute run resets the count). */
    ON_CRASH,

    /** Start it again after any exit, with the same limit. */
    ALWAYS,
}

enum class SupervisedStatus { RUNNING, RESTARTING, CRASHED, EXITED, STOPPED }

/** A process to keep running: [command] runs under `sh -lc` in [directory], a guest path. */
data class SupervisedProcessSpec(
    val name: String,
    val command: String,
    val directory: String = "/workspace",
    val port: Int? = null,
    val restart: RestartPolicy = RestartPolicy.ON_CRASH,
    /** Stopped after this long, so a forgotten server cannot hold the wake lock for days; null is no limit. */
    val maxRunMinutes: Int? = DEFAULT_MAX_RUN_MINUTES,
    /**
     * Whether to read the port from the output. Off for a process that prints someone else's address
     * (a tunnel names the server it forwards to), which would otherwise claim that server's port.
     */
    val detectPort: Boolean = true,
) {
    companion object {
        const val DEFAULT_MAX_RUN_MINUTES = 240
        private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$")

        fun isValidName(name: String): Boolean = NAME.matches(name)
    }
}

data class SupervisedProcess(
    val spec: SupervisedProcessSpec,
    val status: SupervisedStatus,
    val startedAtMillis: Long,
    val exitCode: Int? = null,
    val restarts: Int = 0,
    /** The port given at start, else the first local URL the process printed. */
    val port: Int? = spec.port,
)

/** A started guest process. */
interface GuestProcessHandle {
    /** Blocks until the process exits and returns its exit code. */
    fun waitFor(): Int

    /** Ends the process and everything it started. */
    fun kill()
}

fun interface GuestProcessLauncher {
    /** Starts [spec] with its output appended to [log]. Throws when it cannot start at all. */
    fun start(
        spec: SupervisedProcessSpec,
        log: File,
    ): GuestProcessHandle
}

/** Keeps the list of processes, so the app can offer to bring them back after it was closed. */
interface SupervisorStore {
    fun load(): List<SupervisedProcessSpec>

    fun save(specs: List<SupervisedProcessSpec>)
}

/**
 * A piece of a process's output, read from a cursor by [ProcessSupervisor.readLog].
 *
 * A cursor names one start of the process and a byte offset in everything that start printed, so it
 * stays valid when the log is trimmed and is recognised as stale after a restart.
 */
data class LogChunk(
    val text: String,
    /** Where the next read continues: passing it back returns only output written after [text]. */
    val cursor: String,
    /** The cursor given was from an earlier start (or not one at all): [text] starts this start's output. */
    val reset: Boolean,
    /** Output after the cursor that was trimmed away before it could be read. */
    val skippedBytes: Long,
    /** More output is already waiting after [text]; read again from [cursor]. */
    val more: Boolean,
)

sealed interface StartResult {
    data class Started(val process: SupervisedProcess) : StartResult

    data class AlreadyRunning(val process: SupervisedProcess) : StartResult

    data class LimitReached(val limit: Int) : StartResult

    data class PortTaken(val port: Int, val by: String) : StartResult

    data object InvalidName : StartResult

    data class Failed(val reason: String) : StartResult
}

/**
 * Owns long-running guest processes (dev servers, watchers) for the agents, so they outlive the
 * agent's turn, the chat and the agent itself, and are visible and stoppable in the app.
 *
 * A server started with `nohup … &` from an agent's tool shell dies when the phone sleeps, because
 * nothing holds the wake lock for it, and nobody can see or stop it. Here each running process holds
 * a [RuntimeWorkTracker] lease, so the device stays awake exactly while something runs; a time limit
 * ends a forgotten one. At most [maxProcesses] run at once, because Android kills an app whose
 * process tree grows too large.
 */
class ProcessSupervisor(
    private val launcher: GuestProcessLauncher,
    private val logDirectory: File,
    private val store: SupervisorStore,
    private val runtimeWork: RuntimeWorkTracker,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxProcesses: Int = DEFAULT_MAX_PROCESSES,
    private val restartDelayMillis: Long = RESTART_DELAY_MILLIS,
) {
    private val mutableProcesses = MutableStateFlow<List<SupervisedProcess>>(emptyList())

    /** Every process started since the app started, running or not, in start order. */
    val processes: StateFlow<List<SupervisedProcess>> = mutableProcesses.asStateFlow()

    private val lock = Any()

    /**
     * One start of a process, with what belongs to it alone. A stopped run's coroutine is still
     * winding down when the next run of the same name starts (a restart, or the agent's `stop` then
     * `start`); everything it does afterwards checks it is still the current run, so it can never
     * stop, restart or overwrite its successor.
     */
    private class Run(val spec: SupervisedProcessSpec) {
        @Volatile var handle: GuestProcessHandle? = null

        @Volatile var stopped = false

        var job: Job? = null
    }

    /** The current run of each name, guarded by [lock]. */
    private val runs = mutableMapOf<String, Run>()

    /**
     * Where each name's log stands for cursors: which start wrote it and how many bytes trimming has
     * dropped from its front. Guarded by [logLock], which is also held while the log is rotated,
     * trimmed or read by cursor, so an offset and the file it points into always agree.
     */
    private class LogPosition(val generation: Long, var droppedBytes: Long = 0)

    private val logPositions = mutableMapOf<String, LogPosition>()
    private val logLock = Any()
    private var lastGeneration = 0L

    /**
     * What the store held when the app started, read before anything this run saves over it.
     *
     * Read once: the store is rewritten on every start and stop, so reading it later would give this
     * run's processes, not the last run's.
     */
    private val previous: List<SupervisedProcessSpec> by lazy { runCatching { store.load() }.getOrDefault(emptyList()) }

    /**
     * The processes that were kept when the app last ran and have not been started since, to offer
     * to start again. Reads the store on first use, so call it off the main thread.
     */
    fun saved(): List<SupervisedProcessSpec> {
        val started = mutableProcesses.value.map { it.spec.name }.toSet()
        return previous.filterNot { it.name in started }
    }

    fun start(spec: SupervisedProcessSpec): StartResult =
        synchronized(lock) {
            refusal(spec) ?: launch(spec)
        }

    /** Why [spec] may not start now, or null when it may. Called holding [lock]. */
    private fun refusal(spec: SupervisedProcessSpec): StartResult? {
        val running = mutableProcesses.value.filter { it.isActive }
        val sameName = running.firstOrNull { it.spec.name == spec.name }
        val samePort = spec.port?.let { port -> running.firstOrNull { it.port == port } }
        return when {
            !SupervisedProcessSpec.isValidName(spec.name) -> StartResult.InvalidName
            sameName != null -> StartResult.AlreadyRunning(sameName)
            running.size >= maxProcesses -> StartResult.LimitReached(maxProcesses)
            samePort != null -> StartResult.PortTaken(requireNotNull(spec.port), samePort.spec.name)
            else -> null
        }
    }

    /** Starts [spec] as a new run and begins watching it. Called holding [lock]. */
    private fun launch(spec: SupervisedProcessSpec): StartResult {
        val log = logFile(spec.name)
        synchronized(logLock) {
            rotate(log)
            logPositions[spec.name] = LogPosition(nextGeneration())
        }
        val handle =
            try {
                launcher.start(spec, log)
            } catch (error: Exception) {
                return StartResult.Failed(error.message ?: error.javaClass.simpleName)
            }
        val run = Run(spec).also { it.handle = handle }
        runs[spec.name] = run
        val process = SupervisedProcess(spec, SupervisedStatus.RUNNING, clock())
        mutableProcesses.update { list -> list.filterNot { it.spec.name == spec.name } + process }
        run.job = scope.launch { supervise(run) }
        persist()
        return StartResult.Started(process)
    }

    /** Stops [name]. Returns false when it was not running. */
    fun stop(name: String): Boolean = stopRun(name) { true } != null

    /** Stops the current run of [name] when [which] accepts it, and returns that run. */
    private fun stopRun(
        name: String,
        which: (Run) -> Boolean,
    ): Run? {
        val run =
            synchronized(lock) {
                val run = runs[name]?.takeIf { !it.stopped && which(it) } ?: return null
                val process = mutableProcesses.value.firstOrNull { it.spec.name == name && it.isActive } ?: return null
                run.stopped = true
                setStatus(name) { it.copy(status = SupervisedStatus.STOPPED) }
                // A process waiting out its restart delay has no process to kill; ending the wait is enough.
                if (process.status == SupervisedStatus.RESTARTING) run.job?.cancel()
                persist()
                run
            }
        run.handle?.let { handle -> scope.launch(ioDispatcher) { runCatching { handle.kill() } } }
        return run
    }

    fun stopAll() {
        mutableProcesses.value.filter { it.isActive }.forEach { stop(it.spec.name) }
    }

    /** Stops everything and waits, up to a few seconds, for the processes to be gone. */
    suspend fun stopAllAndWait() {
        mutableProcesses.value.filter { it.isActive }.forEach { stopRun(it.spec.name) { true } }
        // Every run still winding down, including ones stopped a moment earlier, whose processes
        // may not have exited yet.
        val exiting = synchronized(lock) { runs.values.mapNotNull { it.job }.filter { it.isActive } }
        withTimeoutOrNull(STOP_WAIT_MILLIS) { exiting.forEach { it.join() } }
    }

    /**
     * Stops [name] if it runs and starts it again with the same settings, once the old one has
     * gone, so it does not find its own port still taken.
     */
    suspend fun restart(name: String): StartResult {
        val spec = mutableProcesses.value.firstOrNull { it.spec.name == name }?.spec ?: return StartResult.Failed("no process named $name")
        // Once the old one is stopped the new one must start, even if the caller is cancelled
        // meanwhile (the bridge stops polling when the app goes idle).
        return withContext(NonCancellable) {
            // The current run, even one stopped a moment ago that is still shutting down.
            val previous = synchronized(lock) { runs[name] }
            stopRun(name) { true }
            previous?.job?.let { job -> withTimeoutOrNull(STOP_WAIT_MILLIS) { job.join() } }
            start(spec)
        }
    }

    /** Forgets a process that is no longer running, from the list and from the saved ones. */
    fun remove(name: String): Boolean {
        synchronized(lock) {
            val process = mutableProcesses.value.firstOrNull { it.spec.name == name } ?: return false
            if (process.isActive) return false
            runs.remove(name)
            mutableProcesses.update { list -> list.filterNot { it.spec.name == name } }
            persist()
            return true
        }
    }

    /**
     * The last [maxCharacters] of [name]'s output; null when it never ran, the name is not one, or
     * the log could not be read just now (a restart rotating it).
     */
    fun logTail(
        name: String,
        maxCharacters: Int = DEFAULT_LOG_CHARACTERS,
    ): String? {
        // The name comes from a file the guest writes: only a valid one may become a path.
        if (!SupervisedProcessSpec.isValidName(name)) return null
        val log = logFile(name)
        if (!log.isFile) return null
        // A restart may rotate the log, or the watcher trim it, between the check and the read.
        return runCatching { readLogTail(log, maxCharacters) }.getOrNull()
    }

    fun logFile(name: String): File = File(logDirectory, "$name.log")

    /** A cursor at the start of [name]'s current output, so a read from it returns all of it; null when it has none. */
    fun logStartCursor(name: String): String? =
        synchronized(logLock) { logPositions[name]?.let { cursorOf(it.generation, it.droppedBytes) } }

    /**
     * [name]'s output after [cursor], at most [maxBytes] of it, ending on a line break when more
     * follows. Without a cursor it is the last [maxBytes], starting on a whole line, with a cursor
     * at the end so the next read returns only what comes after. Null when it never ran, the name is
     * not one, or the log could not be read just now.
     */
    fun readLog(
        name: String,
        cursor: String?,
        maxBytes: Int = DEFAULT_LOG_CHARACTERS,
    ): LogChunk? {
        // The name comes from a file the guest writes: only a valid one may become a path.
        if (!SupervisedProcessSpec.isValidName(name)) return null
        val log = logFile(name)
        return synchronized(logLock) {
            if (!log.isFile) return@synchronized null
            // A log left from before the app started has no position yet: it is a start of its own.
            val position = logPositions.getOrPut(name) { LogPosition(nextGeneration()) }
            runCatching { readChunk(log, position, cursor, maxBytes.coerceIn(1, MAX_LOG_READ_BYTES)) }.getOrNull()
        }
    }

    private fun readChunk(
        log: File,
        position: LogPosition,
        cursor: String?,
        maxBytes: Int,
    ): LogChunk =
        RandomAccessFile(log, "r").use { raf ->
            val first = position.droppedBytes
            val end = first + raf.length()
            val parsed = cursor?.let(::parseCursor)
            val sameStart = parsed != null && parsed.first == position.generation
            val from =
                when {
                    cursor == null -> maxOf(first, end - maxBytes)
                    sameStart -> requireNotNull(parsed).second.coerceIn(0, end)
                    else -> first
                }
            val start = maxOf(from, first)
            val window = minOf(end - start, maxBytes.toLong()).toInt()
            raf.seek(start - first)
            val bytes = ByteArray(window)
            raf.readFully(bytes)
            // A tail that begins mid-file begins on its first whole line, when it has one.
            val skipFront = if (cursor == null && start > first) bytes.afterFirstLineBreak() else 0
            val more = start + window < end
            val keep = if (more) bytes.lastCompleteCut(skipFront) else window
            LogChunk(
                text = bytes.copyOfRange(skipFront, keep).decodeToString(),
                cursor = cursorOf(position.generation, start + keep),
                reset = cursor != null && !sameStart,
                skippedBytes = if (sameStart) start - from else 0,
                more = more,
            )
        }

    private fun nextGeneration(): Long {
        lastGeneration = maxOf(clock(), lastGeneration + 1)
        return lastGeneration
    }

    /** How a log's tail is read; a test swaps it, before any start, to make a read fail the way a rotation can. */
    @Volatile
    internal var readLogTail: (File, Int) -> String = { file, characters -> readTail(file, characters) }

    /** Whether [run] is still the one in charge of its name. Called holding [lock]. */
    private fun isCurrent(run: Run): Boolean = runs[run.spec.name] === run && !run.stopped

    private suspend fun supervise(run: Run) {
        val name = run.spec.name
        var handle = requireNotNull(run.handle)
        var restarts = 0
        var startedAt = clock()
        val lease = runtimeWork.acquire(LEASE_TAG)
        val timer =
            run.spec.maxRunMinutes?.let { minutes ->
                scope.launch {
                    delay(minutes * MILLIS_PER_MINUTE)
                    stopRun(name) { it === run }
                }
            }
        val watcher = scope.launch(ioDispatcher) { watchOutput(name) }
        try {
            while (true) {
                val exit = runCatching { runInterruptible(ioDispatcher) { handle.waitFor() } }.getOrDefault(-1)
                // A process that ran a good while before failing starts a fresh count.
                if (clock() - startedAt > STABLE_RUN_MILLIS) restarts = 0
                val retry =
                    synchronized(lock) {
                        if (!isCurrent(run)) return
                        run.handle = null
                        val retry = shouldRestart(run.spec.restart, exit) && restarts < MAX_RESTARTS
                        setStatus(name) { it.copy(status = exitStatus(retry, exit), exitCode = exit) }
                        if (!retry) persist()
                        retry
                    }
                if (!retry) return
                restarts++
                delay(restartDelayMillis * restarts)
                // A server killed with connections open leaves them closing for a while: started at once, the
                // next one failed with "Address in use" twice in a row and used up its restarts.
                mutableProcesses.value.firstOrNull { it.spec.name == name }?.let { it.port ?: it.spec.port }?.let { port ->
                    awaitPortFree(port, portFree, clock, ioDispatcher) { synchronized(lock) { isCurrent(run) } }
                }
                handle = relaunch(run, restarts) ?: return
                startedAt = clock()
            }
        } finally {
            timer?.cancel()
            watcher.cancel()
            lease.release()
        }
    }

    /** Starts [run] again after a crash; null when it was stopped meanwhile or cannot start. */
    private fun relaunch(
        run: Run,
        restarts: Int,
    ): GuestProcessHandle? =
        synchronized(lock) {
            if (!isCurrent(run)) return null
            val started =
                runCatching { launcher.start(run.spec, logFile(run.spec.name)) }.getOrElse {
                    setStatus(run.spec.name) { process -> process.copy(status = SupervisedStatus.CRASHED) }
                    persist()
                    return null
                }
            run.handle = started
            // The exit code was the last run's: next to "running" it read as this one's.
            setStatus(run.spec.name) {
                it.copy(status = SupervisedStatus.RUNNING, exitCode = null, restarts = restarts, startedAtMillis = clock())
            }
            started
        }

    /** Fills in the port from the output, and keeps the log from growing without end. */
    private suspend fun watchOutput(name: String) {
        while (true) {
            val log = logFile(name)
            val current = mutableProcesses.value.firstOrNull { it.spec.name == name }
            val wantsPort = current?.spec?.detectPort == true && current.port == null
            if (wantsPort && log.isFile) {
                // The log can go between the check and the read (a restart rotates it); an exception
                // here would end the watcher, and in the app's scope the app with it.
                val tail = runCatching { readLogTail(log, PORT_SCAN_CHARACTERS) }.getOrNull()
                tail?.let(::detectPort)?.let { port -> setStatus(name) { it.copy(port = it.port ?: port) } }
            }
            if (log.length() > maxLogBytes) trimLog(name)
            delay(WATCH_INTERVAL_MILLIS)
        }
    }

    private fun setStatus(
        name: String,
        change: (SupervisedProcess) -> SupervisedProcess,
    ) {
        mutableProcesses.update { list -> list.map { if (it.spec.name == name) change(it) else it } }
    }

    /**
     * Saves the processes that should come back: those running or meant to be restarted, and those
     * from last time not started yet, so starting one of them does not lose the rest.
     */
    private fun persist() {
        val kept = mutableProcesses.value.filter { it.isActive }.map { it.spec }
        runCatching { store.save(kept + saved()) }
    }

    private fun rotate(log: File) {
        log.parentFile?.mkdirs()
        if (log.isFile) {
            val previous = File(log.parentFile, log.name + ".1")
            previous.delete()
            log.renameTo(previous)
        }
    }

    /**
     * Keeps the newest output. The process appends, so truncating the file in place is safe: its
     * next write lands at the new end. What was dropped is counted, so cursors still point at the
     * same output.
     */
    internal fun trimLog(name: String) {
        val log = logFile(name)
        synchronized(logLock) {
            runCatching {
                val before = log.length()
                val tail = readTail(log, keptLogCharacters)
                RandomAccessFile(log, "rw").use { it.setLength(0) }
                log.appendText(tail)
                logPositions[name]?.let { it.droppedBytes += (before - tail.encodeToByteArray().size).coerceAtLeast(0) }
            }
        }
    }

    /** How big a log may grow before it is trimmed, and how much a trim keeps; a test makes them small. */
    @Volatile
    internal var maxLogBytes: Long = MAX_LOG_BYTES

    /** Whether a server could listen on a port now; tests stand in for the real check. */
    @Volatile
    internal var portFree: (Int) -> Boolean = ::canBind

    @Volatile
    internal var keptLogCharacters: Int = KEPT_LOG_CHARACTERS

    companion object {
        const val DEFAULT_MAX_PROCESSES = 5
        const val MAX_RESTARTS = 5
        const val LEASE_TAG = "supervised-processes"
        private const val RESTART_DELAY_MILLIS = 2_000L
        private const val STOP_WAIT_MILLIS = 5_000L
        private const val STABLE_RUN_MILLIS = 10 * 60_000L
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val WATCH_INTERVAL_MILLIS = 2_000L
        private const val DEFAULT_LOG_CHARACTERS = 4_000
        private const val PORT_SCAN_CHARACTERS = 16_000
        private const val MAX_LOG_BYTES = 2L * 1024 * 1024
        private const val KEPT_LOG_CHARACTERS = 200_000

        /** The most one cursor read returns; an agent reads on with the cursor for more. */
        const val MAX_LOG_READ_BYTES = 100_000

        private val LOCAL_URL = Regex("""https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1?])(?::(\d{2,5}))""")

        /** The port of the first local URL in [output], the way dev servers announce themselves. */
        internal fun detectPort(output: String): Int? =
            LOCAL_URL.find(output)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..65_535 }

        internal fun exitStatus(
            restarting: Boolean,
            exitCode: Int,
        ): SupervisedStatus =
            when {
                restarting -> SupervisedStatus.RESTARTING
                exitCode == 0 -> SupervisedStatus.EXITED
                else -> SupervisedStatus.CRASHED
            }

        internal fun shouldRestart(
            policy: RestartPolicy,
            exitCode: Int,
        ): Boolean =
            when (policy) {
                RestartPolicy.NEVER -> false
                RestartPolicy.ON_CRASH -> exitCode != 0
                RestartPolicy.ALWAYS -> true
            }

        internal fun cursorOf(
            generation: Long,
            offset: Long,
        ): String = "$generation-$offset"

        /** The start and offset in [cursor], or null when it is not one this class wrote. */
        internal fun parseCursor(cursor: String): Pair<Long, Long>? {
            val parts = cursor.trim().split('-')
            if (parts.size != 2) return null
            val generation = parts[0].toLongOrNull() ?: return null
            val offset = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return generation to offset
        }

        /** The index after the first line break, or 0 when there is none. */
        private fun ByteArray.afterFirstLineBreak(): Int = indexOf('\n'.code.toByte()).let { if (it < 0) 0 else it + 1 }

        /**
         * Where to end a chunk that has more after it: after its last line break, else before a
         * character split in two, so the next read starts on a whole line or at least a whole character.
         */
        private fun ByteArray.lastCompleteCut(from: Int): Int {
            val lastBreak = lastIndexOf('\n'.code.toByte())
            if (lastBreak >= from) return lastBreak + 1
            // Find the lead byte of the last character, past its UTF-8 continuation bytes (10xxxxxx).
            var lead = size - 1
            while (lead > from && (this[lead].toInt() and 0xC0) == 0x80) lead--
            val byte = this[lead].toInt() and 0xFF
            val length =
                when {
                    byte < 0x80 -> 1
                    byte >= 0xF0 -> 4
                    byte >= 0xE0 -> 3
                    byte >= 0xC0 -> 2
                    else -> 1
                }
            return if (lead + length <= size || lead <= from) size else lead
        }

        internal fun readTail(
            file: File,
            maxCharacters: Int,
        ): String =
            RandomAccessFile(file, "r").use { raf ->
                // Read the length once: a trim shrinking the file in between would seek before 0.
                val length = raf.length()
                val window = (maxCharacters.toLong() * 4).coerceAtMost(length)
                raf.seek(length - window)
                val bytes = ByteArray(window.toInt())
                raf.readFully(bytes)
                bytes.decodeToString().takeLast(maxCharacters)
            }
    }
}

/** Running, or about to run again. */
val SupervisedProcess.isActive: Boolean
    get() = status == SupervisedStatus.RUNNING || status == SupervisedStatus.RESTARTING

private const val PORT_FREE_WAIT_MILLIS = 30_000L
private const val PORT_POLL_MILLIS = 250L
private const val MIN_UNPRIVILEGED_PORT = 1024

/**
 * Waits, up to [PORT_FREE_WAIT_MILLIS], until [free] says [port] can be listened on again, or [wanted] says the
 * process is no longer to be started (stopped, or replaced by a new run that holds the port itself).
 */
internal suspend fun awaitPortFree(
    port: Int,
    free: (Int) -> Boolean,
    clock: () -> Long,
    ioDispatcher: CoroutineDispatcher,
    wanted: () -> Boolean,
) {
    if (port < MIN_UNPRIVILEGED_PORT) return
    val until = clock() + PORT_FREE_WAIT_MILLIS
    while (wanted() && !runInterruptible(ioDispatcher) { free(port) } && clock() < until) {
        delay(PORT_POLL_MILLIS)
    }
}

/**
 * Whether a server could listen on [port] now. Without SO_REUSEADDR, as a server that does not ask for it
 * binds: one that does could take the port sooner, so it may wait for the closing connections it would not
 * have needed to (at most [PORT_FREE_WAIT_MILLIS]) instead of failing to start.
 */
internal fun canBind(port: Int): Boolean =
    runCatching {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(port))
        }
    }.isSuccess
