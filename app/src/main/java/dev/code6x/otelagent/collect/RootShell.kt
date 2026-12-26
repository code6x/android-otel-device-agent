package dev.code6x.otelagent.collect

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs commands as root, in one `su` shell that stays open: a root manager can ask the user, show
 * a message and write a log line at each start of `su`. No Android classes here, so that unit
 * tests can run it with a script in place of `su`.
 */
class RootShell(
    private val memory: Memory,
    /** Milliseconds since the boot. */
    private val clock: () -> Long,
    private val su: List<String> = listOf("su"),
    /** Time for the user to answer the question of the root manager. */
    private val askTimeoutMs: Long = 90_000,
    /** A bit longer than dumpsys waits for a service (10 s): it then ends by itself, and the shell can stay. */
    private val timeoutMs: (ShellCommand) -> Long = { it.timeoutMs + 5_000 },
    /** The result of each start of `su`; comes on another thread. */
    private val onState: (State) -> Unit = {},
) : Shell {
    /** [key] is the metric attribute value. */
    enum class State(val key: String, val text: String) {
        READY("root", "ready"),
        ASKING("root_asking", "asks for root (the root manager may show a question)"),
        REFUSED("root_refused", "su gave no root: this app is not allowed in the root manager, or the root manager is not ready yet"),
        MISSING("root_missing", "no su for this app: the phone is not rooted, or the root manager does not allow this app yet"),
        NO_ANSWER("root_no_answer", "su gave no answer"),
        STOPPED("root_stopped", "the root shell is not open (the app opens it again in some minutes)"),
    }

    /** What is kept when the app is started again, so that it does not ask at each start. */
    interface Memory {
        /** The last result: [State.READY], or why there is no root. */
        var last: State?

        /** No new try before this time ([clock]); 0: none is planned. To be cleared at a boot. */
        var nextTryMs: Long
    }

    @Volatile var state = State.STOPPED
        private set

    /** Root was given, and not refused since then. True also while the shell is opened again. */
    @Volatile var given = false
        private set

    private var session: Session? = null
    private var notBefore = 0L
    private var quickTries = 0

    /** Opens the shell if it is not open and it is time for a try. Does not wait for the answer. */
    @Synchronized
    fun open() {
        session?.let {
            if (state == State.ASKING || it.alive) return
            end(it)
        }
        val now = clock()
        if (memory.nextTryMs - now in 1..RETRY_MS) {
            memory.last?.let { state = it }
            return
        }
        if (now < notBefore) return
        val s = Session()
        session = s
        state = State.ASKING
        Thread({ ask(s) }, "root-shell-open").apply { isDaemon = true; start() }
    }

    /** Closes the shell, or stops the question. */
    @Synchronized
    fun close() {
        session?.let { end(it) }
        notBefore = 0
    }

    /** The next [open] tries at once, also when root was refused a short time ago. */
    @Synchronized
    fun forget() {
        memory.nextTryMs = 0
        notBefore = 0
        quickTries = 0
    }

    private fun end(s: Session) {
        s.kill()
        session = null
        state = State.STOPPED
    }

    private fun ask(s: Session) {
        val result = try {
            s.start(su)
            s.run("su", ":", askTimeoutMs) {}
            State.READY
        } catch (e: Broken) {
            if (e.timedOut) State.NO_ANSWER else State.REFUSED
        } catch (_: Exception) {
            State.MISSING
        }
        synchronized(this) {
            if (session !== s) return // Closed meanwhile.
            if (result == State.READY) opened() else failed(s, result)
        }
        onState(result)
    }

    private fun opened() {
        state = State.READY
        given = true
        quickTries = 0
        notBefore = clock() + REOPEN_MS
        memory.last = State.READY
        memory.nextTryMs = 0
    }

    private fun failed(s: Session, result: State) {
        end(s)
        state = result
        given = false
        if (memory.last == State.READY && quickTries < QUICK_TRIES) {
            // Root was given before: the root manager may be late, most of all after a boot.
            notBefore = clock() + (QUICK_MS shl quickTries++)
        } else {
            memory.last = result
            memory.nextTryMs = clock() + RETRY_MS
        }
    }

    override fun check() {
        if (state != State.READY) throw ShellNotAvailable("root: ${state.text}")
    }

    override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T {
        check()
        val s = synchronized(this) { session } ?: throw ShellNotAvailable("root: ${state.text}")
        try {
            return s.run(cmd.args[0], cmd.args.joinToString(" "), timeoutMs(cmd), cmd.exitCodes, parse)
        } catch (e: Broken) {
            synchronized(this) { if (session === s) end(s) }
            throw e
        }
    }

    /** The shell cannot be used any more. */
    private class Broken(message: String, val timedOut: Boolean = false) : IOException(message)

    /** One `su` process with a shell that reads commands from its input. One command at a time. */
    private class Session {
        private var process: Process? = null
        private lateinit var output: BufferedReader
        @Volatile private var killed = false
        @Volatile private var waiting: CompletableFuture<*>? = null

        val alive: Boolean get() = process?.isAlive == true

        @Synchronized
        fun start(su: List<String>) {
            if (killed) throw IOException("closed")
            // Error output is dropped: it cannot fill a pipe and does not mix with the output.
            process = ProcessBuilder(su).redirectError(File("/dev/null")).start().also { output = it.inputStream.bufferedReader() }
        }

        @Synchronized
        fun kill() {
            killed = true
            waiting?.completeExceptionally(IOException("closed"))
            // This also closes the pipes, and that ends the shell where the signal does not reach it: with
            // Magisk it is a child of its daemon, with KernelSU su itself is root. A shell ends at the end
            // of its input, after the command that runs.
            process?.destroyForcibly()
        }

        fun <T> run(name: String, command: String, timeoutMs: Long, exitCodes: IntRange = 0..0, parse: (Sequence<String>) -> T): T {
            // Random and new for each command, so no output can look like the end line.
            val end = UUID.randomUUID().toString()
            val done = CompletableFuture<Pair<Int, Result<T>>>()
            waiting = done
            if (killed) throw Broken("$name: the root shell is closed")
            Thread({
                try {
                    process!!.outputStream.run {
                        // The command must not read the next commands. The empty line: the output may have no last line break.
                        write("$command </dev/null; r=\$?; echo; echo \"$end \$r\"\n".toByteArray())
                        flush()
                    }
                    val lines = Lines(output, end)
                    val result = try {
                        Result.success(parse(generateSequence { lines.next() }))
                    } catch (e: Throwable) {
                        // Also OutOfMemoryError: an uncaught error here would end the app.
                        Result.failure(e)
                    }
                    while (lines.next() != null) {
                        // Skip what the parser did not read.
                    }
                    done.complete(lines.exitCode!! to result)
                } catch (e: Throwable) {
                    done.completeExceptionally(e)
                }
            }, "root-shell-read").apply { isDaemon = true; start() }
            val (code, result) = try {
                done.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                throw Broken("$name: no answer in $timeoutMs ms", timedOut = true)
            } catch (_: ExecutionException) {
                throw Broken("$name: the root shell stopped")
            }
            val value = result.getOrElse { throw IOException("$name: output not read: $it", it) }
            if (code !in exitCodes) throw IOException("$name: exit code $code")
            return value
        }
    }

    /** The output lines of one command, up to its end line (`<end> <exit code>`). */
    private class Lines(private val from: BufferedReader, private val end: String) {
        var exitCode: Int? = null
            private set
        private var held: String? = null

        /** The next line; null at the end. Throws [IOException] when the shell stopped before it. */
        fun next(): String? {
            while (exitCode == null) {
                val line = from.readLine() ?: throw IOException("end of the output")
                val last = held
                held = line
                if (line.startsWith("$end ")) {
                    exitCode = line.substring(end.length + 1).trim().toIntOrNull() ?: throw IOException("no exit code")
                    // Empty: the output ended with a line break, and this line is only the one before the end line.
                    return last?.takeIf { it.isNotEmpty() }
                }
                if (last != null) return last
            }
            return null
        }
    }

    companion object {
        /** After a refusal, or no answer. */
        const val RETRY_MS = 6 * 3_600_000L

        /** Two starts of a shell that stopped, or that a command blocked, are at least this far apart. */
        const val REOPEN_MS = 10 * 60_000L

        /** When root was given before: tries after 1, 2, 4 and 8 minutes. */
        const val QUICK_TRIES = 4
        const val QUICK_MS = 60_000L
    }
}
