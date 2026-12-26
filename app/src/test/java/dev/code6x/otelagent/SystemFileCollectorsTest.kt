package dev.code6x.otelagent

import dev.code6x.otelagent.collect.ChargerCollector
import dev.code6x.otelagent.collect.Collector
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import dev.code6x.otelagent.collect.StorageHealthCollector
import dev.code6x.otelagent.collect.ThermalZonesCollector
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemFileCollectorsTest {
    private val commands = mutableListOf<ShellCommand>()

    /** A reading of the collector when the command prints [output]. */
    private fun read(output: String, collector: (Shell) -> Collector): List<Reading> = collector(
        object : Shell {
            override fun check() = Unit
            override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T = parse(output.lineSequence()).also { commands += cmd }
        },
    ).collect()

    private val ufs = "/sys/block/sda/device/../../../health_descriptor"
    private val emmc = "/sys/block/mmcblk0/device"

    private fun lifeUsed(estimate: String, value: Double) =
        Reading(Metrics.STORAGE_LIFE_USED, value, mapOf("device.storage.life_estimate" to estimate))

    private fun reserve(state: String) = listOf("normal", "warning", "urgent").map {
        Reading(Metrics.STORAGE_RESERVE, if (it == state) 1.0 else 0.0, mapOf("device.storage.reserve.state" to it))
    }

    @Test fun ufsStorage() {
        val output = "$ufs/eol_info:0x01\n$ufs/life_time_estimation_a:0x03\n$ufs/life_time_estimation_b:0x0A\n"
        assertEquals(listOf(lifeUsed("a", 0.3), lifeUsed("b", 1.0)) + reserve("normal"), read(output, ::StorageHealthCollector))
        assertEquals(listOf(ShellCommand.STORAGE_HEALTH), commands)
    }

    @Test fun emmcStorage() {
        val output = "$emmc/pre_eol_info:0x03\n$emmc/life_time:0x02 0x0b"
        assertEquals(listOf(lifeUsed("a", 0.2), lifeUsed("b", 1.1)) + reserve("urgent"), read(output, ::StorageHealthCollector))
        assertEquals(reserve("warning"), read("$emmc/pre_eol_info:0x02", ::StorageHealthCollector))
    }

    @Test fun storageThatDoesNotSayIt() {
        // 0 is "not defined"; numbers above the known ones have no meaning.
        assertEquals(emptyList<Reading>(), read("$ufs/eol_info:0x00\n$ufs/life_time_estimation_a:0x00\n$ufs/life_time_estimation_b:0xFF", ::StorageHealthCollector))
        assertEquals(emptyList<Reading>(), read("$emmc/pre_eol_info:0x04\n$emmc/life_time:0x0c", ::StorageHealthCollector))
        assertEquals(listOf(lifeUsed("a", 0.1)), read("$emmc/life_time:0x01\n$emmc/pre_eol_info:\nbroken", ::StorageHealthCollector))
    }

    private fun zone(number: String, sensor: String, celsius: Double) =
        Reading(Metrics.THERMAL_ZONE_TEMPERATURE, celsius, mapOf("device.thermal.sensor" to sensor, "device.thermal.zone" to number))

    @Test fun thermalZones() {
        val dir = "/sys/class/thermal/thermal_zone"
        val output = """
            ${dir}0/type:battery
            ${dir}1/type:cpu-0-0
            ${dir}10/type:cpu-0-0
            ${dir}2/type:usb:port/1
            ${dir}3/type:off
            ${dir}4/type:hot
            ${dir}5/type:no-value
            ${dir}6/type:text
            ${dir}0/temp:25000
            ${dir}1/temp:41250
            ${dir}10/temp:-500
            ${dir}2/temp:200000
            ${dir}3/temp:-274000
            ${dir}4/temp:200001
            ${dir}6/temp:none
            ${dir}7/temp:30000
        """.trimIndent()
        assertEquals(
            // The order of the lines. No value, no temperature, or no name: not sent.
            listOf(zone("0", "battery", 25.0), zone("1", "cpu-0-0", 41.25), zone("10", "cpu-0-0", -0.5), zone("2", "usb:port/1", 200.0)),
            read(output, ::ThermalZonesCollector),
        )
        assertEquals(listOf(ShellCommand.THERMAL_ZONES), commands)
    }

    private fun charger(name: String, type: String, volts: Double?, amperes: Double?): List<Reading> {
        val attributes = mapOf("device.charger.name" to name, "device.charger.type" to type)
        return listOfNotNull(
            volts?.let { Reading(Metrics.CHARGER_VOLTAGE, it, attributes) },
            amperes?.let { Reading(Metrics.CHARGER_CURRENT, it, attributes) },
        )
    }

    /** The files of one power supply. */
    private fun supply(name: String, vararg files: Pair<String, String>) =
        files.joinToString("\n", postfix = "\n") { (file, value) -> "/sys/class/power_supply/$name/$file:$value" }

    @Test fun chargers() {
        val output = supply("battery", "type" to "Battery", "online" to "1", "voltage_now" to "4377000", "current_now" to "-250000") +
            supply("bms", "type" to "BMS", "voltage_now" to "4377000") +
            supply("usb", "type" to "USB", "online" to "1", "usb_type" to "Unknown SDP [PD_PPS] CDP", "voltage_now" to "9012000", "current_now" to "1670000") +
            supply("ucsi-source-psy-USBC000:001", "type" to "USB", "online" to "1", "usb_type" to "[C] PD", "voltage_now" to "5000000") +
            supply("wireless", "type" to "Wireless", "online" to "0", "voltage_now" to "0", "current_now" to "0") +
            supply("ac", "type" to "Mains", "online" to "1", "current_now" to "500000") +
            supply("second-gauge", "type" to "Unknown", "voltage_now" to "4210000", "current_now" to "-150000") +
            supply("no-values", "type" to "USB", "online" to "1") +
            supply("no-type", "online" to "1", "voltage_now" to "5000000")
        assertEquals(
            charger("usb", "PD_PPS", 9.012, 1.67) + charger("ucsi-source-psy-USBC000:001", "C", 5.0, null) + charger("ac", "Mains", null, 0.5),
            read(output, ::ChargerCollector),
        )
        assertEquals(listOf(ShellCommand.CHARGER), commands)
    }

    @Test fun chargerOfQualcomm() {
        fun read(realType: String) = read(
            supply("usb", "type" to "USB_PD", "real_type" to realType, "online" to "1", "voltage_now" to "5012000", "input_current_now" to "480000"),
            ::ChargerCollector,
        )
        assertEquals(charger("usb", "USB_DCP", 5.012, 0.48), read("USB_DCP"))
        assertEquals(charger("usb", "USB_PD", 5.012, 0.48), read("Unknown"))
        // The files of the kernel's documentation come first.
        val all = supply(
            "usb", "type" to "USB", "real_type" to "USB_DCP", "usb_type" to "[CDP]", "online" to "1",
            "input_current_now" to "480000", "current_now" to "470000",
        )
        assertEquals(charger("usb", "CDP", null, 0.47), read(all, ::ChargerCollector))
    }

    @Test fun millivolts() {
        fun volts(value: String) = read(supply("usb", "type" to "USB", "online" to "1", "voltage_now" to value), ::ChargerCollector).single().value
        assertEquals(5.0, volts("5000"), 0.0)
        assertEquals(20.0, volts("20000"), 0.0)
        assertEquals(4.4, volts("4400000"), 0.0)
        assertEquals(0.0, volts("0"), 0.0)
    }

    @Test fun units() {
        val metrics = listOf(Metrics.STORAGE_LIFE_USED, Metrics.STORAGE_RESERVE, Metrics.THERMAL_ZONE_TEMPERATURE, Metrics.CHARGER_VOLTAGE, Metrics.CHARGER_CURRENT)
        assertEquals(listOf("1", "1", "Cel", "V", "A"), metrics.map { it.unit })
    }

    @Test fun usbTypes() {
        fun type(text: String) = read(supply("usb", "type" to "USB", "online" to "1", "usb_type" to text, "voltage_now" to "5000000"), ::ChargerCollector).single().attributes["device.charger.type"]
        assertEquals("DCP", type("Unknown SDP [DCP] CDP"))
        assertEquals("DCP", type("DCP"))
        // Not known: the type of the source itself.
        assertEquals("USB", type("[Unknown] SDP DCP"))
        assertEquals("USB", type("Unknown"))
        assertEquals("USB", type("SDP DCP"))
    }

    @Test fun noFiles() {
        for (collector in listOf<(Shell) -> Collector>(::StorageHealthCollector, ::ThermalZonesCollector, ::ChargerCollector)) {
            assertEquals(emptyList<Reading>(), read("", collector))
        }
    }
}
