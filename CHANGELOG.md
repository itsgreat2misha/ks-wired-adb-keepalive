# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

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
  plugin logs that once and does nothing.
