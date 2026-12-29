# Releases

[release-please](https://github.com/googleapis/release-please) makes the
version, the tag and the release notes from the titles of the merged pull
requests. The workflow is `.github/workflows/release.yml`.

## Make a release

1. **Read the release pull request.** It is open whenever `main` has something
   to release, and it updates itself. It holds the new version and the notes.
   To change a line, edit the title of that pull request before it is merged.
   After that, put this at the end of its description, and run the last run of
   the workflow on `main` again (or wait for the next merge):

   ```text
   BEGIN_COMMIT_OVERRIDE
   fix: the better text
   END_COMMIT_OVERRIDE
   ```
2. **Merge it.** This is the decision to release. The workflow then:
   - makes the tag `vX.Y.Z` and a draft release;
   - runs the unit tests, and builds the APK twice in two folders: both must be
     the same, byte for byte;
   - signs the APK in a job of its own;
   - installs it over the newest release on an emulator
     ([`tools/update-test.sh`](../tools/update-test.sh)): the config, the
     waiting data and the running service must be kept;
   - publishes the APK and its sha256 as a **pre-release**.
3. **Install it on a real phone**, over the version before it, and check that
   the data goes on.
4. **Make it the newest release:**
   `gh release edit vX.Y.Z --prerelease=false --latest`. From now on the
   [self-update](../README.md#self-update) of the app finds it.

Published releases are immutable: nobody can change the files or move the tag.

| Title of the pull request | Next version from 0.2.0 |
|---|---|
| `feat: ...` | 0.3.0 |
| `fix: ...`, `perf: ...` | 0.2.1 |
| `feat!: ...` (breaking) | 0.3.0 before 1.0, then the next major version |
| `docs`, `ci`, `test`, `build`, `refactor`, `chore` | no release |

`versionCode` = X·10000 + Y·100 + Z.

**Dry run:** `gh workflow run release.yml` builds, signs and tests `main` with
the last version, and publishes nothing. Do it after a change of the workflow.

**When a job fails,** the release stays a draft and nobody sees it.

- For a network problem: **Re-run failed jobs**. Never "Re-run all jobs": then
  release-please finds nothing to release, all other jobs are skipped, and the
  run is green.
- For anything else: fix it in a pull request, delete the draft, and release the
  next version. The tag of the failed one stays unused. The next notes start
  after that tag, so give the pull request of the repair an override block (see
  step 1) with all `feat:` and `fix:` lines of the failed version, and one for
  the repair. Without a `feat:` or `fix:` line there is no new version.

## Setup

Once per repository.

1. **GitHub environment `release`**, which only the branch `main` may use. It
   holds all secrets below, so a workflow on another branch cannot read them.
2. **Signing key**, as secrets of that environment:

   | Secret | What |
   |---|---|
   | `KEYSTORE_B64` | The keystore file, base64 (`base64 -w0 release.jks`) |
   | `KEYSTORE_PASSWORD` | Keystore password |
   | `KEY_ALIAS` | Key alias |
   | `KEY_PASSWORD` | Key password |

   `gh secret set NAME --env release` reads the value from stdin. The key is
   never in git (`*.jks` and `*.keystore` are in `.gitignore`). Keep a backup
   outside GitHub: with a lost key, users must uninstall the app before they
   can install a new version. The workflow refuses a key with another
   certificate than the one of the releases so far.
3. **GitHub App** with write access to contents and pull requests, installed on
   this repository: its client ID in the **repository** variable
   `RELEASE_APP_CLIENT_ID`, and a private key in the secret
   `RELEASE_APP_PRIVATE_KEY` of the environment. With the normal token of a
   workflow, CI would not run on the release pull request. Without the
   variable, the job `release-please` is skipped.
4. **Labels** `autorelease: pending` and `autorelease: tagged`. release-please
   finds its own pull request by them, and the App may not make labels.
5. **Squash merges** take the title of the pull request and no text:
   `gh api -X PATCH repos/OWNER/REPO -f squash_merge_commit_title=PR_TITLE -f squash_merge_commit_message=BLANK`.
   Otherwise a pull request with one commit takes the title of that commit.
6. **Rules:** `PR title` is a required check of `main`. Only the App may make
   tags `v*`, and nobody may move or delete them.
7. **Android developer verification:** the package name and the certificate of
   the releases are registered in the owner's Play Console (**Android developer
   verification** → **Package names**), also for an app that is not on Google
   Play. [From 2027](https://developer.android.com/developer-verification)
   certified phones install and update only registered apps without extra
   steps. A new signing key must be added there before the first release with
   it. Google then asks for an APK that is signed with the new key and holds a
   code from Google; the job in #123 made such an APK.

To make a key:

```bash
keytool -genkeypair -v -keystore release.jks -alias release \
  -keyalg RSA -keysize 4096 -validity 10000
```

A local signed build: set `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and
`KEY_PASSWORD` in the environment and run
`./gradlew :app:assembleRelease -PversionName=X.Y.Z`. Without `KEYSTORE_FILE`
the release APK is unsigned.

## Reproducible build

The same source gives the same APK, byte for byte, apart from the signature.
So anyone (and F-Droid or IzzyOnDroid) can check that a release APK was made
from the tagged source.

What makes it so:

- Fixed versions of all dependencies and plugins, and of Gradle itself
  (`gradle-wrapper.properties` has the `distributionSha256Sum`). Dependabot opens
  pull requests for new versions each week (`.github/dependabot.yml`). After an
  update of Gradle or a plugin, do a dry run (see above): it checks that two
  builds are still the same.
  - Their titles start with `build:`, which makes no release. If users need the
    update, for example for a security problem, change the title to `fix: ...`
    before the merge.
  - Update by hand, together, and test on an emulator: OkHttp, the OpenTelemetry
    libraries, and major versions of Gradle and the Android plugin. Libraries that
    others bring get no pull request, only a security alert.
- No dependency info block in the APK (`dependenciesInfo` is off in
  `app/build.gradle.kts`): it is encrypted with a Google key, so no one else
  could rebuild it.
- No git info in the APK (`vcsInfo` is off for release). Without it, a
  build from a folder with no `.git` gave a different
  `META-INF/version-control-info.textproto`.
- No build time or build path goes into the APK.

Checked on 2026-11-28: two clean `assembleRelease` builds of the same commit,
in two different folders, gave unsigned APKs with the same sha256. A rebuild
of v0.1.0 from a folder with no `.git` was the same as the released APK in
every file but `META-INF/version-control-info.textproto`.

To check a release (from v0.2.0 on; v0.1.0 was built before this was done):

```bash
git checkout vX.Y.Z
./gradlew :app:assembleRelease -PversionName=X.Y.Z   # JDK 17, no KEYSTORE_FILE
gh release download vX.Y.Z -R code6x/android-otel-device-agent -p '*.apk'
pip install apksigcopier   # it needs apksigner from the Android build-tools in PATH
apksigcopier compare --unsigned android-otel-device-agent-X.Y.Z.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk && echo same
```

`apksigcopier compare` copies the signature of the release APK onto your
build and checks that the result is the same file.
