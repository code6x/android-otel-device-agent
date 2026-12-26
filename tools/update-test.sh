#!/usr/bin/env bash
# Does an update keep the config, the waiting data and the running service?
# usage: tools/update-test.sh OLD.apk NEW.apk
#
# Needs one running emulator with root (a "default" or "google_apis" image; ANDROID_SERIAL when there
# are more), curl, python3, and a VictoriaMetrics on this computer:
#   docker run -d --rm -p 127.0.0.1:8428:8428 victoriametrics/victoria-metrics:v1.156.0
# It REMOVES the app and its data from the emulator first. It takes less than two minutes.
set -uo pipefail
[ $# -eq 2 ] || { echo "usage: $0 OLD.apk NEW.apk" >&2; exit 64; }
OLD=$1 NEW=$2 PORT=${VM_PORT:-8428}
P=dev.code6x.otelagent VM=http://127.0.0.1:$PORT ID=update-test-$(date +%s)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
failed=0
ok() { echo "ok      $*"; }
bad() { echo "FAILED  $*"; failed=1; }
check() { local text=$1; shift; if "$@"; then ok "$text"; else bad "$text"; fi; }
stop() { echo "FAILED  $*"; adb logcat -d -s OtelAgent AndroidRuntime:E | tail -30; exit 1; }
sh_() { adb shell "$@" | tr -d '\r'; }
network() { sh_ svc wifi "$1"; sh_ svc data "$1"; }
version() { sh_ dumpsys package $P | grep -m1 versionName | tr -d ' '; }
queue() { sh_ "ls /data/data/$P/files/queue/metrics 2>/dev/null" | sort; }
config() { sh_ "sha256sum /data/data/$P/files/config.json" | cut -c1-64; }
foreground() { sh_ dumpsys activity services $P | grep -q 'isForeground=true'; }
# until_true SECONDS COMMAND...
until_true() { local end=$((SECONDS + $1)); shift; until "$@"; do [ $SECONDS -lt $end ] || return 1; sleep 1; done; }
waiting() { [ "$(queue | grep -c .)" -ge "$1" ]; }
drained() { [ "$(queue | grep -c .)" -le 1 ]; }

adb get-serialno > /dev/null 2>&1 || stop "no emulator, or more than one (set ANDROID_SERIAL)"
[ "$(sh_ getprop ro.kernel.qemu)$(sh_ getprop ro.boot.qemu)" != "" ] || stop "not an emulator: this test removes the app"
curl -sf "$VM/health" > /dev/null || stop "no VictoriaMetrics at $VM"
adb root > /dev/null; adb wait-for-device; until_true 20 sh -c '[ "$(adb shell id -u | tr -d "\r")" = 0 ]' || stop "no root on this emulator"

adb uninstall $P > /dev/null 2>&1; network enable; adb logcat -c
adb install -g "$OLD" | grep -q Success || stop "the old APK does not install"
sh_ dumpsys deviceidle whitelist +$P > /dev/null
cat > "$T/config.json" << J
{"exporter": {"endpoint": "http://10.0.2.2:$PORT/opentelemetry/v1/metrics", "headers": {"X-Test": "keep-me"}},
 "resource": {"device.id": "$ID"}, "wake_policy": "always",
 "collectors": {"battery": {"interval": 10}, "power": {"interval": 10}, "boot": {"interval": 10},
  "network": {"interval": 10}, "device": {"interval": 10}, "thermal": {"enabled": false}}}
J
sh_ am broadcast -a $P.SET_CONFIG -n $P/.ConfigReceiver --es json_b64 "$(base64 < "$T/config.json" | tr -d '\n')" \
  --ez start true | grep -q 'service started' || stop "the old version does not start"
start=$(date +%s); sleep 12
old=$(version); echo "old     $old"

network disable
# Enough files that a lost queue makes a gap over the limit below.
until_true 90 waiting 4 || stop "no data waits while the network is off"
queue > "$T/before"; before=$(config)
adb install -r -g "$NEW" | grep -q Success || stop "the new APK does not install over the old one"
updated=$(date +%s)
until_true 30 foreground; check "the service runs again by itself" foreground
sleep 5; echo "new     $(version)"
queue > "$T/after"
lost=$(comm -23 "$T/before" "$T/after" | grep -c .)
check "no waiting data lost ($(grep -c . "$T/before") files waited, $lost lost)" [ "$lost" -eq 0 ]
check "the config file is the same" [ -n "$before" -a "$before" = "$(config)" ]

network enable
until_true 60 drained; check "the queue is empty after the network is back" drained
sleep 12; curl -s "$VM/internal/force_flush"
curl -s "$VM/api/v1/export" --data-urlencode "match[]={__name__=\"system.uptime\",device.id=\"$ID\"}" \
  -d "start=$start" -d "end=$(($(date +%s) + 1))" > "$T/points"
python3 -I - "$T/points" "$updated" << 'Y' || failed=1
import json, sys
t = []
for line in open(sys.argv[1]):
    t += json.loads(line)["timestamps"]
t.sort()
gap = max((b - a for a, b in zip(t, t[1:])), default=0) / 1000
twice = len(t) - len(set(t))
new = sum(x >= int(sys.argv[2]) * 1000 for x in t)
good = new >= 2 and len(t) > new and gap <= 30 and not twice
print("ok     " if good else "FAILED ", f"{len(t)} readings arrived, {new} of them from after the update, largest gap {gap:.1f} s (interval 10 s), {twice} sent twice")
sys.exit(not good)
Y
crash=$(adb logcat -d -s AndroidRuntime:E | grep -c "Process: $P")
check "no crash" [ "$crash" -eq 0 ]
[ $failed -eq 0 ] || adb logcat -d -s OtelAgent | tail -30
exit $failed
