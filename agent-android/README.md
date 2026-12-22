# MDMesh agent (Android)

A new, self-hosted **custom DPC** (Device Owner) Android MDM agent, with some parts ported from
the upstream project's agent (see [NOTICE](../NOTICE)).
Modern Kotlin: coroutines/Flow, Hilt, DataStore, WorkManager,
kotlinx.serialization + Retrofit.

- `applicationId` / base namespace: `com.mdmesh.agent`
- `minSdk 28`, `targetSdk 36`, `compileSdk 36`
- Identity is a **server-issued device id** (DataStore). The agent never uses
  IMEI/IMSI/serial as identity (restricted post-Android 10).

> Building needs JDK 17 and the Android SDK: set `ANDROID_HOME`, or `sdk.dir` in
> `local.properties` (gitignored). Gradle itself comes from the committed wrapper.

## Module map

| Module | Type | Responsibility |
|--------|------|----------------|
| `:proto` | Kotlin/JVM lib | `@Serializable` wire contract mirroring `../proto/` (`CapabilityMatrix`, `CommandEnvelope`, `CommandResult`, `ProtocolJson`). No Android deps. |
| `:policy` | android-lib | **Capability-abstraction layer.** `DeviceControl`, `PolicyStrategy`, SDK-gated `WifiPolicy` (modern/legacy strategies + factory), `CapabilityRegistry`. |
| `:core` | android-lib | Sync/check-in: Retrofit `MdmApi`, `CapabilityCollector`, `CommandDispatcher` (+ handlers), `DeviceIdStore` (DataStore), `CheckInCoordinator`/`CheckInWorker`. Base URL from the enrollment QR (`com.mdmesh.SERVER_URL`, kept in `ServerConfigStore`); `BuildConfig.MDM_BASE_URL` is the fallback for ADB enrollment. |
| `:devicepolicy` | android-lib | `DpmWrites`: the `DevicePolicyManager` writes `:policy` and `:kiosk` share, which skip a value already set on verified API levels. Depends on no other module. |
| `:kiosk` | android-lib | COSU lock-task: `KioskController`, its real impl `LockTaskKioskController` (+ `StubKioskController`), `CrashLoopGuard`, `ExitPinGate`. |
| `:remote` | android-lib | Remote view/control skeleton: `RemoteControlSession`, `RemoteControlTierDetector`, and the **only** Accessibility surface (`InputInjectionService`). |
| `:oem` | android-lib | `OemAdapter` + `GenericOemAdapter` (no-op) + `KnoxAdapter` (PARKED, no Knox dep). |
| `:app` | android-app | Hilt `Application`, `AdminReceiver`, provisioning activities, `LaunchActivity` (the launcher entry, no window), `StatusActivity`, `KioskLauncherActivity` (the kiosk HOME), `CheckInService`, manifest with the minimal permission set. |

### The capability-abstraction intent

Android is a permanent version treadmill — every OS release adds, removes, or
restricts a policy API. Rather than scatter `Build.VERSION.SDK_INT` branches through
feature code, each policy directory defines an interface (`WifiPolicy`) with one or more
`PolicyStrategy` implementations; a factory picks the supported one **once**. The
`CapabilityRegistry` reports only the keys that have a working strategy, and that
set becomes the `capabilities` advertised in the `CapabilityMatrix`. The server is
contractually forbidden from sending a command whose `requiresCapability` isn't
advertised, so a 3-year-old agent on Android 9 and a fresh agent on Android 16 talk
to the same server without special-casing. Unknown command types degrade to
`status=unsupported` instead of crashing.

### Permission minimization (Play Protect)

- Base `:app` manifest has **no** `READ_SMS`. It does request `QUERY_ALL_PACKAGES`
  (with a `<queries>` LAUNCHER entry): a sideloaded Device Owner agent manages arbitrary
  packages. A Play-distributed build would have to scope this to explicit `<queries>`
  ([ADR 0005](../docs/adr/0005-play-protect-permission-minimization.md)).
- **Accessibility / input injection lives only in `:remote`.** `:app` currently always
  includes `:remote`, so the service is in every APK, but its `AccessibilityService` ships
  `android:enabled="false"` and is toggled on only for an authorised control session.
- `READ_PHONE_STATE` / `READ_PHONE_NUMBERS` are requested for telemetry only; they are
  never used as identity, which is server-issued
  ([ADR 0003](../docs/adr/0003-server-issued-device-ids.md)).

## Build

```bash
./gradlew assembleDebug                                      # app/build/outputs/apk/debug/app-debug.apk
./gradlew detekt detektDebug assembleDebug lintDebug testDebugUnitTest assembleDebugAndroidTest :proto:test   # what CI runs (T0)
```

> The Gradle wrapper is committed (`gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar`
> and `.properties`, pinned to Gradle 8.11.1), so no system Gradle is needed: the first `./gradlew`
> run downloads that version. Upgrade it with `./gradlew wrapper --gradle-version <version>` and
> commit all four files.

Release signing reads from env vars (`MDM_RELEASE_STORE_FILE`,
`MDM_RELEASE_STORE_PASSWORD`, `MDM_RELEASE_KEY_ALIAS`, `MDM_RELEASE_KEY_PASSWORD`);
see the `// TODO(keystore custody)` note in `app/build.gradle.kts`. The DO binding
is tied to the signing certificate — re-signing a deployed DPC with a different key
forces a factory reset of every enrolled device, so guard the release key carefully.

## ADB Device-Owner dev enrollment loop

Device Owner can only be set on a device/emulator with **no accounts** (fresh or
factory-reset). Then:

```bash
# 1. Install the agent.
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 2. Bind it as Device Owner (note the .debug applicationIdSuffix on debug builds).
adb shell dpm set-device-owner com.mdmesh.agent.debug/com.mdmesh.agent.admin.AdminReceiver
#   release build would be:
#   adb shell dpm set-device-owner com.mdmesh.agent/com.mdmesh.agent.admin.AdminReceiver

# 3. Confirm.
adb shell dumpsys device_policy | grep -i "Device Owner"
```

If `set-device-owner` fails with "Not allowed to set the device owner because
there are already some accounts" — remove all accounts, or factory reset.

### Offline kiosk regression (manual)

On a fresh disposable Android emulator, follow the [ADB enrollment loop](#adb-device-owner-dev-enrollment-loop)
above, then run:

```bash
./gradlew :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell svc wifi disable
adb shell svc data disable
adb shell am instrument -w -r -e class com.mdmesh.agent.OfflineKioskReturnTest \
  com.mdmesh.agent.debug.test/androidx.test.runner.AndroidJUnitRunner
```

CI builds the instrumented tests but doesn't run them, so run this after changing the classes they use. The tests
skip unless running on an offline Device Owner Android emulator with no existing kiosk or saved/delivered
configuration.

### Device-policy read-back (manual)

`DpmWrites` skips a write only on the Android versions in `VERIFIED_LEVELS`. Before adding one, run `DpmReadBackTest`
on a fresh Device Owner emulator of that version ([enrollment loop](#adb-device-owner-dev-enrollment-loop)). It
must pass: a skip means it didn't run there.

```bash
./gradlew :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e class com.mdmesh.agent.policy.DpmReadBackTest \
  com.mdmesh.agent.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Its reboot pair runs with `-e rebootPhase write`, then a 60 s wait and `adb reboot`, then `-e rebootPhase check`
(the rest of the class skips in either phase).

### Getting OFF Device Owner (dev cycle)

A Device Owner cannot simply be uninstalled. To clear it:

```bash
# Clears the DO binding (works on debug/userdebug builds).
adb shell dpm remove-active-admin com.mdmesh.agent.debug/com.mdmesh.agent.admin.AdminReceiver

# If that is blocked, factory reset:
adb shell am broadcast -a android.intent.action.MASTER_CLEAR   # or wipe via Settings / recovery
```

On an emulator, the fastest reset is **Wipe Data** (cold boot) from the AVD
manager, then re-run the enrollment loop.

## Real provisioning (production)

Production enrollment is via QR / NFC / zero-touch using the
`GET_PROVISIONING_MODE` + `ADMIN_POLICY_COMPLIANCE` activities (already wired). The
ADB loop above is for the dev inner loop only.

### GrapheneOS (manual enrollment without QR)

For the Windows release build and enrollment scripts, see [GRAPHENEOS-RU.md](GRAPHENEOS-RU.md).

On a fresh device, install the release APK and set it as Device Owner from a computer with ADB. GrapheneOS does not
provide the QR setup flow used by the standard provisioning path. After assigning Device Owner, either open **MDMesh**
from the launcher, choose **Connect to MDMesh** and scan the enrollment QR, or launch that screen with the server URL
and a fresh, single-use enrollment token for the device:

```powershell
adb install app-release.apk
adb shell dpm set-device-owner com.mdmesh.agent/com.mdmesh.agent.admin.AdminReceiver
adb shell am start -n com.mdmesh.agent/.BootstrapActivity `
  --es com.mdmesh.SERVER_URL "https://mdm.example.com" `
  --es com.mdmesh.ENROLL_TOKEN "<fresh-token>"
```

The first screen shows the server address and confirms that the token was received without displaying it. Select
**Confirm server and continue**, choose the desired total number of additional users, and select **Save and enroll**.
The agent locks the settings while it enrolls. If setup was interrupted before the token was stored, or the
server reports an invalid, expired or used token, reopen MDMesh and scan a new enrollment QR code. This retry
is for incomplete manual enrollment only. A temporary network error keeps the existing attempt. Once the device
has an identity or a successful check-in, this flow cannot change its server. Keep tokens out of shell history
and scripts.

The agent keeps command results until the check-in carrying them is acknowledged. If preparing the event log
fails, the next attempt retries the same results in order. A partial acknowledgement applies only to that request.

After processing a batch with Users commands, the agent immediately checks in again to refresh inventory
and deliver the durable results. The server safely handles duplicates. If the device loses connectivity,
the agent keeps the results for retry.

With protocol 1.26, servers can enable `userResults` to accept a completed Users command result immediately at
`/command-results`, while other commands in the batch continue. The agent keeps the result for the next ordinary
check-in even if the early request succeeds. The early request has a five-second timeout.

To investigate latency on a connected test device, run
`adb logcat -v time -s UsersLatency CheckInService TransportManager`. Compare collection, HTTP, profile
binding and execution times with delivery and result times in Users. The WebSocket indicator reflects
the server session. A wake receipt confirms signal delivery only. The agent holds a partial wake lock for
up to 30 seconds during that exchange. Socket pings run every 30 seconds instead of 50.

The device must satisfy Android's Device Owner setup requirements (typically a newly set up or factory-reset device,
with no accounts added). Use the release APK and keep using the same release signing key for later updates.

A configuration's kiosk waits for the setup wizard's remaining pages, capped (`UserSetup`, `SetupWait`); see
[KIOSK.md](../docs/KIOSK.md#set-up-a-kiosk).

Pages an OEM adds can be skipped instead, on Android 12 and later. The QR's admin extras bundle may name system apps
to hide, comma-separated, under `com.mdmesh.HIDE_PACKAGES`; the agent hides them in `ADMIN_POLICY_COMPLIANCE`, before
the wizard reaches their pages. On a Lenovo tablet, `com.tblenovo.setup,com.aura.oobe.lenovo` removes the
navigation-mode and "setup complete" pages and the app promoter shown after setup. Hidden apps are not uninstalled, but
they stay hidden: only a factory reset brings them back. See `EnrollmentHiddenApps`. The one exception is a launcher:
if, once setup is complete, no other system launcher is on (one left at enrollment may turn itself off after setup),
the agent shows the launchers it hid again, at the next process start or heartbeat, and the device's activity says
"Hidden launchers shown again" (`HomeRecovery`). The agent's own kiosk HOME doesn't count as a launcher left, so this
happens while a kiosk runs too: the kiosk stays on screen, and leaving it lands on that launcher. Apps the device
doesn't have are left out, and so are those setup needs (`EssentialPackages`: the setup wizard, keyboards, Settings,
provisioning, the package installer, permission controller and verifier, core system apps, device admins and the agent).
A launcher is hidden only if another system launcher that is on now is left, not counting the wizard's, the agent's,
Settings' FallbackHome or any listed app, and only on a device whose setup wizard Android can name (`SETUP_WIZARD`). An
app the agent keeps, or that Android didn't hide, shows on the device's activity as "Apps not hidden at enrollment",
with why. When nothing is left to hide, the agent does nothing else. Only the Device Owner's user is affected.

Hiding an OEM's setup app can make the setup wizard crash when it next loads that app's part of its script. Closed, the
wizard restarts on its short provisioned path and finishes, skipping the remaining pages, Google's included. So that no
"has stopped" dialog waits for the person enrolling, the agent sets `DISALLOW_SYSTEM_ERROR_DIALOGS` before it hides
anything. It lifts it after setup completes (seen after the last restart, or at the next 10-minute heartbeat), after 30
minutes or the third reboot if setup never does, or at once if nothing could be hidden (`SetupQuiet`). Each crash only
closes the wizard's top page, though, and it reopens its history back to the QR scanner. So the agent then restarts the
wizard from scratch, opening its entry in a new task that replaces its own, which sends it down its short path to its
exit, repeated a few times while an app is hidden and setup is not complete (`SetupWizardRestart`). The agent keeps
where it is in that sequence, so after a process death it goes on at the next process start, with the restarts left and
within the same 30-minute cap. Never by hiding the wizard's package: Android then treats it as uninstalled and deletes
the Wi-Fi networks it saved, the setup Wi-Fi included. The restart has been seen working on a Lenovo TB311XU (Android
16) only.

The kiosk launcher waits on its splash for a pinned app that a running check-in batch is installing
(`PendingInstalls`, from the batch's start until that install ends) and opens it when it lands. A pinned app that
isn't installed and isn't on its way gets the grid's "not installed" notice. Permission rules for an app on its way
report `deferred: install pending` and keep the revision stale. After each installation the agent merges that
package's permission outcomes into the saved result before starting the next command. It reuses successful
writes from the installation handler. A server advertising `configProgress` receives this update immediately.
The next ordinary check-in also carries the saved result, including after an interrupted network request.

If the package is still missing after its install attempt, or the batch has no install for it, the rule reports
`deferred: app not installed`. The agent keeps the rule and can confirm the configuration revision. A failed
install keeps its own error. The agent applies the current rules when the package arrives or changes. To catch
missed Android broadcasts, each regular check-in checks the installation and update times of packages with rules.
Changes to permission outcomes are saved across restarts and reported against the original command and revision
through `permissionOutcomes` (protocol 1.21). An Android policy error still triggers configuration reconciliation.
