# Security

## Report a vulnerability

Please report it in private, not in a public issue:

1. Open the [Security tab](https://github.com/code6x/android-otel-device-agent/security)
   of this repository.
2. Press **Report a vulnerability**
   ([direct link](https://github.com/code6x/android-otel-device-agent/security/advisories/new)).

GitHub keeps the report private. Please give:

- the app version (Android's App info screen of the app) or the commit, the
  phone model and the Android version;
- what an attacker can do, and what they need for it (for example another app
  on the phone, or the same network);
- the steps to repeat it, if you have them.

Do not put real tokens, header values or the address of your receiver in the
report. Use example values.

This is a small project, so there is no promised answer time and no bug bounty.

## Root

The app can run the commands of its shell collectors as root (`su`). What limits it:

- It is off by default, and so are the shell collectors.
- Only the local config of the phone turns it on: the app screen, a config file that
  the user imports, or `adb`. Managed configurations and OpAMP cannot set
  `shell.access`. The root manager of the phone must allow it too.
- Only a few fixed commands run as root; they only read. They are listed in the
  [README](README.md#shell-collectors-optional), and in the code in `ShellCommand`
  (`collect/Shell.kt`). No text from a config, a server or the phone gets into a command line.
- When it is on, managed configurations and OpAMP can still turn the shell collectors on
  and off and change their interval, as with Shizuku. So they can choose when and which of these
  fixed commands run, but no other command.

A way to run another command as root through this app, or to turn root on from a remote
config, is a vulnerability: please report it as above.

## Which versions get fixes

The newest [release](https://github.com/code6x/android-otel-device-agent/releases)
and `main`. A fix comes in a new release; older releases do not get one.
