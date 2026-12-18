# Device permissions

Use **Devices → select a device → Permissions → Scan now** to inspect the Android user or profile in which the agent runs. Each profile reports separately. A scan covers all packages visible to the agent, including system services without launcher icons. The existing Apps tab and kiosk picker still list launchable apps.

## Reading a report

The console shows the last successful report available in command history and its completion time. A device editor can request a scan or apply a change. Other viewers with access to that history can read the saved report. Search by application label, package name or permission. Clear **Show system apps** to hide system packages.

| Column | Meaning |
| --- | --- |
| Runtime permission | A dangerous permission requested by the installed package. Apps with none still appear. |
| On device | Android's grant flag at scan time. An unavailable flag appears as Unknown. |
| Admin policy | The policy read from Android DevicePolicyManager. Unknown means the agent could not read it. |

A grant alone does not prove the app can use a resource. AppOps, foreground requirements and device settings such as the location switch can still restrict access. Special access such as drawing over other apps is outside this report.

## Changing a permission

1. Find the package and permission. Check the profile and scan time before editing a system service.
2. Choose **Grant**, **Deny** or **Default** and click **Apply**. Each command changes one permission or one location group on one device.
3. Wait for the updated report. The agent checks the policy Android returned after the write and rescans the packages. If the command fails, scan again before retrying. A failed report can follow a successful policy change.

**Default** removes the administrator override. The current grant may remain unchanged. Use **Deny** to explicitly revoke access. The agent protects its own permissions and rejects changes to rules held by the configuration. Edit those under **Configurations → Applications → Permissions**. Device changes do not edit the shared configuration. Reinstallation, kiosk restrictions or subsequent configuration changes can affect them.

## Editing permissions in a shared configuration

Open **Configurations → select a configuration → Apps**. Find an app set to **Install** and expand **Permissions** below its package name. The count includes **Location** once, even if the app requests several location permissions. The app icon, installation action and removal button stay in the header area when you expand the panel.

Choose a policy in the row for each permission. For **Location**, choose the access mode and use **Precise location** when available. On a wide screen the switch sits beside the mode selector. On narrower screens it moves below the selector, and labels stack above the controls on phones.

Review the devices using this configuration before choosing **Save and apply**. The configuration applies to all of them. To inspect a single device’s reported grants, open its **Permissions** tab and select **Scan now**.

## Location

Open **Location** in the device report or the configuration editor. Search also matches the individual Android permission names. Photo location is separate.

| Mode | Result |
| --- | --- |
| Allow all the time | Allow foreground and background access. Available when the app requests both. |
| While using the app | Allow foreground access and deny background access when requested. |
| Don’t allow | Deny all requested location permissions. |
| Default | Release all location overrides. Android may retain an existing grant. |

**Precise location** is available for apps requesting both coarse and fine location. Turn it off for approximate access. Apps with only one precision level use that level. A new grant defaults to approximate when both are available. **Custom settings** indicates an existing combination that does not match a mode. It stays unchanged until you choose a replacement.

Choose **Apply** on a device or save the configuration. A direct device change requires a fresh report from an agent supporting protocol 1.18. If any member of the group is configured, edit the group in the configuration. Android applies the permissions individually. On failure the device command attempts to restore the previous state. Scan again to check the result.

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

Agents predating the scan command return `unsupported`. An agent that can scan but omits `locationModes: true` still supplies a readable report. The console enables grouped writes only after a supporting agent reports that flag. Protocol 1.18 adds this flag and the grouped request while preserving single-permission commands. Update the console and the agent in the target profile, then request a fresh scan. No database migration is required.
