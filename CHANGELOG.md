# Changelog

## [0.3.0](https://github.com/code6x/android-otel-device-agent/compare/v0.2.0...v0.3.0) (2026-12-26)


### New

* battery save mode, on by default: read every 15 minutes at 20 % battery or less, or with Battery Saver on ([#52](https://github.com/code6x/android-otel-device-agent/issues/52)) ([5b2289a](https://github.com/code6x/android-otel-device-agent/commit/5b2289aa974d8ac75729d229e8a7cea58b0e8739))
* log record with the reason why Android stopped the app ([#48](https://github.com/code6x/android-otel-device-agent/issues/48)) ([d145ca5](https://github.com/code6x/android-otel-device-agent/commit/d145ca5c9ac5575aa052bbdb3dd00091ff7ee362))
* restart the service when Android stopped it ([#50](https://github.com/code6x/android-otel-device-agent/issues/50)) ([38fdbdd](https://github.com/code6x/android-otel-device-agent/commit/38fdbddfbf673088a8d191d4e91b0175e32b48cc))
* send with gzip (exporter.compression) ([#45](https://github.com/code6x/android-otel-device-agent/issues/45)) ([e52136f](https://github.com/code6x/android-otel-device-agent/commit/e52136f6423c02b616b010ce56c7e201719b82dd)), refs [#22](https://github.com/code6x/android-otel-device-agent/issues/22)


### Fixed

* show the Start/Stop button on Android 15 ([#51](https://github.com/code6x/android-otel-device-agent/issues/51)) ([cc2aa06](https://github.com/code6x/android-otel-device-agent/commit/cc2aa06dff0f9aef5485c5864d9ee1593255ff85))
