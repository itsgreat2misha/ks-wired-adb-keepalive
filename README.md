# Wired ADB Keepalive for Kiosk Satellite

Keep wired Android debugging (`adb_enabled`) turned on, on kiosks where
Kiosk Satellite is the device owner.

Some devices turn wired debugging off again, for example around a
reboot. The Portal Mini is one such device: it does not keep wired
ADB turned on after a reboot. When that happens the kiosk stays
unreachable over a USB ADB connection until someone turns debugging
back on in the device settings.
This plugin turns it back on for you. It checks the setting when it
starts, keeps re-checking it every 30 seconds for the first 5 minutes
(a device may turn the setting off around boot, possibly before the
plugin has started), and then every minute for as long as it runs, so
a change at any later time is restored within about a minute.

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
- Kiosk Satellite 2026.12.2 or newer. The plugin uses the device
  owner access that release adds for plugins, and declares the
  `device.owner` capability, so the review screen before installing
  or updating shows a notice that the plugin can change Android
  settings.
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

Wired ADB Keepalive is listed in the Community Plugins catalog, and
that is the normal way to install it:

1. In Kiosk Satellite, open **Settings > Plugin Manager**.
2. Open the **Community Plugins** list and find **Wired ADB
   Keepalive**.
3. Open its entry, review the plugin, and install it from there.
4. Enable **Wired ADB Keepalive** from its entry row. There is
   nothing to configure.

On the review screen, the plugin declares two capabilities:
`device.owner`, which is how it sets the setting through Kiosk
Satellite's device owner admin (the review screen shows a notice
that the plugin can change Android settings), and `entities`, which
it uses for its one status sensor. It declares no network or command
capability.

If you are not using the catalog, for example on a Kiosk Satellite
version without the catalog or when installing a specific release,
you can install from this repository instead. Open this page on the
kiosk itself and use the button below to open this plugin in your
Kiosk Satellite, where you review it and choose **Trust and
install**. If you are reading this on another device, use the
manual steps below instead:

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=itsgreat2misha/ks-wired-adb-keepalive)

### Check it works

1. In the device's settings, turn Android debugging off.
2. Wait up to about a minute (the plugin re-checks every 30 seconds
   in the first 5 minutes after it starts, and every minute after
   that).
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
`not device owner`, or `write failed`. Failure states that occur
before the first successful check (for example a failed device-owner
check) appear in the plugin status and the log only, not in the
sensor.

## How it works

When the plugin starts it asks Kiosk Satellite, through the plugin
host API, whether Kiosk Satellite is the device owner (and keeps
asking for the first 5 minutes if it is not yet). Once it is, the
plugin:

1. Reads `adb_enabled` through the host API and, if it is not 1,
   writes it back to 1 through the host API, which sets it with
   Kiosk Satellite's device owner admin, then reads it back to
   confirm. Kiosk Satellite writes each change the plugin makes to
   the plugin's log itself.
2. Re-checks every 30 seconds for the first 5 minutes, because some
   devices turn the setting off around boot, possibly after the
   plugin has already started.
3. Keeps re-checking every minute for as long as it runs. The host
   API has no change event for settings, so polling is how the
   plugin watches: a change is restored at the next re-check, within
   about a minute. Restores after the start restore are rate limited
   to one write every 5 seconds, so something that turns the setting
   off repeatedly cannot make the plugin write and log at full speed.

Every observed change and every restore is logged with the elapsed
time since the plugin started. The state is also published as the
**Wired ADB keepalive status** text sensor and shown in the plugin
status.

If Kiosk Satellite is not the device owner, a write is refused and
the plugin logs the reason and does not retry the write: that
condition does not fix itself. A temporary failure (for example a
system service that is not ready yet just after boot) is retried on
the re-check cadence; a write that is still failing after the first
5 minutes, across at least one full re-check interval, is logged
and given up on. Restarting the plugin (or Kiosk Satellite) checks
again.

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
  can observe it, only the final value is seen and logged. A change
  is restored at the next re-check, so up to about a minute can pass
  with debugging off (up to 30 seconds in the first 5 minutes after
  the plugin starts).
- Developed and tested on Android 10 with Kiosk Satellite 2026.12.2,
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
- **`write failed`** — Android refused the setting write through
  Kiosk Satellite's device owner admin. The plugin does not retry;
  check that Kiosk Satellite is still the device owner, then restart
  the plugin by disabling and re-enabling it from its entry row in
  Plugin Manager.
- **`READ_REFUSED` in the log** — Android refused to show the
  setting to Kiosk Satellite, so the plugin could not check it. The
  plugin stops and reports this in its status instead of retrying
  in silence.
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
