# Protocol (v1) — source of truth

Language-neutral contract between the **device agent** (Kotlin) and the **control plane**
(Java server). The admin frontend never speaks this directly — it goes through the server's
REST API.

This directory is the canonical definition. Implementations mirror it:
- Agent: `agent-android/proto/` (kotlinx.serialization `@Serializable` data classes), used by `MdmApi` in
  `agent-android/core/`.
- Server: plain Java DTOs in `common/src/main/java/com/hmdm/rest/json/agent/`, served by `AgentResource`.

Golden fixtures in `common/src/test/resources/contract/v1/` include the enroll and check-in requests a 1.0 agent sends.
`AgentV1ContractTest` reads them and fails the build when a server DTO change drops or renames a field it checks.

## Design goals (the "evolvable / dynamically-typed" requirement)

1. **Versioned.** Every message carries `protocolVersion` (semver). See `VERSIONING.md`.
2. **Unknown-tolerant.** A device MUST ignore command `type`s it doesn't recognize and reply
   `status: "unsupported"`. The server MUST ignore unknown fields in reports.
3. **Capability-gated.** The server MUST NOT send a command whose `requiresCapability` is
   absent from the device's most recent capability matrix. This is what lets old agents and
   new servers coexist — features degrade instead of crashing.
4. **Open registries.** Capability keys and command types are open string registries
   (`registry.md`), not closed enums. Adding one is an additive, backward-compatible change.

<a id="three-message-shapes"></a>
## Messages and their schemas

| Direction | Message | Schema | When |
|-----------|---------|--------|------|
| device → server | **Enroll request** | `agent-enroll-request.schema.json` | `POST /enroll` |
| server → device | **Enroll response** | `agent-enroll-response.schema.json` | the `data` of the `/enroll` reply |
| device → server | **Check-in request** | `agent-checkin-request.schema.json` | `POST /checkin` |
| server → device | **Check-in response** | `agent-checkin-response.schema.json` | the `data` of the `/checkin` reply |
| device → server | **Capability matrix** | `capability-matrix.schema.json` | every check-in / enrollment |
| server → device | **Command envelope** | `command-envelope.schema.json` | when admin acts |
| device → server | **Command result** | `command-result.schema.json` | after handling a command |
| server → device | **`config.apply` payload** | `payloads/config-apply.schema.json` | in a `config.apply` command |
| device → server | **`config.apply` result** | `payloads/config-apply-result.schema.json` | in the command result's `detail` |

`config.apply` is a declarative complement to the imperative commands. Instead of telling the device what to do, it
carries the whole desired-state document (policies/kiosk/location) plus a content-addressed `revision`. The server
re-sends it only when the revision the device last applied differs from the one it just computed. See
`payloads/config-apply.schema.json` for the command payload and `payloads/config-apply-result.schema.json` for the
per-key outcome shape in the command result's `detail`.

## Shared vectors

A format that two planes read has one shared file in `proto/vectors/`, and each reader's test loads it. When the
readers disagree, a reader's test fails.

| File | Readers' tests |
|------|----------------|
| `vectors/agent-performance.json` | server `AgentCheckInLimitsTest`, agent `AgentPerformanceReportTest`, console `DevicePerformance.test.tsx` |
| `vectors/location-reporting-interval.json` | server `DesiredConfigBuilderTest`, agent `LocationModeTest` |
| `vectors/apps-permissions.json` | server `DeviceAppPermissionsPgTest`, agent `RuntimePermissionPolicyTest`, console `DevicePermissions.test.tsx` |
| `vectors/deferred-permissions.json` | server `DeviceAppPermissionsPgTest`, agent `DeferredPermissionsTest`, console `DeviceConfigProgress.test.tsx` |
| `vectors/user-permission-inventory.json` | server `UserPermissionInventoryTest`, agent `UserAppCommandsTest`, console `UserPermissionInventoryView.test.tsx` |
| `vectors/server-addresses.json` | server `AgentAddressesTest`, agent `ServerUrlsTest`, `tests/installer-answers/run.sh` |
| `vectors/kiosk-scrim.json` | console `kioskScrim.test.ts` and `kioskLabelLines.test.ts`; agent `KioskScrimVectorsTest`, `LabelLineVectorsTest` and `LabelViewTest` |
| `vectors/telemetry-interval.json` | server `AgentCheckInConfigResyncTest`, agent `ConfigCommandTest` |
| `vectors/apk-download-retry.json` | server `DownloadFilesServletThrottleTest`, agent `InstallManagerDownloadTest` |
| `vectors/wake-signal.json` | server `AgentWakeHubTest`, agent `WakeSignalTest` |
| `vectors/support-file.json` | agent `IncomingDocumentTest`, console `DeviceSupport.test.tsx` |
| `vectors/support-ice.json` | agent `ScreenPeerTest`, console `DeviceSupport.test.tsx` |

The console's `configFields.test.ts` also reads `payloads/config-apply.schema.json`. The rules behind
`kiosk-scrim.json` are in [docs/kiosk-background-scrim.md](../docs/kiosk-background-scrim.md).

The [per-user permission vector](vectors/user-app-permissions.json) covers the scan payload, a grouped
edit and its verified report. The Android, server and console tests read the same file.

## Transport

Every agent can check in over HTTPS. On `/agent/ws/{deviceNumber}` a wake tells the agent to start
its serial sync loop. WorkManager and the idle heartbeat cover missed signals. From protocol 1.36
a negotiated socket can also carry lightweight check-ins, commands and results. See
[lightweight exchanges](endpoints.md#lightweight-exchanges). Full reports, enrollment and downloads use HTTP.

A wake signal is one JSON text frame: `{"wake":"commands"}` (check in now), `{"wake":"fullSync"}` (request a full report) or
`{"wake":"interactive","ttlSec":120}` (a console is open: check in every few seconds for `ttlSec` seconds). The agent
ignores keys it doesn't know, treats a kind it doesn't know like `commands`, and drops a frame without `wake`.
For a Users action the server may include a positive integer `wakeId` in a commands frame. The agent
replies on that socket with the text `ack:<wakeId>` on receipt. This acknowledges only the hint. A missing
receipt permits two retries (after 4 and 12 seconds) while work remains pending on the same connection.
Older peers do not need to send receipts. The Users inventory's optional `wakeConnected` indicates an open
server socket at read time, not proof of delivery. The agent pings every 30 seconds while connected and
holds a partial wake lock for at most 30 seconds during a tracked wake check-in.
`vectors/wake-signal.json` has the exact frames.

## Capability tiers for remote control

`capabilities.remoteControl.tier`:
- `none` — no capture/inject available.
- `view` — MediaProjection screen capture only (per-session consent). Universal Tier 0.
- `control` — capture + AccessibilityService input injection. Universal Tier 1.
- (`oem` / `system` tiers are future; advertised via `capabilities.oem`.)
