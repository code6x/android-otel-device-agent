package dev.code6x.otelagent

import android.telephony.TelephonyManager
import dev.code6x.otelagent.collect.BatteryCollector
import dev.code6x.otelagent.collect.BatterySnapshot
import dev.code6x.otelagent.collect.BootCollector
import dev.code6x.otelagent.collect.BootSnapshot
import dev.code6x.otelagent.collect.DeviceCollector
import dev.code6x.otelagent.collect.DeviceSnapshot
import dev.code6x.otelagent.collect.InterfaceBytes
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.NetworkCollector
import dev.code6x.otelagent.collect.NetworkSnapshot
import dev.code6x.otelagent.collect.PowerCollector
import dev.code6x.otelagent.collect.PowerSnapshot
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.ThermalCollector
import dev.code6x.otelagent.collect.ThermalSnapshot
import dev.code6x.otelagent.config.CurrentUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectorMappingTest {
    private fun List<Reading>.value(name: String, vararg attrs: Pair<String, String>): Double? =
        firstOrNull { it.def.name == name && it.attributes == attrs.toMap() }?.value

    private fun List<Reading>.current(name: String, attr: String): Set<String> =
        filter { it.def.name == name && it.value == 1.0 }.map { it.attributes.getValue(attr) }.toSet()

    @Test fun battery() {
        val r = BatteryCollector.map(
            BatterySnapshot(
                level = 87, scale = 100, voltageMv = 4123, temperatureTenthsC = 312, status = 2, plugged = 1,
                health = 2, currentRaw = -250_000, chargeCounterMicroAh = 3_100_000, cycleCount = 42,
            ),
        )
        assertEquals(0.87, r.value("hw.battery.charge")!!, 1e-9)
        assertEquals(4.123, r.value("device.battery.voltage")!!, 1e-9)
        assertEquals(31.2, r.value("device.battery.temperature")!!, 1e-9)
        assertEquals(-0.25, r.value("device.battery.current")!!, 1e-9)
        assertEquals(3.1, r.value("device.battery.charge_counter")!!, 1e-9)
        assertEquals(42.0, r.value("device.battery.cycle_count")!!, 0.0)
        assertEquals(setOf("charging"), r.current("device.battery.status", "battery.status"))
        assertEquals(setOf("ac"), r.current("device.battery.plug", "battery.plug"))
        assertEquals(setOf("good"), r.current("device.battery.health", "battery.health"))
        // Every state is sent, so a state that ends goes to 0 at once.
        assertEquals(0.0, r.value("device.battery.plug", "battery.plug" to "none")!!, 0.0)
        assertEquals(5, r.count { it.def.name == "device.battery.plug" })
    }

    private fun snap(raw: Long) = BatterySnapshot(50, 100, null, null, 2, 1, 2, raw, null, null)

    @Test fun batteryCurrentInMilliAmps() {
        // A phone that gives mA, charging at 1.5 A with a negative sign: the sign is kept.
        assertEquals(-1.508, BatteryCollector.map(snap(-1508), CurrentUnit.MILLI_A).value("device.battery.current")!!, 1e-9)
        assertEquals(-0.001508, BatteryCollector.map(snap(-1508), CurrentUnit.MICRO_A).value("device.battery.current")!!, 1e-12)
    }

    @Test fun batteryCurrentUnitChoice() {
        fun unit(set: CurrentUnit, raw: Long?, maker: String, seen: Boolean = false) =
            BatteryCollector.unit(set, raw, maker, seen)
        // A set unit always wins.
        assertEquals(CurrentUnit.MICRO_A, unit(CurrentUnit.MICRO_A, -1508, "OnePlus"))
        assertEquals(CurrentUnit.MILLI_A, unit(CurrentUnit.MILLI_A, -250_000, "Google"))
        // auto: known mA makers, any case.
        assertEquals(CurrentUnit.MILLI_A, unit(CurrentUnit.AUTO, -1508, "OnePlus"))
        assertEquals(CurrentUnit.MILLI_A, unit(CurrentUnit.AUTO, 300, "OPPO"))
        assertEquals(CurrentUnit.MILLI_A, unit(CurrentUnit.AUTO, null, "realme"))
        // auto: other makers (the emulator says "unknown") stay µA, as Android says.
        assertEquals(CurrentUnit.MICRO_A, unit(CurrentUnit.AUTO, 900_000, "Google"))
        assertEquals(CurrentUnit.MICRO_A, unit(CurrentUnit.AUTO, 1500, "unknown"))
        // auto: a value too large to be mA is µA, also on a known maker, now and later.
        assertEquals(CurrentUnit.MICRO_A, unit(CurrentUnit.AUTO, -50_000, "OnePlus"))
        assertEquals(CurrentUnit.MILLI_A, unit(CurrentUnit.AUTO, -15_000, "OnePlus"))
        assertEquals(CurrentUnit.MICRO_A, unit(CurrentUnit.AUTO, 500, "OnePlus", seen = true))
    }

    @Test fun batteryWithoutOptionalValues() {
        val r = BatteryCollector.map(
            BatterySnapshot(50, 100, null, null, 3, 0, 1, null, null, null),
        )
        assertNull(r.value("device.battery.voltage"))
        assertNull(r.value("device.battery.current"))
        assertNull(r.value("device.battery.cycle_count"))
        assertEquals(setOf("discharging"), r.current("device.battery.status", "battery.status"))
        assertEquals(setOf("none"), r.current("device.battery.plug", "battery.plug"))
        assertEquals(setOf("unknown"), r.current("device.battery.health", "battery.health"))
    }

    @Test fun noBattery() {
        // What an Android box for a car gives.
        val s = BatterySnapshot(0, 100, 0, 0, 3, 0, 1, null, null, null, present = false)
        assertEquals(emptyList<Reading>(), BatteryCollector.map(s))
        assertTrue(BatteryCollector.map(s.copy(present = true)).isNotEmpty())
        assertTrue(BatteryCollector.hasPower(present = false, plugged = false))
        assertFalse(BatteryCollector.hasPower(present = true, plugged = false))
        assertTrue(BatteryCollector.hasPower(present = true, plugged = true))
    }

    @Test fun chargeTimeLeft() {
        val charging = "hw.battery.state" to "charging"
        fun left(status: Int, ms: Long?) =
            BatteryCollector.map(BatterySnapshot(50, 100, null, null, status, 1, 2, null, null, null, ms))
        assertEquals(4500.0, left(2, 4_500_000).value("hw.battery.time_left", charging)!!, 0.0)
        // No value: -1 from Android, 0 (can also mean "not known"), or an Android without the call.
        for (ms in listOf(-1L, 0L, null)) assertTrue(left(2, ms).none { it.def == Metrics.BATTERY_TIME_LEFT })
        // Not charging: discharging, on the charger but not charging, full.
        for (status in 3..5) assertTrue(left(status, 4_500_000).none { it.def == Metrics.BATTERY_TIME_LEFT })
    }

    @Test fun batteryPlugTypes() {
        assertEquals(setOf("usb"), BatteryCollector.plugs(2))
        assertEquals(setOf("wireless"), BatteryCollector.plugs(4))
        assertEquals(setOf("dock"), BatteryCollector.plugs(8))
        assertEquals(setOf("none"), BatteryCollector.plugs(0))
        assertEquals("full", BatteryCollector.status(5))
        assertEquals("not_charging", BatteryCollector.status(4))
        assertEquals("overheat", BatteryCollector.health(3))
        assertEquals("cold", BatteryCollector.health(7))
    }

    @Test fun power() {
        val r = PowerCollector.map(PowerSnapshot(screenOn = true, powerSave = false, idle = true))
        assertEquals(1.0, r.value("device.screen.on")!!, 0.0)
        assertEquals(0.0, r.value("device.power.save_mode")!!, 0.0)
        assertEquals(1.0, r.value("device.power.idle")!!, 0.0)
    }

    @Test fun boot() {
        val s = BootSnapshot(elapsedMs = 3_600_500, wallMs = 1_800_000_000_000, bootCount = 12)
        val r = BootCollector.map(s)
        assertEquals(3600.5, r.value("system.uptime")!!, 1e-9)
        assertEquals(12.0, r.value("device.boot.count")!!, 0.0)
        assertEquals(1_799_996_399.0, r.value("device.boot.time")!!, 0.0)
        assertNull(BootCollector.map(s.copy(bootCount = null)).value("device.boot.count"))
    }

    @Test fun newBoot() {
        val s = BootSnapshot(1000, 1_800_000_000_000, 12)
        assertTrue(BootCollector.isNewBoot(null, null, s))
        assertFalse(BootCollector.isNewBoot(12, s.bootTimeS, s))
        assertTrue(BootCollector.isNewBoot(11, s.bootTimeS, s))
        val noCount = s.copy(bootCount = null)
        assertFalse(BootCollector.isNewBoot(null, noCount.bootTimeS + 30, noCount))
        assertTrue(BootCollector.isNewBoot(null, noCount.bootTimeS - 3600, noCount))
    }

    @Test fun network() {
        val r = NetworkCollector.map(NetworkSnapshot(true, setOf("wifi", "vpn"), true, -61, 433))
        assertEquals(1.0, r.value("device.network.connected")!!, 0.0)
        assertEquals(setOf("wifi", "vpn"), r.current("device.network.type", "network.connection.type"))
        assertEquals(0.0, r.value("device.network.type", "network.connection.type" to "cell")!!, 0.0)
        assertEquals(1.0, r.value("device.wifi.connected")!!, 0.0)
        assertEquals(-61.0, r.value("device.wifi.rssi")!!, 0.0)
        assertEquals(433.0, r.value("device.wifi.link_speed")!!, 0.0)
        // Nothing that names the network.
        assertTrue(r.none { it.def.name.contains("ssid") })
    }

    @Test fun networkDown() {
        val r = NetworkCollector.map(NetworkSnapshot(false, emptySet(), false, null, null))
        assertEquals(0.0, r.value("device.network.connected")!!, 0.0)
        assertEquals(emptySet<String>(), r.current("device.network.type", "network.connection.type"))
        assertNull(r.value("device.wifi.rssi"))
    }

    @Test fun networkBytes() {
        val r = NetworkCollector.map(
            NetworkSnapshot(
                true, setOf("wifi"), true, null, null,
                bootMs = 1_800_000_000_000,
                interfaces = listOf(
                    InterfaceBytes("rmnet_data0", "cell", 7_000, 800),
                    InterfaceBytes("wlan0", "wifi", 50_000, null),
                ),
            ),
        ).filter { it.def == Metrics.NETWORK_IO }
        fun bytes(iface: String, type: String, direction: String) = r.value(
            "system.network.io",
            "network.interface.name" to iface, "network.connection.type" to type, "network.io.direction" to direction,
        )
        assertEquals(7_000.0, bytes("rmnet_data0", "cell", "receive")!!, 0.0)
        assertEquals(800.0, bytes("rmnet_data0", "cell", "transmit")!!, 0.0)
        assertEquals(50_000.0, bytes("wlan0", "wifi", "receive")!!, 0.0)
        // No value: no point, not 0.
        assertEquals(3, r.size)
        // A counter since the boot.
        assertTrue(r.all { it.startMs == 1_800_000_000_000 })
    }

    @Test fun networkBytesAreCountedOnce() {
        assertEquals("cell", NetworkCollector.countedAs("rmnet_data0", setOf("cell"), internet = true))
        assertEquals("wifi", NetworkCollector.countedAs("wlan0", setOf("wifi"), internet = true))
        // The bytes of a VPN are also counted on the network below it.
        assertNull(NetworkCollector.countedAs("tun0", setOf("cell", "vpn"), internet = true))
        // The tunnel of a mobile operator over Wi-Fi: Android calls it "cell".
        assertNull(NetworkCollector.countedAs("ipsec0", setOf("cell"), internet = true))
        // The network for calls, or the own hotspot.
        assertNull(NetworkCollector.countedAs("rmnet_data1", setOf("cell"), internet = false))
        // A transport without a name here.
        assertNull(NetworkCollector.countedAs("dummy0", emptySet(), internet = true))
    }

    @Test fun interfaceBytesHoldBothIpVersions() {
        fun bytes(vararg counters: Pair<String, Long>) =
            NetworkCollector.interfaceBytes("rmnet_data0") { counters.toMap()[it] ?: 0 }
        assertEquals(500L, bytes("rmnet_data0" to 500))
        // IPv4 on an IPv6-only network has its own interface.
        assertEquals(800L, bytes("rmnet_data0" to 500, "v4-rmnet_data0" to 300))
        // UNSUPPORTED: no value, also when only one part is missing (a lower sum looks like a reset).
        assertNull(bytes("rmnet_data0" to -1))
        assertNull(bytes("rmnet_data0" to 500, "v4-rmnet_data0" to -1))
    }

    @Test fun counterStartMovesOnlyWithTheBootOrTheClock() {
        fun start(held: Long, heldCount: Int, bootMs: Long, count: Int?) =
            NetworkCollector.counterStart(held, heldCount, BootSnapshot(5_000, bootMs + 5_000, count))
        // First reading of the app.
        assertEquals(1_000_000L, start(0, -1, 1_000_000, 7))
        // The same boot, also after a restart of the app: the clock moved a little.
        assertEquals(1_000_000L, start(1_000_000, 7, 1_000_900, 7))
        assertEquals(1_000_000L, start(1_000_000, 7, 900_000, 7))
        // A new boot, also right after the last one.
        assertEquals(1_060_000L, start(1_000_000, 7, 1_060_000, 8))
        // Only Android started again, not the phone: the bytes go on.
        assertEquals(1_000_000L, start(1_000_000, 7, 1_000_900, 8))
        // The clock was set after the first reading.
        assertEquals(9_000_000L, start(1_000_000, 7, 9_000_000, 7))
        // A phone without a boot count.
        assertEquals(1_000_000L, start(1_000_000, -1, 1_000_900, null))
        assertEquals(9_000_000L, start(1_000_000, -1, 9_000_000, null))
    }

    @Test fun mobileSignalOnlyWithReadySim() {
        assertTrue(NetworkCollector.sendsSignal(TelephonyManager.SIM_STATE_READY))
        for (state in listOf(TelephonyManager.SIM_STATE_ABSENT, TelephonyManager.SIM_STATE_PIN_REQUIRED, TelephonyManager.SIM_STATE_UNKNOWN)) {
            assertFalse(NetworkCollector.sendsSignal(state))
        }
    }

    @Test fun mobileSignal() {
        fun map(dbm: Map<String, Int>) =
            NetworkCollector.map(NetworkSnapshot(true, setOf("cell"), false, null, null, mobileDbm = dbm))
                .filter { it.def == Metrics.MOBILE_SIGNAL }
        val r = map(mapOf("lte" to -97, "nr" to Int.MAX_VALUE))
        assertEquals(-97.0, r.value("device.mobile.signal_strength", "network.connection.subtype" to "lte")!!, 0.0)
        // CellInfo.UNAVAILABLE: no point.
        assertEquals(1, r.size)
        assertTrue(map(emptyMap()).isEmpty())
    }

    @Test fun device() {
        val r = DeviceCollector.map(DeviceSnapshot(8_000, 3_000, false, 100_000, 40_000))
        assertEquals(8000.0, r.value("system.memory.limit")!!, 0.0)
        assertEquals(3000.0, r.value("system.memory.usage", "system.memory.state" to "free")!!, 0.0)
        assertEquals(5000.0, r.value("system.memory.usage", "system.memory.state" to "used")!!, 0.0)
        assertEquals(0.0, r.value("device.memory.low")!!, 0.0)
        val m = "system.filesystem.mountpoint" to "/data"
        assertEquals(100_000.0, r.value("system.filesystem.limit", m)!!, 0.0)
        assertEquals(40_000.0, r.value("system.filesystem.usage", m, "system.filesystem.state" to "free")!!, 0.0)
        assertEquals(60_000.0, r.value("system.filesystem.usage", m, "system.filesystem.state" to "used")!!, 0.0)
    }

    @Test fun thermal() {
        val r = ThermalCollector.map(ThermalSnapshot(2, 0.45f))
        assertEquals(2.0, r.value("device.thermal.status")!!, 0.0)
        assertEquals(0.45, r.value("device.thermal.headroom")!!, 1e-6)
        assertTrue(ThermalCollector.map(ThermalSnapshot(null, Float.NaN)).isEmpty())
    }

    @Test fun metricNamesAreUnique() {
        assertEquals(Metrics.ALL.size, Metrics.ALL.map { it.name }.toSet().size)
    }
}
