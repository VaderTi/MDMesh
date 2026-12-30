# Protocol versioning

`protocolVersion` is `MAJOR.MINOR` (semver-ish).

- **MINOR bump** = additive, backward-compatible: new optional fields, new capability keys,
  new command types, new enum members in open registries. Old peers ignore what they don't
  know. No coordinated deploy needed.
- **MAJOR bump** = breaking: removing/renaming a required field, changing a field's meaning,
  removing a command type. Requires a migration window where the server supports both majors.

## Compatibility rules (enforced, not aspirational)

1. **Device ignores unknown command `type`** → replies `status: "unsupported"`. Never crashes.
2. **Server ignores unknown fields** in capability matrices and results.
3. **Server gates on capability**: never sends a command whose `requiresCapability` is missing
   from the device's latest matrix. A device that can't do something simply never advertises it.
4. **Both sides tolerate a peer one MAJOR behind** during migration windows.

## Why this shape

This is the concrete form of the "evolvable / easy-to-migrate" requirement. Because Android
forces a permanent version treadmill (each OS release removes/limits an API), the agent's set
of real capabilities changes over time and across the fleet. Encoding capabilities in the
protocol — rather than assuming a fixed feature set — means a 3-year-old agent on Android 9
and a fresh agent on Android 16 talk to the same server without special-casing.

## History

From v0.6.0 on, one row per release. A release's wire changes all go in its row, as additions to its notes, and the
release cut freezes the row: the next release's first wire change adds the next row (and bumps `AgentProtocol.VERSION`
and the agent's `PROTOCOL_VERSION` with it). 1.12 is the v0.6.0 row; every 0.6.0 change appends to it. Before 0.6.0 each
change took its own number, so v0.5.0 has several rows. A patch release built from an older tag speaks that tag's
version; one cut from `main` would take the open row with it, and the next feature release would start the next one.

| version | release | notes |
|---------|---------|-------|
| 1.1 | v0.3.0 | config.apply command + device.configApply capability (additive) |
| 1.2 | v0.3.2 | config.apply `factoryReset` policy key + `factoryReset` policy capability (additive) |
| 1.3 | v0.3.3 | config.apply `safeBoot` policy key + `safeBoot` policy capability (additive; older agents report the key `unsupported`); check-in response `installIntegrity` and `resultsAccepted` (additive; absent `resultsAccepted` = all results taken) |
| 1.4 | v0.3.4 | config.apply / `device.locationMode` mode `off` + `locationOff` device capability (additive; older agents treat `off` as passive, so the server also drops locations reported for a "Do not track" configuration); config.apply `wifiRadio` policy key + `wifiRadio` policy capability (additive; older agents report it `unsupported`; `wifi` keeps meaning "lock Wi-Fi settings"); kiosk `features.lockVolume` (additive; older agents ignore it until their update re-sends config.apply); config.apply result outcome `deferred: <reason>` (non-blocking, like `unsupported`) |
| 1.5 | v0.4.0 | config.apply `connectivity` section (`mode`: `adaptive` or `alwaysOn`), the configuration-level counterpart of `device.powerMode` (additive; absent = not managed, so existing revisions don't move; older agents ignore it) |
| 1.6 | v0.5.0 | config.apply `policies.locationServices` and its advertised capability: Device Owners on Android 11 or later turn the global Location service on/off independently of the existing location telemetry mode. |
| 1.7 | v0.5.0 | config.apply `appPermissions` section (per-app `grant`/`deny` of runtime permissions; absent = not managed, an empty list releases every earlier override) + `app.runtimePermissions` capability (additive; sent only to agents that advertise it, under that document's own revision); result keys `appPermissions.<package>.<permission>` with the new non-blocking outcome `not-requested` |
| 1.9 | v0.5.0 | enroll request `enrollAttempt` (optional; a retried enrollment whose response was lost gets its device back, with the same secret; servers before 1.9 ignore it) and `resumeOnly` (optional; the agent's credential recovery, resumes only); enroll response `resumeSupported`; retryable enroll errors `error.agent.enrollment.failed` (rolled back), `error.agent.enrollment.inProgress` (the enrollment couldn't get its locks in time, or too many enrollments with the token are running) and `error.agent.enrollment.deviceLimit` (the customer is at its device limit); `error.agent.enrollment.notResumable` (final for a resume-only request). 1.8 was reserved for a later release and stays unused. |
| 1.10 | v0.5.0 | config.apply / kiosk.enter `theme.backgroundImage.fit` (`fit`: whole, letterboxed; absent = fill) and `focalX`/`focalY` (0..1 of the image, what a fill crop keeps in view; absent = the centre), sent only when not the default (additive: no agent before 0.5.0 draws a background image, so older agents ignore the image and these with it; existing revisions don't move). |
| 1.11 | v0.5.0 | `kiosk.clearPinLockout` command + `kioskClearPinLockout` device capability (additive; the console's Clear PIN lockout; the server holds it from agents that don't advertise the capability). |
| 1.12 | v0.6.0 | check-in response `eventsAccepted` (additive): how many of the request's `events`, counted from the first, the server consumed (stored, or skipped as invalid); the agent resends the rest. Absent (an older server) means the first 100, the most those store, so an agent sends at most 100 events until a response carries it, then up to 500. The check-in request's `protocolVersion` is always sent (it was left out as a default): a database error that stops the events fails the check-in of an agent that doesn't send 1.12 or later, which drops its whole batch on success. Event type `eventsDropped` (open registry): a full agent buffer dropped older events; its `detail` starts with how many. config.apply result key `kiosk.guard` (the agent's kiosk protection, apart from `kiosk`; only ever `deferred: <reason>`, non-blocking; older consoles show the key as is). |
| 1.13 | v0.7.0 | telemetry `dynamic.kioskWaitsFor` (optional: `"setupWizard"` while a configured kiosk that isn't running waits for the device's setup wizard, absent otherwise; older servers and consoles ignore it). A configured kiosk held for the setup wizard reports `kiosk: applied` (agent 0.6.2 reported `deferred: setup wizard not finished: kiosk enters when it is`): `applied` means the configuration's kiosk is the device's, and whether it runs is `kioskActive`. Not a break: both are valid outcomes, and the console reads `applied` together with `kioskActive`. Event type `appsNotHidden` (open registry): apps an enrollment QR's `com.mdmesh.HIDE_PACKAGES` named that the agent kept, each `<package>: <why>`, joined by `; `. Event type `launchersUnhidden` (open registry): launchers that QR hid, shown again after setup since no other launcher was left, in the same form. Also config.apply `policies.modifyAccounts` and its `modifyAccounts` policy capability (additive; older agents report the key `unsupported`): `false` blocks adding and removing accounts (`DISALLOW_MODIFY_ACCOUNTS`), `true` or the key becoming unmanaged lifts the block. The server sends `commandId` as `<row id>-<createdAt>` instead of the bare row id, so a database restore can't repeat one (no change for agents: the id is opaque to them, and a result with a bare id from an older server is still taken). |
| 1.14 | v0.7.1 | config.apply policy `appInstallSources` (true = allow user-controlled app installation sources, false = globally block stores and sideloading except explicitly trusted privileged installers); advertised only by Android 17 QPR2+ Device Owner in User 0. `app.install` is rejected outside that owner context. |
| 1.15 | v0.7.2 | config.apply optional `appAccess` (enabled + allowedPackages) for per-user app-use allowlist enforcement; `packageAccess.suspendPackages` capability is distinct from appManagement so Profile Owners can advertise local package suspension. |
| 1.16 | next | config.apply optional `appUninstallPackages` lists packages to keep absent. The server sends it only to agents advertising `app.silentUninstall`; an absent or empty list releases earlier rules. |
| 1.17 | next | Optional `apps.permissions` command for device runtime permission reports and changes. Older agents return `unsupported`. |
| 1.18 | next | Optional `locationModes` support flag in `apps.permissions` reports and a grouped location change for one app. |
| 1.19 | next | Optional check-in response `configProgress` and authenticated `POST /config-progress` for per-install permission results while the same command batch is running. |
| 1.20 | next | Optional installed `versionCode`, permission `implicit` flag and `appOp` mode in `apps.permissions` reports. |
| 1.21 | next | Missing apps defer their permissions. Optional `permissionOutcomes` and `permissionOutcomesAccepted` update the permission status at check-in after installation. |
| 1.22 | next | Optional `telemetry.androidUsers`, Android user lifecycle events and the `device.androidUsers` capability for short-lived `users.create` and `users.remove` commands on Device Owner devices. |
| 1.23 | next | Optional `appInventory` per Android user in a complete `telemetry.androidUsers` report. The console can read non-system packages by user serial. |
| 1.24 | next | Optional `canManageApps`, `signerSha256` and `firstInstallTime`. Device Owner can advertise `device.androidUserApps` for `users.apps.installExisting`, `users.apps.install` and `users.apps.uninstall`. |
| 1.25 | next | Optional `device.androidUserAppPermissions` for `users.apps.permissions.scan` and `users.apps.permissions.set`. A report and its revision cover one installation in one Android user. |
| 1.26 | next | Optional `userResults` check-in response flag and authenticated `POST /command-results` for reporting individual Users command results as they finish. Older agents continue to report results on ordinary check-ins. |
| 1.27 | next | Optional `state.locationServicesEnabled` and `state.locationReportingMode` report the Android switch and the agent's reporting mode. |
| 1.28 | next | Optional permission provenance, restriction and fixation fields in both scans. Owner scans advertise `releaseVersion: 1` for installation-bound `apps.permissions` releases. |
| 1.29 | next | Optional `device.androidUserPermissionInventory` capability and read-only inventory for one secondary user. |
| 1.30 | next | Optional authenticated diagnostics start and redeem endpoints for short-lived local viewing approved from the console. No command or check-in format changes. |
| 1.31 | next | Optional `policies.wifiRadioKeepOn` and policy capability. The server sends it with `wifiRadio: true`, so older agents still turn Wi-Fi on when applying the configuration. |
| 1.32 | next | Optional `location.intervalMinutes` and `device.locationInterval` capability specify the minimum gap between location reports at check-in. Omitted or zero reports at each check-in. Optional `telemetry.dynamic.locationDeferred` retains the last reported fix in the census without adding a new point. Earlier agents ignore the interval. |
| 1.33 | next | Optional `vpn.wireguard` capability, `vpn.wg.*` commands, `telemetry.wireGuard` snapshots and authenticated `POST /vpn-checkin` for connectivity verification during activation. |
| 1.34 | next | Optional `wantedUp` in WireGuard status items reports the device's saved activation intent. Older agents omit it and older servers ignore it. |
| 1.35 | next | Optional `telemetry.performance` reports numeric check-in timings and rolling counters. See [the shared vector](vectors/agent-performance.json). |
| 1.36 | next | Optional device.telemetryInterval, lightweight reports, fullSync wake, negotiated WebSocket delivery and download retry. See [lightweight exchanges](endpoints.md#lightweight-exchanges). Optional [support invitations](endpoints.md#support-invitations). |
| 1.37 | next | Optional device.exploitProtection command and capability for local timers and USB data control. |
