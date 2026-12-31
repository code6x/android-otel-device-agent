# Metrics reference

This page lists every metric and log record the app sends. The code is the
source of truth: the metric list is `collect/Metrics.kt`, and the readings are
made in `collect/*.kt` and `AgentService.kt`. For the config, see the
[README](../README.md).

## Basics

- All metrics are **gauges** (OTLP type `gauge`, double values), but
  `system.network.io`, `device.app.exits`, `device.app.cpu.time`, `device.motion.count`, `device.agent.collector.failures` and `device.agent.send.failures` are
  **counters**: running totals (OTLP type `sum`, cumulative and monotonic). Live readings
  carry the wall-clock time of the reading. App network usage points carry
  the start time of their window.
- Log records are OTLP log records with severity `INFO`. The record name is the
  OTLP event name. The text is in the body (a string). The time is the time of the
  event, not the time of sending. Log records are sent only when
  `exporter.logs_endpoint` is set.
- Units follow UCUM, as OpenTelemetry does. `1` means "no unit".
- Names follow the OpenTelemetry semantic conventions where they exist
  (`hw.battery.*`, `system.memory.*`, `system.filesystem.*`, `system.network.io`, `system.uptime`),
  else `device.*`.
- A state metric (status, plug, health, network type, Shizuku state, shell state) has one
  point per possible value: 1 for the current one, 0 for the others.
- If the phone does not give a value, the point is left out.
- "Min Android" is empty when the metric works on every supported version
  (the app needs Android 8.0, API 26, or newer).
- The app does **not** collect the Wi-Fi name (SSID) or BSSID, also when it has the
  location permission that Android needs for them. It does not send a cell id, a phone number or the
  name of the mobile operator.

Each collector can be turned on or off with `collectors.NAME.enabled` and has
its own interval `collectors.NAME.interval` (default 60 s). In battery save mode
the intervals are longer: see [Queries in battery save mode](#queries-in-battery-save-mode).

## Collector `battery`

Default: on. Reads the sticky `Intent.ACTION_BATTERY_CHANGED` and `BatteryManager`. It also
reads at once when the charger is connected or taken off: about every 30 seconds at most
(a start or end of the battery save mode can add a reading). On a device without a battery
(`EXTRA_PRESENT` is false, for example a TV box) it sends nothing.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `hw.battery.charge` | gauge | `1` | none | `Intent.ACTION_BATTERY_CHANGED` extras `EXTRA_LEVEL` / `EXTRA_SCALE` | | Battery level, 0 to 1 (0.87 = 87 %) |
| `device.battery.voltage` | gauge | `V` | none | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_VOLTAGE` (mV, divided by 1000). Left out when 0 or less | | Battery voltage |
| `device.battery.temperature` | gauge | `Cel` | none | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_TEMPERATURE` (tenths of °C, divided by 10) | | Battery temperature, °C |
| `device.battery.current` | gauge | `A` | none | `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW` via `getLongProperty` | | Battery current. The sign is kept as the phone gives it: positive is into the battery on most phones, but some phones (for example OnePlus) use the other sign. The unit of the raw value is chosen by `collectors.battery.current_unit`: see [Battery current unit](../README.md#battery-current-unit) |
| `device.battery.charge_counter` | gauge | `A.h` | none | `BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER` via `getIntProperty` (µAh, divided by 1,000,000). Left out when 0 or less | | Remaining charge |
| `device.battery.cycle_count` | gauge | `{cycle}` | none | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_CYCLE_COUNT` | 14 (API 34) | Charge cycles (only when the phone reports it) |
| `hw.battery.time_left` | gauge | `s` | `hw.battery.state`: `charging` | `BatteryManager.computeChargeTimeRemaining()` (ms, divided by 1000). Only while the status is `charging`; 0 or less (no value) is left out | 9 (API 28) | Time left until the battery is full, as Android estimates it. When the phone's battery driver gives no estimate, Android has a value only after the level went up two times on the charger |
| `device.battery.status` | gauge | `1` | `battery.status`: `charging`, `discharging`, `not_charging`, `full`, `unknown` | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_STATUS` | | 1 for the current status, 0 for the others |
| `device.battery.plug` | gauge | `1` | `battery.plug`: `ac`, `usb`, `wireless`, `dock`, `none` | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_PLUGGED` (a bit mask) | | 1 for the current power source, 0 for the others. If the mask has more than one bit, more than one value is 1 |
| `device.battery.health` | gauge | `1` | `battery.health`: `good`, `overheat`, `dead`, `over_voltage`, `failure`, `cold`, `unknown` | `Intent.ACTION_BATTERY_CHANGED` extra `EXTRA_HEALTH` | | 1 for the current health, 0 for the others |

## Collector `power`

Default: on. Reads `PowerManager`.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.screen.on` | gauge | `1` | none | `PowerManager.isInteractive` | | 1 when the screen is on |
| `device.power.save_mode` | gauge | `1` | none | `PowerManager.isPowerSaveMode` | | 1 when battery saver is on |
| `device.power.idle` | gauge | `1` | none | `PowerManager.isDeviceIdleMode` | | 1 in idle (Doze) mode |

## Collector `boot`

Default: on. Reads the clock and the boot count. It also sends one log record per boot
(see [Log records](#log-records)).

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `system.uptime` | gauge | `s` | none | `SystemClock.elapsedRealtime()` | | Time since boot, deep sleep included |
| `device.boot.count` | gauge | `{boot}` | none | `Settings.Global.BOOT_COUNT`. Left out when the setting is missing | | Boots since the phone was set up |
| `device.boot.time` | gauge | `s` | none | `System.currentTimeMillis()` minus `SystemClock.elapsedRealtime()` | | Time of the last boot, Unix seconds |

## Collector `network`

Default: on. Reads `ConnectivityManager`, `WifiManager`, `TelephonyManager` and
`TrafficStats`. It needs no permission that Android asks the user for.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.network.connected` | gauge | `1` | none | `ConnectivityManager.getActiveNetwork()` and `getNetworkCapabilities()` | | 1 when there is an active network |
| `device.network.type` | gauge | `1` | `network.connection.type`: `wifi`, `cell`, `wired`, `vpn`, `bluetooth` | `NetworkCapabilities.hasTransport()` with `TRANSPORT_WIFI`, `TRANSPORT_CELLULAR`, `TRANSPORT_ETHERNET`, `TRANSPORT_VPN`, `TRANSPORT_BLUETOOTH` | | 1 for each transport of the active network, 0 for the others (a VPN over Wi-Fi is both `vpn` and `wifi`) |
| `device.wifi.connected` | gauge | `1` | none | The active network has `TRANSPORT_WIFI`, or `WifiInfo.getSupplicantState()` is `SupplicantState.COMPLETED` | | 1 when Wi-Fi is connected |
| `device.wifi.rssi` | gauge | `dBm` | none | `WifiManager.getConnectionInfo().getRssi()`. Only when Wi-Fi is on and connected; -127 (no value) is left out | | Wi-Fi signal strength |
| `device.wifi.link_speed` | gauge | `Mbit/s` | none | `WifiManager.getConnectionInfo().getLinkSpeed()`. Only when Wi-Fi is on and connected; 0 or less is left out | | Wi-Fi link speed |
| `device.mobile.signal_strength` | gauge | `dBm` | `network.connection.subtype`: `gsm`, `cdma`, `umts`, `td_scdma`, `lte`, `nr` (5G) | `TelephonyManager.getSignalStrength()`, `CellSignalStrength.getDbm()` for each radio type that has a value | 10 (API 29) | Mobile signal strength: see [Mobile signal](#mobile-signal) |
| `system.network.io` | counter | `By` | `network.interface.name`: the name in the system, for example `wlan0` or `rmnet_data0`; `network.connection.type`: `wifi`, `cell`, `wired`, `bluetooth`; `network.io.direction`: `receive`, `transmit` | `TrafficStats.getRxBytes(iface)` and `getTxBytes(iface)` for the interface of each connected network with internet (`ConnectivityManager`). A value that Android does not support is left out | 12 (API 31) | Bytes since the boot: see [Network bytes](#network-bytes) |

### Mobile signal

- With two SIMs it is the signal of the SIM that is set for mobile data. Without
  a SIM, with a SIM that waits for its PIN, or in airplane mode there is no point.
- 5G that works together with 4G gives two points, `nr` and `lte`.
- Do not compare the dBm of two radio types: each measures something else. By Android's
  default limits `lte` is "great" from -98 and "poor" below -118; `gsm` is "great" from
  -89 and "poor" below -103.
- It is the last value Android has from the modem; a reading does not wake the modem.
  With the screen off and the phone on battery, Android usually gets no new values. Then
  the value can be hours old, also when the signal is lost since. For the signal at a
  place, look at the readings with the screen on (`device.screen.on`) or on a charger.

### Network bytes

- The counter of an interface starts at the boot (the start time in the points). It
  goes on when the network is off and on again, or when the app starts again. After a
  reboot it starts at 0.
- The sum over all interfaces is the internet traffic of the device, and no byte is in it
  twice: the bytes of a VPN or of an operator's tunnel (`ipsec0`) are counted only on the
  network below it. Traffic inside the device (loopback), calls over 4G or 5G and MMS on
  a connection of their own are not counted. Traffic in the local network over Wi-Fi is. With
  the hotspot on, its mobile data is counted; its Wi-Fi side is not, when the hotspot has
  an interface of its own.
- A network is seen when it is connected at a reading. After that its interface is
  sent with every reading, also when the network is off, until the app process ends.
- `TrafficStats.getMobileRxBytes()` and `getTotalRxBytes()` are not used: the mobile one
  goes down and up again when mobile data goes off and on, and the total one has the bytes
  of a VPN twice.

For example, in VictoriaMetrics, the bytes of the last 24 hours, by mobile data and
Wi-Fi (Prometheus by default names the metric `system_network_io_bytes_total`):

```promql
sum by (network\.connection\.type) (increase({__name__="system.network.io"}[1d]))
```

## Collector `app_network`

Default: off. Set `collectors.app_network.enabled` to `true` and grant
**Usage access** in one of these ways:

- On the device, open **Settings → Apps → Special app access → Usage access**,
  select the agent and turn on access.
- For scripted setup, run `adb shell appops set dev.code6x.otelagent GET_USAGE_STATS allow`.

Android grants Usage access through an app-op for `android.permission.PACKAGE_USAGE_STATS`.
The agent also asks for `android.permission.QUERY_ALL_PACKAGES` (granted at
install, nothing to do), so it can look up the package names for the UIDs
Android reports. Without it, Android 11+ hides most apps and they show as `unknown`.
With Usage access off, the status gauge is 0 and the other collectors
keep running.

| Name | Type | Unit | Attributes | Source | What |
|---|---|---|---|---|---|
| `device.app.network.io` | gauge | `By` | `app.package`, `app.uid`, `network.connection.type` (`cellular`, `wifi`), `network.metered` (`true`, `false`), `network.io.direction` (`receive`, `transmit`) | `NetworkStatsManager.querySummary` | Bytes over one completed two-hour UTC window. Zero-byte directions are omitted |
| `device.agent.app_network.enabled` | gauge | `1` | none | `AppOpsManager.checkOpNoThrow(GET_USAGE_STATS)`, and `checkSelfPermission(PACKAGE_USAGE_STATS)` when the app-op is at its default; a `SecurityException` from the query also gives 0 | 1 when Usage access is granted, 0 when access is missing |

`app.package` is a comma-separated list in sorted order for shared UIDs.
The special names are `removed` for `UID_REMOVED`, `tethering` for
`UID_TETHERING`, `root` for UID 0, and `system` for UID 1000. The label is
`unknown` when Android gives no current package name for the UID.

Each summary query returns totals for its requested time range. The collector
uses two-hour windows at even UTC hours and waits an hour after each window
ends so Android can record recent traffic. The queries cover cellular and
Wi-Fi. Android handles attribution on the underlying networks when a VPN is
active. On Android 8.0 and 8.1 the cellular query needs the SIM's subscriber
ID, which the agent does not read, so the cellular query returns nothing
there and only Wi-Fi points are sent. Cellular needs Android 9 or later.
Android (checked in the source of Android 15) returns only **metered** cellular
traffic, with or without that ID: bytes on a mobile plan that Android sees as
unmetered are not in the points.
`device.app.network.io` uses the OpenTelemetry direction attribute and
a custom name because `system.network.io` describes a running interface
counter. Sum these gauge values over time for traffic totals.

The first poll requests up to 30 days of history by default, starting at the
first whole window in that range. Set `collectors.app_network.backfill_start`
to a UTC date (`YYYY-MM-DD`) to start at midnight on that date instead. The
available history depends on what Android retains. The agent resumes after
the last window it handled on later polls and restarts. A window that is larger
than `buffer.max_bytes` is dropped and counted in `device.agent.queue.dropped`. The default poll interval
is 3600 seconds. A receiver must accept samples as old as the backfill.

Data cost: one point per app, network, metered state and direction in each
window with traffic, plus one status point per poll. On an emulator a
simulated day gave 62 usage points and 24 status points. A device with more
active apps sends more.

For example, in VictoriaMetrics, sum the received and transmitted bytes for
each app over the previous 24 hours on metered networks:

```promql
sum by (app\.package) (
  sum_over_time({__name__="device.app.network.io", network\.metered="true"}[1d])
)
```

For completed UTC calendar days, evaluate at 23:59:59 UTC for each day, after
the last window has reached the receiver.

## Collector `device`

Default: on. RAM and the space on `/data`.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `system.memory.limit` | gauge | `By` | none | `ActivityManager.MemoryInfo.totalMem` | | Total RAM |
| `system.memory.usage` | gauge | `By` | `system.memory.state`: `free`, `used` | `free`: `ActivityManager.MemoryInfo.availMem`. `used`: `totalMem` minus `availMem` | | RAM. `free` is the memory available to apps |
| `device.memory.low` | gauge | `1` | none | `ActivityManager.MemoryInfo.lowMemory` | | 1 when the system is low on memory |
| `system.filesystem.limit` | gauge | `By` | `system.filesystem.mountpoint`: `/data` | `StatFs(/data).totalBytes` (the path is `Environment.getDataDirectory()`) | | Size of `/data` |
| `system.filesystem.usage` | gauge | `By` | `system.filesystem.mountpoint`: `/data`; `system.filesystem.state`: `free`, `used` | `free`: `StatFs(/data).availableBytes`. `used`: `totalBytes` minus `availableBytes` | | Space on `/data` |

## Collector `thermal`

Default: on. Reads `PowerManager`.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.thermal.status` | gauge | `1` | none | `PowerManager.getCurrentThermalStatus()` | 10 (API 29) | 0 none, 1 light, 2 moderate, 3 severe, 4 critical, 5 emergency, 6 shutdown |
| `device.thermal.headroom` | gauge | `1` | none | `PowerManager.getThermalHeadroom(0)`. Left out when the phone gives no value (NaN) | 11 (API 30) | Thermal headroom; 1.0 is where severe throttling starts |

## Collector `location`

Default: off. Reads `LocationManager.getLastKnownLocation()` of all providers and sends the newest
position. With `mode` `active` it also asks for one, see
[Location](https://github.com/code6x/android-otel-device-agent#location-optional). It needs the location
permission "Allow all the time". All values of one reading belong to the same position. The point has the time
of the reading, so look at `device.location.time` to see how old the position is.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.location.latitude` | gauge | `deg` | none | `Location.getLatitude()` | | Degrees north, WGS 84 |
| `device.location.longitude` | gauge | `deg` | none | `Location.getLongitude()` | | Degrees east, WGS 84 |
| `device.location.time` | gauge | `s` | none | `Location.getElapsedRealtimeNanos()` and the clock of the phone; `Location.getTime()` when the first one is not possible | | When the position was measured, Unix seconds |
| `device.location.accuracy` | gauge | `m` | none | `Location.getAccuracy()` | | The phone is within this distance with a probability of 68 % |
| `device.location.altitude` | gauge | `m` | none | `Location.getAltitude()` | | Above the WGS 84 ellipsoid, not above sea level: the difference can be tens of metres |
| `device.location.speed` | gauge | `m/s` | none | `Location.getSpeed()` | | |
| `device.location.bearing` | gauge | `deg` | none | `Location.getBearing()` | | Direction of the movement, 0 to 360, 0 is north |

With `precision` `approximate`, latitude and longitude are rounded to 0.01 degrees, the accuracy is at
least 1000 m, and there is no altitude, speed and bearing. With `precise`, the last four are there when the
position has them: most often, only the GPS gives altitude, speed and bearing. OpenTelemetry has the attributes `geo.location.lat` and `geo.location.lon` and no
metric for a position. They are values here, not attributes, because each new place would else make a
new time series.

With `min_distance`, a new position near the last one is sent with the latitude, longitude and altitude of the last one.
Time, accuracy, speed and bearing are those of the new one. So `device.location.time` says when the phone was last
seen near this place, and the phone can be up to `min_distance` farther away than the accuracy says. A much more accurate position replaces the place.

On Android 12+, while the phone sleeps and does not move, Android can give the last position again
with a new time.

## Collector `environment`

Default: off. Reads the sensors of the phone with `SensorManager`. It needs no permission. Each sensor is on only until
its first value, for one second at most, and off again until the next reading. For this time the app keeps the CPU awake.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.environment.illuminance` | gauge | `lx` | none | `Sensor.TYPE_LIGHT` | | Light on the front of the phone: under 10 is a dark room, 100 to 500 a lit one, over 10000 is daylight outside |
| `device.environment.pressure` | gauge | `hPa` | none | `Sensor.TYPE_PRESSURE` | | Air pressure at the place of the phone, not calculated for sea level |
| `device.environment.temperature` | gauge | `Cel` | none | `Sensor.TYPE_AMBIENT_TEMPERATURE` | | Temperature of the air. Few phones have this sensor. For the battery see `device.battery.temperature` |
| `device.environment.humidity` | gauge | `1` | none | `Sensor.TYPE_RELATIVE_HUMIDITY` | | Relative humidity, 0 to 1. Few phones have this sensor |

A sensor that the phone does not have, or that gives no value in this second, has no point. When there is none
at all, the app screen says so. A sensor without a value in three readings in a row is asked again only an hour
later, or after a change of the config.

The pressure is in `hPa`, as in weather reports, and not in `Pa`. OpenTelemetry has `hw.host.ambient_temperature`: it is
for the air around a server, so the name here is another one.

## Collector `motion`

Default: off. Uses Android's sensor for significant motion (`Sensor.TYPE_SIGNIFICANT_MOTION`): the phone reports when
it is carried or driven away. It needs little power and no permission. Many phones have it, not all: without it the
app screen says so.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.motion.count` | counter | `{move}` | none | `SensorManager.requestTriggerSensor()` | | How often the phone was moved, since the service started |

A move is read and sent at once, also when the phone sleeps and with any `wake_policy`. After a move the sensor rests for
`collectors.motion.interval`, and for a minute at least. So on a long way the counter goes up once in this time at most. While the
phone sleeps, Android can make the rest up to three quarters longer, and much longer when the battery optimisation for
the app is on. In battery save mode the rest is longer, like the interval.

A short shake or picking the phone up for a moment is mostly not a move: the maker of the phone decides how much it needs.

## Shell collectors

These eleven collectors run shell commands, through Shizuku or as root
(`shell.access`). `storage_health`, `thermal_zones` and `charger` work only as
root. They are all **off by default**. Setup: see
[Shell collectors](../README.md#shell-collectors-optional).
If Shizuku or root is not ready, the collector sends nothing.

### Collector `apps`

Needs `collectors.apps.packages`. One point for each package in the list.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.app.running` | gauge | `1` | `app.package`: the package name from the config | Shell command `ps -A -o NAME` | | 1 when the package has a running process (its main process, or a `package:name` one) |

### Collector `boot_reason`

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.boot.reason` | gauge | `1` | `device.boot.reason`: text of `sys.boot.reason`; `device.shutdown.reason`: text of `sys.boot.reason.last` | System properties `sys.boot.reason` and `sys.boot.reason.last`, read with `getprop` | | Always 1. The attributes hold the reason of this boot and of the last shutdown. The values are free text from the phone |

It also sends one log record per boot (see [Log records](#log-records)).

### Collector `thermal_sensors`

One point for each sensor.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.thermal.temperature` | gauge | `Cel` | `device.thermal.sensor`: sensor name (`mName`); `device.thermal.type`: `cpu`, `gpu`, `battery`, `skin`, `usb_port`, `power_amplifier`, `npu`, `tpu`, `display`, `modem`, `soc`, `wifi`, `camera`, `flashlight`, `speaker`, `ambient`, `pogo`, or the type number if it is not known | Shell command `dumpsys thermalservice`, block "Current temperatures from HAL" (`mValue`, `mType`, `mName`) | | Temperature of each sensor. The types 6, 7 and 8 in that block are left out: they are battery voltage, current and level, not a temperature |

### Collector `app_exits`

Needs `collectors.app_exits.packages` and Android 11+. It tells which app
crashes, hangs or is stopped by the phone.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.app.exits` | counter | `{exit}` | `app.package`: the package name from the config; `device.app.exit.reason`: the same names as `device.agent.exit.reason` in [Log records](#log-records) | Shell command `dumpsys activity exit-info` | 11 (API 30) | How often a process of the app ended, by reason, since the first reading with this package. The reasons `crash`, `crash_native`, `anr` (not responding) and `low_memory` are always sent, also as 0; the others from their first end on |

- A process counts for the package in its name (`package` or `package:name`).
  Some apps have a process with another name: put that name in the list too.
  Android runs a part of a web view in a process of the web view's own package.
- Android can note one crash twice: when it shows "App keeps stopping", and when
  that dialog closes. The app counts it once. On Android 11 to 15 the second note
  can have another reason, for example `excessive_resource_usage`. Without a
  reading before it, the end counts under that reason.
- Android keeps the last 16 ends of an app. When more happen between two
  readings, the older ones are not counted.
- An end while Shizuku or root is not ready, or while this app does not run, is
  counted at the next reading.
- Not each end is a problem: Android stops apps that nobody uses, and
  `package_updated` is an update.

It also sends one log record for each end (see [Log records](#log-records)).

### Collector `app_usage`

Needs `collectors.app_usage.packages`. It tells which app uses the processor
all the time, or needs more and more memory.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.app.cpu.time` | counter | `s` | `app.package`: the package name from the config | Shell command `ps -A -o PID,TIME+,RSS,NAME`, column `TIME+` | | CPU time of all processes of the app. Its rate is the number of CPU cores in use: 0.1 is 10 % of one core |
| `device.app.memory.usage` | gauge | `By` | `app.package` | The same command, column `RSS` | | RAM of all processes of the app. Not sent when the app does not run |

- A process counts for the package in its name (`package` or `package:name`), as
  for `app_exits`.
- The CPU counter starts at 0 with the first reading, and again when this app
  starts again. The start time in the points says since when it counts.
- The CPU time of a process between the last reading and its end is not counted.
  So an app with many very short processes shows too little.
- Memory: a part of the RAM is shared between apps, and it counts for each
  process that uses it. So use this number to see if an app grows, not to add
  apps together. Memory that Android moved out of the RAM (swap) is not in it.
  On a phone with memory pages of 16 KB, `ps` shows only a quarter of the real
  value (most phones have 4 KB).

### Collector `app_battery`

Needs `collectors.app_battery.packages`. It tells which app drains the battery.
Default interval: 900 seconds, because the value changes slowly and the command
asks for the use of all apps.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.app.battery.usage` | gauge | `A.h` | `app.package`: the package name from the config | Shell command `dumpsys -t 25 batterystats -c android`, lines `pwi,uid` (mAh, divided by 1,000) and `i,uid` | | Battery charge that the app used since Android last reset its statistics, most of the time when the phone left the charger almost full. An estimate of Android from a power model of the phone |

- Older Android versions count only while the phone is on battery: on a phone
  that is always on a charger the value stays almost 0. Android 16, and newer
  builds of Android 15, count on the charger too.
- The value can be a little old: Android decides when it calculates it again.
- From Android 13 on, the use of the screen counts for the app in front. Before,
  it is not in the value. So do not compare phones with an older and a newer
  Android.
- It is a gauge: at a reset it falls to 0, and because Android divides the use
  of the radio and the screen between the apps, it can also go down.
- Not sent when the app is not in the statistics, for example when it did not run
  or is not installed.
- Some system packages share one id, and Android knows only the use of the id. So
  each of them shows the use of all.
- The same app in a second user or a work profile counts too.

### Collector `battery_capacity`

It shows a worn battery: the level says 100 %, but the battery is empty much
sooner than when it was new. Default interval: 3,600 seconds.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.battery.capacity` | gauge | `A.h` | `device.battery.capacity.learned`: `min`, `max` | Shell command `dumpsys -t 25 batterystats -c android`, line `bt` (µAh, divided by 1,000,000) | | Charge that the battery can hold when it is full, as the battery hardware of the phone reports it to Android: the lowest and the highest value since Android last reset its battery statistics, most of the time when the phone left the charger almost full |

- Compare it with the size of a new battery in the data sheet of the phone. For
  example 2.0 of 5.0 A·h: the battery holds 40 % of what a new one holds.
- Not sent when the phone does not report it. How good the number is depends on
  the phone. Some phones may always report the size of a new battery.
- `min` and `max` are most of the time almost the same. On a phone that is always
  on a charger, Android 13 and older may not reset the statistics for months. Then
  `min` shows the wear, and `max` is still the old value. Android 14 and newer
  also reset them after 2 to 3 days on the charger.
- Android 8 and 9: `min` is the first value since the reset, not the lowest (a bug
  of Android).
- `device.battery.charge_counter` divided by `hw.battery.charge` can be wrong: on
  some phones the charge counter is only the level times the size of a new
  battery.

### Collector `storage_health`

Only with root. Default interval: 3600 seconds, because the values change in months.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.storage.life_used` | gauge | `1` | `device.storage.life_estimate`: `a`, `b` | UFS: `life_time_estimation_a` and `life_time_estimation_b` in the folder `health_descriptor` of the chip. eMMC: `/sys/block/mmcblk0/device/life_time` | | Used part of the expected life time, as the chip estimates it, in steps of 0.1: 0.1 is up to 10 % used, 1.0 is 90 to 100 %, 1.1 is more than expected. The chip has two estimates, for two kinds of memory in it; the maker decides which is which |
| `device.storage.reserve` | gauge | `1` | `device.storage.reserve.state`: `normal`, `warning`, `urgent` | UFS: `eol_info` in the same folder. eMMC: `/sys/block/mmcblk0/device/pre_eol_info` | | 1 for the current state of the reserved blocks, which replace worn blocks, 0 for the others. `warning`: 80 % of them are used. `urgent`: the storage is near its end |

- A value that the chip does not give (`0x00`) is not sent.
- eMMC: the phone reads the values only when it starts, so they do not change
  before the next restart.
- A phone without these files sends nothing. This is not an error.

### Collector `thermal_zones`

Only with root. One point for each thermal zone of the kernel.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.thermal.zone.temperature` | gauge | `Cel` | `device.thermal.sensor`: name of the zone (`type`); `device.thermal.zone`: its number | `/sys/class/thermal/thermal_zone*/type` and `temp` (thousandths of °C, divided by 1,000) | | Temperature of each zone |

- A phone can have 30 to 100 zones, so this makes many series. The collector
  `thermal_sensors` has only the sensors that Android shows, and needs no root.
- The names are from the maker of the phone. Two zones can have the same name.
  The numbers can change after an update of the phone.
- Values below -100 °C and above 200 °C are not sent: drivers use them for a
  sensor that is off or missing.
- Some older phones have tenths of °C in some zones, for example the Pixel 2
  for its CPU: then the values are 100 times too small.
- On some phones a few zones are not a temperature, but for example the battery
  level or a voltage. Their name tells it.

### Collector `charger`

Only with root. One point for each power source that is connected (it has a file
`online` that is not 0). The battery itself is left out: see the collector
`battery`.

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.charger.voltage` | gauge | `V` | `device.charger.name`: name of the power source in the kernel; `device.charger.type`: the USB type in use as the driver names it, for example `SDP` or `USB` (computer), `DCP` or `USB_DCP` (charger), `PD` or `USB_PD`, or if it is not known the type of the source: `USB`, `Mains`, `Wireless`, `Unknown` | `/sys/class/power_supply/*/voltage_now` (µV, divided by 1,000,000; a value below 100,000 is mV, divided by 1,000); `online`; `usb_type`, else `real_type`, else `type` | | Voltage of the power source |
| `device.charger.current` | gauge | `A` | the same | `/sys/class/power_supply/*/current_now`, else `input_current_now` (µA, divided by 1,000,000) | | Current of the power source |

- Which files there are depends on the driver. One that is missing is not sent.
- Some drivers give the current in mA, not in µA: then it is 1,000 times too small.
- A chip inside the phone can be there as a source too, for example the one that
  charges the battery. Its voltage can be that of the battery.

### Collector `batterystats`

Sends no metric, only a log record (see [Log records](#log-records)). It reads
`dumpsys -t 25 batterystats --history`.

## Collector-independent metrics (agent)

Not a collector. These are sent with every reading (every time at least one
collector is due).

| Name | Type | Unit | Attributes | Source | Min Android | What |
|---|---|---|---|---|---|---|
| `device.agent.shizuku` | gauge | `1` | `shizuku.state`: `ready`, `not_running`, `no_permission`, `too_old` | Shizuku API (`Shizuku.pingBinder()`, `Shizuku.isPreV11()`, Shizuku permission check). Sent only when a shell collector is on and uses Shizuku | | 1 for the current Shizuku state, 0 for the others |
| `device.agent.shell` | gauge | `1` | `shell.state`: `shizuku`, `root`, `root_asking`, `root_refused`, `root_missing`, `root_no_answer`, `root_stopped` | `shell.access` from the config, and the answer of `su`. Sent only when a shell collector is on and `shell.access` is `root` or `auto` | | 1 for what is true now, 0 for the others. `shizuku`: the commands run through Shizuku (`device.agent.shizuku` has its state). `root`: they run as root. The others say why there is no root shell: `su` was started and did not answer yet; it gave no root (the app is not allowed in the root manager, or the root manager is not ready yet); there is no `su` for this app; no answer in 90 seconds; the shell ended and is opened again in some minutes. With `shell.access` `auto`, `shizuku` and one of these can both be 1 |
| `device.agent.start_time` | gauge | `s` | none | Start time of the app process (the app's own clock) | | Start time of the app process, Unix seconds. A new value means a new process |
| `device.agent.queue.size` | gauge | `By` | none | Size of the disk queue for metrics (the app's own queue) | | Bytes waiting in the metrics queue (log records are not counted) |
| `device.agent.queue.dropped` | gauge | `{file}` | none | Counter of the app's two disk queues (metrics and logs) | | Queue files dropped since the service started, both queues together: by the size cap, by max age, or because the receiver refused them (HTTP 400, 413 or 422) |
| `device.agent.collector.failures` | counter | `{failure}` | `device.agent.collector`: name of the collector, for each one that is on | The app's own counter, since the start of the app process | | Readings that failed. "Not available", for example because Shizuku is not running, is not a failure |
| `device.agent.send.failures` | counter | `{failure}` | `device.agent.signal`: `metrics`, or `logs` when `exporter.logs_endpoint` is set; `error.type`: `no_connection` (no network, name not found, refused, connection lost), `timeout`, `tls` (for example a bad certificate), `http_3xx`, `http_4xx`, `http_5xx`, `other` | The app's own counter, since the start of the app process | | Sends that failed, by kind. Each try counts, and the app tries again and again, so one long problem gives many failures. A request with several readings that is refused counts too, also when they go out again in smaller requests. They arrive with the next good send |
| `device.agent.send.last_success` | gauge | `s` | none | The app's own clock | | Time of the last send of metrics that the receiver took, Unix seconds. Not sent before the first one of the app process. The readings of a time without a receiver arrive later and still have the time before it, so they show how long it was |
| `device.agent.wake` | gauge | `1` | none | `wake_policy` from the config (in battery save mode `battery_save.wake_policy`), and `BatteryManager.EXTRA_PLUGGED` for `when_charging` (a device without a battery counts as charging) | | 1 when the timer wakes the CPU for readings |
| `device.agent.battery_save` | gauge | `1` | none | `battery_save` from the config, `PowerManager.isPowerSaveMode`, and the `Intent.ACTION_BATTERY_CHANGED` extras `EXTRA_LEVEL`, `EXTRA_SCALE`, `EXTRA_PRESENT` and `EXTRA_PLUGGED` | | 1 when the [battery save mode](../README.md#battery-save-mode) of the app is on, so the readings come less often. The first reading after a change has the new value already. `device.power.save_mode` is something else: Android's own Battery Saver |
| `device.agent.battery_save.reason` | gauge | `1` | `device.agent.battery_save.reason`: `battery_saver`, `level`, `config` | Same as `device.agent.battery_save` | | Why the battery save mode is on: 1 for the reason that is true now, 0 for the others. All are 0 while the mode is off. `battery_saver`: Android's Battery Saver is on. `level`: the battery is low. `config`: `battery_save.policy` is `always` |

### Queries in battery save mode

While `device.agent.battery_save` is 1, the readings come every 15 minutes
(`battery_save.interval`), and with `battery_save.wake_policy` `never` much later when
the phone sleeps. Prometheus looks back only 5 minutes by default, so a plain query
finds nothing between two readings, and an alert on it goes away. Look back over
the longer gap (the names are as the app sends them; Prometheus by default changes the
dots to underscores and adds the unit):

```promql
last_over_time({__name__="hw.battery.charge"}[30m])
```

Use a window longer than the interval you set, and with `never` one of some hours: a
phone that sleeps can be silent for that long. For a low battery, alert on the
reading at the start of the mode (`0.2` is `battery_save.level`, here 20 %):

```promql
last_over_time({__name__="hw.battery.charge"}[12h]) <= 0.2
```

Battery Saver can start the mode at a higher level, and then there is no extra reading
at `battery_save.level`. So if Battery Saver is used, alert on this too. It finds each
phone that was in the mode when it sent its last reading, also when it is silent now:

```promql
last_over_time({__name__="device.agent.battery_save"}[12h]) == 1
```

Ready alert rules that look back like this: [grafana.md](grafana.md#use-the-alert-rules).

## Log records

Sent to `exporter.logs_endpoint`. Without it, no log record is sent. All have
severity `INFO`.

| Name | Collector | Attributes | Body | Source | When |
|---|---|---|---|---|---|
| `device.boot` | `boot` | `device.boot.time`: Unix seconds of the boot (as text); `device.boot.count`: boot count (as text; left out when the phone has none) | `device boot` | Same as the `boot` metrics: `Settings.Global.BOOT_COUNT`, clocks | Once per boot, when the app first sees a new boot. Time of the record: the boot time |
| `device.boot.reason` | `boot_reason` | `device.boot.reason`: reason of this boot; `device.shutdown.reason`: reason of the last shutdown | `boot reason: <reason>; last shutdown reason: <reason>` | `getprop sys.boot.reason`, `getprop sys.boot.reason.last` | Once per boot. Time of the record: the boot time |
| `device.agent.exit` | none (always on) | `device.agent.exit.reason`: `exit_self`, `signaled`, `low_memory`, `crash`, `crash_native`, `anr`, `initialization_failure`, `permission_change`, `excessive_resource_usage`, `user_requested`, `user_stopped`, `dependency_died`, `freezer`, `package_state_change`, `package_updated`, `other`, `unknown` (also a reason this version does not know); `device.agent.exit.importance` (of the process when it ended): `foreground`, `foreground_service`, `visible`, `perceptible`, `service`, `top_sleeping`, `cant_save_state`, `cached`, `empty`, `gone`, `unknown`; `device.agent.exit.status`: exit code or signal number (as text) | `app stopped: <reason>` | `ActivityManager.getHistoricalProcessExitReasons()`, Android 11+ (API 30). Its free-text description and traces are not read | At the service start, one for each end of an app process since the last one sent; the first time, all that Android still has (it keeps the last 16 or so). Without `exporter.logs_endpoint` they are skipped, not kept for later. Time of the record: the time of the exit. The resource attributes are those of the app that sends it, not of the one that stopped |
| `device.agent.battery_save` | none (always on) | `device.agent.battery_save.state`: `on`, `off`; `device.agent.battery_save.reason`: `battery_saver`, `level`, `charger`, `config`; `device.battery.level`: percent (as text; left out when not known) | `battery save mode <on or off>: <reason> (battery <level>%)`, or `(battery level not known)` | Same as the metric `device.agent.battery_save` | At each start and end of battery save mode. At a start the reason says why it is on: `battery_saver`, `level`, or `config` (`battery_save.policy` is `always`). At an end it says what ended it: `charger`, `config` (a change of the config), `battery_saver` (Battery Saver went off) or `level` (the battery is 5 points above the level). When it started or ended while the app did not run, the record comes at the next start of the service. Time of the record: when the mode changed, the time of the reading that comes with it |
| `device.battery.history` | `batterystats` | `device.agent.gap.start`, `device.agent.gap.end`: UTC time as `yyyy-MM-ddTHH:mm:ssZ`. When there is a history, also: `device.battery.level.start`, `device.battery.level.end`, `device.battery.level.min`, `device.battery.level.max` (percent, as text); `device.battery.plug.changes`: each power source change with its time (empty when none) | With history: `battery from <start> to <end>: level <a>% to <b>% (min <c>%, max <d>%); power source changes: <list or none>`. Without: `no battery history for <start> to <end> (the history was reset or is empty)` | Shell command `dumpsys -t 25 batterystats --history` | After a boot, or after a gap with no reading (more than 3 of the intervals in use, also those of battery save mode, and at least 5 min). A gap seen while Shizuku or root is not ready is kept and sent later. If the dump fails 3 times, the gap is dropped. Time of the record: the time of the reading |
| `device.app.exit` | `app_exits` | `app.package`; `device.app.exit.process`: name of the process; `device.app.exit.reason`, `device.app.exit.importance`, `device.app.exit.status`: as for `device.agent.exit`; `device.app.exit.subreason`: Android's own name for more detail, for example `force_stop`, or `unknown` (always on Android 11) | `app <package> ended: <reason>` | Shell command `dumpsys activity exit-info`. Its free-text description and traces are not sent: they can name other apps | One for each end of a process of a listed package. The first reading with a package also sends the ends that Android still has (up to 16). Time of the record: the time of the end |

## Resource attributes

On every metric and every log record. Fixed ones first; the free-form ones
from `resource.attributes` in the config are added after them (so they can
replace a fixed one); `device.id` is set last.

| Name | Source |
|---|---|
| `service.name` | Fixed: `android-otel-device-agent` |
| `service.version` | The app version (`BuildConfig.VERSION_NAME`) |
| `device.id` | Config key `resource.device.id`. Left out when empty |
| `device.model.identifier` | `Build.MODEL` |
| `device.manufacturer` | `Build.MANUFACTURER` |
| `os.name` | Fixed: `Android` |
| `os.type` | Fixed: `linux` |
| `os.version` | `Build.VERSION.RELEASE` |
| `telemetry.sdk.language` | Fixed: `java` |
| `telemetry.sdk.name` | Fixed: `opentelemetry` |
| any name | Config key `resource.attributes` (text values) |

There is **no** `app.installation.id` (a random id per install: it is private,
and it makes a new series after each reinstall).

The instrumentation scope of every point and record is `dev.code6x.otelagent`,
with the app version.
