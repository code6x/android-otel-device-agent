package dev.code6x.otelagent

import dev.code6x.otelagent.collect.BatteryCollector
import dev.code6x.otelagent.collect.BatteryStatsCollector
import dev.code6x.otelagent.collect.LogEntry
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.PhonePower
import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.SavePolicy
import dev.code6x.otelagent.config.Source
import dev.code6x.otelagent.config.WakePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatterySaveTest {
    private val auto = BatterySaveConfig(SavePolicy.AUTO, level = 20, intervalSeconds = 900, wakePolicy = WakePolicy.NEVER)
    private val always = auto.copy(policy = SavePolicy.ALWAYS)
    private val never = auto.copy(policy = SavePolicy.NEVER)

    private fun battery(level: Int?, saver: Boolean = false) = PhonePower(charging = false, saver = saver, level = level)
    private fun charger(level: Int?, saver: Boolean = false) = PhonePower(charging = true, saver = saver, level = level)

    /** Checks one after the other, as the service does; each start and end as "on: reason" or "off: reason". */
    private fun changes(vararg steps: Pair<BatterySaveConfig, PhonePower>): List<String> {
        var last: SaveReason? = null
        var lastCfg: BatterySaveConfig? = null
        val out = mutableListOf<String>()
        for ((cfg, phone) in steps) {
            val c = BatterySave.check(cfg, phone, last, lastCfg)
            c.change?.let { out += (if (c.on != null) "on: " else "off: ") + it.key }
            assertEquals("a change is told exactly when on/off changes", (last != null) != (c.on != null), c.change != null)
            last = c.on
            lastCfg = cfg
        }
        return out
    }

    private fun changes(vararg phone: PhonePower) = changes(*phone.map { auto to it }.toTypedArray())

    @Test fun lowBatteryStartsAndFivePointsAboveEnds() {
        assertEquals(emptyList<String>(), changes(battery(25), battery(21)))
        assertEquals(listOf("on: level"), changes(battery(25), battery(20)))
        assertEquals(listOf("on: level"), changes(battery(25), battery(19), battery(24), battery(21), battery(20)))
        assertEquals(listOf("on: level", "off: level"), changes(battery(25), battery(19), battery(24), battery(25), battery(24), battery(21)))
    }

    @Test fun theFivePointsEndAtAFullBattery() {
        val high = auto.copy(level = 99)
        assertEquals(listOf("on: level", "off: level"), changes(high to battery(99), high to battery(100)))
    }

    @Test fun batterySaverStartsAndEnds() {
        assertEquals(listOf("on: battery_saver", "off: battery_saver"), changes(battery(60), battery(60, saver = true), battery(60)))
        // Saver went off, but the battery is not yet 5 points above the level.
        assertEquals(
            listOf("on: battery_saver", "off: level"),
            changes(battery(22, saver = true), battery(22), battery(24), battery(25)),
        )
        assertEquals(SaveReason.LEVEL, BatterySave.check(auto, battery(22), SaveReason.BATTERY_SAVER, auto).on)
        // The level started it; Saver keeps it on, with no second start.
        assertEquals(listOf("on: level", "off: battery_saver"), changes(battery(19), battery(30, saver = true), battery(30)))
    }

    @Test fun theChargerEndsItAndKeepsItOff() {
        assertEquals(listOf("on: level", "off: charger"), changes(battery(19), charger(19), charger(20)))
        assertEquals(listOf("on: battery_saver", "off: charger"), changes(battery(60, saver = true), charger(60)))
        assertEquals(emptyList<String>(), changes(charger(5, saver = true)))
        assertEquals(listOf("on: level", "off: charger", "on: level"), changes(battery(19), charger(19), battery(19)))
        // Between level and level + 5 the charger ended it, so it stays off after the charger too.
        assertEquals(listOf("on: level", "off: charger"), changes(battery(19), charger(23), battery(23)))
    }

    @Test fun levelZeroOnlyBatterySaverCounts() {
        val zero = auto.copy(level = 0)
        assertEquals(emptyList<String>(), changes(zero to battery(1), zero to battery(0)))
        assertEquals(
            listOf("on: battery_saver", "off: battery_saver"),
            changes(zero to battery(3, saver = true), zero to battery(3)),
        )
    }

    @Test fun anUnknownLevelDoesNotCount() {
        assertEquals(emptyList<String>(), changes(battery(null)))
        assertEquals(listOf("on: battery_saver", "off: battery_saver"), changes(battery(null, saver = true), battery(null)))
    }

    @Test fun neverAndAlways() {
        assertEquals(emptyList<String>(), changes(never to battery(1, saver = true), never to charger(1)))
        assertEquals(listOf("on: config"), changes(always to charger(100), always to battery(100), always to battery(5, saver = true)))
    }

    @Test fun aConfigChangeThatEndsItIsToldAsConfig() {
        assertEquals(listOf("on: level", "off: config"), changes(auto to battery(19), never to battery(19)))
        assertEquals(listOf("on: level", "off: config"), changes(auto to battery(19), auto.copy(level = 10) to battery(19)))
        assertEquals(listOf("on: config", "off: config"), changes(always to charger(80), auto to charger(80)))
        // Another change of the config at the same time as the end does not hide the real reason.
        assertEquals(listOf("on: level", "off: charger"), changes(auto to battery(19), auto.copy(intervalSeconds = 600) to charger(19)))
        // From always to auto with a low battery: it stays on, for another reason.
        assertEquals(listOf("on: config", "off: charger"), changes(always to battery(19), auto to battery(19), auto to charger(19)))
    }

    /** The state is kept, the config of the last check is not. */
    @Test fun afterARestartOfTheApp() {
        fun check(cfg: BatterySaveConfig, phone: PhonePower, last: SaveReason?) = BatterySave.check(cfg, phone, last, null)
        // Still on: no second start, also between level and level + 5.
        assertEquals(SaveCheck(SaveReason.LEVEL, null), check(auto, battery(23), SaveReason.LEVEL))
        // Without a kept state 23 % is not low.
        assertEquals(SaveCheck(null, null), check(auto, battery(23), null))
        // It ended while the app did not run.
        assertEquals(SaveCheck(null, SaveReason.CHARGER), check(auto, charger(40), SaveReason.LEVEL))
        assertEquals(SaveCheck(null, SaveReason.LEVEL), check(auto, battery(90), SaveReason.LEVEL))
        assertEquals(SaveCheck(null, SaveReason.CONFIG), check(never, battery(19), SaveReason.LEVEL))
        assertEquals(SaveCheck(null, SaveReason.CONFIG), check(auto, charger(80), SaveReason.CONFIG))
    }

    @Test fun reasonKeys() {
        assertEquals(listOf("battery_saver", "level", "charger", "config"), SaveReason.entries.map { it.key })
        SaveReason.entries.forEach { assertEquals(it, SaveReason.parse(it.key)) }
        assertNull(SaveReason.parse(null))
        assertNull(SaveReason.parse("x"))
    }

    @Test fun theMetricHasOneForTheReasonThatIsTrueNow() {
        fun reasons(cfg: BatterySaveConfig, phone: PhonePower) = BatterySave.reasons(BatterySave.check(cfg, phone, null, null).on).associate {
            assertEquals(Metrics.AGENT_BATTERY_SAVE_REASON, it.def)
            it.attributes.getValue("device.agent.battery_save.reason") to it.value
        }
        assertEquals(mapOf("battery_saver" to 1.0, "level" to 0.0, "config" to 0.0), reasons(auto, battery(60, saver = true)))
        assertEquals(mapOf("battery_saver" to 0.0, "level" to 1.0, "config" to 0.0), reasons(auto, battery(19)))
        assertEquals(mapOf("battery_saver" to 0.0, "level" to 0.0, "config" to 1.0), reasons(always, charger(60)))
        // Off.
        assertEquals(mapOf("battery_saver" to 0.0, "level" to 0.0, "config" to 0.0), reasons(auto, battery(60)))
    }

    @Test fun logRecord() {
        assertEquals(
            LogEntry(
                "device.agent.battery_save",
                "battery save mode on: level (battery 19%)",
                mapOf(
                    "device.agent.battery_save.state" to "on",
                    "device.agent.battery_save.reason" to "level",
                    "device.battery.level" to "19",
                ),
                5000,
            ),
            BatterySave.log(true, SaveReason.LEVEL, 19, 5000),
        )
        val end = BatterySave.log(false, SaveReason.CHARGER, null, 5000)
        assertEquals("battery save mode off: charger (battery level not known)", end.body)
        assertEquals(mapOf("device.agent.battery_save.state" to "off", "device.agent.battery_save.reason" to "charger"), end.attributes)
    }

    @Test fun screenTextSaysWhy() {
        assertEquals("off", BatterySave.text(null))
        assertEquals("on (Battery Saver is on)", BatterySave.text(SaveReason.BATTERY_SAVER))
        assertEquals("on (the battery is low)", BatterySave.text(SaveReason.LEVEL))
        assertEquals("on (battery_save > policy is always)", BatterySave.text(SaveReason.CONFIG))
    }

    private val config = ConfigLoader.load(
        listOf(
            Source.LOCAL_FILE to """
                {"wake_policy": "always",
                 "collectors": {"battery": {"interval": 30}, "app_network": {"enabled": true}, "thermal": {"enabled": false}}}
            """,
        ),
    ).config

    @Test fun saveModeUsesTheLongerIntervalAndItsOwnWakePolicy() {
        val c = config.inSaveMode()
        assertEquals(900, c.collector("battery").intervalSeconds)
        assertEquals(900, c.collector("power").intervalSeconds)
        assertEquals(3600, c.collector("app_network").intervalSeconds)
        assertFalse(c.collector("thermal").enabled)
        assertEquals(WakePolicy.NEVER, c.wakePolicy)
        // Nothing else changes.
        assertEquals(config, c.copy(collectors = config.collectors, wakePolicy = config.wakePolicy))
    }

    @Test fun mayWakeCountsBothWakePolicies() {
        fun mayWake(wake: String, policy: String, saveWake: String) = ConfigLoader.load(
            listOf(Source.LOCAL_FILE to """{"wake_policy": "$wake", "battery_save": {"policy": "$policy", "wake_policy": "$saveWake"}}"""),
        ).config.mayWake
        assertTrue(mayWake("when_charging", "auto", "never"))
        assertTrue(mayWake("never", "auto", "always"))
        assertFalse(mayWake("never", "never", "always"))
        assertFalse(mayWake("never", "auto", "never"))
    }

    /** What the service does at a change: reset the plan, then read what is due. */
    @Test fun atAChangeEachCollectorReadsOnceAndThenTogether() {
        fun intervals(on: Boolean) = (if (on) config.inSaveMode() else config).collectors.filter { it.value.enabled }.mapValues { it.value.intervalSeconds }
        val all = intervals(false).keys.toList()
        val short = all - "app_network"
        val p = TickPlan()
        assertEquals(all, p.due(0, intervals(false)))
        assertEquals(listOf("battery"), p.due(30_000, intervals(false)))
        // On, between two ticks.
        p.reset()
        assertEquals(all, p.due(47_000, intervals(true)))
        assertEquals(900_000L, p.nextDelay(47_000, intervals(true)))
        assertEquals(emptyList<String>(), p.due(60_000, intervals(true)))
        assertEquals(short, p.due(947_000, intervals(true)))
        // Off.
        p.reset()
        assertEquals(all, p.due(1_000_000, intervals(false)))
        assertEquals(30_000L, p.nextDelay(1_000_000, intervals(false)))
    }

    @Test fun batteryLevelInPercent() {
        assertEquals(19, BatteryCollector.percent(true, 19, 100))
        assertEquals(20, BatteryCollector.percent(true, 41, 200))
        assertEquals(0, BatteryCollector.percent(true, 0, 100))
        assertNull(BatteryCollector.percent(false, 0, 100))
        assertNull(BatteryCollector.percent(true, -1, 100))
        assertNull(BatteryCollector.percent(true, 50, 0))
    }

    @Test fun longerIntervalOfSaveModeIsNoGapForBatterystats() {
        fun gap(minutes: Int, interval: Int) = BatteryStatsCollector.isGap(1_000_000, 1_000_000 + minutes * 60_000L, interval)
        assertFalse(gap(5, 60))
        assertTrue(gap(6, 60))
        assertFalse(gap(15, 900))
        assertFalse(gap(45, 900))
        assertTrue(gap(46, 900))
    }
}
