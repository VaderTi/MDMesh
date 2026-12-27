# Create a configuration

<sub>[← README](../README.md) · **Create a configuration** · [Configuration settings](CONFIGURATION_SETTINGS.md) · [Put devices on it](ASSIGN_CONFIGURATION.md) · [When it doesn't apply](CONFIGURATION_PROBLEMS.md)</sub>

<a id="configurations"></a>A configuration is the set of apps, kiosk rules and restrictions a group of devices follows. Each device uses one
configuration. When you change it, every device that uses it applies the change and reports the result for each
setting.

On **Configurations**, each card shows the assigned app count, the main app and its version when known.
The list loads one summary for all the cards. Open a configuration to see its full app list.
If the summary fails, **Retry** refreshes the cards. A dash in **Apps** means the count is unavailable.

1. Open **Configurations** and select **New configuration**.
2. If there are built-in templates, choose **Blank configuration**, or **Based on** a template to copy its settings
   and apps, then select **Create**. With no templates, a blank configuration opens directly.
3. Give it a **Name** (it must be unique) and optionally a **Description**.
4. Set the [apps](#apps) and [settings](CONFIGURATION_SETTINGS.md), then select **Create configuration**.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="readme/page-configuration-dark.webp">
  <img src="readme/page-configuration-light.webp" alt="The configuration editor: its sections on the left, then the name, the apps to install and the kiosk switch">
</picture>

<a id="what-a-configuration-contains"></a>The editor has these sections: **Identity**, **Apps**, **Kiosk**, **Network**, **Security**, **Enrollment** and
**Legacy launcher settings**. A setting you change is marked **Changed** until you save.

When **Review configuration changes** opens, compare the old and new values by group. **Edit** takes you
back to the field. For secrets, the review shows only that the value changed. The console rechecks how many
assigned devices you can see and how many support configuration sync. Wiped devices are excluded. Individual
settings can require a newer agent. Devices outside your view can also receive these changes.

## Apps

Select **Add apps** to pick apps from your app library (the **Uploaded** and **System** tabs). For each app, **On
devices** says what happens:

| On devices | What happens |
|---|---|
| **Install** | Devices install it: within seconds with a live connection, otherwise at their next check-in. |
| **Do not install** | Keep the row and any existing installation and data. Skip new installations. |
| **Remove (legacy)** | Keep the row. MDMesh keeps the app and data. A legacy launcher receives a removal request and may delete both. |
| **Uninstall** | Keep the row. Remove the package and its data, including other versions and future installations, on devices applying the policy. |

Use **Remove row** to drop the assignment from the list. This sends no uninstall request.
When several entries share a name or package, check the version and package before choosing one. You can
review the selected APK's requested permissions before saving. An unavailable manifest is marked separately.
The uninstall warning shows visible assignments. The number of devices with that package installed is unknown.

The library takes your own APK uploads, apps from the F-Droid catalog, and links to an APK. Every install is checked
against the app's SHA-256: uploads and F-Droid apps have one already, and for a link you add it. The agent installs
apps without asking the device's user.

The **Main app** and the **Show in kiosk** column (shown once Kiosk mode is on) are kiosk settings: see
[Kiosk mode](KIOSK.md).

### App permissions

Under an app set to Install, **Permissions** lets you **Grant** or **Deny** each runtime permission the app asks for,
or leave it at **Default** (agent 0.5.0 or later, Device Owner). Each device applies what its Android version and the
installed app support. With protocol 1.21 the device can finish applying the configuration while an app is missing.
It keeps the rules and applies them when the assigned package is installed. Check the installation command for
download or installation failures. See [When an app is missing](device-permissions.md#when-an-app-is-missing).

Before saving, switching back to **Install** or showing the app in kiosk again restores the previous choices
unless you changed them yourself. Review the listed permission rules and main app that would be removed.
All installed versions of an Android package share a permission decision. If one grants a permission and another
denies it, use the links to those versions to resolve the conflict before saving.

To override a shared choice for one device, open **Devices → select a device → Permissions** and save a rule under
**This device**. **Inherit** restores the current shared choice. Copying a configuration copies only shared rules.
See [device permissions](device-permissions.md) for inactive assignments, Location and actual grant checks.

### App exceptions for one Android user

Open **Devices → Users**, select the user's app count, then **App policy exceptions → Edit rule**.
Search by label or package name. The list includes configuration assignments and library apps even if
the app is missing from the phone. Changes require device editing and application access.

* **Inherit from configuration** clears the exception. For Owner, the current configuration takes effect
  again. Its Uninstall rule can delete local data, so review the confirmation before saving.
* **Install** selects an APK version from the library. Android shares the version across users. An update
  can affect everyone who uses the app, and conflicting version pins are refused.
* **Uninstall** requests removal for that user, including the app's local data. Confirm before saving.
* **Unmanaged** leaves installation and removal to the operator. For Owner, this also allows that package
  through the assigned-apps restriction. To install an app manually despite a configuration Uninstall
  rule, save Unmanaged, wait for the configuration to sync, then install from Users.

The exception stays with the device, Android user serial and package across configuration changes.
Configuration membership rules apply to Owner. Secondary users retain their existing membership on
inheritance. A managed secondary user must be running and report a fresh app inventory before MDMesh
can apply an install or removal. Check Activity and the next inventory to verify the result.
Saving a rule records a device event. System, agent and kiosk protections still apply.

## Templates and copies

The built-in templates (marked **Built-in**) are view only. Use **Duplicate to edit** to make an editable copy.

Any configuration can be copied with **Duplicate**; devices stay on the configuration they had. When the list has both
kinds, **All**, **Custom** (made on this server) and **Built-in** filter it. The list shows custom configurations
first, the ones the most devices use at the top, then the built-in templates.

**Delete** is refused while devices still use the configuration: move them to another one first.

## Who can edit configurations

Roles decide who can open, create, copy and delete configurations, and who can move devices. An account can also be
limited to selected configurations in **Settings → Users & roles**
([Accounts](USER_MANAGEMENT.md#limit-what-an-account-reaches)).

**Next:** [Configuration settings](CONFIGURATION_SETTINGS.md)

## On other pages

These sections moved. Old links to them land here.

<a id="network-and-security"></a>[Network and Security](CONFIGURATION_SETTINGS.md#network-and-security) ·
<a id="lift-a-block"></a>[Lift a block](CONFIGURATION_SETTINGS.md#lift-a-block) ·
<a id="factory-reset-in-kiosk"></a>[Factory reset in kiosk](CONFIGURATION_SETTINGS.md#factory-reset-in-kiosk) ·
<a id="location-reporting-and-connectivity"></a>[Location reporting and Connectivity](CONFIGURATION_SETTINGS.md#location-reporting-and-connectivity) ·
<a id="kiosk"></a>[Kiosk](KIOSK.md) ·
<a id="enrollment"></a>[Enrollment](CONFIGURATION_SETTINGS.md#enrollment) ·
<a id="extra-qr-parameters"></a>[Extra QR parameters](CONFIGURATION_SETTINGS.md#extra-qr-parameters) ·
<a id="entries-mdmesh-checks"></a>[Entries MDMesh checks](CONFIGURATION_SETTINGS.md#entries-mdmesh-checks) ·
<a id="entries-never-added"></a>[Entries never added](CONFIGURATION_SETTINGS.md#entries-never-added) ·
<a id="legacy-launcher-settings"></a>[Legacy launcher settings](CONFIGURATION_SETTINGS.md#legacy-launcher-settings) ·
<a id="put-devices-on-a-configuration"></a>[Put devices on a configuration](ASSIGN_CONFIGURATION.md) ·
<a id="how-a-configuration-reaches-devices"></a>[How a configuration reaches devices](ASSIGN_CONFIGURATION.md#how-a-configuration-reaches-devices) ·
<a id="which-agent-a-configuration-needs"></a>[Which agent a configuration needs](ASSIGN_CONFIGURATION.md#which-agent-a-configuration-needs) ·
<a id="sync-status"></a>[Sync status](CONFIGURATION_PROBLEMS.md#sync-status) ·
<a id="when-a-configuration-doesnt-apply"></a>[When a configuration doesn't apply](CONFIGURATION_PROBLEMS.md) ·
<a id="retry-apply-or-sync-now"></a>[Retry apply or Sync now](CONFIGURATION_PROBLEMS.md#retry-apply-or-sync-now)
