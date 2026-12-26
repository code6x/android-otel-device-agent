package dev.code6x.otelagent

import dev.code6x.otelagent.collect.CollectorShell
import dev.code6x.otelagent.collect.RootShell
import dev.code6x.otelagent.collect.RootShell.State
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import dev.code6x.otelagent.collect.ShellNotAvailable
import dev.code6x.otelagent.config.ShellAccess
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The root shell with small scripts in place of `su`, run by /bin/sh. */
class RootShellTest {
    @get:Rule val dir = TemporaryFolder()

    private class Memory : RootShell.Memory {
        override var last: State? = null
        override var nextTryMs = 0L
    }

    private val memory = Memory()
    @Volatile private var now = 60_000L
    private val results = LinkedBlockingQueue<State>()
    private val shells = mutableListOf<RootShell>()

    /** One line for each start of the script. */
    private val starts by lazy { File(dir.root, "starts") }
    private fun startCount() = if (starts.exists()) starts.readLines().size else 0

    /** A shell that has [functions] in place of the programs of the phone. */
    private fun granted(functions: String = "") = "$functions\nwhile IFS= read -r line; do eval \"\$line\"; done"

    private fun shell(script: String, askMs: Long = 10_000, commandMs: Long = 10_000): RootShell {
        val su = File(dir.root, "su${shells.size}").apply { writeText("echo \$\$ >> '${starts.path}'\n$script\n") }
        return RootShell(memory, { now }, listOf("/bin/sh", su.path), askMs, { commandMs }, { results.add(it) }).also { shells += it }
    }

    private fun RootShell.openAnd(expected: State) = apply {
        open()
        assertEquals(expected, results.poll(10, TimeUnit.SECONDS))
        assertEquals(expected, state)
    }

    /** A due time that did not come: no start of `su`. */
    private fun RootShell.openDoesNotAsk() {
        val before = startCount()
        open()
        assertTrue("asks again", state != State.ASKING && results.isEmpty() && startCount() == before)
    }

    private fun error(block: () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("no error")
    }

    private fun waitUntil(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!check()) {
            if (System.nanoTime() > end) fail("not in 10 s: $what")
            Thread.sleep(5)
        }
    }

    private fun alive(pid: String) = File("/proc/$pid").exists()

    @After fun nothingIsLeft() {
        shells.forEach { it.close() }
        waitUntil("threads end") { Thread.getAllStackTraces().keys.none { it.name.startsWith("root-shell") } }
        if (File("/proc/self").exists() && starts.exists()) waitUntil("su ends") { starts.readLines().none(::alive) }
    }

    @Test fun commandsAreFixedText() {
        assertEquals(
            listOf(
                "ps -A -o NAME", "ps -A -o PID,TIME+,RSS,NAME", "getprop sys.boot.reason", "getprop sys.boot.reason.last",
                "dumpsys -t 25 batterystats --history", "dumpsys -t 25 batterystats -c android",
                "dumpsys thermalservice",
                "dumpsys activity exit-info",
                "grep -Hs . " + listOf("eol_info", "life_time_estimation_a", "life_time_estimation_b").joinToString(" ") { "/sys/block/sda/device/../../../health_descriptor/$it" } +
                    " /sys/block/mmcblk0/device/pre_eol_info /sys/block/mmcblk0/device/life_time",
                "grep -Hs . /sys/class/thermal/thermal_zone*/type /sys/class/thermal/thermal_zone*/temp",
                "grep -Hs . " + listOf("type", "online", "usb_type", "real_type", "voltage_now", "current_now", "input_current_now").joinToString(" ") { "/sys/class/power_supply/*/$it" },
            ),
            ShellCommand.entries.map { it.args.joinToString(" ") },
        )
        // dumpsys ends by itself (-t, in seconds) before the app stops waiting for it.
        for (c in ShellCommand.entries.filter { "-t" in it.args }) {
            assertTrue(c.name, c.args[c.args.indexOf("-t") + 1].toLong() * 1000 < c.timeoutMs)
        }
        for (c in ShellCommand.entries) assertEquals(c.name, if (c.args[0] == "grep") 0..2 else 0..0, c.exitCodes)
        // Nothing that a shell reads in a special way, but `*` in a path for root.
        for (c in ShellCommand.entries) for (arg in c.args) {
            assertTrue(arg, Regex("[A-Za-z0-9.,+-]+").matches(arg) || c.root && Regex("/sys/[a-z0-9_./*]+").matches(arg))
        }
    }

    @Test fun oneShellRunsAllCommands() {
        val s = shell(granted("getprop() { echo \"value of \$1\"; }\nps() { echo \"\$*\"; echo com.example.a; }"))
        assertEquals(State.STOPPED, s.state)
        s.openAnd(State.READY)
        s.open()
        assertEquals("value of sys.boot.reason", s.run(ShellCommand.BOOT_REASON))
        assertEquals("value of sys.boot.reason.last", s.run(ShellCommand.SHUTDOWN_REASON))
        assertEquals("-A -o NAME\ncom.example.a", s.run(ShellCommand.PROCESSES))
        assertEquals(1, startCount())
        assertEquals(State.READY, memory.last)
        s.close()
        assertEquals(State.STOPPED, s.state)
        assertTrue(error { s.run(ShellCommand.PROCESSES) } is ShellNotAvailable)
    }

    @Test fun outputIsReadExactly() {
        val outputs = mapOf(
            "" to "",
            "a" to "a",
            "a\\n" to "a",
            "a\\nb" to "a\nb",
            "a\\n\\n" to "a\n",
            "\\n" to "",
            "\\na" to "\na",
        )
        for ((printed, expected) in outputs) {
            val s = shell(granted("ps() { printf '$printed'; }")).openAnd(State.READY)
            assertEquals(printed, expected, s.run(ShellCommand.PROCESSES))
            // The next command does not get what is left of this one.
            assertEquals(printed, expected, s.run(ShellCommand.PROCESSES))
            s.close()
        }
    }

    @Test fun outputThatLooksLikeTheEndLine() {
        // The shape of an end line, and the command line itself, which holds the real one.
        val s = shell(
            """
            ps() { echo; echo "3f0c1f7e-8a51-4c53-9d0e-0d8a5e0c7b11 0"; echo "${'$'}line"; echo last; }
            ${granted()}
            """.trimIndent(),
        ).openAnd(State.READY)
        val lines = s.run(ShellCommand.PROCESSES).lines()
        assertEquals("3f0c1f7e-8a51-4c53-9d0e-0d8a5e0c7b11 0", lines[1])
        assertTrue(lines[2], lines[2].startsWith("ps -A -o NAME </dev/null"))
        assertEquals("last", lines[3])
        assertEquals(4, lines.size)
    }

    @Test fun exitCodeAndErrorOutput() {
        val s = shell(
            granted("dumpsys() { echo out; i=0; while [ \$i -lt 3000 ]; do echo 'a long line of error output, more than a pipe holds' >&2; i=\$((i+1)); done; return 7; }\nps() { echo x; }"),
        ).openAnd(State.READY)
        assertEquals("dumpsys: exit code 7", error { s.run(ShellCommand.THERMAL) }.message)
        // The shell stays.
        assertEquals("x", s.run(ShellCommand.PROCESSES))
        assertEquals(1, startCount())
    }

    @Test fun missingFilesAreNotAnError() {
        val s = shell(granted("code=2\ngrep() { echo /sys/block/mmcblk0/device/life_time:0x01 0x02; return \$code; }\nps() { code=127; }")).openAnd(State.READY)
        assertEquals("/sys/block/mmcblk0/device/life_time:0x01 0x02", s.run(ShellCommand.STORAGE_HEALTH))
        s.run(ShellCommand.PROCESSES)
        assertEquals("grep: exit code 127", error { s.run(ShellCommand.STORAGE_HEALTH) }.message)
    }

    @Test fun longOutputIsAStream() {
        val s = shell(granted("dumpsys() { i=0; while [ \$i -lt 100000 ]; do echo \"line \$i\"; i=\$((i+1)); done; }\nps() { echo x; }")).openAnd(State.READY)
        assertEquals(100_000 to "line 99999", s.read(ShellCommand.BATTERY_HISTORY) { lines ->
            var n = 0
            var last = ""
            lines.forEach { n++; last = it }
            n to last
        })
        // A parser that stops early, or fails: the rest of the output is skipped.
        assertEquals("line 0", s.read(ShellCommand.BATTERY_HISTORY) { it.first() })
        assertTrue(error { s.read(ShellCommand.BATTERY_HISTORY) { it.first().toInt() } }.message!!.startsWith("dumpsys: output not read"))
        assertEquals("x", s.run(ShellCommand.PROCESSES))
        assertEquals(1, startCount())
    }

    @Test fun commandCannotReadTheNextCommand() {
        val s = shell(granted("getprop() { cat; echo end; }")).openAnd(State.READY)
        assertEquals("end", s.run(ShellCommand.BOOT_REASON))
        assertEquals("end", s.run(ShellCommand.BOOT_REASON))
    }

    @Test fun refusedIsNotAskedAgainSoon() {
        val s = shell("exit 1").openAnd(State.REFUSED)
        assertEquals("not available: root: ${State.REFUSED.text}", error { s.run(ShellCommand.PROCESSES) }.message)
        now += RootShell.RETRY_MS - 1
        s.openDoesNotAsk()
        assertEquals(State.REFUSED, s.state)
        // Another start of the app remembers it, also after the shell was not wanted for some time.
        val next = shell("exit 1")
        next.close()
        next.openDoesNotAsk()
        assertEquals(State.REFUSED, next.state)
        now += 1
        next.openAnd(State.REFUSED)
        // The button on the screen.
        next.openDoesNotAsk()
        next.forget()
        next.openAnd(State.REFUSED)
        assertEquals(3, startCount())
    }

    @Test fun missingSu() {
        val s = RootShell(memory, { now }, listOf(File(dir.root, "none").path), onState = { results.add(it) }).openAnd(State.MISSING)
        s.openDoesNotAsk()
        assertTrue(error { s.check() } is ShellNotAvailable)
    }

    @Test fun suWithoutAnAnswer() {
        val s = shell("exec sleep 60", askMs = 1000).openAnd(State.NO_ANSWER)
        s.openDoesNotAsk()
        assertEquals(1, startCount())
    }

    @Test fun openAndCloseDoNotWaitForTheQuestion() {
        val s = shell("exec sleep 60", askMs = 60_000)
        s.open()
        assertEquals(State.ASKING, s.state)
        assertTrue(error { s.run(ShellCommand.PROCESSES) } is ShellNotAvailable)
        waitUntil("su runs") { startCount() == 1 }
        s.open()
        s.close()
        // The question was stopped by us: that is no refusal. nothingIsLeft() checks the process and the threads.
        assertEquals(State.STOPPED, s.state)
        assertEquals(null, memory.last)
        assertTrue(results.isEmpty())
    }

    @Test fun rootManagerThatIsLate() {
        memory.last = State.READY // From before the boot.
        val s = shell("[ -e '${dir.root}/up' ] || exit 1\n${granted("ps() { echo x; }")}").openAnd(State.REFUSED)
        s.openDoesNotAsk()
        now += RootShell.QUICK_MS
        s.openAnd(State.REFUSED)
        now += RootShell.QUICK_MS
        s.openDoesNotAsk()
        File(dir.root, "up").writeText("")
        now += RootShell.QUICK_MS
        s.openAnd(State.READY)
        assertEquals("x", s.run(ShellCommand.PROCESSES))
    }

    @Test fun rootThatWasTakenBack() {
        memory.last = State.READY
        val s = shell("exit 1")
        repeat(RootShell.QUICK_TRIES) {
            s.openAnd(State.REFUSED)
            now += RootShell.QUICK_MS shl it
        }
        s.openAnd(State.REFUSED)
        // From now on seldom, also after a boot.
        now += RootShell.RETRY_MS - 1
        s.openDoesNotAsk()
        assertEquals(State.REFUSED, memory.last)
    }

    @Test fun shellThatDiesInACommand() {
        val s = shell(granted("dumpsys() { echo half; exit 0; }\nps() { echo x; }")).openAnd(State.READY)
        assertEquals("dumpsys: the root shell stopped", error { s.run(ShellCommand.THERMAL) }.message)
        assertEquals(State.STOPPED, s.state)
        assertTrue(s.given)
        // Not a new su in each minute.
        s.openDoesNotAsk()
        now += RootShell.REOPEN_MS
        s.openAnd(State.READY)
        assertEquals("x", s.run(ShellCommand.PROCESSES))
        assertEquals(2, startCount())
    }

    @Test fun shellThatDiesBetweenCommands() {
        val s = shell(granted()).openAnd(State.READY)
        now += RootShell.REOPEN_MS
        val pid = starts.readLines().single()
        ProcessBuilder("kill", "-9", pid).start().waitFor()
        waitUntil("su ends") { !alive(pid) }
        // The end of a process is seen a moment later.
        waitUntil("a new su") { s.open(); s.state == State.ASKING || startCount() == 2 }
        assertEquals(State.READY, results.poll(10, TimeUnit.SECONDS))
        assertEquals(2, startCount())
    }

    @Test fun commandThatHangs() {
        // As with Magisk, the shell is another process than su, and killing su does not stop it.
        // The command ends when it writes to the closed pipe.
        val pid = File(dir.root, "pid")
        val root = granted("dumpsys() { echo half; while sleep 0.05; do echo; done; }\nps() { echo x; }")
        val s = shell("(\nsh -c 'echo \$PPID' > '$pid'\n$root\n)\nexit \$?", commandMs = 1000).openAnd(State.READY)
        val first = pid.readText().trim()
        assertTrue(first != starts.readText().trim() && (alive(first) || !File("/proc/self").exists()))
        val e = error { s.run(ShellCommand.THERMAL) }
        assertEquals("dumpsys: no answer in 1000 ms", e.message)
        assertFalse(e is ShellNotAvailable)
        assertEquals(State.STOPPED, s.state)
        waitUntil("the command ends") { !alive(first) }
        now += RootShell.REOPEN_MS
        s.openAnd(State.READY)
        assertEquals("x", s.run(ShellCommand.PROCESSES))
    }

    /** Shizuku that is always ready. */
    private val shizuku = object : Shell {
        override fun check() = Unit
        override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T = parse(sequenceOf("shizuku"))
    }

    private fun CollectorShell.assertUses(way: String, vararg states: String) {
        assertEquals(way, run(ShellCommand.PROCESSES))
        assertEquals(states.toSet(), states())
    }

    @Test fun commandsForRootOnlyNeverUseShizuku() {
        val c = CollectorShell(shizuku, shell(granted("grep() { echo root; }")))
        c.update(ShellAccess.SHIZUKU, true)
        for (cmd in ShellCommand.entries.filter { it.args[0] == "grep" }) {
            assertEquals("not available: needs root (shell.access)", error { c.run(cmd) }.message)
        }
        c.update(ShellAccess.ROOT, true)
        assertEquals(State.READY, results.poll(10, TimeUnit.SECONDS))
        assertEquals("root", c.run(ShellCommand.THERMAL_ZONES))
    }

    @Test fun shizukuNeverStartsSu() {
        val c = CollectorShell(shizuku, shell(granted()))
        c.update(ShellAccess.SHIZUKU, true)
        c.assertUses("shizuku", "shizuku")
        assertEquals(State.STOPPED, c.root.state)
        assertEquals(0, startCount())
    }

    @Test fun rootNeverUsesShizuku() {
        val c = CollectorShell(shizuku, shell("exit 1"))
        c.update(ShellAccess.ROOT, true)
        assertEquals(State.REFUSED, results.poll(10, TimeUnit.SECONDS))
        c.update(ShellAccess.ROOT, true)
        assertTrue(error { c.run(ShellCommand.PROCESSES) } is ShellNotAvailable)
        assertEquals(setOf("root_refused"), c.states())
        assertFalse(c.usesShizuku)
    }

    @Test fun autoUsesShizukuUntilRootIsGiven() {
        val c = CollectorShell(shizuku, shell("while [ ! -e '${dir.root}/yes' ]; do sleep 0.01; done\n${granted("ps() { echo root; }\ndumpsys() { exit 0; }")}"))
        c.update(ShellAccess.AUTO, true)
        c.assertUses("shizuku", "shizuku", "root_asking")
        File(dir.root, "yes").writeText("")
        assertEquals(State.READY, results.poll(10, TimeUnit.SECONDS))
        // The same shell for the whole tick.
        c.assertUses("shizuku", "shizuku")
        c.update(ShellAccess.AUTO, true)
        c.assertUses("root", "root")
        // The shell is lost: no way back to Shizuku for some minutes.
        error { c.run(ShellCommand.THERMAL) }
        c.update(ShellAccess.AUTO, true)
        assertTrue(error { c.run(ShellCommand.PROCESSES) } is ShellNotAvailable)
        assertEquals(setOf("root_stopped"), c.states())
        now += RootShell.REOPEN_MS
        c.update(ShellAccess.AUTO, true)
        assertFalse(c.usesShizuku)
        assertEquals(State.READY, results.poll(10, TimeUnit.SECONDS))
        c.assertUses("root", "root")
    }

    @Test fun autoWithoutRootStaysWithShizuku() {
        val c = CollectorShell(shizuku, shell("exit 1"))
        c.update(ShellAccess.AUTO, true)
        assertEquals(State.REFUSED, results.poll(10, TimeUnit.SECONDS))
        repeat(3) {
            c.update(ShellAccess.AUTO, true)
            c.assertUses("shizuku", "shizuku", "root_refused")
        }
        assertEquals("not available: needs root (shell.access)", error { c.run(ShellCommand.CHARGER) }.message)
        assertEquals(1, startCount())
    }

    @Test fun rootShellIsClosedWhenItIsNotUsed() {
        val c = CollectorShell(shizuku, shell(granted("ps() { echo root; }")))
        fun open(access: ShellAccess, count: Int) {
            c.update(access, true)
            assertEquals(State.READY, results.poll(10, TimeUnit.SECONDS))
            assertEquals(count, startCount())
        }
        fun assertClosed() {
            assertEquals(State.STOPPED, c.root.state)
            waitUntil("su ends") { starts.readLines().none(::alive) }
        }
        open(ShellAccess.ROOT, 1)
        // No shell collector is on.
        c.update(ShellAccess.ROOT, false)
        assertClosed()
        open(ShellAccess.ROOT, 2)
        // Another choice: a new shell.
        open(ShellAccess.AUTO, 3)
        c.update(ShellAccess.SHIZUKU, true)
        assertClosed()
        c.assertUses("shizuku", "shizuku")
    }

    @Test fun aNewChoiceAsksAtOnce() {
        val c = CollectorShell(shizuku, shell("exit 1"))
        var before = 0
        for ((access, count) in listOf(ShellAccess.ROOT to 1, ShellAccess.ROOT to 1, ShellAccess.AUTO to 2, ShellAccess.SHIZUKU to 2, ShellAccess.ROOT to 3)) {
            c.update(access, true)
            if (count > before) assertEquals(State.REFUSED, results.poll(10, TimeUnit.SECONDS))
            assertEquals("$access", count, startCount())
            before = count
        }
    }
}
