# Contributing

Thank you for helping. Bug reports, phone reports and pull requests are welcome.

## Report a bug or a phone

Use the issue templates. Please give:

- the phone model, the Android version and the app version (Android's App info
  screen of the app);
- what you expected and what happened;
- the config you use, **without** tokens, header values or private endpoints;
- logcat lines if you have them: `adb logcat -s OtelAgent`.

Do not post secrets, tokens or the address of your own receiver in an issue.

A phone that drops readings (gaps in the data) is useful to know. Say which
setup checklist items are done (README, "Setup checklist").

A security problem does not go in a public issue: see [SECURITY.md](SECURITY.md).

## Build and test

You need JDK 17 and the Android SDK (compileSdk 36).

```bash
./gradlew :app:testDebugUnitTest   # unit tests
./gradlew :app:assembleDebug       # debug APK
./gradlew :app:lintVitalRelease    # lint, as in CI
```

CI runs the same three commands on every pull request.

Test on an emulator first. `tools/emulator-test.sh` tests the screen, a bad
config, no network, an update and a reboot; CI runs it when the app changes
([how to run it](docs/update-tests.md)). The README shows how to test managed
configurations and OpAMP on an emulator.

## Pull requests

- One change per pull request. Small is better.
- The title starts with a type: `feat: ...` for something new, `fix: ...` for a
  repair, or `docs`, `ci`, `test`, `build`, `refactor`, `perf`, `chore`. It
  becomes a line in the release notes, so write it for users of the app.
- Add or change unit tests for the code you change.
- A new metric: add it to [`docs/metrics.md`](docs/metrics.md) with its unit,
  type, attributes, collector and source.
- A new config key: add it to the config table in the README.
- Use plain, simple English in docs and messages.

## How this project is made

AI agents write most of the code, and other agents review it. A person decides
what is built and what is released, and answers for it.

### AI tools

You may use AI tools too. You answer for what you send:

- understand the change, so that you can explain it;
- run it: build it, run the tests, and try it on an emulator first;
- keep it small;
- when a tool wrote a big part, say in the pull request which tool.

## License

By sending a pull request you agree that your change is under the
[Apache-2.0](LICENSE) license of this project. The pull request form has one
box about the license: tick it when you wrote the change, or may send it under
this license. There is nothing to sign.
