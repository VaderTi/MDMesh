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
2. Choose **Grant**, **Deny** or **Default** and click **Apply**. Each command changes one permission on one device.
3. Wait for the updated report. The agent checks the policy Android returned after the write and rescans the packages. If the command fails, scan again before retrying. A failed report can follow a successful policy change.

**Default** removes the administrator override. The current grant may remain unchanged. Use **Deny** to explicitly revoke access. The agent protects its own permissions and rejects changes to rules held by the configuration. Edit those under **Configurations → Applications → Permissions**. Device changes do not edit the shared configuration. Reinstallation, kiosk restrictions or subsequent configuration changes can affect them.

## Location

On Android 10 and later, search for **Background location** or `ACCESS_BACKGROUND_LOCATION`. The app must request this permission. Grant approximate location first, then precise if needed, then background. The console and agent check foreground access before a background grant. To stop background use while retaining foreground access, deny background only.

Profile owners on Android 12 and later can deny location but cannot force location grants. Android can reject changes to protected system packages. Verify the **On device** column after each change.

## Compatibility and storage

Protocol 1.17 adds [apps.permissions](../proto/registry.md) to the existing command queue. An empty request scans without writing. A change carries the package, permission and policy. The returned report contains package names, labels, system flags and runtime permission states. Treat command history as sensitive device inventory.

Older agents return `unsupported`. Update the console and the agent in the target profile, then request a fresh scan. No database migration is required for this feature.
