# Emulator and update tests

`tools/emulator-test.sh` tests on an emulator what unit tests cannot see:

| Test | What must be true |
|---|---|
| `screen` | A tap on Start starts the service, and a tap on Stop stops it |
| `config` | A bad config is refused, the old one stays in use, the service keeps running |
| `network` | Data waits while there is no network, and each reading arrives once after that |
| `update` | From the newest release to the new build: no waiting data lost, the same config, the service runs again by itself |
| `reboot` | The service runs again by itself, and readings arrive |

It needs a running emulator with root, and a receiver:

```bash
docker run -d --rm -p 127.0.0.1:8428:8428 victoriametrics/victoria-metrics:v1.156.0
gh release download -R code6x/android-otel-device-agent -p '*.apk' -O old.apk --clobber
./gradlew :app:assembleRelease -PversionName=99.0.0   # Android refuses an update to a lower version
APK=app/build/outputs/apk/release/app-release-unsigned.apk
tools/emulator-test.sh old.apk $APK   # all tests, about three minutes
tools/emulator-test.sh $APK reboot    # one test; only `update` needs the old APK
```

**It removes the app and its data from the emulator.** With more than one
device on adb, set `ANDROID_SERIAL`. The release key is only in the release
workflow, so the script signs both APKs again with a throw-away key. When a
test fails, the logs and a picture of the screen are in `build/emulator-test/`.
Exit code 1: a test failed. Exit code 3: no result, because the emulator or the
receiver is not there, or ended during a test; this says nothing about the app.

CI runs it (Android 15) on `main` and on each pull request that changes the
app, its build or these scripts. By hand, on any branch:
`gh workflow run emulator.yml --ref BRANCH` (another Android: `-f api=LEVEL`).

Not tested: a real phone (its battery rules, sleep, a vendor's own Android),
other Android versions, `https`, log records, OpAMP, managed configurations,
Shizuku, battery save mode, a slow or broken receiver, and a network that goes
off in the middle of a send.

## Self-update

`tools/self-update-test.sh` tests `self_update`: the app itself finds, downloads and
installs a newer version. A small server on this computer is in place of GitHub:

| Part | What must be true |
|---|---|
| What is wrong changes nothing | No server, no JSON, an older or the same version, a wrong checksum, an APK of another version or with another signing key: the old version runs on, and the app says why, also after a tap on its button. After three downloads there is a pause. When the release is there no more, the app forgets it |
| `notify` | One notification for one version |
| A phone that refuses | The script gives the app the answer of HyperOS on Xiaomi phones to an install without a question. On Android 12+ the app lets Android ask, without a new download. When this is refused too (on older versions at once), one notification for the release page |
| Without "Install unknown apps" | A notification waits for a tap. When the user removes it, the next check shows it again, without a new download. The mode `off` takes it away, and so does a release that is there no more |
| A reboot while it waits | The next check downloads the version again and shows the notification again, and the system process of Android does not crash. When the setting is allowed later, the next check installs the version, on Android 8 to 11 after the taps. Only Android 11 needs a new download for this, because it ends the app when the setting changes |
| The update | From the old to the new version: without a tap on Android 12+, else with a tap on the notification and on Android's question. Then the same checks as in `update` above |

It needs the same as above, Python 3, and an old version that asks this computer:

```bash
APK=app/build/outputs/apk/release/app-release-unsigned.apk
./gradlew :app:assembleRelease -PversionName=98.0.0 -PupdateUrl=http://10.0.2.2:8480/latest && cp $APK self-update-old.apk
./gradlew :app:assembleRelease -PversionName=99.0.0
tools/self-update-test.sh self-update-old.apk $APK   # about four minutes
```

`updateUrl` is only for this test: a build without it uses the address of the GitHub
API. For another port, change it there and set `UPDATE_PORT`. CI runs this test after the others.

On 2026-12-29 all parts passed on emulators with Android 9, 11, 12, 15 and 16, and on 2027-01-02 also the new one about
a phone that refuses, with Android 11, 12, 15 and 16. CI has only Android 15, so the taps
of Android 8 to 11 are tested only when somebody starts the script there. By hand, on some of them:

- A build of version 0.6.0 with a throw-away key found v0.7.0 on GitHub and downloaded it, the checksum was right,
  and Android refused it because of the key.
- When the app is killed in the middle of a download, the next check starts again.
- **Stop** takes the notification away, and ends an update that the button started.
- With no network at all, the button says why there is no update.
- With a build that answers each install without a question as HyperOS does: the question came at once, a tap installed
  the version, and the next version went straight to the question (Android 15 and 16, 2027-01-02).

Not tested: a real phone, also if HyperOS installs the update after the question, the limits for a metered network, a
low battery and low storage (the test starts the job by hand, and Android then skips them), an update from GitHub that
Android accepts, a device admin that forbids the install of apps, and a full disk.

## In the release workflow

The release workflow runs only the update test, with the real signed APKs:
`tools/update-test.sh OLD.apk NEW.apk`. The first update test, below, was done
by hand.

## v0.1.0 to v0.2.0, 2026-12-26

Emulator, Android 15 (API 35, x86_64). Receiver: a throw-away VictoriaMetrics
container. Both APKs are debug builds with the same key: the tag `v0.1.0`, and
the code of v0.2.0 built with `-PversionName=0.2.0`. The release APKs were not
used, as the release key is not on the test computer.

Steps:

1. Install v0.1.0, import a config over adb (endpoint, one header, `device.id`,
   one attribute, all intervals 10 s, `wake_policy` `always`) and start.
2. Turn off Wi-Fi and mobile data for 24 s, so readings wait in the queue.
3. Install v0.2.0 over it with `adb install -r`, while the network is off.
4. Turn the network on, and wait until the queue is empty.

| Check | Result |
|---|---|
| Config file | The same (sha256) |
| Files that waited before the update | 2, all still there after it |
| Service | Running in the foreground again, without a tap |
| Queue after the network came back | Empty |
| `system.uptime` in the receiver | Points from both versions, largest gap 10.1 s, no time sent twice |

The same test with the two published APKs, on the same day, gave the same
result: nothing lost, largest gap 10.0 s.

On a real phone (Redmi Note 12S, HyperOS 2, Android 15), the update of the
published v0.1.0 to v0.2.0 kept the config and the service started by itself;
26 s between the last reading of the old version and the first of the new one.
Data that waits in the queue was not tested there.
