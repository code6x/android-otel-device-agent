# android-otel-device-agent

> This page describes `main`, which can have more than the newest release.
> For the app you installed, pick its version in the list of
> [releases](https://github.com/code6x/android-otel-device-agent/releases) and
> open the docs there. The newest one is in
> [this folder](https://github.com/code6x/android-otel-device-agent/tree/v0.10.1). <!-- x-release-please-version -->

An Android app that reads **device health** (battery, power, boot, network,
memory and storage, thermal) and sends it over **OTLP/HTTP** (OpenTelemetry)
to any OTLP receiver. It keeps the data on disk while the network is down,
and sends it later, in order.

Where to send, what to send and how often are settings, not code.

- One foreground service with a timer reads the collectors (default every 60 s).
- Each reading goes to a **disk queue** first (one OTLP request body per file).
  A sender posts the files in order and deletes a file only after a 2xx answer.
  Files that wait go out together, up to 128 KB in one request, and fewer when
  the network is slow.
  After a send that failed, the app waits before the next try: 30 seconds, then
  1, 2, 4 and at most 8 minutes, from the start of one try to the next (never more
  than half of `buffer.max_age`). On a phone that sleeps, the next try comes with the
  first reading after that. The wait ends when a network comes back or changes, the
  charger is connected or taken off, battery save mode starts or ends, or the config changes.
  The queue lives through network cuts and app restarts.
- Settings come from built-in defaults and a **local config file** (JSON).
  Managed configurations and OpAMP use the same JSON shape
  ([Remote config](#remote-config)).

Status: early. The design came from a spike: [`docs/spike.md`](docs/spike.md).

## Install

Download the signed APK from [GitHub Releases](https://github.com/code6x/android-otel-device-agent/releases)
and install it. Android 8.0 (API 26) or newer. Then:

1. Import a config (see [Config](#config)) with at least `exporter.endpoint`.
2. Press **Start** in the app.
3. Go through the [setup checklist](#setup-checklist) on the same screen.

If it was running before, the service starts again by itself after a reboot,
after an app update and after Android stopped it: see
[What restarts the service](#what-restarts-the-service).

## Updates

By itself the app does not look for new versions. Choose one of two ways:

- [Self-update](#self-update): the app installs its new versions. Allow it once, and on
  Android 12 and newer an update needs no tap. So it fits phones that nobody touches.
- [Obtainium](#obtainium): another app does it. Only on Android 12 and 13 can it update without a tap.

### Self-update

The app can update itself from
[GitHub Releases](https://github.com/code6x/android-otel-device-agent/releases). This is
**off by default**. Turn it on in the config:

```json
{ "self_update": { "mode": "install" } }
```

| `self_update.mode` | What it does |
|---|---|
| `off` (**default**) | The app never looks for a new version by itself |
| `notify` | One notification for each new version. A tap opens its release page |
| `install` | Downloads the new version and installs it |

**With a mode other than `off`, the app talks to GitHub,** which then sees the IP address of
the phone. It sends nothing else about the phone.

- **When:** from **Start** until **Stop**, once in `self_update.interval` (a day), when the battery (if there
  is one) and the free storage are not low. A metered network, for example mobile data, is used only with `self_update.metered`.
- **What:** the newest release that is not a pre-release. The address is fixed in the app. Before
  the install the app compares the size and the sha256 with those from GitHub, and checks that it is the
  same app in a higher version. Android itself refuses an APK with another signing key.
- **How:** allow **Install unknown apps** for this app ([setup checklist](#setup-checklist)). On Android 12
  and newer the update then needs no tap. On Android 8 to 11, or without this setting, a notification
  opens Android's own question. Only Android decides this, so it can ask in other cases too. When you
  remove the notification, the next check shows it again. After a restart of the phone or of the app this
  needs a new download.
- **Xiaomi phones:** on HyperOS 3 the phone refused an update without a tap. Then the app asks you with the
  same notification, and when the phone refuses that too, a notification opens the release page. When the
  question fails for another reason, the app waits a week before it asks again.
- **After it** the service starts again by itself, with the same config and the data that waits.
- **When it does not work,** the old version goes on, and the app screen says why. After three downloads
  of one version that did not lead to an update, the app waits a week before each new try. A download
  that the network broke, or for which Android asked you, does not count. After you said no, only the
  button tries this version again.

The app has the Android permissions for this in every mode, but Android installs nothing from it until you
allow **Install unknown apps**: without it, Android's question first leads you to this setting.

The button **Check for update** on the app screen works in every mode, also `off`, and on every network.
It asks GitHub once, and offers to install a newer version or to open its release page.

Managed configurations (`config_json`) and OpAMP can also set `self_update`. They cannot change where the
update comes from. Leave it `off` when another app or a device admin updates this app.

### Obtainium

[Obtainium](https://github.com/ImranR98/Obtainium) is another app that updates this one. On a phone that has it, open
**[Add this app to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/code6x/android-otel-device-agent)**,
or tap **Add** in Obtainium and paste `https://github.com/code6x/android-otel-device-agent`.
Keep **Include prereleases** off and tap **Add**. Tap **Update** to install a new version: the
config stays and a running service starts again. The first time, Android asks
you to allow installs from Obtainium, and may ask you to confirm.
With Obtainium's default installation method:

- Android 8 to 11: [each update needs a confirmation](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int)).
- Android 12 and 13: an app that Obtainium installed can update in the
  background with no tap (tested on Android 12).
- Android 14 and newer: do not count on background updates. Android holds them
  back while the app uses the network, and our app keeps sending data (tested
  on Android 15). Tap **Update** instead.

## Quick start

The app sends OTLP/HTTP protobuf, so any OTLP receiver works. Three examples
follow. In every example:

- Replace `HOST` with the address of your receiver. **The phone must be able
  to reach it.** Plain `http://` has no encryption: use it only on a local
  network you trust. For anything else use `https://`.
- Import the app config as described in [Import the config](#import-the-config).
- Use a short `interval` (for example `15`) while you test, then use a
  longer one.

### OpenTelemetry Collector

Tested with `otel/opentelemetry-collector-contrib:0.165.0`.

`otelcol.yaml`:

```yaml
receivers:
  otlp:
    protocols:
      http:
        endpoint: 0.0.0.0:4318

exporters:
  debug:
    verbosity: detailed
  # Put your real exporter here (for example otlphttp or
  # prometheusremotewrite), and add it to the two lists below.

service:
  pipelines:
    metrics:
      receivers: [otlp]
      exporters: [debug]
    logs:
      receivers: [otlp]
      exporters: [debug]
```

```bash
docker run -d -p 4318:4318 \
  -v "$PWD/otelcol.yaml:/etc/otelcol-contrib/config.yaml:ro" \
  otel/opentelemetry-collector-contrib:0.165.0
```

App config:

```json
{
  "exporter": {
    "endpoint": "http://HOST:4318/v1/metrics",
    "logs_endpoint": "http://HOST:4318/v1/logs"
  }
}
```

Look in `docker logs`: you see the metric `hw.battery.charge` and, once per
phone boot (the first time the app runs after a boot), a log record `device.boot`.

### VictoriaMetrics

Tested with `victoriametrics/victoria-metrics:v1.156.0` (single node).

```bash
docker run -d -p 8428:8428 victoriametrics/victoria-metrics:v1.156.0
```

App config:

```json
{
  "exporter": { "endpoint": "http://HOST:8428/opentelemetry/v1/metrics" }
}
```

VictoriaMetrics does not take OTLP logs, so there is no `logs_endpoint`.
The boot log record is not sent.

Metric names have dots, so put the name in a label match:

```bash
curl -G 'http://HOST:8428/api/v1/query' \
  --data-urlencode 'query={__name__="hw.battery.charge"}'
```

You can also open `http://HOST:8428/vmui` in a browser and type the same query.

### Grafana

A ready dashboard and alert rules, for Prometheus and VictoriaMetrics:
**[docs/grafana.md](docs/grafana.md)**.

**With Grafana Alloy.** Tested with `grafana/alloy:v1.22.0`. This is a
real-use config: Alloy gets the data from the phone and sends it on to
Grafana Cloud. Set `OTLP_USERNAME` (your Grafana Cloud instance ID) and
`OTLP_API_KEY` (an access policy token with the `metrics:write` and
`logs:write` scopes) in Alloy's environment.

```alloy
otelcol.receiver.otlp "default" {
  http {
    endpoint = "0.0.0.0:4318"
  }
  output {
    metrics = [otelcol.exporter.otlphttp.cloud.input]
    logs    = [otelcol.exporter.otlphttp.cloud.input]
  }
}

otelcol.exporter.otlphttp "cloud" {
  client {
    endpoint = "https://otlp-gateway-prod-REGION.grafana.net/otlp"
    auth     = otelcol.auth.basic.cloud.handler
  }
}

otelcol.auth.basic "cloud" {
  client_auth {
    username = sys.env("OTLP_USERNAME")
    password = sys.env("OTLP_API_KEY")
  }
}
```

For your own Prometheus, replace the exporter with
`otelcol.exporter.prometheus` and `prometheus.remote_write`
([Alloy docs](https://grafana.com/docs/alloy/latest/)). Prometheus takes no
logs: remove the `logs` line, or send logs to a Loki exporter. The app config is
the same as for the Collector (`http://HOST:4318/v1/metrics` and
`/v1/logs`).

Only the receiver part was tested: with `otelcol.exporter.debug` in place of
the cloud exporter, Alloy logged the metrics from the app (see
[docs/receiver-tests.md](docs/receiver-tests.md)). The Grafana Cloud part
follows the Grafana docs and was not run.

**Grafana Cloud direct** (no Alloy). The app can send straight to the
Grafana Cloud OTLP gateway. In the Grafana Cloud portal, open your stack and
**Configure** on the **OpenTelemetry** tile: it shows the OTLP endpoint URL (use it in place of the URLs below), the
instance ID, and it makes a token. The header value is `Basic ` and then
the base64 of `instanceID:token` (`echo -n 'ID:TOKEN' | base64 -w0`). This
is not tested.

```json
{
  "exporter": {
    "endpoint": "https://otlp-gateway-prod-REGION.grafana.net/otlp/v1/metrics",
    "logs_endpoint": "https://otlp-gateway-prod-REGION.grafana.net/otlp/v1/logs",
    "headers": { "Authorization": "Basic REPLACE_ME" }
  }
}
```

## What it collects

Each collector can be turned on or off, and has its own interval (usually 60 s).
All metrics are **gauges**, but `system.network.io` is a counter since the boot.
Live readings use the wall-clock time of the reading. App network usage uses the
start of each completed window.

Names follow the OpenTelemetry semantic conventions where they exist
(`hw.battery.*`, `system.memory.*`, `system.filesystem.*`, `system.network.io`, `system.uptime`),
else `device.*`.

The full list of every metric and log record (name, unit, attributes, the
Android API it is read from, minimum Android version) is in the
**[metrics reference](docs/metrics.md)**. The collectors:

- `battery` (on): level, voltage, temperature, current, charge counter, cycle count, charge time left, status, power source, health
- `power` (on): screen on, battery saver, idle (Doze) mode
- `boot` (on): uptime, boot count, boot time; one log record per boot (needs `exporter.logs_endpoint`)
- `network` (on): active network and its transports, Wi-Fi connected, signal strength, link speed, mobile signal strength, bytes by network interface
- `app_network` (off): bytes per app on cellular and Wi-Fi, split by metered status.
  Needs [Usage access](docs/metrics.md#collector-app_network).
- `device` (on): RAM and the space on `/data`
- `thermal` (on): thermal status and headroom
- `location` (off): where the phone is, see [Location](#location-optional)
- `environment` (off): light, air pressure, temperature and humidity around the phone, from the sensors that it has. Needs no permission
- `motion` (off): how often the phone was moved, for example for a phone that should stay in its place. Needs no permission
- `apps` ¹ (off): is each configured package running
- `boot_reason` ¹ (off): boot and last shutdown reason; one log record per boot
- `batterystats` ¹ (off): no metric; one log record after a boot or a gap, with the battery history
- `thermal_sensors` ¹ (off): temperature of each sensor
- `app_exits` ¹ (off): how often and why each configured app ended (crash, not responding, low memory and more); one log record for each end
- `app_usage` ¹ (off): CPU time and memory of each configured app
- `app_battery` ¹ (off): battery charge that each configured app used
- `battery_capacity` ¹ (off): how much charge the full battery can hold, to see a worn battery
- `storage_health` ² (off): wear of the storage chip
- `thermal_zones` ² (off): temperature of every thermal zone of the kernel
- `charger` ² (off): voltage, current and type of the connected power source

The app also sends its own `device.agent.*` metrics (start time, queue size,
dropped queue files, failed readings and sends, wake, battery save mode) with every reading. When a shell collector is on, it also
sends the state of Shizuku, or of root when `shell.access` is `root` or `auto`. On Android 11+, each start of the service also sends one log record
for each time the app was stopped since the last one (`device.agent.exit`: why, needs
`exporter.logs_endpoint`). Each start and end of the
[battery save mode](#battery-save-mode) sends one too (`device.agent.battery_save`).

¹ A shell collector: off by default, see [Shell collectors](#shell-collectors-optional).
² A shell collector that needs [root](#root).

The app does **not** collect the Wi-Fi name (SSID) or BSSID, also when it has the
location permission that Android needs for them.

**Resource attributes** (on every metric and log record) include
`service.name`, `service.version`, `device.id` (from the config; left out when
empty), the device model and maker, the OS, and the free-form attributes from
`resource.attributes` in the config. The full list is in the
[metrics reference](docs/metrics.md#resource-attributes). There is **no**
`app.installation.id` (a random id per install: it is private, and it makes a
new series after each reinstall).

### Notes for VictoriaMetrics

VictoriaMetrics takes OTLP at `/opentelemetry/v1/metrics`. It keeps the names
as they are, with dots, so a query must quote them:
`{__name__="hw.battery.charge", device.id="phone-1"}`. It drops the units, so
use the [metrics reference](docs/metrics.md). Every resource attribute becomes a label.

## Config

One JSON document. Every key is optional: a key that is not set keeps its
default. Example (all keys):

```json
{
  "exporter": {
    "endpoint": "https://otlp.example.com/v1/metrics",
    "logs_endpoint": "https://otlp.example.com/v1/logs",
    "protocol": "http/protobuf",
    "headers": { "Authorization": "Bearer REPLACE_ME" },
    "timeout": 10,
    "compression": "none"
  },
  "resource": {
    "device.id": "tablet-1",
    "attributes": { "location": "lobby" }
  },
  "collectors": {
    "battery": { "enabled": true, "interval": 60, "current_unit": "auto" },
    "power":   { "enabled": true, "interval": 60 },
    "boot":    { "enabled": true, "interval": 300 },
    "network": { "enabled": true, "interval": 60 },
    "app_network": { "enabled": false, "interval": 3600, "backfill_start": "" },
    "device":  { "enabled": true, "interval": 300 },
    "thermal": { "enabled": false },
    "environment": { "enabled": false, "interval": 60 },
    "motion": { "enabled": false, "interval": 60 },
    "apps":            { "enabled": false, "interval": 60, "packages": "com.example.a, com.example.b" },
    "boot_reason":     { "enabled": false, "interval": 60 },
    "batterystats":    { "enabled": false, "interval": 60 },
    "thermal_sensors": { "enabled": false, "interval": 60 },
    "app_exits": { "enabled": false, "interval": 60, "packages": "" },
    "app_usage": { "enabled": false, "interval": 60, "packages": "" },
    "app_battery": { "enabled": false, "interval": 900, "packages": "" },
    "battery_capacity": { "enabled": false, "interval": 3600 },
    "storage_health": { "enabled": false, "interval": 3600 },
    "thermal_zones": { "enabled": false, "interval": 60 },
    "charger": { "enabled": false, "interval": 60 }
  },
  "shell": { "access": "shizuku" },
  "buffer": {
    "max_bytes": 20971520,
    "max_age": 604800
  },
  "wake_policy": "when_charging",
  "battery_save": {
    "policy": "auto",
    "level": 20,
    "interval": 900,
    "wake_policy": "never"
  },
  "opamp": {
    "enabled": true,
    "endpoint": "https://opamp.example.com/v1/opamp",
    "headers": { "Authorization": "Bearer REPLACE_ME" },
    "poll_interval": 30
  },
  "self_update": { "mode": "off", "interval": 86400, "metered": false }
}
```

| Key | Default | What |
|---|---|---|
| `exporter.endpoint` | empty | Full URL of the OTLP/HTTP **metrics** endpoint (for VictoriaMetrics: `http://HOST:8428/opentelemetry/v1/metrics`). Empty: the data stays in the queue until an endpoint is set |
| `exporter.logs_endpoint` | empty | Full URL of the OTLP/HTTP **logs** endpoint, for the log records. Empty: no log records |
| `exporter.protocol` | `http/protobuf` | The only value supported now |
| `exporter.headers` | none | HTTP headers for both endpoints, for example a token. The app does not show their values. A value must not have control characters (a tab is allowed). They belong to the server they were set for: see [Remote config](#remote-config) |
| `exporter.timeout` | `10` | Seconds, 1–300, for connecting and for waiting for the answer. A send that makes no progress for 45 seconds (or for this time, when it is longer) ends too, for example when the receiver stops reading. Better not above 60: the app keeps the CPU awake for a minute at most, so on a phone that sleeps a longer timeout can end much later, and the readings wait |
| `exporter.compression` | `none` | `none` or `gzip`, for metrics and logs. `gzip` sends less data (useful on a metered network); the receiver must accept `Content-Encoding: gzip`. Try it first: a receiver that cannot read it may answer 400, and the app then drops that data. It also holds for data that already waits in the queue |
| `resource.device.id` | empty | The `device.id` resource attribute |
| `resource.attributes` | none | More resource attributes (text values). A name is 1 to 255 printable ASCII characters |
| `collectors.NAME.enabled` | `true` | NAME is `battery`, `power`, `boot`, `network`, `device` or `thermal`. `location`, `environment` and `motion` are `false` |
| `collectors.NAME.enabled` | `false` | The [shell collectors](#shell-collectors-optional): NAME is `apps`, `boot_reason`, `batterystats`, `thermal_sensors`, `app_exits`, `app_usage`, `app_battery`, `battery_capacity`, `storage_health`, `thermal_zones` or `charger` (the last three only with root) |
| `collectors.apps.packages` | empty | Package names for the `apps` collector, with commas: `"com.example.a, com.example.b"` |
| `collectors.app_exits.packages`, `collectors.app_usage.packages`, `collectors.app_battery.packages` | empty | The same for these collectors: each has a list of its own |
| `collectors.NAME.interval` | `60` | Seconds, 10–86400. App network usage, `battery_capacity` and `storage_health` default to `3600`, `app_battery` to `900`. |
| `collectors.app_network.enabled` | `false` | Collect per-app network usage after Usage access is granted |
| `collectors.app_network.backfill_start` | empty | First collection starts 30 days back. Set a UTC date (`YYYY-MM-DD`) to start at that day's midnight |
| `collectors.battery.current_unit` | `auto` | Unit of the raw battery current: `auto`, `uA` or `mA`; see [Battery current unit](#battery-current-unit) |
| `collectors.location.mode` | `passive` | `passive` or `active`, see [Location](#location-optional) |
| `collectors.location.max_age` | `900` | Only for `active`: seconds, 10–86400. When the newest position is older, the app asks for a new one |
| `collectors.location.move_max_age` | `0` | Only for `active`: the same after the phone has moved, seconds, 60–86400. `0`: a move changes nothing |
| `collectors.location.min_distance` | `0` | Metres, 0–100000. A new position nearer than this to the last one keeps the place of the last one. `0`: off |
| `collectors.location.precision` | `approximate` | `approximate` (about a kilometre, no GPS) or `precise` (GPS too) |
| `shell.access` | `shizuku` | How the shell collectors run their commands: `shizuku`, `root` (with `su`), or `auto` (root when it is given, else Shizuku). Only the local config can set it, not managed configurations or OpAMP. See [Root](#root) |
| `buffer.max_bytes` | `20971520` (20 MiB) | Disk queue size cap. When it is full, the oldest file is dropped first. Allowed: 65536 to 1073741824 |
| `buffer.max_age` | `604800` (7 days) | Seconds. Older queue files are dropped. Allowed: 60 to 7776000 |
| `wake_policy` | `when_charging` | `never`, `when_charging` or `always`; see below |
| `battery_save.policy` | `auto` | [Battery save mode](#battery-save-mode). `auto`: on battery, when Android's Battery Saver is on or the battery is at or below `level`. `never`: off. `always`: on, also on the charger |
| `battery_save.level` | `20` | Percent, 0–99. `0`: only Battery Saver counts |
| `battery_save.interval` | `900` | Seconds, 10–86400. The shortest time between two readings of a collector in this mode. A collector with a longer interval keeps its own |
| `battery_save.wake_policy` | `never` | Used in place of `wake_policy` in this mode. `always` keeps the readings on time, and costs more |
| `opamp.enabled` | `true` | `false`: no OpAMP connection, and the stored OpAMP config is not used. See [Remote config](#remote-config) |
| `opamp.endpoint` | empty | OpAMP server: `ws://` or `wss://` (WebSocket), `http://` or `https://` (polling). Which one to use: see [OpAMP](#opamp). Empty: OpAMP is off |
| `opamp.headers` | none | HTTP headers for the connection to the OpAMP server, for example `{"Authorization": "Bearer TOKEN"}` for a login. The rules of `exporter.headers` count here too, and a value must be ASCII. The headers of the connection itself, for example `Content-Type`, `Upgrade` and `Sec-WebSocket-*`, cannot be set. With `ws://` and `http://` anybody on the way can read a login |
| `opamp.poll_interval` | `30` | Only for `http://` and `https://`: seconds, 30–86400, from the last message to the OpAMP server to the next poll. The app also sends a message after each export, so a long interval costs little. See [OpAMP](#opamp) |
| `self_update.mode` | `off` | [Self-update](#self-update) from GitHub. `off`, `notify` (a notification when there is a new version) or `install` (download and install it) |
| `self_update.interval` | `86400` | Seconds between two checks, 3600–604800. Android chooses the moment, so a check can come later |
| `self_update.metered` | `false` | `true`: also use a metered network, for example mobile data |

A wrong value (a bad type, a number out of range, an unknown `wake_policy`,
`battery_save.policy`, `compression`, `current_unit`, `shell.access` or `self_update.mode`, or an invalid `backfill_start` date)
rejects the whole import, and the config in use stays as it was. An unknown
key is ignored with a warning.

The app screen shows the config in use, each value with where it came from
(`default`, `local file`, `managed` or `OpAMP`).

### Battery current unit

Android says the raw battery current (`BATTERY_PROPERTY_CURRENT_NOW`) is in
microamperes (µA). Some phones give milliamperes (mA) instead, for example a
OnePlus Nord CE 2 Lite. Read as µA, that value is 1000 times too small.

`collectors.battery.current_unit` sets the unit:

- `uA` or `mA`: the raw value is always read in this unit.
- `auto` (default), in this order:
  1. A raw value of 50000 or more (in size) is µA, because 50000 mA (50 A)
     is not a real phone current, even with 240 W fast charging. After one such value, the app reads µA
     until it restarts.
  2. On phones made by OnePlus, OPPO or realme (`Build.MANUFACTURER`), mA.
     These makers share one battery service that gives mA. If such a phone
     gives µA, a current below 50 mA reads 1000 times too large until the
     first value of 50000 or more; set `uA` then.
  3. On all other phones, µA, as Android says.

If the value is wrong on your phone (about 1000 times too small or too
large), set `uA` or `mA`. The sign is never changed.

### Import the config

**By file.** In the app: **Import config file**, then pick the JSON file. Or
open a `.json` file from a file manager or share it to the app ("Open with" /
share sheet). The app shows the values it sets and asks before it uses them.

**By QR code.** Put the JSON text in a QR code. Scan it with any QR scanner
app, then share the text to this app. The app shows the values it sets and
asks before it uses them.

**By adb** (scripted setup). Encode the file in base64, so the shell does not
break the JSON:

```bash
adb shell am broadcast -a dev.code6x.otelagent.SET_CONFIG \
  -n dev.code6x.otelagent/.ConfigReceiver \
  --es json_b64 "$(base64 -w0 config.json)" --ez start true
```

The answer is in the `data` of the result line, for example
`Broadcast completed: result=-1, data="ok: config imported; applied"`
(`result=0` and `data="error: …"` when the config is wrong). Other extras:

- `--es json '{"wake_policy":"always"}'`: the JSON as text (mind the quotes);
- `--ez reset true`: remove the local config file and go back to the defaults;
- `--ez start true`: start the service too, if it does not run. Android lets
  a background app start a foreground service only in some cases. If the app
  is on the battery optimisation allow-list (setup checklist) it works; else
  the answer says `service NOT started`, and you press **Start** in the app.

Only the adb shell can send this broadcast: the receiver asks for the
`android.permission.DUMP` permission, which normal apps cannot get.

A new config takes effect at once: all collectors read again with the new
settings. A collector that is turned off sends nothing from then on.

## Remote config

Two standard ways change the config without touching the phone. The layers,
later wins: **defaults → local file → managed configurations → OpAMP**. Each
layer may set only some keys. A layer that is wrong is not used (the screen
shows a warning), and the layers under it stay in use.

Headers stay with their server: when a layer sets an exporter endpoint on
another server (scheme, host, port or `Host` header), the headers from the layers under it are
not used, and the screen shows a warning. Set the headers for the new server in
the same layer or a later one; headers set before any endpoint go to the first
endpoint that a later layer sets. The same is true for `opamp.endpoint` and `opamp.headers`.

### Managed configurations

A device admin (MDM / EMM, for example Android Enterprise) sets these
[managed configurations](https://developer.android.com/work/managed-configurations)
(`res/xml/app_restrictions.xml`). The app reads them at start and again when
the admin changes them (no restart).

| Key | Type | Sets |
|---|---|---|
| `config_json` | text | A whole config document, the same shape as the local file. The keys below win over it. `shell.access`, and what turns on or changes the [location](#location-optional), are not used |
| `exporter_endpoint` | text | `exporter.endpoint` |
| `interval` | number | `collectors.NAME.interval` of every collector |
| `wake_policy` | choice | `wake_policy` |
| `battery_save_policy` | choice (`auto`, `never`, `always`) | `battery_save.policy` |
| `battery_save_level` | number (1–99) | `battery_save.level`. For level 0, set it in `config_json` |
| `battery_save_interval` | number | `battery_save.interval` |
| `battery_save_wake_policy` | choice | `battery_save.wake_policy` |
| `opamp_enabled` | choice (`true`, `false`) | `opamp.enabled` |
| `opamp_endpoint` | text | `opamp.endpoint` |
| `opamp_poll_interval` | number | `opamp.poll_interval` |

Empty text, `0` and an empty choice mean "not set": some admin tools send
every key.

**Test it on an emulator** (never on a phone in use: a device owner controls
the whole phone). The repo has a small test device owner,
`tools/testowner`; [TestDPC](https://github.com/googlesamples/android-testdpc)
works too ("Managed configurations" screen). The emulator must have no
accounts.

```bash
./gradlew :app:assembleDebug :testowner:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
adb install -t tools/testowner/build/outputs/apk/debug/testowner-debug.apk
adb shell dpm set-device-owner dev.code6x.testowner/.Admin
# Start the agent (app or SET_CONFIG broadcast), then set the managed configurations:
adb shell am broadcast -a dev.code6x.testowner.SET -n dev.code6x.testowner/.SetRestrictions \
  --ei interval 30 --es wake_policy always
```

Each `SET` replaces all managed configurations; a key not given is removed.
logcat then shows `managed configurations changed` and
`config: ... wake_policy=always ...`, and the readings come every 30 s. The app
screen shows these values with `[managed]`. To remove the test owner:
`adb shell dpm remove-active-admin dev.code6x.testowner/.Admin`. Then you can
uninstall it: `adb uninstall dev.code6x.testowner`.

### OpAMP

With `opamp.endpoint` set (and `opamp.enabled` not `false`), the app connects
to an [OpAMP](https://opentelemetry.io/docs/specs/opamp/) server with the
`opentelemetry-opamp-client` of opentelemetry-java-contrib. The server sends
a config document of the same shape as the local file, as the config file
with the name `""` (or as the only file).

- **A good config** (it parses, and an exporter endpoint is set after the
  merge) is saved on the phone and used at once. The app reports
  `APPLIED` with the config hash.
- **A wrong config** is refused: the app reports `FAILED` with the reason,
  and the last good config stays.
- **After a change of the local file or the managed configurations** the app
  reports `APPLIED` with the hash of the saved OpAMP config when that config is
  in use, else no status and no hash. So the server offers a config that is not
  in use again, and the app checks it again.
- **An empty config** changes nothing. The server sends one, for example,
  when it has no config for this agent, also after a reconnect or a restart.
  The last good config stays.
- The app does not follow redirects of the OpAMP server: set the final address.
- `opamp.headers` can hold a login. The app sends them only to the server they were set for, and does not show or
  report their values.
- The OpAMP config may not change `opamp.*` keys (a server cannot cut itself
  off), not `shell.access` (only the user of the phone can give root), and nothing that turns on
  or changes the [location](#location-optional). Such
  keys are left out with a warning, and the rest of the config is used. When
  OpAMP is turned off, or `opamp.endpoint` changes, the saved OpAMP
  config is not used either.

**Which address to use:**

- **A phone on battery: `https://` with a long `opamp.poll_interval`**, for example 3600. The app sends its health
  after each export, and the answer can hold a new config. So a new config comes with the next export, and
  there are no other connections in between. In [battery save mode](#battery-save-mode) the app does not
  poll at all, only the message after an export goes out. The time of the interval stands still while the phone sleeps.
  When nothing is exported, the interval is not used as it is: with all collectors off the app polls at least every
  15 minutes, and without an exporter endpoint it sends a message every 30 seconds.
- **A device that is always on power: `wss://`.** The connection stays open, so a new config comes at once. On the
  charger the app pings the server every 20 seconds, so it finds a dead connection, for example after a
  change of the network, and opens a new one within about a minute. On battery it does not ping, and this
  can take some minutes. When the charger comes or goes, the app opens the WebSocket again.

The app also reports its effective config (header values are hidden, and so are
the user name, password and query of an endpoint URL) and its health: healthy
(the last export worked), start time, last error, and a status text with the app
version, the last export time and the queue size. The version is also the
`service.version` attribute.

**Test it with the opamp-go example server** (no TLS), on an emulator:

```bash
git clone https://github.com/open-telemetry/opamp-go.git
cd opamp-go
docker build -t opamp-example -f internal/examples/Dockerfile.server .
docker run --rm -p 127.0.0.1:4320:4320 -p 127.0.0.1:4321:4321 opamp-example -no-tls
```

1. Set `"opamp": {"endpoint": "ws://10.0.2.2:4320/v1/opamp"}` and an exporter
   endpoint in the local file (10.0.2.2 is the computer, seen from the emulator).
2. Open http://localhost:4321, open the agent (`service.name` =
   `android-otel-device-agent`), and save a config in "Additional
   Configuration", for example `{"collectors": {"battery": {"interval": 15}}}`.
3. The app applies it: logcat `OpAMP config applied, hash ...`. The server
   page shows the new "Current Effective Configuration", "Up" (healthy) and
   "Up since"; the server log shows
   `RemoteConfigStatus=APPLIED, RemoteConfigStatusHash=...`.
4. Save `{"wake_policy": "sometimes"}`: logcat `OpAMP config refused`, the
   server log `RemoteConfigStatus=FAILED`, and the last config stays.

## Shell collectors (optional)

Eleven collectors need more rights than an app has: those of the shell user (as
`adb shell`), or root. The last three in the table work only as root. They are **off by default**. The app runs their commands
through [Shizuku](#shizuku) (default) or, on a rooted phone, [as root](#root).
Without both, the other collectors work as before.

| collector | what | command |
|---|---|---|
| `apps` | is each package in `collectors.apps.packages` running | `ps -A -o NAME` |
| `boot_reason` | boot and last shutdown reason: a metric, and one log record per boot (`device.boot.reason`) | `getprop sys.boot.reason`, `getprop sys.boot.reason.last` |
| `batterystats` | after a boot, or a gap with no reading (more than 3 of the intervals in use, and at least 5 min): one log record (`device.battery.history`) with the battery level at the start and end, min and max, and each change of the power source in that time | `dumpsys -t 25 batterystats --history` |
| `thermal_sensors` | temperature of each sensor | `dumpsys thermalservice` |
| `app_exits` | for each package in `collectors.app_exits.packages`: a counter of its ends by reason, and one log record for each end (`device.app.exit`). Android 11+ | `dumpsys activity exit-info` |
| `app_usage` | for each package in `collectors.app_usage.packages`: a counter of its CPU time, and its memory | `ps -A -o PID,TIME+,RSS,NAME` |
| `app_battery` | for each package in `collectors.app_battery.packages`: the battery charge it used since Android last reset its statistics | `dumpsys -t 25 batterystats -c android` |
| `battery_capacity` | how much charge the full battery can hold, as Android learned it from the battery hardware | `dumpsys -t 25 batterystats -c android` |
| `storage_health` (root) | wear of the storage chip: used part of its life time, and the state of its reserved blocks | `grep -Hs .` on the files `eol_info`, `life_time_estimation_a` and `life_time_estimation_b` (UFS), `pre_eol_info` and `life_time` (eMMC) of the first disk |
| `thermal_zones` (root) | temperature of every thermal zone of the kernel | `grep -Hs .` on `type` and `temp` in `/sys/class/thermal/thermal_zone*/` |
| `charger` (root) | voltage, current and type of each connected power source | `grep -Hs .` on `type`, `online`, `usb_type`, `real_type`, `voltage_now`, `current_now` and `input_current_now` in `/sys/class/power_supply/*/` |

Log records go to `exporter.logs_endpoint`; when it is empty, they are not sent.
When the `batterystats` dump fails 3 times for one gap (time-out or error), that gap is dropped.
The `batterystats` history is limited: the phone resets it, for example after a
full charge. Then the record says there is no history for that time.

These are all the commands. Their text is fixed in the app
(`collect/Shell.kt`): nothing from a config gets into a command. Also the
package names in the `packages` lists do not: the app looks for them in the
output. Some commands print something about all apps; the app sends only what
is about the packages in your lists.

### Shizuku

[Shizuku](https://github.com/RikkaApps/Shizuku) runs commands as the shell user.

1. Install Shizuku (Google Play, or the APK from its GitHub releases) and
   start it, as its app explains: with **root**, with **wireless debugging**
   (Android 11+, no computer needed), or with **adb** from a computer.
2. Turn on the collectors you want in the config, for example
   `"collectors": {"apps": {"enabled": true, "packages": "com.example.a"}, "thermal_sensors": {"enabled": true}}`.
3. Open this app. The setup list shows a **Shizuku** line; press **Ask for
   Shizuku permission** and allow it.

**After each boot**, on a phone without root, Shizuku is stopped until it is
started again (with wireless debugging or adb). Shizuku 13.6.0 and newer can
start itself at boot without root on Android 13+, when the phone is on a
trusted Wi-Fi network (a setting in the Shizuku app). With root, Shizuku can
start at boot.

Until Shizuku runs, the app keeps running: the other collectors send as
usual, the shell collectors show **not available** with the reason on the
app screen, and `device.agent.shizuku` says which state it is (`not_running`,
`no_permission`, `too_old`). A boot or gap seen meanwhile is kept, and its
`batterystats` record is sent once Shizuku runs. Shizuku sends its connection
to the app when it starts, so the app does not need a restart.

The shell user cannot read `/sys/class/power_supply` on some phones (HyperOS 2:
"Permission denied"), so the collector `charger` needs root.

### Root

On a rooted phone the app can run the same commands with `su`. Then nobody has
to start Shizuku after a boot. This is tested with Magisk on an emulator, but
**not on a real rooted phone yet**, and not with KernelSU and APatch.

1. Turn on the collectors you want, as for Shizuku.
2. Open this app. In the setup list, press **Shell access: shizuku (change)** and
   choose `root` or `auto`. Or set `"shell": {"access": "root"}` in the local
   config. Managed configurations and OpAMP cannot set it.
3. Allow this app in your root manager:
   - **Magisk 31.1 or newer, KernelSU and APatch** do not ask. Allow the app there
     (Magisk: **Superuser**, **+**), then press **Ask for root** in this app.
   - **Older Magisk** asks. It waits only some seconds: if you miss the question,
     it saves a refusal and does not ask again. Then allow the app in its
     **Superuser** list, and press **Ask for root**.

`root` uses only root. `auto` uses Shizuku until root is given, and then root.

- **What runs as root:** only the commands in the table above, and `echo` lines
  that mark the end and the exit code of each command.
- **One `su` shell** stays open, so the root manager does not show a message or
  write a log line for each reading. The app closes it when no shell collector is on, when
  `shell.access` changes, and when the service stops. If it ends, or a command
  gives no answer in time, the app opens a new one, at most once in 10 minutes.
- **No root** (refused, no `su`, or no answer in 90 seconds): the app screen shows
  the reason, and the other collectors send as usual. The app tries again after 6 hours, after
  a boot, and at once when you press **Ask for root** or change `shell.access` while the service runs. When root was
  given before, the root manager may only be late: then it first tries again
  after 1, 2, 4 and 8 minutes.
- `device.agent.shell` says which way is in use, and why root is not
  ([metrics reference](docs/metrics.md#collector-independent-metrics-agent)).

To take root back, choose `shizuku` in this app, and remove the app in the root
manager.

## Location (optional)

The collector `location` sends the newest position that Android knows, with the time
when it was measured. It is off by default. The [metrics reference](docs/metrics.md#collector-location)
has the list of values.

```json
{
  "collectors": {
    "location": {"enabled": true, "mode": "active", "max_age": 900, "precision": "precise"}
  }
}
```

**`mode`:**

| Value | What it does | Battery |
|---|---|---|
| `passive` (**default**) | Reads only what other apps or Android asked for. On a phone that nobody uses, there may be no new position for hours, or none at all | Nothing extra |
| `active` | The same, and when the newest position is older than `max_age`, the app asks for a new one. A position of another app that is new enough saves the request | Each request keeps the CPU awake until the answer, for at most 30 seconds, or 60 when it asks two sources. With `precise`, the GPS runs for this time |

- After a request that finds nothing, the next one comes after `max_age` too.
- The app looks at the age when the collector reads. So a `max_age` shorter than
  `collectors.location.interval` is the same as one of that length.
- In [battery save mode](#battery-save-mode) the app makes no requests, and reads only what is there.

**When the phone moves:** Android cannot tell the distance without a new position. But many phones have a
sensor for significant motion: it reports that the person with the phone walks or drives away, uses very little power
and needs no permission. With `move_max_age`, the app asks for a position after such a move
when the newest one is older than this time. So a phone that lies still needs few requests, and one on the way
gives a position often:

```json
"location": {"enabled": true, "mode": "active", "max_age": 14400, "move_max_age": 300, "min_distance": 50, "precision": "precise"}
```

- While the phone goes on moving, there is a request each `move_max_age` seconds, also when the phone would else sleep.
- When a request after a move finds nothing (for example indoors), the next one comes after the next move or after `max_age`.
- On a phone without this sensor only `max_age` counts. The log says so once.
- Turn off the battery optimisation for the app ([setup checklist](#setup-checklist)). Else Android can hold back the
  request after a move for hours.
- With battery optimisation on, Android 12 and 13 also need "Alarms & reminders". Else a request can come some minutes late.
- `min_distance` hides the small jumps of a phone that lies still, also with `passive`: the place stays the same, and
  time, accuracy, speed and direction are those of the new position. A much more accurate position replaces the place.

**`precision`:** `approximate` asks only the network (Wi-Fi and mobile cells), and never the GPS. It
sends the place rounded to about a kilometre, without altitude, speed and direction.
Many phones without Google services have no such source: then only `precise` finds a position.
When the app has only the approximate permission, Android gives it a new position every 10 minutes at
most. On Android 8 to 10, `approximate`
does not see the positions that the GPS found for other apps.

**Permission:** Android must allow the location "all the time", or the app gets nothing in the
background. The [setup checklist](#setup-checklist) leads there: on Android 11+ the user
first allows it while the app is used, and then on a second screen all the time. Without the permission the
collector sends nothing and the app screen says why. All other collectors go on.

**Privacy:** a position says where a person lives, works and goes. So:

- only the local config can turn the collector on, or change `mode`, `max_age`,
  `move_max_age`, `min_distance` and `precision`. Managed configurations and OpAMP can only turn it off, and set its interval. But they
  can change `exporter.endpoint`, as for all other data: then the positions go there too;
- the notification of the service says that the location is read;
- the app never writes a position to the log of the phone;
- the receiver stores each position for as long as it keeps its data. Tell the person who
  carries the phone, and use `https://` for the endpoint.

## `wake_policy`: waking the CPU

When the phone is on battery with the screen off, the CPU sleeps, and a
plain timer stops with it. In the spike, a 60 s timer then came 2–3 minutes
apart. On the charger, every reading came on time.

So `wake_policy` decides whether the timer wakes the CPU:

| Value | On the charger | On battery | Battery cost |
|---|---|---|---|
| `never` | does not wake the CPU | does not wake the CPU | None from waking. Readings may come late (minutes apart) when the screen is off |
| `when_charging` (**default**) | wakes the CPU for each reading | does not wake the CPU | None on battery (the charger pays for the wakes). On battery, readings may come late |
| `always` | wakes the CPU for each reading | wakes the CPU for each reading | The CPU wakes once per interval (60 s by default) for a short time. This keeps the readings on time, but uses more battery than the other values. A longer interval costs less. |

A device without a battery, for example a TV box, counts as on the charger.

How the app wakes the CPU: an exact alarm (`setExactAndAllowWhileIdle`) for
each reading, and a short wake lock until the reading is sent, for one minute at
most. When more readings wait in the queue, the minute starts again after each
request that took less than 10 seconds. So a receiver that answers slower than the
readings come does not keep the CPU awake all the time. While the app waits after a
failed send, the lock ends when the reading is in the queue. Without the
"Alarms & reminders" permission (Android 12+ may not grant it), it holds a
partial wake lock between readings instead. When it does not wake the CPU,
the app sets no alarm and holds no wake lock, except for the start and end of
[battery save mode](#battery-save-mode), for the [location](#location-optional) (a request, and a move with `move_max_age`), for
the second in which `environment` reads its sensors, for a move of the phone when `motion` is on, and for this:

When the charger is connected or taken off, the app reads the battery at once (when the
collector `battery` is on), and keeps the CPU awake until this is sent, for one minute at
most. So the receiver knows about it also when the phone then falls asleep. With a loose
cable, this happens about every 30 seconds at most, and one alarm (or the wake lock, without
the permission) waits for the last change. When a change also starts or ends battery save
mode, all collectors read. This has a limit of about 30 seconds of its own.

With any `wake_policy`, Android may also wake the phone for a moment about
every 15 minutes, for the check that
[restarts the service](#what-restarts-the-service).

On battery, or without a battery, Android's Doze mode allows such alarms only about once in 9
minutes, unless the app is on the battery optimisation allow-list (setup
checklist).

When the battery is low, [battery save mode](#battery-save-mode) uses its own
`battery_save.wake_policy` instead.

## Battery save mode

When the battery is low, the app reads and sends less. With the defaults this
starts on battery, when Android's Battery Saver is on or the battery is at 20 %
or less. Then:

- a collector reads at most every 15 minutes (`battery_save.interval`), all at
  the same moment, so there is one send for all of them;
- the timer does not wake the CPU (`battery_save.wake_policy`), also when
  `wake_policy` is `always`;
- the app asks for no position ([Location](#location-optional)).

It ends on the charger, or when Battery Saver is off and the battery is 5 points
above the level (25 %). The app checks the level at each reading; it sees the
charger and Battery Saver at once. After a start or an end, the next one waits until about
30 seconds are over, so a loose cable does not turn the mode on and off all the time. A
change of the config never waits.

The receiver sees each change: all collectors read once at the start and once at
the end, `device.agent.battery_save` is 1 while the mode is on, `device.agent.battery_save.reason`
says why, and a log record says
why it started or ended (needs `exporter.logs_endpoint`). For these two readings
the app keeps the CPU awake until they are sent (at most one minute, as [above](#wake_policy-waking-the-cpu)). The app
screen shows the mode too.

**What it costs you:** fewer readings when the battery is low. With
`battery_save.wake_policy` `never`, a reading that is due waits until the phone is
awake for up to a minute, so a phone that sleeps can send nothing for hours, and the
battery can run empty in that time. So an alert for a low battery needs other
[queries](docs/metrics.md#queries-in-battery-save-mode). If you need all readings
down to an empty battery, set one of these:

- `battery_save.policy` to `never`: no battery save mode;
- `battery_save.wake_policy` to `always`: a reading every 15 minutes, on time.

## Setup checklist

The app screen shows this list with the current state, and buttons that open
the Android screen for each item where one exists.

- **Notifications allowed** (Android 13+). The service shows a quiet notification.
- **Battery optimisation off** for this app. Lets it run and send in the
  background, and start again after an update or after Android stopped it.
- **Alarms & reminders** (exact alarms) allowed, when `wake_policy` or
  `battery_save.wake_policy` is not `never` (Android 12+; on Android 14+ the user
  must allow it).
- **Location allowed all the time**, when the collector [`location`](#location-optional) is on.
- **Install unknown apps** allowed for this app, when `self_update.mode` is `install`
  ([Self-update](#self-update)).
- **OnePlus / OPPO** (OxygenOS, ColorOS): App info → Battery → **Allow
  background activity**. Without it the spike's app was frozen 2 minutes after
  start, even with a foreground service; the Doze allow-list did not help.
- **Xiaomi** (HyperOS / MIUI): **Autostart** on, and battery saver **No
  restrictions** (App info → Battery saver).
- **A VPN with per-app split tunneling**: **include this app**, or the
  receiver may not be reachable. The queue keeps the data meanwhile.

## What restarts the service

After **Start**, and until you press **Stop**, the service starts again by
itself:

- **Android itself**: often a few seconds after it stopped the app, but on some
  phones after hours, or not at all.
- **A check by the app**, once in each 15 minutes: it starts the service when it
  does not run. Android chooses the moment, so this can take up to 30 minutes,
  and longer while the phone sleeps. While the service runs, the check reads and
  sends nothing.
- **A reboot** and **an app update**.

Some devices, for example Android boxes, start with an old date until they get the time from the network or
from GPS. When the date is before the last install or update of the app, the service waits with its first
reading until the clock is set, or until 10 minutes after the start of the device.

On Android 12 and newer, the check can start the service only when
**battery optimisation is off** for this app (setup checklist). Else Android
refuses the start: the app screen and logcat say so, and the app tries again
at the next check. When the battery use of the app is set to **Restricted**,
Android does not run the check at all.

These do not restart it:

- **Stop** in the app: the service stays stopped until you press **Start**.
- **Force stop** in the Android settings: Android then runs nothing of this
  app, also after a reboot, until you open it. Open the app and press **Start**.

**Stop** in Android's own list of active apps (Android 13+) does not last: the
check starts the service again. To keep it stopped, open the app and press
**Stop**. If the button says **Start**, press it first, and then **Stop**.

## Build and test

```bash
./gradlew :app:testDebugUnitTest   # unit tests
./gradlew :app:assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
```

The debug APK has another signature than the release, so Android does not
install it over the release: uninstall the release first. That also removes the
config and the data in the queue.

The `spike/` folder is the separate spike project of issue #1; it is not
part of the app build. `tools/testowner` is a test device owner for the
emulator ([Managed configurations](#managed-configurations)); it is not
released. Test records: [`docs/mvp-tests.md`](docs/mvp-tests.md),
[`docs/remote-config-tests.md`](docs/remote-config-tests.md),
[`docs/update-tests.md`](docs/update-tests.md). Releases: [`docs/release.md`](docs/release.md).

## How this project is made

AI agents write most of the code, and other agents review it. A person decides
what is built and what is released, and answers for it.
You may use AI tools for your changes too: see
[CONTRIBUTING.md](CONTRIBUTING.md#ai-tools).

## Security

To report a vulnerability in private, see [SECURITY.md](SECURITY.md).

## License

Apache-2.0, see [LICENSE](LICENSE).
