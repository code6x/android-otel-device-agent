# Update tests

Does an update keep the config, the waiting data and the running service?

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

Not tested here: a real phone.
