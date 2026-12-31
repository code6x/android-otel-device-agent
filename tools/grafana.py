#!/usr/bin/env python3
"""Writes the Grafana dashboards and the alert rules in docs/grafana/ (see docs/grafana.md).

Prometheus and VictoriaMetrics give the metrics different names. So the panels and the rules are
here once, and each file is made with the names of one of them. Change this file, then run it:

    tools/grafana.py            write the files
    tools/grafana.py --check    fail when a file is not what this script writes (CI)
"""
import json
import pathlib
import sys

OUT = pathlib.Path(__file__).resolve().parent.parent / "docs" / "grafana"

# Metric name as the app sends it (docs/metrics.md): name in Prometheus.
PROMETHEUS = {
    "hw.battery.charge": "hw_battery_charge_ratio",
    "device.battery.plug": "device_battery_plug_ratio",
    "device.battery.temperature": "device_battery_temperature_celsius",
    "device.thermal.status": "device_thermal_status_ratio",
    "device.wifi.rssi": "device_wifi_rssi_dBm",
    "system.network.io": "system_network_io_bytes_total",
    "system.filesystem.usage": "system_filesystem_usage_bytes",
    "system.filesystem.limit": "system_filesystem_limit_bytes",
    "system.memory.usage": "system_memory_usage_bytes",
    "system.memory.limit": "system_memory_limit_bytes",
    "system.uptime": "system_uptime_seconds",
    "device.location.latitude": "device_location_latitude_deg",
    "device.location.longitude": "device_location_longitude_deg",
    "device.location.time": "device_location_time_seconds",
    "device.location.accuracy": "device_location_accuracy_meters",
    "device.agent.wake": "device_agent_wake_ratio",
    "device.agent.battery_save": "device_agent_battery_save_ratio",
    "device.agent.battery_save.reason": "device_agent_battery_save_reason_ratio",
    "device.agent.queue.size": "device_agent_queue_size_bytes",
    "device.agent.queue.dropped": "device_agent_queue_dropped",
    "device.agent.collector.failures": "device_agent_collector_failures_total",
    "device.agent.send.failures": "device_agent_send_failures_total",
}


class Names:
    """The names in one database. `dots`: as the app sends them (VictoriaMetrics)."""

    def __init__(self, dots, filters=()):
        self.dots = dots
        self.filters = filters

    def label(self, name):
        """A label in a query."""
        return f'"{name}"' if self.dots else name.replace(".", "_")

    def field(self, name):
        """The same label in Grafana."""
        return name if self.dots else name.replace(".", "_")

    def series(self, metric, *filters):
        """All series of a metric; a filter is (label, operator, value)."""
        parts = [f'{self.label(k)}{op}"{v}"' for k, op, v in (*self.filters, *filters)]
        if self.dots:
            return "{" + ", ".join([f'"{metric}"', *parts]) + "}"
        return PROMETHEUS[metric] + ("{" + ", ".join(parts) + "}" if parts else "")

    def by(self, *labels):
        return "by (" + ", ".join(self.label(x) for x in ("device.id", *labels)) + ")"

    def now(self, metric, *filters, window="20m"):
        """The value now. Battery save mode reads every 15 minutes, so look back a bit more."""
        return f"max {self.by()} (last_over_time({self.series(metric, *filters)}[{window}]))"

    def last(self, metric, *filters, window, of="max"):
        """The last value in `window`, also when an update of the app or of Android made a new series."""
        return f"last_over_time(({of} {self.by()} ({self.series(metric, *filters)}))[{window}])"

    def grown(self, metric, window, *labels):
        """How much a counter grew. A restart of the app or of the phone, which sets it to 0, is no growth."""
        # After a gap longer than the window, increase() of VictoriaMetrics can count from 0 again.
        increase = "increase_prometheus" if self.dots else "increase"
        return f"sum {self.by(*labels)} ({increase}({self.series(metric)}[{window}]))"


ON_BATTERY = ("battery.plug", "=", "none")
SAVE_REASON = "device.agent.battery_save.reason"
USED_SPACE = ("system.filesystem.state", "=", "used")
USED_MEMORY = ("system.memory.state", "=", "used")

LOCATION = "Location (when the collector is on)"

LOW_BATTERY = 0.2
HOT_BATTERY = 45
FULL_STORAGE = 0.9


def rules(n):
    """(name, for, query, summary, what to do)"""
    device = '{{ index $labels "device.id" }}' if n.dots else "{{ $labels.device_id }}"
    # min: after an update of the app a new series starts, and the old one can still have its 1.
    wake = n.last("device.agent.wake", window="3d:5m", of="min")
    return [
        (
            "DeviceNoData", None,
            f"{wake} == 1\nunless\n{n.now('device.agent.wake', window='1h')}",
            f"{device}: no data for an hour",
            "Its readings should come on time. Look if it is on, has a network and reaches the receiver, "
            "and if the app runs. After a restart some phones wait for the first unlock.",
        ),
        (
            "DeviceNoDataForADay", None,
            f"{wake} == 0\nunless\n{n.now('device.agent.wake', window='1d')}",
            f"{device}: no data for a day",
            "It ran on battery, where readings can be some hours late, but not a day. The battery can be empty.",
        ),
        (
            "DeviceBatteryLow", None,
            f"{n.last('hw.battery.charge', window='1d:5m')} <= {LOW_BATTERY}\nand\n"
            f"{n.last('device.battery.plug', ON_BATTERY, window='1d:5m')} == 1",
            device + ": battery at {{ $value | humanizePercentage }}, not on power",
            "Charge it. This was its last reading: a phone that sleeps can have less by now.",
        ),
        (
            "DeviceBatteryHot", "5m",
            f"{n.now('device.battery.temperature')} > {HOT_BATTERY}",
            device + ": battery at {{ $value }} °C",
            "Take it out of the sun, off the charger or out of its case, and look what uses the CPU.",
        ),
        (
            "DeviceStorageFull", "5m",
            f"{n.last('system.filesystem.usage', USED_SPACE, window='1d:5m')}\n/\n"
            f"{n.last('system.filesystem.limit', window='1d:5m')} > {FULL_STORAGE}",
            device + ": storage is {{ $value | humanizePercentage }} full",
            "Delete files or apps. Android gets slow and apps can fail when it is full.",
        ),
        (
            "DeviceDataDropped", None,
            # Not increase(): in VictoriaMetrics it counts all from 0 again after a day of silence.
            f"sum {n.by()} (rate({n.series('device.agent.queue.dropped')}[1d])) > 0",
            f"{device}: the app dropped readings in the last day",
            "The queue was full (buffer.max_bytes), readings were too old (buffer.max_age), or the receiver "
            "refused them (HTTP 400, 413 or 422: see the log of the receiver).",
        ),
    ]


def rules_file(n, name):
    lines = [
        f"# Alert rules for {name}. Written by tools/grafana.py. How to use them: docs/grafana.md",
        "groups:",
        "  - name: android-otel-device-agent",
        "    rules:",
    ]
    for alert, wait, expr, summary, todo in rules(n):
        lines += [f"      - alert: {alert}", "        expr: |"]
        lines += [f"          {line}" for line in expr.split("\n")]
        if wait:
            lines.append(f"        for: {wait}")
        lines += [
            "        labels:",
            "          severity: warning",
            "        annotations:",
            f"          summary: '{summary}'",
            f"          description: '{todo}'",
        ]
    return "\n".join(lines) + "\n"


SOURCE = {"type": "prometheus", "uid": "${datasource}"}


def line(value, color, **axis):
    """A dashed line at a limit."""
    return {
        "custom": {"thresholdsStyle": {"mode": "dashed"}, **axis},
        "thresholds": {"mode": "absolute", "steps": [{"color": "transparent", "value": None}, {"color": color, "value": value}]},
    }


def panel(kind, title, text, targets, width, defaults, options, **more):
    return {
        "type": kind, "title": title, "description": text, "datasource": SOURCE, "gridPos": {"w": width},
        "targets": [
            {"datasource": SOURCE, "refId": chr(65 + i), "expr": expr, **extra} for i, (expr, extra) in enumerate(targets)
        ],
        "fieldConfig": {"defaults": defaults, "overrides": more.pop("overrides", [])}, "options": options, **more,
    }


def lines(title, text, unit, *targets, width=12, limit=None, **defaults):
    limit = limit or {}
    return panel(
        "timeseries", title, text, [(e, {"legendFormat": legend, "range": True}) for e, legend in targets], width,
        {
            "unit": unit, "color": {"mode": "palette-classic-by-name"}, **defaults, **limit,
            # A gap of up to an hour is normal while a phone sleeps. A longer one stays open.
            "custom": {"lineWidth": 2, "fillOpacity": 0, "showPoints": "never", "spanNulls": 3600000, **limit.get("custom", {})},
        },
        {
            "legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
            "tooltip": {"mode": "multi", "sort": "none"},
        },
        interval="1m",
    )


def states(title, text, expr, legend, values, width=12):
    """One bar for each device. `values`: (text, color) for 0, 1, 2 and so on."""
    options = {str(i): {"index": i, "text": t, "color": c} for i, (t, c) in enumerate(values)}
    return panel(
        "state-timeline", title, text, [(expr, {"legendFormat": legend, "range": True})], width,
        {
            # Not "thresholds": Grafana then shows the thresholds in place of the texts.
            "color": {"mode": "fixed", "fixedColor": "text"}, "mappings": [{"type": "value", "options": options}],
            "custom": {"fillOpacity": 80, "lineWidth": 0, "spanNulls": 3600000},
        },
        {
            "mergeValues": True, "showValue": "never", "rowHeight": 0.8, "alignValue": "left",
            "legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
            "tooltip": {"mode": "single"},
        },
        interval="1m",
    )


def table(n, columns):
    """One line for each device: the queries, and the steps that make one table of them. `columns`: (name, query)"""
    key = n.field("device.id")
    refs = [f"Value #{chr(65 + i)}" for i in range(len(columns))]
    return [(expr, {"format": "table", "instant": True, "range": False}) for _, expr in columns], [
        {"id": "joinByField", "options": {"byField": key, "mode": "outer"}},
        {"id": "filterFieldsByName", "options": {"include": {"names": [key, *refs]}}},
        {"id": "organize", "options": {
            "indexByName": {f: i for i, f in enumerate([key, *refs])},
            "renameByName": {key: "Device", **{ref: name for ref, (name, _) in zip(refs, columns)}},
        }},
    ]


def overrides(columns):
    return [
        {"matcher": {"id": "byName", "options": name}, "properties": [{"id": k, "value": v} for k, v in props.items()]}
        for name, props in columns
    ]


def positions(n):
    """The newest position of each device on a map. It can be up to 3 days old."""
    window = "3d:1m"
    targets, steps = table(n, [
        ("Latitude", n.last("device.location.latitude", window=window)),
        ("Longitude", n.last("device.location.longitude", window=window)),
        ("Measured", f"1000 * {n.last('device.location.time', window=window)}"),
        ("Accuracy", n.last("device.location.accuracy", window=window)),
    ])
    return panel(
        "geomap", "Newest position", "The newest position of each device in the 3 days before the end of the time range. "
        "Point at a device to see when it was measured. Your browser loads the map from a map server on the internet.",
        targets, 24, {"color": {"mode": "fixed", "fixedColor": "blue"}},
        {
            "view": {"id": "fit", "allLayers": True, "lat": 0, "lon": 0, "zoom": 15, "padding": 15},
            "basemap": {"type": "default", "name": "Map", "config": {}},
            "layers": [{
                "type": "markers", "name": "Devices", "tooltip": True,
                "location": {"mode": "coords", "latitude": "Latitude", "longitude": "Longitude"},
                "config": {"showLegend": False, "style": {
                    "color": {"fixed": "blue"}, "opacity": 0.9, "size": {"fixed": 7, "min": 2, "max": 15},
                    "symbol": {"mode": "fixed", "fixed": "img/icons/marker/circle.svg"},
                    "text": {"mode": "field", "field": "Device", "fixed": ""},
                    "textConfig": {"fontSize": 13, "offsetX": 0, "offsetY": -16, "textAlign": "center", "textBaseline": "middle"},
                }},
            }],
            "controls": {"showZoom": True, "mouseWheelZoom": False, "showAttribution": True, "showScale": True},
            "tooltip": {"mode": "details"},
        },
        overrides=overrides([
            ("Latitude", {"decimals": 5}), ("Longitude", {"decimals": 5}),
            ("Measured", {"unit": "dateTimeFromNow"}), ("Accuracy", {"unit": "lengthm", "decimals": 0}),
        ]),
        transformations=steps,
    )


def devices(n):
    """One line for each device, with its last values. They can be up to 3 days old."""
    window = "3d:1m"
    red_from = lambda v: [{"color": "text", "value": None}, {"color": "red", "value": v}]
    red_to = lambda v: [{"color": "red", "value": None}, {"color": "text", "value": v}]
    colored = {"custom.cellOptions": {"type": "color-text"}}
    columns = [
        ("Last reading", f"1000 * max {n.by()} (max_over_time(timestamp({n.series('device.agent.wake')})[{window}]))", {"unit": "dateTimeFromNow"}),
        ("Battery", n.last("hw.battery.charge", window=window),
         {"unit": "percentunit", "decimals": 0, **colored, "thresholds": {"mode": "absolute", "steps": red_to(LOW_BATTERY + 0.001)}}),
        ("Power", n.last("device.battery.plug", ON_BATTERY, window=window),
         {"mappings": [{"type": "value", "options": {"0": {"text": "On power"}, "1": {"text": "On battery"}}}]}),
        ("Battery temperature", n.last("device.battery.temperature", window=window),
         {"unit": "celsius", "decimals": 1, **colored, "thresholds": {"mode": "absolute", "steps": red_from(HOT_BATTERY)}}),
        ("Storage used", f"{n.last('system.filesystem.usage', USED_SPACE, window=window)} / {n.last('system.filesystem.limit', window=window)}",
         {"unit": "percentunit", "decimals": 0, **colored, "thresholds": {"mode": "absolute", "steps": red_from(FULL_STORAGE)}}),
        ("Time since restart", n.last("system.uptime", window=window), {"unit": "s", "decimals": 1}),
    ]
    targets, steps = table(n, [(name, expr) for name, expr, _ in columns])
    return panel(
        "table", "Devices", "The last values of each device in the 3 days before the end of the time range.", targets, 24,
        {"custom": {"align": "left"}}, {"showHeader": True, "cellHeight": "sm", "sortBy": [{"displayName": "Device", "desc": False}]},
        overrides=overrides([(name, props) for name, _, props in columns]),
        transformations=steps,
    )


def dashboard(n, name):
    n = Names(n.dots, (("device.id", "=~", "$device"),))
    device = "{{" + n.field("device.id") + "}}"
    percent = {"min": 0, "max": 1}
    rows = [
        (None, 6, [devices(n)]),
        ("Battery", 8, [
            lines("Battery level", "The dashed line is the limit of the alert.", "percentunit",
                  (n.now("hw.battery.charge"), device), limit=line(LOW_BATTERY, "red"), width=8, **percent),
            states("Power", "Is the device on a charger?", f"1 - {n.now('device.battery.plug', ON_BATTERY)}", device,
                   [("On battery", "#8e8e8e"), ("On power", "blue")], width=8),
            states("Battery save mode", "Is the battery save mode of the app on, and why? 'Always': the config says so.",
                   " + ".join(f"{i} * {n.now('device.agent.battery_save.reason', (SAVE_REASON, '=', reason))}"
                              for i, reason in enumerate(("battery_saver", "level", "config"), 1)), device,
                   [("Off", "#8e8e8e"), ("Battery Saver is on", "light-orange"), ("Battery is low", "orange"), ("Always", "blue")], width=8),
        ]),
        ("Temperature", 8, [
            lines("Battery temperature", "The dashed line is the limit of the alert.", "celsius",
                  (n.now("device.battery.temperature"), device), limit=line(HOT_BATTERY, "red", axisSoftMin=20, axisSoftMax=50)),
            states("Thermal status", "How much Android slows the device down because of heat. Android 10 and newer.",
                   n.now("device.thermal.status"), device,
                   [("None", "#8e8e8e"), ("Light", "light-yellow"), ("Moderate", "yellow"), ("Severe", "orange"),
                    ("Critical", "red"), ("Emergency", "dark-red"), ("Shutdown", "dark-purple")]),
        ]),
        ("Network", 8, [
            lines("Wi-Fi signal", "Above -67 dBm is good, below -80 dBm is weak. No line without Wi-Fi.", "dBm",
                  (n.now("device.wifi.rssi"), device)),
            lines("Data in the last hour", "Sent and received by the whole device in the hour before each point. "
                  "Android 12 and newer.", "decbytes",
                  (n.grown("system.network.io", "1h", "network.connection.type"),
                   device + " {{" + n.field("network.connection.type") + "}}"), min=0),
        ]),
        ("Storage and memory", 8, [
            lines("Storage used", "The dashed line is the limit of the alert.", "percentunit",
                  (f"{n.now('system.filesystem.usage', USED_SPACE)} / {n.now('system.filesystem.limit')}", device),
                  limit=line(FULL_STORAGE, "red"), **percent),
            lines("Memory used", "Memory that is not free for apps. A high value is normal on Android.", "percentunit",
                  (f"{n.now('system.memory.usage', USED_MEMORY)} / {n.now('system.memory.limit')}", device), **percent),
        ]),
        ("Agent health", 8, [
            states("Readings", "Do the readings come on time? 'Can be late': the app does not wake the phone, so there are "
                   "gaps while it sleeps. In battery save mode they come every 15 minutes or later.",
                   f"{n.now('device.agent.wake')} + 2 * {n.now('device.agent.battery_save')}", device,
                   [("Can be late", "#8e8e8e"), ("On time", "blue"), ("Battery save, can be late", "orange"), ("Battery save", "light-orange")], width=8),
            lines("Data that waits on the device", "It grows while the receiver cannot be reached.", "decbytes",
                  (n.now("device.agent.queue.size"), device), width=8, min=0),
            lines("Problems in the last hour", "Failed sends (each try counts), failed readings and dropped files in the "
                  "hour before each point. Empty when there were none.", "short",
                  (n.grown("device.agent.send.failures", "1h", "error.type") + " > 0",
                   device + " send: {{" + n.field("error.type") + "}}"),
                  (n.grown("device.agent.collector.failures", "1h", "device.agent.collector") + " > 0",
                   device + " reading: {{" + n.field("device.agent.collector") + "}}"),
                  (n.grown("device.agent.queue.dropped", "1h") + " > 0", device + " dropped files"),
                  width=8, min=0, decimals=0, noValue="No problems"),
        ]),
        (LOCATION, 14, [positions(n)]),
    ]
    panels, y = [], 0
    for title, height, row in rows:
        # Closed: the collector is off by default, and a closed part asks the database and the map server for nothing.
        closed = title == LOCATION
        if title:
            panels.append({"type": "row", "title": title, "collapsed": closed, "panels": row if closed else [], "gridPos": {"x": 0, "y": y, "w": 24, "h": 1}})
            y += 1
        x = 0
        for p in row:
            p["gridPos"] = {"x": x, "y": y, "w": p["gridPos"]["w"], "h": height}
            x += p["gridPos"]["w"]
            if not closed:
                panels.append(p)
        y += height
    for i, p in enumerate([*panels, *(p for row in panels for p in row.get("panels", []))]):
        p["id"] = i + 1
    query = f"label_values({Names(n.dots).series('device.agent.wake')}, {n.label('device.id')})"
    return {
        "title": f"Android devices ({name})",
        "uid": f"android-otel-{name.lower()}",
        "description": "Made by tools/grafana.py of https://github.com/code6x/android-otel-device-agent",
        "tags": ["android", "opentelemetry"],
        "schemaVersion": 39,
        "editable": True,
        "graphTooltip": 1,
        "refresh": "1m",
        "time": {"from": "now-24h", "to": "now"},
        "templating": {"list": [
            {"name": "datasource", "label": "Data source", "type": "datasource", "query": "prometheus"},
            {
                "name": "device", "label": "Device", "type": "query", "datasource": SOURCE, "refresh": 2, "sort": 1,
                "definition": query, "query": {"query": query, "refId": "device"},
                "multi": True, "includeAll": True, "allValue": ".*", "current": {"text": ["All"], "value": ["$__all"]},
            },
        ]},
        "panels": panels,
    }


def files():
    for name, dots in (("Prometheus", False), ("VictoriaMetrics", True)):
        n = Names(dots)
        yield f"dashboard-{name.lower()}.json", json.dumps(dashboard(n, name), indent=2, ensure_ascii=False) + "\n"
        yield f"alerts-{name.lower()}.yml", rules_file(n, name)


def main():
    check = sys.argv[1:] == ["--check"]
    if sys.argv[1:] and not check:
        sys.exit(__doc__)
    old = []
    for name, text in files():
        path = OUT / name
        if not check:
            OUT.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
        elif not path.exists() or path.read_text(encoding="utf-8") != text:
            old.append(str(path.relative_to(OUT.parent.parent)))
    if old:
        sys.exit("Not what tools/grafana.py writes: " + ", ".join(old) + ". Run tools/grafana.py.")


if __name__ == "__main__":
    main()
