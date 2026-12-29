#!/usr/bin/env bash
# Does an update keep the config, the waiting data and the running service?
# usage: tools/update-test.sh OLD.apk NEW.apk
#
# Both must have the same signing key. What it needs: emulator-lib.sh. It takes about one minute.
[ $# -eq 2 ] || { echo "usage: $0 OLD.apk NEW.apk" >&2; exit 64; }
# shellcheck source=tools/emulator-lib.sh
. "$(dirname "$0")/emulator-lib.sh"

fresh "$1" update
start
echo "old     $(version)"

network disable
until_true 90 waiting 3 || stop "no data waits while the network is off"
queue > "$T/waiting"; before=$(config)
adb install -r -g "$2" | grep -q Success || stop "the new APK does not install over the old one"
after_update "$before" network enable
finish
