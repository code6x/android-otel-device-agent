package dev.code6x.otelagent

import dev.code6x.otelagent.collect.LogEntry
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.PhonePower
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.states
import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.SavePolicy

/** Why battery save mode is on, or what ended it. */
enum class SaveReason(val key: String) {
    BATTERY_SAVER("battery_saver"),
    LEVEL("level"),
    CHARGER("charger"),
    CONFIG("config"),
    ;

    companion object {
        fun parse(key: String?): SaveReason? = entries.firstOrNull { it.key == key }
    }
}

/** [on]: why save mode is on now; null: it is off. [change]: what started or ended it just now; null: no change. */
data class SaveCheck(val on: SaveReason?, val change: SaveReason?)

/** Battery save mode (`battery_save`): on or off, and why. No Android classes here, so that unit tests can check it. */
object BatterySave {
    /** Save mode ends only this many points above the level, so that it does not go on and off all the time. */
    private const val END_POINTS = 5

    private const val REASON = "device.agent.battery_save.reason"

    /**
     * [last] and [lastCfg] are from the check before: why save mode was on (null: it was off), and
     * the config (null: not known, the app was started again).
     */
    fun check(cfg: BatterySaveConfig, phone: PhonePower, last: SaveReason?, lastCfg: BatterySaveConfig?): SaveCheck {
        val on = reasonOn(cfg, phone, last != null)
        val change = when {
            (on != null) == (last != null) -> null
            on != null -> on
            // It ended. With the config of the check before it would still be on: the new config ended it.
            lastCfg != null && reasonOn(lastCfg, phone, true) != null -> SaveReason.CONFIG
            cfg.policy == SavePolicy.NEVER || last == SaveReason.CONFIG -> SaveReason.CONFIG
            phone.charging -> SaveReason.CHARGER
            else -> last
        }
        return SaveCheck(on, change)
    }

    private fun reasonOn(cfg: BatterySaveConfig, phone: PhonePower, wasOn: Boolean): SaveReason? = when {
        cfg.policy == SavePolicy.ALWAYS -> SaveReason.CONFIG
        cfg.policy == SavePolicy.NEVER || phone.charging -> null
        phone.saver -> SaveReason.BATTERY_SAVER
        cfg.level == 0 || phone.level == null -> null
        phone.level <= cfg.level -> SaveReason.LEVEL
        // Not above 100, or a high level would never end it.
        wasOn && phone.level < minOf(cfg.level + END_POINTS, 100) -> SaveReason.LEVEL
        else -> null
    }

    /** The metric that says why it is [on]. Without the charger: it can only end the mode. */
    fun reasons(on: SaveReason?): List<Reading> =
        states(Metrics.AGENT_BATTERY_SAVE_REASON, REASON, (SaveReason.entries - SaveReason.CHARGER).map { it.key }, setOfNotNull(on?.key))

    /** The log record of a start ([on]) or an end. */
    fun log(on: Boolean, reason: SaveReason, level: Int?, timeMs: Long): LogEntry {
        val state = if (on) "on" else "off"
        val attrs = mutableMapOf("device.agent.battery_save.state" to state, REASON to reason.key)
        level?.let { attrs["device.battery.level"] = it.toString() }
        val battery = if (level == null) "battery level not known" else "battery $level%"
        return LogEntry("device.agent.battery_save", "battery save mode $state: ${reason.key} ($battery)", attrs, timeMs)
    }

    /** For the screen. */
    fun text(on: SaveReason?): String = when (on) {
        null -> "off"
        SaveReason.BATTERY_SAVER -> "on (Battery Saver is on)"
        SaveReason.LEVEL -> "on (the battery is low)"
        else -> "on (battery_save > policy is always)"
    }
}
