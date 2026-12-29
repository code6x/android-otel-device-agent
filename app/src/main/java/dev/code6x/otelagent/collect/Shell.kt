package dev.code6x.otelagent.collect

import dev.code6x.otelagent.config.ShellAccess
import java.io.IOException

/**
 * Every command the app runs as the shell user or as root. The text is fixed when the app is
 * built, and a [Shell] takes nothing else: no part of a command line can come from a config.
 */
enum class ShellCommand(vararg args: String, val timeoutMs: Long = 10_000, val root: Boolean = false) {
    PROCESSES("ps", "-A", "-o", "NAME"),
    PROCESS_USAGE("ps", "-A", "-o", "PID,TIME+,RSS,NAME"),
    BOOT_REASON("getprop", "sys.boot.reason"),
    SHUTDOWN_REASON("getprop", "sys.boot.reason.last"),

    /** dumpsys stops a service after 10 s by default and cuts its output; the history can be long. */
    BATTERY_HISTORY("dumpsys", "-t", "25", "batterystats", "--history", timeoutMs = 30_000),

    /** With a package name Android leaves out the long history, but still prints the head line of the statistics and the use of all apps. */
    BATTERY_USAGE("dumpsys", "-t", "25", "batterystats", "-c", "android", timeoutMs = 30_000),
    THERMAL("dumpsys", "thermalservice"),
    EXIT_INFO("dumpsys", "activity", "exit-info"),

    // Only as root, whose shell also replaces each `*`. -H: the file name in front of each line, -s: no
    // messages about missing files.
    /** The folder of the UFS chip is three above its disk, on the phones of all makers. */
    STORAGE_HEALTH(
        "grep", "-Hs", ".",
        "/sys/block/sda/device/../../../health_descriptor/eol_info",
        "/sys/block/sda/device/../../../health_descriptor/life_time_estimation_a",
        "/sys/block/sda/device/../../../health_descriptor/life_time_estimation_b",
        "/sys/block/mmcblk0/device/pre_eol_info",
        "/sys/block/mmcblk0/device/life_time",
        root = true,
    ),
    THERMAL_ZONES("grep", "-Hs", ".", "/sys/class/thermal/thermal_zone*/type", "/sys/class/thermal/thermal_zone*/temp", root = true),
    CHARGER(
        "grep", "-Hs", ".",
        "/sys/class/power_supply/*/type",
        "/sys/class/power_supply/*/online",
        "/sys/class/power_supply/*/usb_type",
        "/sys/class/power_supply/*/real_type",
        "/sys/class/power_supply/*/voltage_now",
        "/sys/class/power_supply/*/current_now",
        "/sys/class/power_supply/*/input_current_now",
        root = true,
    ),
    ;

    /** The first item is the program. */
    val args: List<String> = args.toList()

    /** The exit codes that are not an error. grep: 1 is nothing found, 2 is a missing file. */
    val exitCodes: IntRange = if (args[0] == "grep") 0..2 else 0..0
}

/** No command can run now. Normal, for example, after a boot before Shizuku is started again. */
class ShellNotAvailable(text: String) : NotAvailable(text)

/** Runs a [ShellCommand] with more rights than the app has. */
interface Shell {
    /** Throws [ShellNotAvailable] when [read] would. */
    fun check()

    /**
     * Runs [cmd] and gives its output lines to [parse], so a long output is not held in memory.
     * Throws [ShellNotAvailable] when the shell is not ready, [IOException] on a time-out, an exit
     * code that is not in [ShellCommand.exitCodes], or a failure.
     */
    fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T

    /** Runs [cmd] and returns its standard output. */
    fun run(cmd: ShellCommand): String = read(cmd) { it.joinToString("\n") }
}

/**
 * The shell of the collectors: Shizuku or root, as `shell.access` says. [update] chooses once for
 * each tick, so all collectors of a tick use the same one. For the tick thread.
 */
class CollectorShell(private val shizuku: Shell, val root: RootShell) : Shell {
    private var access: ShellAccess? = null
    private var current: Shell = shizuku

    val usesShizuku: Boolean get() = current === shizuku

    /** [wanted]: a shell collector is on. If not, or with Shizuku only, the root shell is closed. */
    fun update(access: ShellAccess, wanted: Boolean) {
        if (this.access != null && this.access != access) {
            root.close()
            // The user chose just now: ask at once, also when root was refused before.
            root.forget()
        }
        this.access = access
        if (wanted && access != ShellAccess.SHIZUKU) root.open() else root.close()
        // `auto`: Shizuku until root is given; then root, also while its shell is opened again.
        current = if (access == ShellAccess.ROOT || access == ShellAccess.AUTO && root.given) root else shizuku
    }

    /** The values that are 1 in `device.agent.shell`: the way in use, and with `auto` also why it is not root. */
    fun states(): Set<String> = when {
        !usesShizuku -> setOf(root.state.key)
        // Root that is ready is used from the next tick on.
        access == ShellAccess.AUTO && root.state != RootShell.State.READY -> setOf(SHIZUKU, root.state.key)
        else -> setOf(SHIZUKU)
    }

    override fun check() = current.check()

    override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T {
        if (cmd.root && usesShizuku) throw ShellNotAvailable("needs root (shell.access)")
        return current.read(cmd, parse)
    }

    companion object {
        private const val SHIZUKU = "shizuku"
        val STATES = listOf(SHIZUKU) + RootShell.State.entries.map { it.key }
    }
}
