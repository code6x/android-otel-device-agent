# Helpers for update-test.sh and emulator-test.sh, which source this file.
#
# Both need one running emulator with root (a "default" or "google_apis" image; ANDROID_SERIAL when
# there are more), curl, and a VictoriaMetrics on this computer (VM_PORT when it is not on 8428):
#   docker run -d --rm -p 127.0.0.1:8428:8428 victoriametrics/victoria-metrics:v1.156.0
# They REMOVE the app and its data from the emulator first.
# Exit code: 0 all is ok, 1 a check failed, 3 no result (the emulator or the receiver is not there, or not any more).
# shellcheck shell=bash
set -u
P=dev.code6x.otelagent PORT=${VM_PORT:-8428}
VM=http://127.0.0.1:$PORT LOGS=$(cd "$(dirname "$0")/.." && pwd)/build/emulator-test
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
failed=0

ok() { echo "ok      $*"; }
bad() { echo "FAILED  $*"; failed=1; }
check() { local text=$1; shift; if "$@"; then ok "$text"; else bad "$text"; return 1; fi; }
is_here() { adb get-state > /dev/null 2>&1; }
receiver_is_here() { curl -sf "$VM/health" > /dev/null; }
# When the emulator or the receiver is gone, there is no result, and `adb logcat` waits for ever.
# In CI also a note on the page of the run.
must_be_here() {
  local gone
  if ! is_here; then gone="The emulator itself ended or is offline ($(adb get-state 2>&1))"
  elif ! receiver_is_here; then gone="The receiver at $VM ended"
  else return; fi
  echo "${GITHUB_ACTIONS:+::error::}$gone, so this is no result about the app"; exit 3
}
app_log() {
  mkdir -p "$LOGS"; adb logcat -d > "$LOGS/$ID.log"; adb exec-out screencap -p > "$LOGS/$ID.png"
  adb logcat -d -s OtelAgent AndroidRuntime:E | tail -30; echo "All logs and a picture of the screen: $LOGS/$ID.*"
}
stop() { bad "$*"; must_be_here; app_log; exit 1; }
# The end of each test. Also after a check, when the others need it: check ... || finish
finish() { must_be_here; check "no crash" no_crash; [ $failed -eq 0 ] || app_log; exit $failed; }
# until_true SECONDS COMMAND...
until_true() { local end=$((SECONDS + $1)); shift; until "$@"; do [ $SECONDS -lt $end ] || return 1; sleep 1; done; }

sh_() { adb shell "$@" 2> /dev/null | tr -d '\r'; }
is_root() { adb root > /dev/null 2>&1; [ "$(sh_ id -u)" = 0 ]; }
network() { sh_ svc wifi "$1"; sh_ svc data "$1"; }
version() { sh_ dumpsys package $P | grep -m1 versionName | tr -d ' '; }
queue() { sh_ "ls /data/data/$P/files/queue/metrics" | sort; }
config() { sh_ "sha256sum /data/data/$P/files/config.json" | cut -c1-64; }
foreground() { sh_ dumpsys activity services $P | grep -q 'isForeground=true'; }
no_crash() { ! adb logcat -d -s AndroidRuntime:E | grep -q "Process: $P"; }
# The clock of the emulator, in milliseconds.
now() { echo "$(sh_ date +%s)000"; }

emulator_ready() {
  local no=
  if ! is_here; then no="no emulator, or more than one (set ANDROID_SERIAL)"
  elif [ "$(sh_ getprop ro.kernel.qemu)$(sh_ getprop ro.boot.qemu)" = "" ]; then no="not an emulator: this test removes the app"
  elif ! receiver_is_here; then no="no VictoriaMetrics at $VM"
  elif ! until_true 30 is_root; then no="no root on this emulator"
  else return; fi
  bad "$no"; exit 3
}

# fresh APK TEST: installs the app without any old data.
fresh() {
  emulator_ready
  ID=$2-test-$(date +%s)
  adb uninstall $P > /dev/null 2>&1; network enable; adb logcat -c
  adb install -g "$1" | grep -q Success || stop "the APK does not install"
  # Android 12+ lets only such an app start its service from the background.
  sh_ dumpsys deviceidle whitelist +$P > /dev/null
}
# send_config JSON [EXTRA...]: prints the answer of the app.
send_config() {
  local json; json=$(printf %s "$1" | base64 | tr -d '\n'); shift
  sh_ am broadcast -a $P.SET_CONFIG -n $P/.ConfigReceiver --es json_b64 "$json" "$@"
}
good_config() {
  cat << J
{"exporter": {"endpoint": "http://10.0.2.2:$PORT/opentelemetry/v1/metrics", "headers": {"X-Test": "keep-me"}},
 "resource": {"device.id": "$ID"}, "wake_policy": "always",
 "collectors": {"battery": {"interval": 10}, "power": {"interval": 10}, "boot": {"interval": 10},
  "network": {"interval": 10}, "device": {"interval": 10}, "thermal": {"enabled": false}}}
J
}
# Config and service, until the first reading is sent.
start() {
  send_config "$(good_config)" --ez start true | grep -q 'service started' || stop "the service does not start"
  until_true 60 arrived 1 0 || stop "no reading arrives"
  until_true 30 sent || stop "a sent reading stays in the queue"
}

# waiting COUNT: so many readings are in the queue.
waiting() { [ "$(queue | grep -c .)" -ge "$1" ]; }
# No reading of the list $T/waiting is in the queue any more (without the list: the queue is empty).
sent() { queue > "$T/queue"; if [ -f "$T/waiting" ]; then [ -z "$(comm -12 "$T/waiting" "$T/queue")" ]; else [ ! -s "$T/queue" ]; fi; }
# The times of the readings that the receiver has, in milliseconds. One that came twice is there twice.
readings() {
  curl -s "$VM/internal/force_flush"
  curl -s "$VM/api/v1/export" --data-urlencode "match[]={__name__=\"system.uptime\",device.id=\"$ID\"}" \
    -d "end=$(($(date +%s) + 60))" | grep -o '"timestamps":\[[0-9,]*' | grep -oE '[0-9]+' | sort -n
}
# arrived COUNT SINCE: the receiver has so many readings from after this time.
arrived() { [ "$(readings | awk -v since="$2" '$1 >= since' | grep -c .)" -ge "$1" ]; }
# Did each reading of the list $T/waiting arrive, and none twice? The name of a file in the queue
# starts with the time when it was written, some milliseconds after the reading.
each_once() {
  readings > "$T/readings"
  local all twice waited lost
  all=$(grep -c . "$T/readings"); twice=$(uniq -d "$T/readings" | grep -c .); waited=$(grep -c . "$T/waiting")
  lost=$(awk -F- 'FILENAME == ARGV[1] { time[$1]; next }
    { n = 0; for (t in time) { ms = $1 - t; n += (ms >= 0 && ms < 5000) } if (!n) print }' "$T/readings" "$T/waiting" | grep -c .)
  check "each reading that waited arrived ($waited waited, $lost lost)" [ "$waited" -gt 0 -a "$lost" -eq 0 ]
  check "no reading arrived twice ($all arrived, $twice twice)" [ "$all" -gt 0 -a "$twice" -eq 0 ]
}
