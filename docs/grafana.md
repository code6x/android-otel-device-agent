# Grafana dashboard and alerts

A dashboard and alert rules to start with, for Prometheus and for VictoriaMetrics.

![The dashboard with two devices](grafana/dashboard.png)

*Two devices with made-up data: one always on a charger, one on battery most of the day.*

| | Prometheus | VictoriaMetrics |
|---|---|---|
| Dashboard | [dashboard-prometheus.json](grafana/dashboard-prometheus.json) | [dashboard-victoriametrics.json](grafana/dashboard-victoriametrics.json) |
| Alert rules | [alerts-prometheus.yml](grafana/alerts-prometheus.yml) | [alerts-victoriametrics.yml](grafana/alerts-victoriametrics.yml) |
| Name of a metric | `hw_battery_charge_ratio` | `hw.battery.charge` |
| Name of the device label | `device_id` | `device.id` |

They differ in the names: by default Prometheus changes the dots to underscores and adds the
unit, and VictoriaMetrics keeps the names as the app sends them. If you changed that, take the
files whose names look like yours. The dashboard for VictoriaMetrics also uses its function
`increase_prometheus`. For a Prometheus that keeps the dots, replace it with `increase`.

All but the [map](#the-map) use only metrics that the app sends with its default settings. Tested with Grafana 13.4.1 and
12.4.18, Prometheus 3.17.0 and VictoriaMetrics 1.156.0. VictoriaMetrics before 1.137.0 cannot give Grafana the
list of devices.

## Before you start

**Each device needs a name of its own**: set `resource.device.id` in the
[config](../README.md#config). Do not use a double quote (`"`) in it: Grafana cannot choose such
a device.

**VictoriaMetrics** needs no other setting.

**Prometheus** takes the data at `http://HOST:9090/api/v1/otlp/v1/metrics`. Start it with
`--web.enable-otlp-receiver`, and add this to `prometheus.yml`:

```yaml
otlp:
  # Without this, all devices write to the same series.
  promote_resource_attributes: [device.id]
storage:
  tsdb:
    # The app keeps readings while there is no network, up to 7 days (buffer.max_age). Without this,
    # Prometheus refuses the ones that come too late.
    out_of_order_time_window: 7d
```

**An OpenTelemetry Collector** that writes to Prometheus with `prometheusremotewrite` needs
`resource_to_telemetry_conversion: { enabled: true }` in that exporter. Prometheus then needs
`--web.enable-remote-write-receiver`, and still the `storage` part above.

## Import the dashboard

1. In Grafana, add your database as a data source of the type **Prometheus**, also for
   VictoriaMetrics (`http://HOST:8428`).
2. **Dashboards → New → Import**, and upload the JSON file.
3. Choose the data source and the devices at the top.

A line has no break when the gap between two readings is less than an hour: that is normal while a
phone sleeps. A longer gap stays open. The panel **Readings** says if the readings should
come on time.

## The map

The last part, **Location**, is closed: open it with a click. It has a map with the newest position of
each device, for the collector [`location`](../README.md#location-optional), which is off by default.
Point at a device to see how old its position is, and how exact.

When the part is open, your browser loads the map from servers on the internet: with the default settings from
CARTO, and its fonts from jsDelivr. They can see your IP address and which area you look at: with
one device on the map, the streets around it. They get no device name. You can choose another map:
[Grafana docs](https://grafana.com/docs/grafana/latest/panels-visualizations/visualizations/geomap/).

## Use the alert rules

- Prometheus: add the file to `rule_files` in `prometheus.yml`.
- VictoriaMetrics: start [vmalert](https://docs.victoriametrics.com/victoriametrics/vmalert/) with
  `-rule=alerts-victoriametrics.yml -datasource.url=http://HOST:8428`, and with the address of your
  Alertmanager in `-notifier.url` (or `-notifier.blackhole` to only try the rules).

| Alert | When | Ends |
|---|---|---|
| `DeviceNoData` | No reading for an hour, from a device whose readings should come on time | With a reading, or after 3 days |
| `DeviceNoDataForADay` | No reading for a day, from a device that may sleep | With a reading, or after 3 days |
| `DeviceBatteryLow` | The last reading says 20 % or less, and not on power | With a reading that says something else, or after a day |
| `DeviceBatteryHot` | Above 45 °C for 5 minutes, or in the last reading before a pause | With a cooler reading, or 20 minutes after the last one |
| `DeviceStorageFull` | More than 90 % of `/data` is used | With less, or a day after the last reading |
| `DeviceDataDropped` | The app dropped readings in the last day | After a day |

A device that is often without power, for example a box in a car, gives `DeviceNoData` each time. Set its
`wake_policy` to `never`, or leave it out of that rule.

Why these times:

- **A phone that sleeps is not a problem.** With the default
  [`wake_policy`](../README.md#wake_policy-waking-the-cpu) the app wakes the phone for its readings only
  on the charger. On battery they can come hours late. The last value of `device.agent.wake` says
  which case it is: 1 is on time, 0 can be late.
- **An hour, not some minutes:** in [battery save mode](../README.md#battery-save-mode) with
  `battery_save.wake_policy` `always`, 15 minutes between two readings are normal, and a short time
  without a network is no problem. For a device that is always on a charger you can use `[10m]` in
  place of `[1h]`.
- **App 0.5.0 and older:** a phone that falls asleep right after it is taken off the charger may not send
  the 0 before. Then `DeviceNoData` is a false alert, and ends with the next reading. Newer
  versions send a reading at once, if there is a network.
- **A low battery** looks a day back: the phone sends a reading at 20 %, and can then sleep until it is
  empty. If you changed `battery_save.level`, change the `0.2` too.
- **After 3 days** without data a device counts as removed, and its alerts end.
- With longer intervals change the times too: `[20m]` must be longer than the interval of the collector
  `battery`, and `[1h]` longer than the shortest interval you use. The same goes for `battery_save.interval`.
- After more than a day without any reading, `DeviceDataDropped` cannot see what was dropped in that time.

### No new position

There is no ready rule for this: with `mode` `passive` a phone can be without a new position for days, and
that is no problem. For a device with `mode` `active` that is always on a charger, you can add
this rule. It fires when the newest position is more than 6 hours old, although other readings come on time:

```yaml
# Prometheus
- alert: DeviceNoPosition
  expr: |
    time() - max by (device_id) (last_over_time(device_location_time_seconds{device_id="test-device"}[1d])) > 6 * 3600
    and on (device_id)
    device_agent_wake_ratio == 1

# VictoriaMetrics
- alert: DeviceNoPosition
  expr: |
    time() - max by ("device.id") (last_over_time({"device.location.time", "device.id"="test-device"}[1d])) > 6 * 3600
    and on ("device.id")
    {"device.agent.wake"} == 1
```

- 6 hours is for the default `max_age` of 15 minutes. Take a time longer than two times your `max_age`: a request
  that finds nothing, for example indoors, is normal.
- It ends a day after the last position, also when nothing is repaired, and it does not see a device that never sent one.
- Do not use it with `battery_save.policy` `always`: then the app makes no requests.

## Change them

The script [`tools/grafana.py`](../tools/grafana.py) writes the four files. Change the script, not
the files, and run it. Then test the rules:

```bash
tools/grafana.py
docker run --rm --entrypoint promtool -v "$PWD:/r:ro" -w /r/tools \
  prom/prometheus:v3.17.0 test rules grafana-test.yml
```

CI runs this test, and checks that the files are what the script writes.
