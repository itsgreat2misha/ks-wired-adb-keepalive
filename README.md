# Wired ADB Keepalive for Kiosk Satellite

Keep wired Android debugging (`adb_enabled`) turned on, on kiosks where
Kiosk Satellite is the device owner.

Some devices turn wired debugging off again, for example around a
reboot. The Portal Mini is one such device: it does not keep wired
ADB turned on after a reboot. When that happens the kiosk stays
unreachable over a USB ADB connection until someone turns debugging
back on in the device settings.
This plugin turns it back on for you. It checks the setting when it
starts, keeps re-checking it every 30 seconds for the first 5 minutes,
and also watches the setting for as long as it runs, so a change at
any later time is restored right away. Both are needed: the watcher
only sees changes that happen while it is watching, so the re-checks
cover the start-up period, when a device may turn the setting off
before the plugin has started or before the watcher is in place.

## Requirements

- **Kiosk Satellite must be the device owner** on the device. This is a
  hard requirement, not a recommendation: the plugin sets the setting
  through Kiosk Satellite's device-owner privileges, and without them
  Android refuses the call. If Kiosk Satellite is not the device owner
  when the plugin starts, the plugin keeps checking for the first
  5 minutes (device owner is sometimes granted during that time, for
  example while a device is being set up). If it is still not the
  device owner after that, the plugin logs why, reports
  `not device owner` in its status and text sensor, and does nothing
  else.
- Kiosk Satellite 2026.10.40 or newer.
- Android 7.0 (API 24) or newer.

Setting a device owner is part of setting a device up, before
accounts are added; the steps are device-specific and are not covered
here. To check whether Kiosk Satellite already is the device owner on
your device, install this plugin and read its status (see
[Troubleshooting](#troubleshooting)): it reports `not device owner`
when it is not.

## Installation

> **Before you install:** this plugin keeps Android debugging
> permanently on. Debugging is a privileged access path to the device —
> read [Security](#security) first, and only install this plugin on
> devices where you accept that tradeoff.

Open this page on the kiosk itself and use the button below to open
this plugin in your Kiosk Satellite, where you review it and choose
**Trust and install**. If you are reading this on another device, use
the manual steps instead:

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=itsgreat2misha/ks-wired-adb-keepalive)

Then enable **Wired ADB Keepalive** from its entry row. There is
nothing to configure. On the review screen, the only capability the
plugin declares is `entities`, which it uses for its one status
sensor; it declares no network or command capability.

### Check it works

1. In the device's settings, turn Android debugging off.
2. Wait a few seconds.
3. The plugin restores it: debugging is on again, and the plugin
   status in Plugin Manager reads `Wired ADB keepalive on:
   re-asserted adb_enabled=1.`

If instead the status reads `not device owner`, Kiosk Satellite is
not the device owner on this device and the plugin cannot work there
(see [Requirements](#requirements)).

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on
   **Enable Plugins**.
2. Choose **Add plugin**, paste
   `https://github.com/itsgreat2misha/ks-wired-adb-keepalive` and
   choose **Preview**.
3. Review the plugin and choose **Trust and install**.
4. Enable **Wired ADB Keepalive** from its entry row.

For local testing only, **Plugin Manager > Developer Tools > Install
from ZIP** accepts the ZIP built by `python3 tools/build.py`.

## Upgrading and uninstalling

To upgrade, install the newer release the same way, over the top of
the installed one; the plugin stays enabled. The version you have is
shown on the plugin's entry in Plugin Manager. This plugin has no
settings, so there is nothing to carry over or lose. Kiosk Satellite
does not update plugins by itself: check this repository's releases
when you want a newer version.

To stop the plugin temporarily, disable it from its entry row in
Plugin Manager; there is no pause or schedule setting. To uninstall
it, open its entry in **Settings > Plugin Manager** and choose the
remove option.

Uninstalling stops the plugin from restoring the setting.
Uninstalling does not turn debugging off by itself; the setting stays
at whatever value it has at that moment, so turn debugging off in the
device settings yourself if you want it off.

Earlier proof-of-concept builds of this plugin used a different plugin
ID (`kiosk-adb-keepalive`). A different ID is a different plugin to
Kiosk Satellite: uninstall the old one first, then install this one.
There is no migration, and nothing is lost — the plugin has no
settings.

## Settings and data

This plugin has no settings and no commands. It collects no data and
has no network code of its own; Kiosk Satellite may forward its text
sensor to Home Assistant when the kiosk is connected to one. Its only
outputs are its plugin status, one text sensor, and log lines in the
Kiosk Satellite log, all on the device itself. The text sensor,
**Wired ADB keepalive status**, is a plugin reading shown by Kiosk
Satellite (and sent to Home Assistant as a text sensor when the kiosk
is connected to one). Its values are `adb_enabled=1` when the setting
is on, `adb_enabled=0` after a restore attempt that did not take,
`not device owner`, or `setGlobalSetting failed`. Failure states that
occur before the first successful check (for example a missing
Context or a failed device-owner check) appear in the plugin status
and the log only, not in the sensor.

## How it works

When the plugin starts it checks that Kiosk Satellite is the device
owner (and keeps checking for the first 5 minutes if it is not yet).
Once it is, the plugin:

1. Reads `adb_enabled` and, if it is not 1, sets it to 1 through
   `DevicePolicyManager.setGlobalSetting` with Kiosk Satellite's admin
   component, then reads it back to confirm.
2. Re-checks every 30 seconds for the first 5 minutes, because some
   devices turn the setting off around boot, possibly after the plugin
   has already started.
3. Keeps watching the setting for as long as it runs. A change wakes
   the plugin's worker immediately, and the setting is restored right
   away, without waiting for the next 30-second re-check. As a safety
   net in case a change is ever missed, a re-check also runs once a
   day. Restores after the start restore are rate limited to one
   write every 5 seconds, so something that turns the setting off
   repeatedly cannot make the plugin write and log at full speed.

Every observed change and every restore is logged with the elapsed
time since the plugin started. The state is also published as the
**Wired ADB keepalive status** text sensor and shown in the plugin
status.

If Android refuses the `setGlobalSetting` call because Kiosk
Satellite is not the device owner, the plugin logs the reason and
does not retry the call: that condition does not fix itself. A
temporary failure (for example a system service that is not ready
yet just after boot) is retried on the re-check cadence during the
first 5 minutes; if it is still failing after that, the plugin logs
it and stops. Restarting the plugin (or Kiosk Satellite) checks
again.

One implementation detail worth knowing: to reach the device-policy
service the plugin needs an Android `Context`. The Kiosk Satellite
plugin SDK does not hand plugins one, so the plugin looks up Kiosk
Satellite's own application object through an internal Android class
(`ActivityThread`). That internal is not a public Android API, and a
future Android version could restrict it. If the lookup ever fails,
the plugin logs `NO_CONTEXT` and does nothing.

## What it does not do

- **It does not enable wireless (network) ADB.** It restores the
  `adb_enabled` flag only. Wireless ADB also needs the device's ADB
  TCP port property to be set, which is a separate, provisioning-time
  property this plugin does not touch. A device can have the flag on
  and still not listen for ADB over the network.
- **It does not bypass the ADB host authorization prompt.** The first
  connection from a new computer still needs the usual on-device
  approval; the plugin only keeps the on/off flag on.
- **It does not work without device owner.** There is no root or
  Shizuku fallback in this plugin. If you have root or Shizuku
  already, use the [Task Scheduler](https://github.com/itsgreat2misha/ks-task-scheduler)
  plugin instead, which can run the command that turns this setting
  on through root or Shizuku.

## Security

Keeping Android debugging on is a deliberate, persistent security
tradeoff, and it is the whole point of this plugin: a computer that
has been authorized for ADB access to a kiosk running it keeps
working across reboots and across the platform's own attempts to turn
debugging off, because the on/off flag is always restored. A computer
that was never authorized gains nothing: the first connection still
needs the on-device approval, and revoking a computer's authorization
in the Android settings still works, because the plugin restores only
the on/off flag, never an authorization. Install it only on devices
where you want debugging to stay on and where physical access to the
device is already controlled.

The plugin itself runs no commands, opens no network connections, and
stores nothing beyond its log lines and sensor state inside Kiosk
Satellite. See [SECURITY.md](SECURITY.md) for how to report a problem.

## Limitations

- Only the `adb_enabled` flag is restored. Anything else a device
  resets on reboot (including the ADB TCP port property behind
  wireless ADB) is out of scope.
- If a device turns the setting off and on again faster than a check
  can observe it, only the final value is seen and logged.
- The internal `Context` lookup described under How it works is the
  one mechanism available to a Kiosk Satellite plugin; on an Android
  version that blocks it, the plugin reports `NO_CONTEXT` and does
  nothing.
- Developed and tested on Android 10 with Kiosk Satellite 2026.12.1,
  on a device where Kiosk Satellite is the device owner. Other
  combinations meet the stated requirements but are untested.

## Troubleshooting

Check the plugin's status in Plugin Manager, its **Wired ADB
keepalive status** text sensor, or the `plugin:wired-adb-keepalive`
lines in the Kiosk Satellite log:

- **`not device owner`** — Kiosk Satellite is not the device owner on
  this device, so the plugin cannot set the setting. The plugin can
  only work where Kiosk Satellite can be made the device owner,
  which is a device-setup step (see [Requirements](#requirements)).
- **`setGlobalSetting failed`** — Android refused the device-owner
  call. The plugin does not retry; check that Kiosk Satellite is still
  the device owner, then restart the plugin by disabling and
  re-enabling it from its entry row in Plugin Manager.
- **`NO_CONTEXT` in the log** — the internal `Context` lookup failed
  on this Android version. The plugin does nothing in that state;
  please open an issue with your Android and Kiosk Satellite versions.
- **Debugging is on but wireless ADB does not connect** — expected on
  devices where the ADB TCP port property is not set persistently.
  That is outside this plugin's scope (see What it does not do).

## Building

The build is script-driven (Python + `javac` + `d8`), not Gradle, and
the repository is self-contained: the Kiosk Satellite plugin SDK is
bundled under `sdk/` and the tooling under `tools/`. You need a JDK
(17 or newer) and an Android SDK with a platform and build-tools
installed, pointed to by `ANDROID_HOME` (and `JAVA_HOME` if your JDK
is not on `PATH`).

```sh
python3 tools/test.py                          # unit tests
python3 tools/build.py --android-platform 35   # package into dist/
```

The version lives in one place, `kiosk-satellite-plugin.json`, and
the release tag matches it. Releases are built by GitHub Actions; the
ZIP, its `.sha256` and the manifest are attached to the GitHub release
by the workflow.

## License

Apache-2.0. See [LICENSE](LICENSE). The bundled plugin SDK under
`sdk/` is also Apache-2.0, from the Kiosk Satellite project, and keeps
its own license headers.
