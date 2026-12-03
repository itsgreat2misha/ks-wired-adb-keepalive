# Security Policy

## Supported versions

Only the latest release is supported. Fixes ship in a new release;
there are no backports to older versions.

## Reporting a vulnerability

Please do not open a public issue for a security problem. Use
GitHub's private vulnerability reporting for this repository
(**Security > Report a vulnerability**) so the details stay private
until a fix is available.

Include what you can: the plugin version, your Kiosk Satellite
version, whether Kiosk Satellite is the device owner on the device,
and steps to reproduce. Remove any secrets from logs or screenshots
before sending them.

## Scope notes

This plugin's function is to keep Android debugging (`adb_enabled`)
turned on, on devices where Kiosk Satellite is the device owner. That
debugging stays on persistently is the feature, not a vulnerability —
the README's Security section describes the tradeoff. Reports that
the plugin restored the setting, on a device where Kiosk Satellite is
the device owner, are not vulnerabilities.

On a device where Kiosk Satellite is not the device owner, the
plugin only checks device-owner status, logs the result, and reports
it in its status and text sensor; it never writes the setting.
Problems in Kiosk Satellite itself should be reported to the Kiosk
Satellite project instead.
