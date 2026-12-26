#!/usr/bin/env bash
# Does an update keep the config, the waiting data and the running service?
# usage: tools/update-test.sh OLD.apk NEW.apk
#
# Both must have the same signing key. What it needs: emulator-lib.sh. It takes about one minute.
[ $# -eq 2 ] || { echo "usage: $0 OLD.apk NEW.apk" >&2; exit 64; }
# shellcheck source=tools/emulator-lib.sh
. "$(dirname "$0")/emulator-lib.sh"
new_reading() { queue > "$T/after"; [ -n "$(comm -13 "$T/waiting" "$T/after")" ]; }

fresh "$1" update
start
echo "old     $(version)"

network disable
until_true 90 waiting 3 || stop "no data waits while the network is off"
queue > "$T/waiting"; before=$(config)
adb install -r -g "$2" | grep -q Success || stop "the new APK does not install over the old one"
updated=$(now)
check "the service runs again by itself" until_true 30 foreground
echo "new     $(version)"
check "the new version reads" until_true 30 new_reading
lost=$(comm -23 "$T/waiting" "$T/after" | grep -c .)
check "no waiting data lost by the update ($(grep -c . "$T/waiting") files waited, $lost lost)" [ "$lost" -eq 0 ]
check "the config file is the same" [ -n "$before" -a "$before" = "$(config)" ]

network enable
check "the waiting data is sent after the network is back" until_true 60 sent
check "new readings arrive" until_true 60 arrived 2 "$updated"
each_once
gap=$(awk 'NR > 1 && $1 - last > gap { gap = $1 - last } { last = $1 } END { print int(gap / 1000) }' "$T/readings")
check "no gap over 30 s (largest $gap s, interval 10 s)" [ "$gap" -le 30 ]
finish
