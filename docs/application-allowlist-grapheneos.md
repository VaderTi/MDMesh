# Application allowlist on GrapheneOS: investigation notes

Status: implementation in progress; device QA is still required. This records findings, implementation boundaries, and verification steps.

## Product requirement under consideration

The original request was to prevent app installation outside kiosk mode, including on secondary users. The refined requirement is that a user should be able to use only apps in an allowlist. These are different controls:

- Installation controls decide which installers or installation operations are permitted.
- Runtime controls make installed packages unavailable to launch.
- An installer-source restriction is not an app-package allowlist.

## Android and GrapheneOS mechanisms

### Restricting installation sources

- `DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY` is device-wide but does not block registered app stores.
- Android 17 QPR2 / minor SDK 37.2 adds `DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES`. It blocks registered app stores and their installations, but the API reference still allows privileged installers explicitly trusted by the system. It selects sources, not package names.
- In Owner, an APK opened from Vanadium installed while the registered-store restriction alone was effective. The agent now also requests `DISALLOW_INSTALL_UNKNOWN_SOURCES` and checks both effective restrictions. On the test device, Settings displayed install access as disabled by the administrator; the operator reported that external installs were blocked and MDMesh installs worked. Verify each installation path on the target device; a confirmed restriction alone does not prove enforcement.
- The Device Owner applies the restriction through its admin-scoped `DevicePolicyManager.addUserRestriction()` API. Android's Device Owner policy determines whether this key is global. The actual acceptance and enforcement of the 37.2 key by the target GrapheneOS build must be verified. Do not report global success unless both users show the effective restriction.
- `DISALLOW_INSTALL_APPS` is the broad restriction, but Android documents that it also prevents Device Owners and Profile Owners from installing apps. This conflicts with MDMesh `app.install` and agent/app updates while enabled.
- Temporarily clearing `DISALLOW_INSTALL_APPS` for MDMesh installation creates a window in which other installers are also allowed. It is not a per-installer exception.

### Restricting app use

- `DevicePolicyManager.setPackagesSuspended()` (API 24+) prevents a package from starting activities and hides its notifications. Some critical packages, including the active launcher and required package installer/verifier, cannot be suspended.
- The API is scoped to the user making the call. A Device Owner in User 0 must not be assumed to suspend packages for other users. The target device has an MDMesh Profile Owner in User 10, which may permit separately managed operations there.
- Each Android user needs its own agent enrollment/device record and a copy of the configuration. The DO in User 0 and PO in a secondary user each reconcile packages only in their own user. The enrollment token selects a configuration; issue one token per managed user with the same configuration. This is per-user enforcement, not one global suspension command.
- `setApplicationHidden()` makes an app unavailable while keeping its package/data, but it is also a post-install action and must be checked per user.
- PackageInstaller session callbacks may observe sessions, but a caller cannot abandon a session owned by another installer. `ACTION_PACKAGE_ADDED` arrives after installation, so package-event handling is remediation, not pre-install enforcement.
- GrapheneOS's “User-installed apps can be disabled” feature prevents a disabled installed app from running while preserving its data; it does not prevent installation. GrapheneOS also has a separate Owner control for disabling app installation by secondary users.

### App-use allowlist implementation

- A configuration can opt into restricting app use to packages assigned to that configuration with the `Install` action.
- Protocol 1.15 carries the optional `appAccess` section (`enabled`, `allowedPackages`). The server derives allowed packages from configuration applications whose action is `Install`; the list is distinct from kiosk's launcher allowlist.
- Agents advertise `packageAccess.suspendPackages` independently of device-wide app-management capabilities. The server strips `appAccess` for agents without this capability and exposes an `appAccessUnsupported` status.
- The section is per-user. Each managed Owner/Profile Owner agent instance must receive the configuration to enforce the same package policy in its own user. This does not make the Device Owner's suspension global.
- Empty enabled lists are rejected without changing package state; the console must also prevent saving that configuration. Turning the setting off releases packages MDMesh previously suspended.
- The agent suspends non-system installed apps outside the allowlist, then reconciles again on package add/remove events and config re-apply after boot. System apps and packages the OS refuses to suspend remain available; the feature does not promise that every visible package can be blocked.
- Suspension happens after installation. It does not cancel another installer's session or close the brief gap before the package-added event is handled. The `appInstallSources` restriction is a separate install-source control.
- Local state tracks packages MDMesh suspended so disabling the option only requests release of that set. Partial Android failures are reported on the `appAccess` outcome and retried by config reconciliation.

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

## Device QA checklist

1. Issue separate enrollment tokens for Owner and User 10, selecting the same configuration. Confirm two device rows with separate capabilities and config results.
2. Turn on the setting with one harmless user app assigned. Confirm only unassigned user apps suspend in each enrolled user and approved apps remain launchable.
3. Confirm system apps, the active launcher, Settings, package installer, and the MDMesh agent remain available, as designed.
4. Install a harmless unassigned test APK in each user. Verify it is suspended after package-added reconciliation; test whether a launch can race ahead of the receiver.
5. Assign the test app and sync: it should resume. Remove it from the allowlist and sync: it should suspend again. Turn the setting off: only MDMesh-managed suspensions should be released.
6. Reboot, switch users, repeat enrollment/capability/status checks, and test GrapheneOS “Install available apps”.
7. Test app installation sources separately (Files/browser, Play, Aurora/F-Droid, ADB, MDMesh `app.install`); record install, update, and launch results independently.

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
