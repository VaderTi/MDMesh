# Device permissions

Open **Devices → select a device → Apps** and choose the Android user. **Installed apps** lists non-system apps
for that user and contains the **Install app**, **Uninstall** and **Permissions** actions. The app count in
**Users** links to the same list. Older agents may only have a saved Owner list of launchable apps.

<a id="permissions-in-users"></a>
## Permissions for one app

Select **Permissions** next to the app. Check the user serial, package, version and last scan. **Scan now**
asks the agent for that installation. This also works for apps installed outside the MDMesh catalog.
Existing device access controls apply to saved reports. Scanning and applying changes require device
editing rights and a running, unlocked session. Stopped users keep the last saved report for viewing.
MDMesh does not start sessions or queue changes for the next unlock.

Choose up to 32 changes and apply them together. The Android permission flag, administrator policy,
app operation mode (when available) and saved rule may differ. Android can restart the app when access
is revoked. A fixed permission can also lock the user's controls for its group. After a partial failure,
review each result and scan again. A scan expires for editing after 15 minutes or a change of installation.

- In Owner, this dialog makes one-time changes. Use **Apps → Permissions overview** on the device for a managed rule.
  Configuration, device overrides and kiosk behavior retain their existing priority.
- In an affiliated secondary user created by MDMesh, **Grant** and **Deny** save an independent rule
  inside that user. The agent checks it after unlock, package updates and successful app inventories.
  Owner's configuration is not copied. A new installation, signer change or different user requires
  fresh choices. Newly requested permissions do not gain access automatically. Recheck location when
  the APK changes its requested location permissions.
- **Default** removes the local rule and releases the Android policy. Existing access may stay granted.
  Use **Deny** to block access.

The agent, other active administrators, protected kiosk apps and packages sharing a UID are read-only.
Android may forbid a sensor grant. Location options depend on the requested accuracy and background access.
On GrapheneOS, Network and Sensors appear if Android reports them as runtime permissions. Contact Scopes
and Storage Scopes are independent. This editor cannot assign special access such as Accessibility.

## Permissions overview for a user

Switch to **Permissions overview** in **Apps**. The Owner view supports managed rules, scans and lock release.
To scan a secondary user, choose a running and unlocked user created by MDMesh and select **Scan user permissions**.
Search by app, package or permission. The report shows its time and how many non-system apps it covers. When a
report is partial, results apply only to the apps listed. An older agent can still scan one app at a time.
A saved overview cannot authorize an edit. Open the app and use a current, installation-specific scan.

## Override a shared rule on one device

Open **Devices → select a device → Apps → Owner → Permissions overview**. The managed list contains the apps set to **Install** in the
device's current configuration. To edit, you need device editing rights and access to the device and configuration.
The agent must report support for configuration and runtime permission management. Use the Device Owner registration.

1. Find an app. **Configuration** shows the shared rule. An assigned APK with known permissions can be configured
   before installation. If its manifest is unavailable, install the app and choose **Scan now**.
2. Under **This device**, choose **Grant**, **Deny** or **Inherit** for as many rows and apps as needed.
   **Save changes** submits the entire selection for this device, including rows hidden by search or pagination.
   A grant or denial pins the choice even when it matches the shared value today. **Discard** clears the draft.
3. Check **Effective policy** and wait for a successful configuration sync. An unchanged effective value needs no
   new sync. A change can reapply the whole configuration, including kiosk and Wi-Fi settings. An offline device or
   an app installed by an earlier command may still use the previous policy until the device applies the new one.
4. Select **Scan now** to check what Android reports. **On device** is the last report and can predate your edit.
   If the report predates the last successful configuration apply, the console suggests scanning again.
   The reminder clears when a new scan starts. **Configuration in sync** describes the configuration only.

Save up to 256 changes together. A location group counts as one change. The server checks the whole selection
against the version you edited. If another editor changes the rules, discard the stale draft, review the
current settings and make your selections again. A failed validation saves none of the changes. One-time
commands have their own **Apply** button and take effect independently.

Choose **Inherit** and **Save changes** to remove the device rule. The current shared value takes effect. With no shared
rule the agent returns control to Android. The current grant or denial remains until the user or Android
changes it. This applies to MDMesh installs and kiosk apps too. Use **Deny** to require a refusal.

Rules follow the same catalog app and package through APK updates and configuration changes. Removing **Install**
or changing the package leaves an inactive rule you can clear. Restoring the same assignment reactivates it.
Resolve duplicate assignments before adding rules. Deleting a device or catalog app deletes its rules.

## When an app is missing

With protocol 1.21, **In sync (some settings deferred)** can mean that an assigned app is missing. Its permissions
show **Deferred · app not installed**. The device keeps the rules and applies the latest ones when that package
is installed. Other settings can finish syncing. A failed permission write or another configuration error still
needs attention.

Check the **package name** in the assignment. Two apps with the same display name can have different packages.
Only the assigned package receives its rules. Check the installation command separately if it failed. Saving a
permission does not install an APK. After installation, check the permission result at the next check-in and use
**Scan now** to refresh **On device**.

Older agents can show **Out of sync** with automatic retries paused. Update the agent or use **Retry apply**
after installing the missing package if the device has not reported the installation.

## Reading a report

The console shows the last successful report available in command history and its completion time. A device editor can request a scan or apply a change. Other viewers with access to that history can read the saved report. Search by application label, package name or permission. Clear **Show system apps** to hide system packages.

| Column | Meaning |
| --- | --- |
| Runtime permission | A dangerous permission requested by the installed package. Apps with none still appear. |
| On device | The permission flag at scan time, qualified by Android operation restrictions and conflicting readings. |
| Admin policy | The Android policy reading. Unknown means the agent could not read it or the available evidence conflicts. |

### Review and release old permission locks

**Fixed** means Android reports administrative control. A permission can be granted while system privacy
controls block its use. For example, turning off the microphone for the whole phone can make a granted
permission look denied to the agent. **Blocked by AppOps** describes the observed operation. It does
not identify which switch or policy blocked it. **Device location is off** reports the device switch.
The app's own grant may become effective again when the restriction ends.

In **Apps → Owner → Permissions overview**, run **Scan now**. Use **Rule source** to distinguish the configuration, device override,
manual decision, saved user rule, verified legacy lock, unknown source or unmanaged access. A source
identifies who set or manages a rule. It does not prove that the app can currently use the permission.
Older agents did not keep per-installation evidence for automatic grants. Their locks can appear as
**Unknown source** even when MDMesh installed the app.

1. Review the app summaries and expand an app to see each permission. Compare **Current access** with the reported
   admin policy. The console hides system apps.
2. Choose **Release lock** for a permission, **Release app locks** for an app or **Release matching locks** for all
   matching pages. Review the preview and uncheck any entries to keep. Select up to 100 per request.
3. Confirm the release to return control to Android. The existing grant or denial can remain.
   Run another scan after a failure. A batch can stop after some entries have already changed.

This action requires a recent Owner scan (15 minutes). It excludes current configuration and device
rules, known manual decisions, the agent, active admins, kiosk-protected apps and shared UIDs.
For known manual locks use the individual control. For secondary users use **Apps** and select that user.
Remove explicit configuration rules or device overrides at their source.

Android can retain the grant flag when the administrator denies access. **Blocked by AppOps** indicates an
operation Android ignores or rejects. **Foreground only** indicates a foreground restriction. **Conflicting
reports** means the grant flag and admin denial disagree and the report cannot establish a block. Older agents
may lack the operation mode. Check the app in the same Android profile if the result remains unclear.
Device settings such as the location switch can still restrict access. Special access such as drawing over
other apps is outside this report.

## One-time changes

For apps outside **Install**, changes use the last scan and a one-time command. To release an old one-time policy
on an assigned app, clear competing rules first, wait for sync, scan again and select **Use Default once**.

1. Find the package and permission. Check the profile and scan time before editing a system service.
2. Choose **Grant**, **Deny** or **Default** and click **Apply**. Each command changes one permission or one location group on one device.
3. Wait for the updated report. The agent checks the policy Android returned after the write and rescans the packages. If the command fails, scan again before retrying. A failed report can follow a successful policy change.

**Default** releases the one-time policy. The current grant may remain unchanged. The agent protects its own
permissions and rejects one-time changes to managed permissions. Reinstallation, kiosk restrictions and subsequent
configuration changes can affect one-time settings.

## Editing permissions in a shared configuration

Open **Configurations → select a configuration → Apps**. Find an app set to **Install** and expand **Permissions** below its package name. The count includes **Location** once, even if the app requests several location permissions. The app icon, installation action and removal button stay in the header area when you expand the panel.

Choose a policy in the row for each permission. For **Location**, choose the access mode and use **Precise location** when available. On a wide screen the switch sits beside the mode selector. On narrower screens it moves below the selector, and labels stack above the controls on phones.

Review the devices using this configuration before choosing **Save and apply**. Each device inherits changes except
where it has a pinned rule. To inspect its reported grants, open **Permissions** and select **Scan now**.

## Location

Open **Location** in the device report or the configuration editor. Search also matches the individual Android permission names. Photo location is separate.

| Mode | Result |
| --- | --- |
| Allow all the time | Allow foreground and background access. Available when the app requests both. |
| While using the app | Allow foreground access and deny background access when requested. |
| Don’t allow | Deny all requested location permissions. |
| Default | Release all location overrides. Android may retain an existing grant. |

**Precise location** is available for apps requesting both coarse and fine location. Turn it off for approximate access. Apps with only one precision level use that level. A new grant defaults to approximate when both are available. **Custom settings** indicates an existing combination that does not match a mode. It stays unchanged until you choose a replacement.

Android can add approximate location to an app that declares only precise location. A fresh report matching the
assigned APK version lets the device editor include this extra level. A shared denial of precise location alone
can leave approximate access available. Select **Don’t allow** under **This device** to block both levels.
For an APK declaring precise location without approximate location, new device grants require a matching scan.
Check the assigned version, update the agent and scan again. **Don’t allow** and **Inherit** remain available.

For an individual rule, **Save changes** applies to the whole group. The server also pins a denial for any missing member,
so a future APK adding background or precise access cannot inherit a grant. **Inherit** clears all three choices.
Android applies them individually. If one fails, review the individual results and retry after correcting the cause.
Scan again to check the result. A one-time **Apply** requires a fresh report from an agent supporting protocol 1.18
and attempts to restore the previous state on failure.

Profile owners on Android 12 and later can deny location but cannot force location grants. Android can reject changes to protected system packages. Verify the **On device** column after each change.

### How the mode maps to Android permissions

The table assumes the app requests all three permissions. The agent only changes permissions the app requests. In the configuration editor, choosing Default removes the group’s rules and leaves other permissions intact.

| Access | Precise location | ACCESS_COARSE_LOCATION | ACCESS_FINE_LOCATION | ACCESS_BACKGROUND_LOCATION |
| --- | --- | --- | --- | --- |
| Allow all the time | On | Grant | Grant | Grant |
| Allow all the time | Off | Grant | Deny | Grant |
| While using the app | On | Grant | Grant | Deny |
| While using the app | Off | Grant | Deny | Deny |
| Don’t allow | Inactive | Deny | Deny | Deny |
| Default | Inactive | Default | Default | Default |

For example, to let a navigation app use accurate location only while in use, choose **While using the app**, turn on **Precise location** and apply. Check the new report for both the mode and accuracy. If an app update changed the permissions it requests since the scan, the agent rejects the stale command. Scan again and review the new choices.

## Compatibility and storage

Protocol 1.17 adds [apps.permissions](../proto/registry.md) to the existing command queue. An empty request scans without writing. A change carries the package, permission and policy. The returned report contains package names, labels, system flags and runtime permission states. Treat command history as sensitive device inventory.

Agents predating the scan command return `unsupported`. Protocol 1.18 adds `locationModes: true` for grouped one-time
changes. Persistent rules use the existing `config.apply` section. The server stores device choices separately from
configuration rules and reports. See [upgrade notes](UPGRADING.md#individual-app-permissions).
