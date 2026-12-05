# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.1.0] - 2026-12-04

### Changed

- **Minimum Kiosk Satellite version raised to 2026.12.2.** The
  plugin now uses the device owner access that release adds for
  plugins, and declares the `device.owner` capability, so the
  review screen before installing or updating shows a notice that
  the plugin can change Android settings. Kiosk Satellite older
  than 2026.12.2 cannot install this version.
- The plugin reaches the setting only through the Kiosk Satellite
  host API (`deviceOwnerState`, `readDeviceSetting`,
  `writeDeviceSetting`), which sets it with Kiosk Satellite's
  device owner admin. The previous design, which obtained an
  Android Context through reflection and called
  `DevicePolicyManager` directly, is removed.
- The setting is no longer watched with a change observer, because
  the host API has no change event. After the first 5 minutes
  (30-second re-checks, as before), the plugin now re-checks every
  minute, so a change is restored within about a minute instead of
  right away.

## [1.0.1] - 2026-12-03

### Fixed

- A restart of the plugin while the previous worker was still busy in
  a slow system call could let the old worker interfere with the new
  one, including turning the new one off. Each start is now fully
  retired before the next one begins, and a finished worker only ever
  tears down its own watcher and executor.
- A temporary failure while checking device-owner status, reading the
  setting, or writing it (most likely in the first moments after boot)
  was treated as permanent and left the plugin inactive. Temporary
  failures are now retried on the re-check cadence: a device-owner
  check that keeps failing is retried until it gives a clean answer,
  and a write that keeps failing is only given up on once it has been
  retried past the start window.
- If the change watcher ever stopped delivering after the first
  5 minutes, nothing checked the setting again. A safety-net check
  now runs once a day, and a failed read-back of the setting keeps
  the re-check cadence running instead of ending the worker.
- Restores are now rate limited to one write every 5 seconds (the
  restore at start is exempt), so something that turns the setting
  off repeatedly cannot make the plugin write and log at full speed.
- The CI build now compiles against the Android 24 platform, so the
  stated Android 7.0 (API 24) minimum is verified by the build rather
  than only by inspection.
- README corrections: a paragraph wrongly stating that Kiosk
  Satellite cannot become device owner on stock Meta Portal devices
  was removed, the Portal Mini is named as an example device that
  turns wired debugging off at reboot, and the no-device-owner
  section now points readers with root or Shizuku to the Task
  Scheduler plugin.

## [1.0.0] - 2026-12-03

### Added

- First release. On devices where Kiosk Satellite is the device owner,
  the plugin keeps the wired Android debugging setting (`adb_enabled`)
  at 1: it re-asserts the setting on start, re-checks it every
  30 seconds for the first 5 minutes after start, and watches it for
  as long as it runs, restoring it whenever something turns it off.
- The state is published as the **Wired ADB keepalive status** text
  sensor and shown in the plugin status; every observed change and
  every restore is logged in the Kiosk Satellite log.
- On a device where Kiosk Satellite is not the device owner, the
  plugin keeps checking for the first 5 minutes after it starts; if
  Kiosk Satellite is still not the device owner then, it logs why,
  reports `not device owner` in its status and text sensor, and does
  nothing else.
