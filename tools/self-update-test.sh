#!/usr/bin/env bash
# Does the app update itself (self_update in the config), and refuse what is wrong?
# usage: tools/self-update-test.sh OLD.apk NEW.apk
#
# OLD.apk must be a build that asks this computer for updates, and NEW.apk a normal one with a higher version:
#   ./gradlew :app:assembleRelease -PversionName=98.0.0 -PupdateUrl=http://10.0.2.2:8480/latest
# The script signs both again with a throw-away key, and is the server (UPDATE_PORT when not on 8480).
# On Android 12+ the update must need no tap. On an older one the script taps, as the user has to.
# What it needs: emulator-lib.sh, Python 3, and the Android build-tools (ANDROID_HOME).
[ $# -eq 2 ] || { echo "usage: $0 OLD.apk NEW.apk" >&2; exit 64; }
# shellcheck source=tools/emulator-lib.sh
. "$(dirname "$0")/emulator-lib.sh"
UPDATE_PORT=${UPDATE_PORT:-8480}
server=''
trap 'receiver -D; kill $server 2> /dev/null; rm -rf "$T"' EXIT

# release VERSION APK [SHA256]: what the server says is the newest release.
release() {
  cp "$2" "$T/www/app.apk"
  cat > "$T/www/latest" << J
{"tag_name": "v$1", "assets": [{"name": "android-otel-device-agent-$1.apk", "size": $(wc -c < "$2"),
 "digest": "sha256:${3:-$(sha256sum "$2" | cut -c1-64)}", "browser_download_url": "http://10.0.2.2:$UPDATE_PORT/app.apk"}]}
J
}
downloads() { grep -c 'GET /app.apk' "$T/requests"; }
checks() { grep -c 'GET /latest' "$T/requests"; }
# job: runs it as Android does when its time has come, and waits until the app has asked the server.
job() {
  local before; before=$(checks)
  sh_ cmd jobscheduler run -f $P 2 > /dev/null # The number is the one in UpdateJob.kt.
  until_true 30 asked "$before"
}
asked() { [ "$(checks)" -gt "$1" ]; }
# says TEXT: the app has saved this text about its updates. The screen shows it.
says() { sh_ cat /data/data/$P/shared_prefs/agent.xml | grep 'name="update_' | grep -q "$1"; }
# after_check TEXT VERSION: after a check now, the app says this, and has this version.
after_check() { job && until_true 30 says "$1" && is_version "$2"; }
# A check now leads to no new download.
no_download() { local before; before=$(downloads); job && sleep 4 && [ "$(downloads)" = "$before" ]; }
self_update() { MORE_CONFIG='"self_update": {"mode": "'$1'", "metered": true},'; }
allow_install() { sh_ appops set $P REQUEST_INSTALL_PACKAGES allow; }
# shows TEXT: a notification of the app has this title, once.
shows() { [ "$(sh_ dumpsys notification --noredact | grep -c "android.title=String ($1)")" = 1 ]; }
shows_nothing() { ! sh_ dumpsys notification --noredact | grep -q "android.title=String (Version "; }
# As a user who swipes them away: removes all notifications that can be removed.
dismiss() { sh_ service call notification 1 > /dev/null; until_true 10 shows_nothing; }
nothing_stays() { shows_nothing && ! sh_ ls /data/data/$P/cache | grep -q update; }
is_version() { [ "$(version)" = "versionName=$1" ]; }
# receiver -I: the app cannot reach the receiver any more; -D: it can again. The server for updates stays there.
# With a reset: else a connection of before would send its data again later, and the reading would arrive twice.
receiver() { sh_ iptables "$1" OUTPUT -p tcp --dport "$PORT" -j REJECT --reject-with tcp-reset; }
unlock() { sh_ input keyevent KEYCODE_WAKEUP; sh_ wm dismiss-keyguard; }
on_screen() { sh_ uiautomator dump /data/local/tmp/ui.xml > /dev/null; sh_ cat /data/local/tmp/ui.xml | grep -q "$1"; }
# What the user does when Android wants a tap: first on the notification, then on the question of Android.
tap_question() {
  shows "Version $new is ready to install" || return
  sh_ cmd statusbar expand-notifications
  until_true 30 tap "Version $new is ready to install" com.android.systemui &&
    until_true 30 tap '\(Install\|Update\)' 'com[a-z.]*\.packageinstaller'
}
# As HyperOS of Xiaomi: Android says that the phone refused to install the session that the app has now.
refuse() {
  local id; id=$(sh_ cat /data/data/$P/shared_prefs/agent.xml | grep 'name="update_session"' | tr -cd 0-9)
  sh_ am broadcast -n $P/.UpdateReceiver --ei android.content.pm.extra.SESSION_ID "$id" --ei android.content.pm.extra.STATUS 3 \
    --es android.content.pm.extra.STATUS_MESSAGE "'INSTALL_FAILED_ABORTED: Permission denied'" > /dev/null
}
# Goes down the screen and taps on the button for a check, until the app says why there is no update. The button can
# be under the navigation bar: then the tap leaves the app, and the next one comes after some more pixels.
says_why() {
  on_screen 'No update.*ConnectException' && return
  sh_ am start -W -n $P/.MainActivity > /dev/null
  sh_ input swipe 200 500 200 200
  tap "Check for update" && sleep 2 && on_screen 'No update.*ConnectException'
}
# Android 12+ installs an app without a tap only once in 30 seconds, and not in the first 30 seconds after its start.
after_30() {
  local left=$((last + 31 - SECONDS)) start; start=$((31 - $(sh_ cut -d. -f1 /proc/uptime)))
  [ "$left" -ge "$start" ] || left=$start
  [ "$left" -le 0 ] || sleep "$left"
}
# part TEXT: starts the next part. A new install clears the log, so what went wrong before ends the test here.
part() { [ $failed -eq 0 ] && no_crash || finish; echo "== $1"; }

mkdir "$T/www"
sign "$1" "$T/OLD.apk" && sign "$2" "$T/NEW.apk" && sign "$2" "$T/OTHER.apk" other-key || exit 1
new=$("$BUILD_TOOLS/aapt2" dump badging "$2" | grep -o "versionName='[^']*" | cut -d"'" -f2)
emulator_ready
sdk=$(sh_ getprop ro.build.version.sdk)
sh_ settings put global hide_error_dialogs 1 # A slow System UI must not cover the screen.
unlock

echo "== what is wrong changes nothing"
self_update install
fresh "$T/OLD.apk" self-update
allow_install
old=$(version | cut -d= -f2)
echo "old     $old, Android $(sh_ getprop ro.build.version.release)"
start
pid=$(sh_ pidof $P)
check "no server" until_true 30 says ConnectException
check "the button on the screen says why there is no update" until_true 90 says_why
sh_ input keyevent KEYCODE_HOME

python3 -m http.server "$UPDATE_PORT" --bind 127.0.0.1 -d "$T/www" 2> "$T/requests" &
server=$!
echo '<html>Sign in</html>' > "$T/www/latest"
until_true 10 curl -sf -o /dev/null "http://127.0.0.1:$UPDATE_PORT/latest" || stop "the server for the updates does not start"
check "an answer that is not JSON" after_check 'not valid JSON' "$old"
release 0.0.1 "$T/OLD.apk"
check "an older version" after_check '"update_newest">0.0.1<' "$old"
release "$old" "$T/OLD.apk"
check "the same version" after_check "\"update_newest\">$old<" "$old"
check "no download until now" [ "$(downloads)" -eq 0 ]
release "$new" "$T/NEW.apk" "$(printf '0%.0s' {1..64})"
check "a wrong checksum" after_check 'sha256 of the download is wrong' "$old"
release "$new" "$T/OLD.apk"
check "an APK with another version than the release" after_check 'version code of the download' "$old"
echo 'not an APK' > "$T/text"
release "$new" "$T/text"
check "a download that is not an APK" after_check 'the download is not an APK' "$old"
release "$new" "$T/NEW.apk"
check "after three downloads no more of them" no_download
release "$old" "$T/OLD.apk"
check "a release that is there no more" after_check "\"update_newest\">$old<" "$old"
release "$new" "$T/OTHER.apk"
check "the same version again, a new release of it" job
if [ "$sdk" -lt 31 ]; then until_true 30 says 'waits for your OK'; tap_question; fi
check "an APK with another signing key" until_true 30 says 'not installed: INSTALL_FAILED_UPDATE_INCOMPATIBLE'
last=$SECONDS
release "$new" "$T/NEW.apk"
check "the service ran all the time" [ -n "$pid" -a "$pid" = "$(sh_ pidof $P)" ]
check "it has the old version" is_version "$old"

part notify
self_update notify
send_config "$(good_config)" > /dev/null
check "a notification for the new version" until_true 30 shows "Version $new is available"
dismiss
check "the next check" job
sleep 4
check "shows no other one for the same version" shows_nothing

part "a phone that refuses an install without a question"
self_update install
fresh "$T/OLD.apk" self-update
start
check "Android waits for a tap" until_true 30 shows "Version $new is ready to install"
before=$(downloads)
if [ "$sdk" -ge 31 ]; then
  allow_install # So only the app itself wants the question from now on.
  after_30
  refuse
  check "after a refusal the app remembers it" until_true 30 says 'update_no_silent">[^<]'
  check "and lets Android ask" until_true 30 says 'waits for your OK'
  check "with a notification" until_true 10 shows "Version $new is ready to install"
  check "the next check" job
  sleep 4
  check "does not install it without a tap" is_version "$old"
fi
refuse
check "after a refusal of the question, a notification for the release page" until_true 30 shows "Version $new is available"
dismiss
check "the next check" job
sleep 4
check "shows no other one" shows_nothing
check "and all this was one download" [ "$(downloads)" -eq "$before" ]

part "without \"Install unknown apps\""
self_update install
fresh "$T/OLD.apk" self-update
start
check "Android waits for a tap, and the app shows a notification" until_true 30 shows "Version $new is ready to install"
dismiss
check "the next check downloads nothing" no_download
check "and shows the notification again" until_true 10 shows "Version $new is ready to install"
release "$old" "$T/OLD.apk"
check "a check when this release is there no more" job
check "takes it away" until_true 10 shows_nothing
release "$new" "$T/NEW.apk"
check "when it is there again" job
check "the notification is there again too" until_true 30 shows "Version $new is ready to install"
self_update off
send_config "$(good_config)" > /dev/null
check "the mode \"off\" takes it away" until_true 20 shows_nothing
self_update install
send_config "$(good_config)" > /dev/null
check "with \"install\" it is there again" until_true 30 shows "Version $new is ready to install"

part "a reboot while it waits"
# If the app used its old session after the reboot, the system process of Android 11 would crash.
# The new session of the shell only makes Android save the state of all sessions.
sh_ pm install-abandon "$(sh_ pm install-create | grep -o '[0-9]*')" > /dev/null
sleep 3
before=$(downloads)
reboot
unlock
check "the service runs again by itself" until_true 90 foreground || finish
system=$(sh_ pidof system_server)
check "the next check" job
check "shows the notification again" until_true 30 shows "Version $new is ready to install"
check "after a new download" [ "$(downloads)" -eq $((before + 1)) ]
check "the system process did not crash" [ -n "$system" -a "$system" = "$(sh_ pidof system_server)" ]
allow_install
after_30
if [ "$sdk" -eq 30 ]; then # Android 11 ends the app when this setting changes, so it cannot use the session again.
  sleep 3
  check "after \"Install unknown apps\" is allowed, the next check" job
else check "after \"Install unknown apps\" is allowed, the next check downloads nothing" no_download; fi
if [ "$sdk" -lt 31 ]; then check "the user can tap on the notification and on the question of Android" tap_question; fi
check "and the new version is installed$([ "$sdk" -lt 31 ] || echo " without a tap")" until_true 60 is_version "$new"
last=$SECONDS
check "the service runs again by itself" until_true 30 foreground

part "the update"
self_update off
fresh "$T/OLD.apk" self-update
allow_install
start
# Just after a reading was sent: a send that is cut off can arrive twice.
until_true 30 arrived 2 0 && until_true 10 sent
receiver -I
until_true 90 waiting 3 || stop "no data waits while the receiver is not reachable"
after_30
queue > "$T/waiting"
self_update install
send_config "$(good_config)" > /dev/null
before=$(config)
if [ "$sdk" -lt 31 ]; then
  check "the app shows a notification" until_true 30 shows "Version $new is ready to install"
  check "the user can tap on it, and on the question of Android" tap_question
fi
check "the new version is installed$([ "$sdk" -lt 31 ] || echo " without a tap")" until_true 60 is_version "$new" || finish
after_update "$before" receiver -D
check "the app says so" says '"update_result">installed<'
check "no file and no notification stays" nothing_stays
finish
