# Application allowlist on GrapheneOS: investigation notes

Status: implementation in progress. This records findings, device observations, and the current delivery boundary.

## Product requirement under consideration

The original request was to prevent app installation outside kiosk mode, including on secondary users. The refined requirement is that a user should be able to use only apps in an allowlist. These are different controls:

- Installation controls decide which installers or installation operations are permitted.
- Runtime controls make installed packages unavailable to launch.
- An installer-source restriction is not an app-package allowlist.

## Android and GrapheneOS mechanisms

### Restricting installation sources

- `DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY` is device-wide but does not block registered app stores.
- Android 17 QPR2 / minor SDK 37.2 adds `DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES`. It blocks registered app stores and their installations, but the API reference still allows privileged installers explicitly trusted by the system. It selects sources, not package names.
- `DevicePolicyManager.addUserRestrictionGlobally()` is the API for setting a restriction across users. The actual acceptance and enforcement of the 37.2 key by the target GrapheneOS build must be verified. Do not report global success unless both users show the effective restriction.
- `DISALLOW_INSTALL_APPS` is the broad restriction, but Android documents that it also prevents Device Owners and Profile Owners from installing apps. This conflicts with MDMesh `app.install` and agent/app updates while enabled.
- Temporarily clearing `DISALLOW_INSTALL_APPS` for MDMesh installation creates a window in which other installers are also allowed. It is not a per-installer exception.

### Restricting app use

- `DevicePolicyManager.setPackagesSuspended()` prevents a package from starting activities and hides its notifications. Some critical packages, including the active launcher and required package installer/verifier, cannot be suspended.
- The API is scoped to the user making the call. A Device Owner in User 0 must not be assumed to suspend packages for other users. The target device has an MDMesh Profile Owner in User 10, which may permit separately managed operations there.
- This device's actual topology offers a possible non-OS-fork design: use the DO instance for Owner and a Profile Owner instance in each secondary user to reconcile that user's own app allowlist. This works only if every managed user is provisioned with the agent as a PO and receives the right policy. The current server/device identity and capability model must be checked before assuming multiple per-user agents can share one physical-device configuration; current capability collection explicitly gates app management on `isDeviceOwner`.
- `setApplicationHidden()` makes an app unavailable while keeping its package/data, but it is also a post-install action and must be checked per user.
- PackageInstaller session callbacks may observe sessions, but a caller cannot abandon a session owned by another installer. `ACTION_PACKAGE_ADDED` arrives after installation, so package-event handling is remediation, not pre-install enforcement.
- GrapheneOS's “User-installed apps can be disabled” feature prevents a disabled installed app from running while preserving its data; it does not prevent installation. GrapheneOS also has a separate Owner control for disabling app installation by secondary users.

## Current MDMesh implementation

- The Android agent is currently configured with `compileSdk = 36`, `targetSdk = 36`, `minSdk = 28`. The restriction is sent by its stable string key; runtime support is gated by major/minor SDK version. Target SDK need not be raised solely for `addUserRestrictionGlobally()` because current target 36 is already above API 34.
- `agent-android/app/src/main/kotlin/com/mdmesh/agent/service/PackageEventReceiver.kt` currently records package add/remove telemetry; it does not enforce an allowlist.
- `agent-android/core/src/main/kotlin/com/mdmesh/core/install/InstallManager.kt` installs MDMesh-delivered APKs through `PackageInstaller` sessions.
- Current config app reconciliation manages desired installations, but that does not by itself make the list an execution allowlist.

## Current implementation change

- Configuration policy `appInstallSources` is being added. `false` requests the Android 17 QPR2 global restriction that blocks user-controlled stores and sideloading; `true` clears MDMesh's restriction; an omitted value leaves the policy unmanaged.
- The restriction is advertised only by a Device Owner agent in User 0 on Android SDK 37.2 or newer.
- The agent's `app.install` handler now checks that it is running as Device Owner in User 0 before invoking PackageInstaller.
- These controls govern installation sources and install target. They do **not** yet suspend previously installed applications outside the app allowlist. Full runtime allowlist enforcement, especially in secondary users, remains separate work.
- It is still unverified whether this GrapheneOS build permits MDMesh PackageInstaller sessions while the source restriction is active. Do not enable this configuration on the working phone until that device test is performed.

## Target-device baseline

Observed over ADB on 2026-12-15:

- Device: Pixel 10a (`stallion`), GrapheneOS Android 17, SDK 37, build incremental `2026121001`.
- User 0 (“Owner”) runs `com.mdmesh.agent/.admin.AdminReceiver` as Device Owner.
- User 10 (“User 1”) is also running and has the same MDMesh component as Profile Owner.
- Both users have `com.mdmesh.notificationrules`; representative user apps include Play Store, Aurora Store, Telegram, and Threema.
- At the time of the read-only snapshot, neither active user showed `no_install_apps`, `no_install_unknown_sources_globally`, or `no_install_unknown_sources_including_registered_app_stores` as active. No app policies were changed during baseline capture.
- ADB Wireless debugging was paired successfully. The current Wi-Fi ADB endpoint is `192.168.88.165:40627`; the one-time pairing code is not recorded here.

## Reversible experiment performed

Using the Android shell package manager, `com.mdmesh.notificationrules` was temporarily suspended first for User 0 and then for User 10. In each case, `dumpsys package` showed `suspended=true` only for the selected user; the other user's state remained `false`. Each operation was immediately reversed with `cmd package unsuspend`, and both users ended with `suspended=false`.

This confirms that the OS package state is per-user and that suspension is reversible. It does not prove Device Owner/Profile Owner API authorization, because the test command ran as ADB shell rather than through the MDMesh DPC.

## Next device checks

1. Through the MDMesh DO in User 0, set and clear the 37.2 restriction with the explicit global DPM API; read effective state in Owner and User 10.
2. Repeat through the Profile Owner in User 10 only if the policy/API design needs profile-local control; capture ownership and policy results separately.
3. Through the actual DPC API, suspend and unsuspend one noncritical test package in each user; verify that one user's operation leaves the other unchanged and that critical packages are rejected/reported.
4. Verify how each PO/DO agent instance enrolls and reports capabilities, and how the server maps per-user policies to the physical device.
5. Try a harmless test APK from Files/browser, Play, GrapheneOS App Store, Aurora/F-Droid, ADB, and MDMesh `app.install` with each restriction mode. Record whether install, update, and launch are blocked separately.
6. Test new package detection, app launch race, reboot/reconciliation, Owner and secondary user switch, and GrapheneOS “Install available apps”.

## References

- [Android `DISALLOW_INSTALL_APPS`](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_APPS)
- [Android global unknown-source restriction](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
- [Android API 37.2 registered-store restriction](https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES)
- [Android `addUserRestrictionGlobally`](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#addUserRestrictionGlobally(java.lang.String))
- [Android `setPackagesSuspended`](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#setPackagesSuspended(android.content.ComponentName,java.lang.String%5B%5D,boolean))
- [Android `setApplicationHidden`](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#setApplicationHidden(android.content.ComponentName,java.lang.String,boolean))
- [Android PackageInstaller sessions](https://developer.android.com/reference/android/content/pm/PackageInstaller)
- [GrapheneOS disabling secondary-user app installation](https://grapheneos.org/features#disabling-app-installation)
- [GrapheneOS disabling user-installed apps](https://grapheneos.org/features#user-installed-apps-can-be-disabled)
