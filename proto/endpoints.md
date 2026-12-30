# Agent v1 HTTP endpoints

Base path `/rest/public/agent/v1` (public filter chain). All bodies are JSON wrapped in the
server's `Response{status,message,data}` envelope on the response side. Requests are the raw
objects below. Mirrors the schemas in this directory.

The server stores/forwards ordinary command types and payloads and gates them on capability
tokens (below). Managed workflows such as WireGuard also validate their commands and reports
on the server.

## Support invitations

`POST /rest/public/agent/v1/support` requires HTTPS and the enrolled device bearer. The phone polls
only while its support screen or session is active. The body contains `deviceId` and `action`.
Use `poll` without `sessionId` to discover a pending invitation, then send the same `sessionId`
on subsequent `poll`, `accept` and `stop` actions. Only `accept` sends `answer` (WebRTC SDP).
The console posts `ice`, `start` with `offer`, then `poll` or `stop` with the returned ID to
`/rest/private/agent/v1/devices/{deviceId}/support`. Neither peer sends trickle candidates.

The envelope data contains `state` (idle, pending, active or ended). Live invitations include
`sessionId`, `operator` and `expiresAt` in epoch milliseconds. Only the phone sees the offer.
Only the initiating operator sees the answer. Discovery and console ICE setup may return
`iceServers` entries with `urls`, `username` and `credential`. Never log these bodies.
The existing queued `remote.*` commands remain unsupported. No check-in fields change.

With TURN configured, each peer waits up to eight seconds from setting its own local description
for a relay candidate. An initial gathering completion with only host candidates does not end the
wait. After this deadline, available direct candidates can be used. An offer or answer requires
at least one [recognized ICE candidate](vectors/support-ice.json). The selected route may be direct.

The browser opens an ordered WebRTC data channel called `support`. UTF-8 JSON messages use
`type` as discriminator. Chat carries `text`. Each document is a `file` header with `name` and
`size` in bytes, then `chunk` packets with Base64 `data` (up to 12 KiB decoded) and one `done`.
See [file acceptance cases](vectors/support-file.json). Only one transfer per direction is active.

The optional `file.id` is an opaque string of 1–64 UTF-16 code units, unique per sender in the session.
After assembling the exact byte count at `done`, a receiver supporting receipts responds to a valid
ID with `{"type":"fileAck","id":"1","accepted":true}`, echoing the original ID. The boolean
`accepted` indicates acceptance into the receiving app. Saving to storage is a separate action.
An occupied phone inbox returns `false` and preserves the earlier document. An absent or invalid
ID requests no receipt. Peers that do not implement receipts can still exchange files.

Each sender can track up to 16 outstanding receipts and starts a separate 15-second timer after
sending each `done`. At capacity, a new send fails locally and can be retried after a slot frees up.
Match receipts by ID, even when received
out of order. Ignore malformed, duplicate, expired and unknown receipts. A timeout means delivery
is unconfirmed. Clear outstanding receipts on session close.

`frame` indicates advancing browser playback. A `control` request has a positive increasing
`request`. A `decision` echoes it and carries a new `grant` or the empty string for refusal or
revocation. A `gesture` echoes both with an increasing `sequence`, normalized `x`, `y`, `toX`,
`toY` and a `duration` of 50–800 ms. The agent checks local approval and video freshness.
`stop` ends the call. Discard grants and queued input on disconnect.

## Capability tokens (the gating key space)

Both sides flatten a `CapabilityMatrix.capabilities` object into a flat `Set<String>` of tokens:

| Source | Token form | Example |
|--------|-----------|---------|
| `policy[]` entry | `policy.<key>` | `policy.wifi`, `policy.camera`, `policy.factoryReset` |
| `appManagement[]` entry | `app.<key>` | `app.silentInstall` |
| `device[]` entry | `device.<key>` | `device.lock`, `device.wipe`, `device.configApply` |
| `remoteControl.tier` (if not `none`) | `remote.<tier>` | `remote.view`, `remote.control` |
| `oem.knox` (if true) | `oem.knox` | `oem.knox` |

A `CommandEnvelope.requiresCapability` (when present) MUST be one of these tokens. The server
sends a command to a device only if `requiresCapability` is null or ∈ the device's latest token
set. This is the entire gate — dynamic and type-agnostic. A command held back this way expires an hour after it was
queued, with the capability it waited for in its detail; the console's queue answer names that capability up front.

## POST /enroll

Token-gated. Creates (or re-attaches) the device and returns the server-issued id.

Request (`agent-enroll-request.schema.json`):
```json
{
  "protocolVersion": "1.0",
  "enrollToken": "<server-issued enrollment token>",
  "agent": { "version": "0.1.0", "package": "com.mdmesh.agent" },
  "device": { "androidSdkInt": 34, "androidRelease": "14", "manufacturer": "samsung", "model": "SM-X510", "isDeviceOwner": true },
  "capabilities": { "policy": ["wifi","camera"], "appManagement": [], "remoteControl": {"tier":"none"}, "oem": {"vendor":"samsung","knox":false} }
}
```
Response `data` (`agent-enroll-response.schema.json`):
```json
{ "protocolVersion": "1.0", "deviceId": "<server-issued opaque id>", "configurationName": "default", "deviceSecret": "<per-device secret, returned once>" }
```
The server mints a per-device secret, stores only its SHA-256 hash, and returns the plaintext
**once** here. The agent persists it and presents it on every `/checkin`.

`enrollAttempt` (optional, protocol 1.9): a random id (16-128 of `A-Z a-z 0-9 _ -`) the agent generates and stores
before its first enroll request, sends again on every retry of that enrollment, and deletes once its first check-in
succeeds. When a response is lost, the retry returns the device the first request created instead of
`error.agent.token.used` or a second device from a batch code, with the same secret: a device enrolled with an attempt
gets a secret derived from it (HMAC-SHA256 keyed with a server-only key, over a version label, the device number and
the attempt id), so every answer for one attempt carries the same credential, and a late duplicate of the request
can't replace a secret the agent already saved. The key is 32 random bytes the server makes on first use and keeps in
its database (table `agentEnrollmentKey`); it is in no setting. This works until that device's first check-in and for
24 hours, and not for a stopped token (checked under the token's lock, so a stop that commits while a retry waits is
seen). The server keeps only SHA-256(token id ":" attempt) and SHA-256(secret). Older servers ignore the field.

`resumeOnly` (optional, protocol 1.9): `true` on the agent's credential recovery. The server then only resumes the
device the attempt already made (not checked in yet, within the window); otherwise it answers
`error.agent.enrollment.notResumable` and creates nothing, taking no use of the code. The enroll response carries
`resumeSupported: true` from servers that do this; the agent recovers only against those. Recovery: if the server
refuses the saved secret (`error.agent.unauthorized`) before the first check-in succeeds, the agent sends a
resume-only enroll with the same token and attempt, once per refused check-in and at most 3 times per run, and saves
what it gets. A final answer (`notResumable`, `token.used`, `token.invalid`) stops recovering: the agent drops the
attempt and its status screen says the device has to be enrolled again (a persistent state, cleared by a successful
enrollment). A retryable answer (`inProgress`, `failed`) or a network failure keeps the attempt for the next refused
check-in.

Each enrollment is one database transaction that first locks its token's row, so enrollments with one token run one
after another: a retry sent while its first request still runs waits for it, then resumes it. The token is claimed
before the customer's device limit is checked, so a used-up, stopped or expired token always gets its final error.
When a limit applies, the customer's devices are counted under a transaction-scoped advisory lock: device inserts
through the console, on-demand creation and enrollment all count under it, so concurrent adds through them can't
together pass the limit (they wait for each other, by design). No row is locked: other writes, and sign-ins, don't wait
for it. A new customer's default devices are capped at its limit when it sets one.

Errors: `Response.ERROR("error.agent.token.invalid")`, `...token.used`, `...token.expired` and
`...enrollment.disabled` are final for that token: retrying cannot succeed. These are retryable, and the agent keeps
trying:
- `...enrollment.failed`: the server failed and rolled the enrollment back (no device kept, no use spent);
- `...enrollment.inProgress`: the enrollment couldn't get its locks in time (15 s: the token's, held by another
  enrollment with it, typically the request this one retries; the customer's, held while another device is added;
  or a row a console transaction held), or 8 enrollments with that token are already running on that server instance;
  nothing was kept, and the next retry resumes it or goes through;
- `...enrollment.notResumable` is final for a resume-only request (nothing of that attempt to resume);
- `...enrollment.deviceLimit`: on an install with several customers, the token's customer has as many devices as its
  limit allows (as in the console: none for a master customer, 0 = no limit, a negative limit blocks); the device
  enrolls once there is room.

## POST /checkin

From 1.27, optional `state.locationServicesEnabled` (boolean) and `state.locationReportingMode`
(`off`, `passive`, `active`) describe the last observed Android switch and agent mode. Missing or null
values mean unknown. These observations never authorize storing coordinates. The server combines the
assigned configuration and device choices before generating `config.apply`. The existing
`policies.locationServices` and `location.mode` fields carry the result.

The console device telemetry response may include `dynamic.wifiLastObserved` (`ssid` and Unix-millisecond
`observedAt`) as a presentation field. The server derives it only from an already received regular
`dynamic.wifiSsid` observation, keeps the historical cache in process memory for at most 15 minutes, and never writes
it to disk. It is scoped to the latest default Wi-Fi telemetry and is omitted when the device stops reporting
Wi-Fi or stops reporting that Android Location services are on. This does not change the agent check-in contract,
coordinate reporting, or imply that two observations came from the same access point. The server continues
persisting the latest telemetry as before. The memory cache is local to each server process and lost on restart.

Authenticated by `Authorization: Bearer <deviceSecret>` (the secret from `/enroll`); the
server verifies it against the stored hash for `deviceId` **before any state change** and
rejects mismatches with `error.agent.unauthorized` (a body without `deviceId` gets `error.agent.device.unknown`). Posts the current capability matrix +
results of previously-received commands; receives the next batch of capability-gated commands.

Request (`agent-checkin-request.schema.json`):
```json
{
  "protocolVersion": "1.0",
  "deviceId": "<server-issued opaque id>",
  "capabilities": { "policy": ["wifi","camera"], "appManagement": [], "remoteControl": {"tier":"none"}, "oem": {"vendor":"samsung","knox":false} },
  "results": [ { "protocolVersion":"1.0","commandId":"...","status":"done","completedAt":"..." } ]
}
```
Response `data` (`agent-checkin-response.schema.json`):
```json
{ "protocolVersion": "1.0", "commands": [ { "protocolVersion":"1.0","commandId":"...","type":"policy.apply","issuedAt":"...","requiresCapability":"policy.wifi","payload":{"policy":"wifi","value":false} } ] }
```

`installIntegrity: "required"` (protocol 1.3) says every `app.install` this server queues carries the APK's
`sha256`; the agent keeps the last value and, while it is set, refuses an `app.install` without one. An older server
omits it and the agent installs as before.

`results` acks let the server mark queued commands `done`/`failed`/`unsupported`. `capabilities`
is re-posted every check-in (cheap, keeps the token set fresh as the OS/agent changes).

A `commandId` is opaque: the agent only compares it and returns it as sent. From 0.7.0 the server sends
`<row id>-<createdAt in ms>`, because a restored database hands out the same row ids again. It ignores a result whose
`commandId` names no command it holds, and still counts it in `resultsAccepted`. A bare row id, from a server before
0.7.0, names only a command that was already delivered.

`resultsAccepted` (protocol 1.3) is how many of the request's `results`, counted from the first, the server took (it
takes at most 1000 per check-in). The agent drops those and keeps the rest for its next check-in. Absent (an older
server) means all of them were taken.

`events` are the agent's buffered lifecycle events, oldest first. `eventsAccepted` (protocol 1.12) is how many of
them, counted from the first, the server consumed; the agent drops those and sends the rest on its next check-in. The
server stores at most 500 per check-in, in one transaction. It skips an event whose `type` isn't 1 to 64 of
`A-Z a-z 0-9 . _ -`, or whose data the database refuses (SQL state class 22 or 23), and counts it as consumed. Any other database error (a lost
connection, a failover) stops the events, uncounted from the first one not stored, so the agent sends that event and
the ones after it again.
That needs an agent that reads `eventsAccepted`, so agents send `protocolVersion` on every check-in from 1.12 on (they
leave out other defaults). For a check-in without it, or below 1.12, such an error fails the check-in instead, as before
1.12: an older agent drops its whole batch on a successful check-in, and keeps it for a retry on a failed one.
A server without `eventsAccepted` stores the first 100 and drops the rest without saying so, so an agent sends at most
100 until a response carries the field, and then up to 500. An agent keeps at most 500 events waiting besides the
batch a check-in is sending; past that it drops the oldest and puts one `eventsDropped` event in front, whose `detail`
starts with how many it dropped.

Delivery is at least once: a check-in that fails or loses its response after the server stored its events makes the
agent send them again, and the server doesn't recognise a resent event, so the timeline can show one twice.

An agent runs its commands inside a check-in, one check-in at a time, and reports each result in a later check-in. So
when a check-in arrives without the result of a `config.apply` delivered before it, and the server would send the
configuration again (the device's applied revision differs from the current one, or its agent version changed), the
server takes it that the agent stopped mid-apply (Android ended it, a restart, an update): it records that `config.apply` as `expired` and sends the current configuration in the same response. A
result that arrives later still counts. Agents must keep this property: never send a check-in while a delivered
`config.apply` is still running.

### Android users

From 1.22 the agent in the system user with Device Owner privileges can advertise
`device.androidUsers` and send `telemetry.androidUsers`. See [the shared example](vectors/android-users.json).
The key for a row is the Android serial number within this enrollment. Owner has serial 0. The remaining
rows come from `getSecondaryUsers`. Stopped users count. The agent reports a creation name only when it
recorded one locally. Session states are best effort and `lastActivityAt` is the time of a lifecycle event.
Times in the inventory are Unix milliseconds. The events `android_user_added`, `android_user_started`,
`android_user_switched`, `android_user_stopped` and `android_user_removed` carry `serialNumber=N` or
`serialNumber=unknown` when Android can no longer resolve the handle.

The server stores the last complete list separately. An incomplete, absent or invalid census leaves the
previous list available for reference. Changes require a complete, supported report received within 15 minutes.
`GET /private/agent/v1/devices/{number}/android-users` adds `reportedAt`, `canManage` and optional row aliases.
POST to the following suffixes requires device edit access.

* `/rename` accepts `serialNumber` and `alias` (up to 64 UTF-16 units, empty to clear). This is a server-side label.
* `/create` accepts a nonblank `name` of up to 64 UTF-16 units.
* `/remove` requires matching positive integer `serialNumber` and `confirmSerialNumber` and a removable row.
  Android permanently deletes the selected user's data.

Only these routes can queue `users.create` and `users.remove`. The server allows one open user operation per
device and checks it against the delivering check-in. Both commands require `device.androidUsers`, an ISO-8601
`issuedAt` and a 900-second TTL. The agent records the command ID before invoking Android and checks the target
again at execution. If the result is uncertain, check a new complete list before issuing another command.

After a batch containing a Users command (including the app and permission operations below), the agent
immediately starts a follow-up check-in with those results first. It shares the check-in with any waiting
heartbeat and processes the response normally. At most three follow-up cycles run per trigger. A complete
roster received after command delivery can accompany its result in the same request, so its server timestamp
can precede the time the server recorded completion.

From protocol 1.26, a check-in response can include `userResults: true`. When enabled, the agent may POST a
single completed Users command result to `/command-results` using the device bearer secret and the ordinary
check-in request shape, with that result in `results`. This lets the server record the outcome before the rest
of a command batch finishes. The endpoint returns a status envelope without commands. The agent retains the
result for its next ordinary check-in even after HTTP success. Duplicate delivery is safe. An absent or false
flag selects only the ordinary follow-up path. The endpoint never claims commands or reconciles configuration.

The Android users GET can include `wakeConnected`. A Users wake can carry a numeric `wakeId`. The client
replies `ack:<wakeId>` on that socket. The server may repeat an unacknowledged hint after 4 and 12 seconds
while work remains pending. A receipt does not change the command status.

#### Non-system apps per Android user

From 1.23 a row in a complete `telemetry.androidUsers.users` list can include an optional `appInventory`.
See the [shared example](vectors/android-user-apps.json). Its `collectedAt` is the scan time in Unix
milliseconds, independent of the roster timestamp. `apps` contains the complete list visible to the agent in
that user. Each app has `pkg`, `label` and optional `versionName` and `versionCode`. System apps and updated
system apps are excluded. There is no launcher requirement.

The server keys each report by enrollment and the enclosing user's serial. Only a successful scan with
`apps: []` clears the list. An omitted or malformed scan leaves the previous report intact. A complete
roster that no longer includes a serial retires its app report. Report times more than five minutes ahead
of the server are ignored. The agent sends at most 1,024 apps per user and budgets 500 KiB per check-in
for these scans, deferring whole lists as needed.

The existing Android users GET adds optional `appCount` and `appsCollectedAt` to each row with a saved report.
`GET /private/agent/v1/devices/{number}/android-users/{serial}/apps` requires the same device access and returns
`serialNumber`, `collectedAt` and `apps`. Missing reports return `error.agent.androidUsers.unavailable`.
These reads do not wake the device or start any user.

### Per-user app changes

From 1.24 a complete roster can mark a user `canManageApps` after a successful scan in this session.
Absence means false. Each app can carry `firstInstallTime` (epoch ms) and `signerSha256` (lowercase
SHA-256 of the current certificate, or SHA-256 of the concatenated sorted hex digests for multiple signers).
Stored reports survive session end. The admin checks availability separately from the last saved count.

With device edit permission, POST to
`/private/agent/v1/devices/{number}/android-users/{serial}/apps/{action}`. Include `confirmSerialNumber`
equal to the target, including zero for Owner. The response is a command history item.

| Action | Additional request fields |
|---|---|
| `installExisting` | `sourceSerialNumber`, `packageName`, `versionCode`, `signerSha256` from another managed user's report |
| `install` | `applicationId`, `versionId`, `packageName`, `versionCode`, `confirmSharedUpdate: true`. Requires library access. |
| `uninstall` | `packageName`, `versionCode`, `signerSha256`, `firstInstallTime` from the target report |

These are the only administrative routes that queue the [three user app commands](vectors/user-app-commands.json).
The server supplies the certificate digest or constructs the APK payload from the permitted version.
For splits, replace `url` and `sha256` with `parts`, an array of 1–128 objects containing those two fields.
Every file requires its own SHA-256. The receiving agent must advertise `device.androidUserApps`.
The 900-second TTL limits when an operation can start. Serialize with user creation and deletion, and with
conflicting package changes. Never translate to legacy `app.install` or `app.uninstall`.

Owner checks the source package live or stages the APKs and routes the operation by serial. The local
administrator checks its identity and Android restrictions again before acting. An interrupted operation
may report an unknown outcome. Re-read the inventory before issuing a new command. A library install
invalidates scans across users because the APK is shared. Other operations prioritize the target scan.

### Whole-user permission report
From 1.29, an agent can advertise `device.androidUserPermissionInventory`. The console uses
`GET /private/agent/v1/devices/{number}/android-users/{serial}/apps/permissions/inventory` to read
the last successful report. Append `/scan` and POST as a device editor to queue a new read-only scan
for a running, unlocked secondary user. The server constructs the serial-only payload and drops
report details from command history. See the [request and report](vectors/user-permission-inventory.json).
A successful response can be partial. Begin a separate scan for one installation before editing.

### Permissions for one user's installed app

From 1.25, the system Device Owner can advertise `device.androidUserAppPermissions`. The console uses
`GET /private/agent/v1/devices/{number}/android-users/{serial}/apps/{pkg}/permissions` to read the last
report for that installation. A read does not enqueue a scan. The server adds `commandId` and
`reportedAt` (server delivery time in epoch ms) to the [agent report](vectors/user-app-permissions.json).
The history row has a serial and package but omits the detailed report.

Device editors can POST to the same path with `/scan` or `/set` appended. Both requests confirm
`confirmSerialNumber`, `versionCode`, `signerSha256` and `firstInstallTime`. Set also needs the report's
`scanCommandId`, `revision` and 1–32 distinct `changes`. A location edit lists the entire requested group,
with `locationMode` (`foreground`, `always`, `deny` or `default`) and a `precise` boolean. Use false for
deny and default. Each other edit contains `permission` and `state` (`grant`, `deny` or `default`).
The report must be current, less than 15 minutes old and free of failed edits.

On the wire the server uses `users.apps.permissions.scan` or `users.apps.permissions.set`, includes the
verified installation identity, and sends `changes` and the opaque revision only for a write. Never
forward a targeted request to `apps.permissions`. The local administrator compares a new scan with the
revision under its permission lock. The JSON string in a successful command's `detail` contains the
fresh report for this package only (up to 256 permissions, 48 KiB). A command can finish with individual
failures. Check each element of `results` for `applied` or `failed`. For a scan this array is empty.
Re-scan after a partial failure or lost response. A secondary's optional `rule` reflects the last
confirmed local rule. Owner's `configured` pairs are reserved for the existing configuration editor.

### Permission results after installation

From protocol 1.21, `deferred: app not installed` in a `config.apply` result leaves the rule active without
blocking the revision. An installation still in the same command batch uses `deferred: install pending` until
the agent settles that batch. A failed permission write continues to make the revision stale.

On a later regular check-in, the agent can send [`permissionOutcomes`](agent-checkin-request.schema.json)
with the original `commandId`, the reported applied `revision` and only the changed permission `outcomes`.
See [the waiting result and installation update](vectors/deferred-permissions.json). The server accepts keys
from the latest successful `config.apply` for that device only while it is still the latest configuration
command. It merges them into the current status and keeps the original result in command history.
The Android agent sends at most 512 changed outcomes per check-in and keeps the rest for later check-ins.

Retry if the check-in fails or `permissionOutcomesAccepted` is false (a command result or concurrent update
is pending). A true or missing flag consumes the update. Stale and invalid readings are discarded. Older
servers can keep displaying the original result until the next configuration delivery.

### Android user app exceptions (console)

`GET /private/agent/v1/devices/{number}/android-users/{serial}/app-policy` returns the profile name
and package rules for one user. Each rule includes `packageName`, `profileMode`, `mode` and any pinned
version codes. `PUT` takes `confirmSerialNumber`, `packageName` and `mode` (inherit, install, uninstall,
unmanaged). Install uses the same library selection and shared-update confirmation as a user install.
Removal requires `confirmRemoval: true`, including returning Owner to an Uninstall assignment.
Returning Owner to an Install pin requires `confirmSharedUpdate: true`. The response is the updated GET
view. Inventory timestamps used for server-side deduplication are never sent as command fields.

### Device location policy (console)

`GET /private/agent/v1/devices/{number}/location-policy` requires access to the device. It returns the saved
`services` and `reporting` choices, `profileServices`, `profileReporting`, `effectiveServices` and
`effectiveReporting`. Optional `actualServices` (boolean) and `actualReporting` come from the last state report.
Missing values mean unknown.

`PUT` on the same path requires device editing rights. Send both `services` (inherit, on, off, user)
and `reporting` (inherit, off, passive, active). Setting passive or active over a profile with reporting
off requires `confirmTracking: true`. The response has the same shape as GET. Saving both as inherit
restores the profile. The agent receives the resolved values through the existing `config.apply` command.

## POST /config-progress

A server that returns `configProgress: true` in the check-in response accepts this optional request.
It uses the same device bearer secret and request format as `/checkin`. Send the device ID, capabilities,
one result for the current `config.apply`, and optionally the compact state. The result detail contains
the complete configuration result so far, including the delivered revision and the outcome of each rule.

- `accepted` replaces only the detail of the latest delivered configuration. More installs are pending.
- `done` or `failed` closes that command. Only a successful report whose state confirms the same revision
  advances the applied revision.

The response is an ordinary status envelope without commands. This endpoint never reconciles or delivers work.
A stale or duplicate report can be ignored. The agent retains the updated result for the next ordinary check-in
even if this request fails. Servers without the flag receive only ordinary check-ins.

## Local diagnostics approval

The agent opens a request only when someone uses the diagnostics screen on the device. Agent requests use
the enrollment bearer and the normal response envelope. These endpoints never claim or complete commands.

- `POST /diagnostics/start` accepts `{ "deviceId": "…" }`. Its data contains the private `requestId`,
  the display `code` and `expiresInSeconds`. Starting again replaces a previous request for that device.
- `POST /rest/private/agent/v1/devices/{deviceId}/diagnostics/approve` accepts `{ "code": "…" }`.
  The operator needs the diagnostics permission and access to the device.
- `POST /diagnostics/redeem` accepts `{ "deviceId": "…", "requestId": "…" }`. Its data contains a
  `status` of `pending`, `expired` or `granted`. A successful redemption includes `sessionSeconds` for
  the one local foreground session. Redemption rechecks the approving operator and the device enrollment.

The device never sends the local journal or the diagnostic configuration snapshot through these endpoints.
An older server cannot approve a session. Its normal check-in and command endpoints remain usable.

## Auth posture (v1)

- `/enroll` is gated by the `enrollToken` (minted by an authenticated admin via a private
  endpoint; carried into the device through the QR provisioning bundle). Each token enrolls up to
  its `maxUses` devices (1 by default: single use) before it expires (24 h by default, 30 days at
  most); every enroll uses one, atomically. An admin can stop every token of the customer at once
  (`POST /rest/private/agent/v1/token/revoke-all`); a stopped token is answered `error.agent.token.used`.
  Tokens are stored as their SHA-256 hash. No global shared secret baked into the APK (ADR 0002 /
  0005).
- `/checkin` is authenticated by a per-device secret (`Authorization: Bearer <deviceSecret>`),
  minted at `/enroll`, stored server-side only as a SHA-256 hash, verified before any state
  change. Bare `deviceId` is not sufficient — this prevents IDOR / device spoofing.
## Lightweight exchanges

Protocol 1.36 adds `device.telemetryInterval` and optional `connectivity.telemetryIntervalMinutes`
(1–1440). Omit the field for agents without the capability and recompute their revision. A process
starts with a full check-in. Only after `telemetryIntervalSupported: true` may it set
`telemetryDeferred: true`, omit `telemetry` and report a due fix separately in `location`.
Preserve the previous census and `telemetryAt`. If `telemetryRequested: true` or support disappears,
finish the batch before sending a full check-in. Both flags default to false on older servers.

For WSS an agent offers `X-MDMesh-Sync: 1` on the wake handshake. The server opts in with
`{"syncReady":1}` when the public API has no device address allowlist. Otherwise continue over HTTPS.
The [shared vector](vectors/wake-signal.json) shows the request and response. `sync` is a positive
sequence number scoped to the socket. Only one request may be outstanding. Each session serializes
greetings, wakes and replies. A queue of 16 writes including the current one is the limit. The server
closes an overloaded socket so the agent can resume over HTTPS. Check the authenticated
device binding and revocation on every pull. The 64 KiB client frame limit, a fresh route check,
disconnection or a 15 second timeout select HTTPS. Ignore stale responses.

The server accepts a lightweight request using the same result and policy checks as HTTP. A batch
of up to 32 commands containing only `config.apply`, `device.lock`, `device.powerMode`,
`device.locationMode`, `device.lockscreenMessage` or `device.ringStop` may return on the socket
with `socketDelivery: true`. Request a full HTTPS exchange before claiming any other batch.
This includes Users, WireGuard, installs, reboot and wipe. A result from a different session or
from HTTP goes back over HTTPS.

Before dispatch the agent records an interrupted outcome for each fast command and sends
`received:<sync>` for the current batch. This only confirms receipt. An interrupted action has an
unknown outcome. Configuration uses its existing revision recovery. On the next serialized exchange,
process results before recovering any unconfirmed fast commands. Keep results until `resultsAccepted`.
On reconnect the server issues a wake for pending work, unconfirmed socket deliveries and open
delivered configurations. A progress frame does not replace the original batch or its receipt ID.
After a regular pull times out, the agent replaces the stalled socket using reconnect backoff.
Legacy `ack:<wakeId>` still confirms only a wake. No credential appears in a frame.

A frame with `progress: true` carries a single mid-install configuration report. It goes to the same
handler as `/config-progress`, never to the command claim loop. On timeout after 1.5 seconds the
agent retries that report over HTTPS. The ordinary check-in still carries the final outcome.

New download clients offer `X-MDMesh-Download-Retry: 1`. The server can reply 503 with that same
header and `Retry-After: 5`. Release the response before waiting 5–20 seconds and retry at most
12 times. Independently, the Android agent retries a verified APK download up to five times
after a connection loss, timeout or premature EOF, with 5–20 seconds of jitter. Each attempt starts
the file and digest from scratch. This does not retry the install operation, checksum mismatch,
certificate rejection, cancellation or arbitrary HTTP errors.

## Check-in performance (1.35)

The optional `telemetry.performance` object describes completed work before the current collection.
See [the shared example](vectors/agent-performance.json). All values are non-negative integers up to
2147483647. Required counters inside this optional object are `samples` (0–128), `successes`, `failures`,
`coalesced`, `reconnects` and `vpnRestores`. The latter five are rolling totals over at most 24 hours of the
current process, with minute resolution. Never sum successive snapshots. Process restart and enrollment reset them.

Optional millisecond values are `lastMs`, `averageMs` and `p95Ms` for the latest 128 successful check-ins,
plus `stateMs`, `telemetryMs`, `locationMs`, `vpnMs` and `httpMs` for each stage's latest measurement.
The server stores the latest snapshot with the existing census and its report timestamp. It discards unknown
metrics, invalid timings and sections with malformed counters. If necessary it drops performance first to
preserve the census size limit. No additional permission, command or database migration is required.

## WireGuard connectivity check (1.33)

`POST /rest/public/agent/v1/vpn-checkin` uses the ordinary check-in authentication and device ID
over HTTPS. It returns an empty successful check-in response after authentication. It claims no
commands and acknowledges no results, so an activation can check management connectivity without
interfering with the running command batch. See [WireGuard commands](registry.md#wireguard-commands).
