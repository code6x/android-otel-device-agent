# Changelog

## [0.10.1](https://github.com/code6x/android-otel-device-agent/compare/v0.10.0...v0.10.1) (2027-01-02)


### Fixed

* self-update asks for your OK on phones that refuse a silent install ([#146](https://github.com/code6x/android-otel-device-agent/issues/146)) ([945ea8e](https://github.com/code6x/android-otel-device-agent/commit/945ea8ef68ab07645497ffad13f8fc4f19dbffaa))

## [0.10.0](https://github.com/code6x/android-otel-device-agent/compare/v0.9.0...v0.10.0) (2026-12-31)


### New

* a metric says why battery save mode is on ([#139](https://github.com/code6x/android-otel-device-agent/issues/139)) ([5e74a0b](https://github.com/code6x/android-otel-device-agent/commit/5e74a0b325a74752921d86e734ba2462cc13d58f))
* fewer connections to an OpAMP server on battery ([#141](https://github.com/code6x/android-otel-device-agent/issues/141)) ([4791e67](https://github.com/code6x/android-otel-device-agent/commit/4791e67345838495171aa4d96a40ef63f159353e))

## [0.9.0](https://github.com/code6x/android-otel-device-agent/compare/v0.8.1...v0.9.0) (2026-12-31)


### New

* the app can log in at an OpAMP server ([#136](https://github.com/code6x/android-otel-device-agent/issues/136)) ([1e71bcb](https://github.com/code6x/android-otel-device-agent/commit/1e71bcbf0b29dfe19239e935fa4cf82ad4a1b995))


### Fixed

* a device without a battery no longer reports 0 % and can update itself ([#129](https://github.com/code6x/android-otel-device-agent/issues/129)) ([6ebb5fc](https://github.com/code6x/android-otel-device-agent/commit/6ebb5fc56f09bc7adc4ee77a3a6362b0b2176107))
* a login is not sent to another server when an address holds a backslash ([#135](https://github.com/code6x/android-otel-device-agent/issues/135)) ([cd76070](https://github.com/code6x/android-otel-device-agent/commit/cd760703df802a06ab5c993b9664c852da6e6e3b))
* values after a start of a device without a clock battery have the right date ([#133](https://github.com/code6x/android-otel-device-agent/issues/133)) ([addaeca](https://github.com/code6x/android-otel-device-agent/commit/addaeca878ffb17a67962f3c39c75c83dd2d0e6b))

## [0.8.1](https://github.com/code6x/android-otel-device-agent/compare/v0.8.0...v0.8.1) (2026-12-29)


### Fixed

* try less often while the receiver cannot be reached ([#126](https://github.com/code6x/android-otel-device-agent/issues/126)) ([a498899](https://github.com/code6x/android-otel-device-agent/commit/a498899bd94b65e1e3869d11e769af9243198d0a))

## [0.8.0](https://github.com/code6x/android-otel-device-agent/compare/v0.7.0...v0.8.0) (2026-12-29)


### New

* collector battery_capacity: how much charge the battery can still hold (off by default) ([#112](https://github.com/code6x/android-otel-device-agent/issues/112)) ([ddc10e2](https://github.com/code6x/android-otel-device-agent/commit/ddc10e23e6fe014930218a5a1901fa4287407572))
* self-update from GitHub Releases (off by default) ([#118](https://github.com/code6x/android-otel-device-agent/issues/118)) ([b0b4265](https://github.com/code6x/android-otel-device-agent/commit/b0b4265140c05e20b6d69fab9df3eb22889097f4))

## [0.7.0](https://github.com/code6x/android-otel-device-agent/compare/v0.6.0...v0.7.0) (2026-12-26)


### New

* collector environment: light, air pressure, temperature and humidity (off by default) ([#107](https://github.com/code6x/android-otel-device-agent/issues/107)) ([bd35596](https://github.com/code6x/android-otel-device-agent/commit/bd35596548bc3c351d7453d1ad51e2387971e872))
* collector motion: how often the phone was moved (off by default) ([#108](https://github.com/code6x/android-otel-device-agent/issues/108)) ([a2945c7](https://github.com/code6x/android-otel-device-agent/commit/a2945c7ef503890ff29d5b093d37e4502f50e18e))
* location, passive or active (off by default) ([#100](https://github.com/code6x/android-otel-device-agent/issues/100)) ([4815560](https://github.com/code6x/android-otel-device-agent/commit/48155606c317580b0ff7288484c6a8cd3722e6e5))
* location: a new position soon after the phone has moved ([#103](https://github.com/code6x/android-otel-device-agent/issues/103)) ([5c7b351](https://github.com/code6x/android-otel-device-agent/commit/5c7b35167f44fbb7310bebb46ca09ecd84b60df9))


### Fixed

* a loose cable on a low battery no longer gives a full reading for each change ([#95](https://github.com/code6x/android-otel-device-agent/issues/95)) ([7dfd662](https://github.com/code6x/android-otel-device-agent/commit/7dfd662eae62f2bfebec458bf2762762ff74f7fd))
* a send always ends, also when the receiver stops reading ([#97](https://github.com/code6x/android-otel-device-agent/issues/97)) ([e1d1af3](https://github.com/code6x/android-otel-device-agent/commit/e1d1af3f48a7f44caf154bdfee68e61763bfd5aa))
* slow collectors no longer make the time between readings longer ([#106](https://github.com/code6x/android-otel-device-agent/issues/106)) ([097ac07](https://github.com/code6x/android-otel-device-agent/commit/097ac073255dfb6e5e8e088d09f113ce089ddfa8))

## [0.6.0](https://github.com/code6x/android-otel-device-agent/compare/v0.5.0...v0.6.0) (2026-12-26)


### New

* a reading at once when the charger is connected or taken off ([#85](https://github.com/code6x/android-otel-device-agent/issues/85)) ([f15c642](https://github.com/code6x/android-otel-device-agent/commit/f15c6422b731ca41e04ee8d9d8b4b5f86e6d4e8d))
* readings that wait go out together in one request ([#80](https://github.com/code6x/android-otel-device-agent/issues/80)) ([de8f840](https://github.com/code6x/android-otel-device-agent/commit/de8f8400320538e015c6b5a3eeb525c23215ede6))

## [0.5.0](https://github.com/code6x/android-otel-device-agent/compare/v0.4.1...v0.5.0) (2026-12-26)


### New

* battery charge that chosen apps used ([#75](https://github.com/code6x/android-otel-device-agent/issues/75)) ([fad484b](https://github.com/code6x/android-otel-device-agent/commit/fad484bd6ebadbaf96fc4194d17e8a4c6890f17a))
* count how often and why chosen apps end, for example crashes ([#73](https://github.com/code6x/android-otel-device-agent/issues/73)) ([ba4206f](https://github.com/code6x/android-otel-device-agent/commit/ba4206fbdaf31293d7d61337fcfe7ffe3416d18d))
* CPU time and memory of chosen apps ([#74](https://github.com/code6x/android-otel-device-agent/issues/74)) ([d977442](https://github.com/code6x/android-otel-device-agent/commit/d977442befc312ff0768c0ced7297a16108f08ef))
* failed readings and failed sends of the app as metrics ([#78](https://github.com/code6x/android-otel-device-agent/issues/78)) ([569acfb](https://github.com/code6x/android-otel-device-agent/commit/569acfb9eac05bcda3aca58e0d17055958fc7f21))
* storage wear, all temperature zones and charger details, with root ([#77](https://github.com/code6x/android-otel-device-agent/issues/77)) ([ecb3098](https://github.com/code6x/android-otel-device-agent/commit/ecb30983d7479f416ba142d1a8eca90982df998e))


### Fixed

* a slow receiver no longer keeps the phone awake all the time ([#70](https://github.com/code6x/android-otel-device-agent/issues/70)) ([b31dd82](https://github.com/code6x/android-otel-device-agent/commit/b31dd82d1f79bedd2ac533450109d240ec439504))
* the OpAMP server gets the config status also after a time without network ([#71](https://github.com/code6x/android-otel-device-agent/issues/71)) ([3469a78](https://github.com/code6x/android-otel-device-agent/commit/3469a7844f09af82f6b5acc394e282b94d1cc8a3))

## [0.4.1](https://github.com/code6x/android-otel-device-agent/compare/v0.4.0...v0.4.1) (2026-12-26)


### Fixed

* a phone without a SIM sends no mobile signal strength ([#68](https://github.com/code6x/android-otel-device-agent/issues/68)) ([2d55dd9](https://github.com/code6x/android-otel-device-agent/commit/2d55dd93557563cabed372c60cd69884aa44a33f))

## [0.4.0](https://github.com/code6x/android-otel-device-agent/compare/v0.3.0...v0.4.0) (2026-12-26)


### New

* new metrics: network bytes, mobile signal and charge time left ([#59](https://github.com/code6x/android-otel-device-agent/issues/59)) ([a45ec69](https://github.com/code6x/android-otel-device-agent/commit/a45ec69f33d00deaea72eb261b81b8a30bf95fd0))
* root mode: on a rooted phone the shell collectors work without Shizuku ([#62](https://github.com/code6x/android-otel-device-agent/issues/62)) ([c704536](https://github.com/code6x/android-otel-device-agent/commit/c7045367d85ef678087425f0c5929a2d9103af7d))


### Fixed

* the app asks before it uses a config file that you pick ([#66](https://github.com/code6x/android-otel-device-agent/issues/66)) ([e70ec15](https://github.com/code6x/android-otel-device-agent/commit/e70ec15ecb33d95222847bdc7861a03c6feff882))
* the OpAMP server sees the right config status after a local change ([#55](https://github.com/code6x/android-otel-device-agent/issues/55)) ([6cf76f8](https://github.com/code6x/android-otel-device-agent/commit/6cf76f8fa6cd04969fca9b6dc141d4c03d261779))
* the screen keeps showing why an OpAMP config was refused ([#61](https://github.com/code6x/android-otel-device-agent/issues/61)) ([7bcf75b](https://github.com/code6x/android-otel-device-agent/commit/7bcf75b9c84300000e9d8cb01ce859a361f4656a))

## [0.3.0](https://github.com/code6x/android-otel-device-agent/compare/v0.2.0...v0.3.0) (2026-12-26)


### New

* battery save mode, on by default: read every 15 minutes at 20 % battery or less, or with Battery Saver on ([#52](https://github.com/code6x/android-otel-device-agent/issues/52)) ([5b2289a](https://github.com/code6x/android-otel-device-agent/commit/5b2289aa974d8ac75729d229e8a7cea58b0e8739))
* log record with the reason why Android stopped the app ([#48](https://github.com/code6x/android-otel-device-agent/issues/48)) ([d145ca5](https://github.com/code6x/android-otel-device-agent/commit/d145ca5c9ac5575aa052bbdb3dd00091ff7ee362))
* restart the service when Android stopped it ([#50](https://github.com/code6x/android-otel-device-agent/issues/50)) ([38fdbdd](https://github.com/code6x/android-otel-device-agent/commit/38fdbddfbf673088a8d191d4e91b0175e32b48cc))
* send with gzip (exporter.compression) ([#45](https://github.com/code6x/android-otel-device-agent/issues/45)) ([e52136f](https://github.com/code6x/android-otel-device-agent/commit/e52136f6423c02b616b010ce56c7e201719b82dd)), refs [#22](https://github.com/code6x/android-otel-device-agent/issues/22)


### Fixed

* show the Start/Stop button on Android 15 ([#51](https://github.com/code6x/android-otel-device-agent/issues/51)) ([cc2aa06](https://github.com/code6x/android-otel-device-agent/commit/cc2aa06dff0f9aef5485c5864d9ee1593255ff85))
