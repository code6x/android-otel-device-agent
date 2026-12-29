# android-otel-device-agent: rules for agents

An Android app (Kotlin) that reads device health (battery, power, boot,
network, memory and storage, thermal) and sends it over OTLP/HTTP to any
OTLP receiver. What it does for users is in `README.md`.

## Privacy: this repository is public

- Never add the real host name, domain name or endpoint URL of a private
  setup, an IP address, a MAC address, a VPN, Wi-Fi or tailnet name, a device
  id, a serial number, a secret (token, password, key, private header value),
  a user-assigned device name, a private name of a person, household or
  company, a private file path, or
  the name, issue or link of a private repository. This holds for code,
  tests, docs, commits, branch names, PRs, issues and comments. Public links
  (this repo, its releases, upstream docs) and standard protocol values are
  fine. So are `localhost`, `127.0.0.1`, `0.0.0.0` and the emulator's
  address for the host computer (`10.0.2.2`).
- Use example values: `HOST`, `example.com`, IP addresses from the
  documentation range `192.0.2.0/24`, device ids like `test-device`.
- Results of runs on a real phone go into docs, PRs and issues without its
  endpoint, device id or serial: counts, percentages, the phone model, the
  Android and app versions and redacted log lines are fine.
- Settings that carry data (endpoint, headers, tokens) come from the config
  file, managed configurations or OpAMP, never from the repo.
  `tools/vm_report.py` takes its URL as an argument for the same reason.

## Code map

- `app/src/main/java/dev/code6x/otelagent/`: the service (`AgentService.kt`),
  the screen (`MainActivity.kt`), the setup checklist (`Setup.kt`), OpAMP
  (`OpampAgent.kt`), the self-update (`SelfUpdate.kt`, `UpdateSource.kt`,
  `UpdateJob.kt`, `Updater.kt`).
  - `collect/`: one collector per area; the shell collectors with their parsers,
    fixed commands (`Shell.kt`) and two ways to run them (Shizuku, root).
  - `config/`: config shape, layers (defaults, file, managed, OpAMP), loader.
  - `export/`: OTLP encoding, the disk queue (`FileQueue.kt`), the sender.
- `app/src/test/`: unit tests (JVM); shell output fixtures in `resources/shell`.
- `tools/testowner/`: a small test device owner for managed configurations.
- `docs/`: metrics reference (`metrics.md`), test reports, release, spike.
  `tools/grafana.py` writes the dashboards and alert rules in `docs/grafana/`.
- `spike/`: the code of the first spike (see `docs/spike.md`).

## How to work

- Each change starts from a GitHub issue. Make the smallest change that meets
  its "Done when". One change per pull request.
- Before you push, run what CI runs (JDK 17, Android SDK):
  `./gradlew :app:testDebugUnitTest`, `./gradlew :app:assembleDebug`,
  `./gradlew :app:lintVitalRelease`.
- Add or change unit tests for the code you change. Test on an emulator first:
  `tools/emulator-test.sh` ([how to run it](docs/update-tests.md)).
- A new metric goes into `docs/metrics.md` (unit, type, attributes, collector,
  source). A new config key goes into the config table in `README.md`.
- The title of a pull request starts with a type (`feat:`, `fix:`, `docs:`,
  `ci:` and so on; `!` for a breaking change). It makes the next version and,
  for `feat` and `fix`, a line in the release notes: write it for users.
- Releases: `docs/release.md`. The signing key is never in git. Never edit the
  version or `CHANGELOG.md` by hand, and never merge the release pull request
  without the owner's OK.
- Never log or show a token, a header value or a full endpoint with
  credentials.
- Plain, simple English in docs, messages and commits.
