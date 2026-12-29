package dev.code6x.otelagent

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import dev.code6x.otelagent.collect.LocationCollector
import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.LocationConfig
import dev.code6x.otelagent.config.UpdateMode

/** One line of the setup checklist. [done] is null when the app cannot read the setting. */
data class SetupItem(
    val title: String,
    val help: String,
    val done: Boolean?,
    val open: Intent?,
    /** The button asks for these; [open] is for a user who said no before, as Android then does not ask again. */
    val permissions: List<String> = emptyList(),
)

/** The setup checklist: the phone settings that keep the service alive and on time. */
object Setup {
    fun items(context: Context, config: AgentConfig): List<SetupItem> {
        val mayWake = config.mayWake
        val pkg = context.packageName
        val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        val out = mutableListOf<SetupItem>()
        if (Build.VERSION.SDK_INT >= 33) {
            out += SetupItem(
                "Notifications allowed",
                "The service shows a quiet notification while it runs.",
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
            )
        }
        val pm = context.getSystemService(PowerManager::class.java)
        out += SetupItem(
            "Battery optimisation off",
            "Lets the service run and send in the background, and start again when Android stopped it.",
            pm.isIgnoringBatteryOptimizations(pkg),
            @Suppress("BatteryLife")
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
        )
        if (Build.VERSION.SDK_INT >= 31 && mayWake) {
            val am = context.getSystemService(AlarmManager::class.java)
            out += SetupItem(
                "Alarms & reminders allowed",
                "Exact alarms wake the CPU for each reading (wake_policy). Without them the app holds a wake lock instead.",
                am.canScheduleExactAlarms(),
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$pkg")),
            )
        }
        if (config.collector(LocationCollector.NAME).enabled) out += location(context, config.location, appInfo)
        if (config.selfUpdate.mode == UpdateMode.INSTALL) {
            out += SetupItem(
                "Install unknown apps allowed",
                "Lets this app install its own updates (self_update). On Android 12+ this then needs no tap; Android 8 to 11 asks for each update.",
                context.packageManager.canRequestPackageInstalls(),
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg")),
            )
        }
        val maker = Build.MANUFACTURER.lowercase()
        if (maker in setOf("oneplus", "oppo", "realme")) {
            out += SetupItem(
                "OnePlus / OPPO: Allow background activity",
                "App info > Battery > Allow background activity. Without it the system freezes the app a few minutes after start, even with a foreground service.",
                null, appInfo,
            )
        }
        if (maker in setOf("xiaomi", "redmi", "poco")) {
            val autostart = Intent().setComponent(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            )
            out += SetupItem(
                "Xiaomi: Autostart on",
                "Security > Autostart: turn it on for this app, or it is not started after a reboot and may be killed.",
                null,
                if (autostart.resolveActivity(context.packageManager) != null) autostart else appInfo,
            )
            out += SetupItem(
                "Xiaomi: Battery saver \"No restrictions\"",
                "App info > Battery saver > No restrictions.",
                null, appInfo,
            )
        }
        out += SetupItem(
            "VPN with split tunneling: include this app",
            "If a VPN sends only some apps through it, include this app, or the receiver may not be reachable. The queue keeps the data meanwhile.",
            null, Intent(Settings.ACTION_VPN_SETTINGS),
        )
        return out
    }

    /** One line for all steps: the button does the next one. */
    private fun location(context: Context, cfg: LocationConfig, appInfo: Intent): SetupItem {
        val missing = LocationCollector.missing(context, cfg)
        val next = LocationCollector.permissions(cfg.precise)
            .firstOrNull { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        return SetupItem(
            "Location allowed all the time",
            "The collector location is on: the app reads and sends where this phone is." +
                missing?.let { " It $it." }.orEmpty(),
            missing == null,
            if (next == null) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS) else appInfo,
            when (next) {
                null -> emptyList()
                // From Android 12 on, the precise one alone is not asked for.
                Manifest.permission.ACCESS_FINE_LOCATION -> listOf(Manifest.permission.ACCESS_COARSE_LOCATION, next)
                else -> listOf(next)
            },
        )
    }
}
