#!/usr/bin/env bash
# Tests the app on an emulator: what unit tests cannot see.
# usage: tools/emulator-test.sh [OLD.apk] NEW.apk [TEST...]
#
#   screen   a tap on Start and on Stop starts and stops the service
#   config   a bad config is refused, and the old one stays in use
#   network  data waits while there is no network, and arrives once after that
#   update   from OLD.apk to NEW.apk (update-test.sh)
#   reboot   the service runs again and sends
#
# Without a TEST it runs all; only `update` needs OLD.apk. It signs both APKs again with a
# throw-away key, so any build can update a release. NEW.apk may be unsigned.
# What it needs: emulator-lib.sh, and the Android build-tools (ANDROID_HOME).
# shellcheck source=tools/emulator-lib.sh
. "$(dirname "$0")/emulator-lib.sh"
usage() { echo "$1; usage: $0 [OLD.apk] NEW.apk [screen|config|network|update|reboot]..." >&2; exit 64; }

test_screen() {
  send_config "$(good_config)" | grep -q 'config imported' || stop "the config is not imported"
  sh_ settings put global hide_error_dialogs 1 # A slow System UI must not cover the app.
  sh_ input keyevent KEYCODE_WAKEUP; sh_ wm dismiss-keyguard
  sh_ am start -W -n $P/.MainActivity > /dev/null
  check "the screen has a Start button" until_true 30 tap Start || finish
  check "a tap on it starts the service" until_true 30 foreground || finish
  check "readings arrive" until_true 30 arrived 1 0
  check "the screen has a Stop button" until_true 30 tap Stop || finish
  check "a tap on it stops the service" until_true 30 stopped
}
stopped() { sh_ dumpsys activity services $P | grep -q '(nothing)'; }
# tap TEXT: finds the button on the screen and taps on its middle.
tap() {
  local x1 y1 x2 y2
  sh_ uiautomator dump /data/local/tmp/ui.xml > /dev/null
  read -r x1 y1 x2 y2 <<< "$(sh_ cat /data/local/tmp/ui.xml | tr '>' '\n' | grep -i "text=\"$1\".*package=\"$P\"" |
    grep -o 'bounds="[^"]*' | tr -cs '0-9\n' ' ')"
  [ -n "$y2" ] && sh_ input tap $(((x1 + x2) / 2)) $(((y1 + y2) / 2))
}

test_config() {
  start
  local before pid text since
  before=$(config) pid=$(sh_ pidof $P)
  for text in '{"exporter": {' '{"exporter": {"endpoint": "ftp://example.com"}}' '{"collectors": {"battery": {"interval": "often"}}}'; do
    check "refused: $text" refused "$text"
  done
  since=$(now)
  check "the old config file stays" [ -n "$before" -a "$before" = "$(config)" ]
  check "readings arrive as before" until_true 30 arrived 1 "$since"
  check "the service was not started again" [ -n "$pid" -a "$pid" = "$(sh_ pidof $P)" ]
}
refused() { send_config "$1" | grep -q 'data="error: '; }

test_network() {
  start
  network disable
  check "data waits while the network is off" until_true 90 waiting 3
  queue > "$T/waiting"
  network enable
  local since; since=$(now)
  check "it is sent after the network is back" until_true 60 sent
  check "new readings arrive" until_true 60 arrived 1 "$since"
  each_once
}

test_reboot() {
  start
  local boot since; boot=$(boot_id)
  # As with the power button. `adb reboot` is too fast: Android loses what it did not save yet.
  sh_ svc power reboot
  until_true 180 booted_after "$boot" || stop "the emulator does not come back"
  since=$(now)
  check "the service runs again by itself" until_true 90 foreground || finish
  check "readings arrive" until_true 60 arrived 2 "$since"
}
boot_id() { sh_ cat /proc/sys/kernel/random/boot_id; }
# A reboot takes root away, so this asks for it again.
booted_after() { [ "$(sh_ getprop sys.boot_completed)" = 1 ] && is_root && local id && id=$(boot_id) && [ -n "$id" ] && [ "$id" != "$1" ]; }

OLD='' NEW=''
while [ $# -gt 0 ] && [ "${1%.apk}" != "$1" ]; do OLD=$NEW NEW=$1; shift; done
[ -n "$NEW" ] || usage "no APK"
[ $# -gt 0 ] || set -- screen config network update reboot
for test in "$@"; do
  case $test in
    update) [ -n "$OLD" ] || usage "the update test needs OLD.apk" ;;
    screen | config | network | reboot) ;;
    *) usage "no test $test" ;;
  esac
done

keytool -genkeypair -keystore "$T/key" -storepass throw-away -alias test -keyalg RSA -dname CN=test 2> /dev/null
apksigner=$(ls "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/*/apksigner | sort -V | tail -1)
for apk in OLD NEW; do
  [ -z "${!apk}" ] || "$apksigner" sign --ks "$T/key" --ks-pass pass:throw-away --v4-signing-enabled false --out "$T/$apk.apk" "${!apk}" || exit 1
done

for test in "$@"; do
  echo "== $test"; began=$SECONDS
  if [ "$test" = update ]; then "$(dirname "$0")/update-test.sh" "$T/OLD.apk" "$T/NEW.apk"
  else (failed=0; rm -f "$T/waiting"; fresh "$T/NEW.apk" "$test"; "test_$test"; finish); fi
  code=$?; echo "== $test: $((SECONDS - began)) s"
  # No more tests; but a test that failed before is still a result.
  [ $code -ne 3 ] || exit $((failed ? 1 : 3))
  [ $code -eq 0 ] || failed=1
done
exit $failed
