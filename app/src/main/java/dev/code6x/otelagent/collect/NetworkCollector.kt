package dev.code6x.otelagent.collect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellSignalStrengthCdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthTdscdma
import android.telephony.CellSignalStrengthWcdma
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlin.math.abs

/** Bytes of one network interface since the boot; null when Android has no value. */
data class InterfaceBytes(val name: String, val type: String, val receive: Long?, val transmit: Long?)

data class NetworkSnapshot(
    val connected: Boolean,
    val types: Set<String>,
    val wifiConnected: Boolean,
    val rssiDbm: Int?,
    val linkSpeedMbps: Int?,
    /** Start of the byte counters (the boot), Unix ms. */
    val bootMs: Long = 0,
    val interfaces: List<InterfaceBytes> = emptyList(),
    /** Radio type (as in `network.connection.subtype`) to dBm. */
    val mobileDbm: Map<String, Int> = emptyMap(),
)

/**
 * Wi-Fi signal and link speed, active network and its transports, mobile signal, bytes by network
 * interface. No SSID or BSSID: they need location. No cell id or operator name.
 */
class NetworkCollector(private val context: Context) : Collector {
    override val name = "network"

    /** Interface to network type, for each network seen since the app process started. */
    private val interfaces = sortedMapOf<String, String>()
    private val prefs = context.getSharedPreferences("network_counter", Context.MODE_PRIVATE)

    override fun collect(): List<Reading> = map(read())

    private fun read(): NetworkSnapshot {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val types = types(caps)
        val wm = context.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val info = if (wm?.isWifiEnabled == true) wm.connectionInfo else null
        // Without location permission Android hides networkId (always -1), so "connected"
        // comes from the network's transports and the supplicant state. RSSI -127: no value.
        @Suppress("DEPRECATION")
        val wifiConnected = "wifi" in types || info?.supplicantState == SupplicantState.COMPLETED
        return NetworkSnapshot(
            connected = caps != null,
            types = types,
            wifiConnected = wifiConnected,
            rssiDbm = info?.rssi?.takeIf { wifiConnected && it > -127 },
            linkSpeedMbps = info?.linkSpeed?.takeIf { wifiConnected && it > 0 },
            bootMs = readCounterStart(),
            interfaces = readInterfaces(cm),
            mobileDbm = readMobileDbm(),
        )
    }

    /** Kept on disk: after a restart of the app the start time must be the same, or it is a new counter. */
    private fun readCounterStart(): Long {
        val boot = BootCollector.read(context)
        val count = boot.bootCount ?: -1
        val held = prefs.getLong("start_ms", 0)
        val heldCount = prefs.getInt("boot_count", -1)
        val start = counterStart(held, heldCount, boot)
        if (start != held || count != heldCount) prefs.edit().putLong("start_ms", start).putInt("boot_count", count).apply()
        return start
    }

    private fun types(caps: NetworkCapabilities?): Set<String> {
        val types = mutableSetOf<String>()
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) types += "wifi"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) types += "cell"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) types += "wired"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) types += "vpn"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) types += "bluetooth"
        }
        return types
    }

    /**
     * Not TrafficStats.getMobileRxBytes() and getTotalRxBytes(): the mobile one holds only the
     * networks connected now, so it falls and jumps back when mobile data goes off and on, and
     * the total one counts the bytes of a VPN twice. An interface stays in the list when its
     * network is gone, so its last bytes are sent too.
     */
    private fun readInterfaces(cm: ConnectivityManager?): List<InterfaceBytes> {
        if (Build.VERSION.SDK_INT < 31 || cm == null) return emptyList()
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            val iface = cm.getLinkProperties(network)?.interfaceName ?: continue
            // DUN: the connection some operators want for the hotspot.
            val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_DUN)
            countedAs(iface, types(caps), internet)?.let { interfaces[iface] = it }
        }
        return interfaces.map { (iface, type) ->
            InterfaceBytes(
                iface, type,
                receive = interfaceBytes(iface) { TrafficStats.getRxBytes(it) },
                transmit = interfaceBytes(iface) { TrafficStats.getTxBytes(it) },
            )
        }
    }

    /** The last values from the modem for the SIM set for mobile data. This needs no permission. */
    private fun readMobileDbm(): Map<String, Int> {
        if (Build.VERSION.SDK_INT < 29) return emptyMap()
        val sim = SubscriptionManager.getDefaultDataSubscriptionId()
        // Without this check TelephonyManager takes the SIM for calls.
        if (!SubscriptionManager.isValidSubscriptionId(sim)) return emptyMap()
        val signal = try {
            context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sim)
                ?.takeIf { sendsSignal(it.simState) }?.signalStrength
        } catch (e: RuntimeException) {
            null // Android 15+ without a mobile radio; or a phone maker's own check. The other readings go on.
        }
        val out = mutableMapOf<String, Int>()
        for (s in signal?.cellSignalStrengths.orEmpty()) {
            val radio = when (s) {
                is CellSignalStrengthNr -> "nr"
                is CellSignalStrengthLte -> "lte"
                is CellSignalStrengthWcdma -> "umts"
                is CellSignalStrengthTdscdma -> "td_scdma"
                is CellSignalStrengthGsm -> "gsm"
                is CellSignalStrengthCdma -> "cdma"
                else -> continue
            }
            out[radio] = s.dbm
        }
        return out
    }

    companion object {
        val TYPES = listOf("wifi", "cell", "wired", "vpn", "bluetooth")

        fun map(s: NetworkSnapshot): List<Reading> {
            val out = mutableListOf(Reading(Metrics.NETWORK_CONNECTED, flag(s.connected)))
            out += states(Metrics.NETWORK_TYPE, "network.connection.type", TYPES, s.types)
            out += Reading(Metrics.WIFI_CONNECTED, flag(s.wifiConnected))
            s.rssiDbm?.let { out += Reading(Metrics.WIFI_RSSI, it.toDouble()) }
            s.linkSpeedMbps?.let { out += Reading(Metrics.WIFI_LINK_SPEED, it.toDouble()) }
            for ((radio, dbm) in s.mobileDbm) {
                // CellInfo.UNAVAILABLE is the largest Int.
                if (dbm < 0) out += Reading(Metrics.MOBILE_SIGNAL, dbm.toDouble(), mapOf("network.connection.subtype" to radio))
            }
            for (i in s.interfaces) {
                val attrs = mapOf("network.interface.name" to i.name, "network.connection.type" to i.type)
                i.receive?.let { out += Reading(Metrics.NETWORK_IO, it.toDouble(), attrs + ("network.io.direction" to "receive"), s.bootMs) }
                i.transmit?.let { out += Reading(Metrics.NETWORK_IO, it.toDouble(), attrs + ("network.io.direction" to "transmit"), s.bootMs) }
            }
            return out
        }

        /**
         * Without a usable SIM the phone still measures a cell, for emergency calls, and some
         * phones then keep a valid id for the SIM set for mobile data.
         */
        fun sendsSignal(simState: Int): Boolean = simState == TelephonyManager.SIM_STATE_READY

        /**
         * The type the bytes of a network are counted under; null when they are not counted:
         * a VPN or an operator's tunnel ("ipsec0", of type "cell"), because its bytes are also
         * counted on the network below it, and a network without internet (the one for calls,
         * the own hotspot).
         */
        fun countedAs(iface: String, types: Set<String>, internet: Boolean): String? =
            if (internet && "vpn" !in types && !iface.startsWith("ipsec")) types.firstOrNull() else null

        /**
         * The bytes of an interface; [read] gives one counter, -1 when Android has no value.
         * On an IPv6-only network Android counts IPv4 on an interface of its own, "v4-" and the
         * name (0 when there is none), and not on the first one.
         */
        fun interfaceBytes(iface: String, read: (String) -> Long): Long? {
            val first = read(iface)
            val v4 = read("v4-$iface")
            return if (first < 0 || v4 < 0) null else first + v4
        }

        /**
         * The boot time (Unix ms), but [heldMs] in the same boot while the clock did not move much:
         * a start time that moves is a new counter. [heldCount] is -1 when there is no boot count.
         * The count also goes up when only Android starts again, not the phone; the bytes and the
         * boot time then stay.
         */
        fun counterStart(heldMs: Long, heldCount: Int, now: BootSnapshot): Long {
            val nowMs = now.wallMs - now.elapsedMs
            val slackMs = if (heldCount == (now.bootCount ?: -1)) 120_000 else 10_000
            return if (abs(nowMs - heldMs) > slackMs) nowMs else heldMs
        }
    }
}
