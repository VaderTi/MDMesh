# Configuration settings

<sub>[← README](../README.md) · [Create a configuration](CONFIGURATIONS.md) · **Configuration settings** · [Put devices on it](ASSIGN_CONFIGURATION.md) · [When it doesn't apply](CONFIGURATION_PROBLEMS.md)</sub>

A configuration covers device settings from kiosk options to Wi-Fi, camera, factory reset and Safe Mode. This page
explains the **Network**, **Security** and **Enrollment** sections of the editor. The others are on
[Create a configuration](CONFIGURATIONS.md#apps) (apps and their permissions) and [Kiosk settings](KIOSK_SETTINGS.md).

## Network and Security

In **Network**, use **Networks and radios** for Wi-Fi and Bluetooth, **Location** for the reporting interval,
and **Command delivery** for connectivity. Links at the top jump directly to the interval and delivery fields.
In **Security**, **App installation and launch** groups the rules
for outside installs and restricting apps to those assigned. The same heading in **Apps** opens these controls.
Use **Kiosk settings** to switch kiosk mode on, then follow the link back to choose the main app in **Apps**.

Most of these settings have three states:

| State | Meaning |
|-------|---------|
| **Not managed** | MDMesh doesn't change the setting. |
| **Allow** / **On** | MDMesh allows it, or turns it on. |
| **Block** / **Off** | MDMesh blocks it, or turns it off. |

| Section | Settings |
|---------|----------|
| Network | **Wi-Fi settings**, **Wi-Fi radio** (agent 0.3.4), **Location services** (agent 0.5.0, Android 11 or later), **Bluetooth**, **Location reporting**, **Connectivity** (agent 0.4.0) |
| Security | **Camera**, **Accounts** (agent 0.7.0), **USB storage**, **Screenshots**, **Factory reset**, **Safe Mode** |

**Keep Wi-Fi on** checks the radio when the Device Owner agent starts and at each background heartbeat, even offline.
If Wi-Fi is off, the agent turns it back on. Heartbeats are scheduled about 10 minutes apart and can run later
when Android is idle. Earlier agents apply this mode as **On** and report Wi-Fi maintenance as unsupported.
The **Wi-Fi radio** card on a device's page can override the configuration for that device.
Choose **Use configuration** to inherit its profile again, or **Not managed** to release Wi-Fi control on that device.


### Lift a block

**Not managed doesn't undo a block.** Switching a setting from Block to Not managed leaves the device as it is,
blocked included. To lift a block, set the setting to **Allow**.

The exceptions:

| Setting | What Not managed does |
|---|---|
| **Wi-Fi radio**, **Location services** | Lifts their lock. |
| **Camera** (agent 0.5.0 or later) | Restores the camera after an MDMesh camera block. |
| **Bluetooth**, **USB storage**, **Wi-Fi settings**, **Screenshots**, **Factory reset** (agent 0.7.0 or later) | Lifts an MDMesh block. On a device in kiosk, the Factory reset block stays until kiosk ends. |
| **Accounts** (agent 0.7.0 or later) | Lifts a block the configuration set on adding and removing accounts. Block stops people adding accounts; an app that manages its own accounts can still add them itself. |
| **Safe Mode** (agent 0.3.7 or later) | Blocks Safe Mode on a configuration with kiosk on and on any device in kiosk, and otherwise allows it, lifting an earlier block. |

### Factory reset in kiosk

From agent 0.6.0, a device in kiosk can't be factory reset from its settings, whatever this setting says. **Allow**
takes effect when kiosk ends ([Kiosk mode](KIOSK_SETTINGS.md#while-a-device-is-in-kiosk)).

A configuration applied in kiosk reports it as deferred. The result shown refreshes with the next configuration change,
not when a device enters or leaves kiosk by itself. The console's Wipe still works.

### Location reporting and Connectivity

**Location reporting** (Do not track, Last known (passive), GPS (fresh fix)) sets what location MDMesh collects.
**Connectivity** (Battery-saver, Always-on, or **—** for not managed) sets how the device keeps its live connection to
the server. Each setting's help text in the console explains the details.

In Battery-saver, the agent's default, a device connects only while its screen is on or it's charging. The rest of the
time Sync now and new commands wait for its next check-in, usually within 10 minutes, and Sync now says so.

Set Always-on here for devices that must take commands at once.

### Full telemetry interval

Set **Network → Command delivery → Full telemetry interval (minutes)** to a whole number from
1 through 1440. For example, 30 requests a full report every half hour. A blank configuration
keeps reporting on each check-in. In **Devices → Control → Location and telemetry**, an individual
value overrides the configuration. Clear the device field to inherit it again.

The timer runs while the service is active. The first scheduled report has a random delay of up
to 10% of the interval, capped at one minute. Sleep and network loss can delay a report. A process
start, **Sync now** on a connected device, an active network change or a change to users or installed
apps may bring a full report forward. A Wi-Fi change behind the same active VPN may only appear
in the next full report. Power and low battery events trigger a compact update. The service groups
changes for two seconds and waits 30 seconds after each event report before sending another one.

The device status shows WebSocket connectivity and the age
of the full report separately from last contact. A newer contact can update compact state such
as battery and kiosk status while the previous full report remains visible.

Commands and location retain their own schedules. An ordinary command wake can skip a GPS fix.
The next eligible check-in will collect it. The idle heartbeat and WorkManager still run even
with a long reporting interval.

## Enrollment

Enter **Setup Wi-Fi name (SSID)**, then **Setup Wi-Fi security** and the password if required. The default
is WPA/WPA2. The editor runs the same checks as **Enroll** without creating a code. Enterprise (EAP) and
networks with invalid keys stay out of the setup QR. Open networks omit the password while keeping any
saved value in the configuration. A password included in the QR is plain text. After enrollment the
**Wi-Fi radio** setting under **Network** controls the radio.

### Extra QR parameters

**Extra QR parameters** holds any other Android provisioning entry for the enrollment QR code (a name starting with
`android.app.extra.`), as one JSON object:

```
{
  "android.app.extra.PROVISIONING_LOCALE": "fr_FR",
  "android.app.extra.PROVISIONING_TIME_ZONE": "Europe/Paris",
  "android.app.extra.PROVISIONING_USE_MOBILE_DATA": true,
  "android.app.extra.PROVISIONING_ALLOW_OFFLINE": true
}
```

The **Enroll** page adds the entries to the QR code it shows for the configuration and sums them up under **Setup** (a
token used without the code carries none of them). Like the Wi-Fi password, the entries are in the QR code in plain
text.

<details>
<summary>What the field accepts</summary>

The members without the braces, as the legacy launcher's console took them, are read too, and saved as an object the
next time the configuration is saved. A name given twice keeps its last value.

Typed text that isn't one JSON object can't be saved, nor a number JSON can't hold exactly (out of range, or a whole
number past 2^53). Text stored before that can't be read is kept as it is until it is fixed, and stays out of the code.

</details>

### Entries MDMesh checks

MDMesh checks the value of the entries it knows, and leaves out a value the entry doesn't take:

| Entry | Value |
|---|---|
| `PROVISIONING_LOCALE` | A locale, such as `fr_FR`, `es_419` or `zh_Hans_CN` |
| `PROVISIONING_TIME_ZONE` | A tz database name such as `Europe/Paris`, with its capitals |
| `PROVISIONING_SKIP_EDUCATION_SCREENS`, `PROVISIONING_USE_MOBILE_DATA`, `PROVISIONING_ALLOW_OFFLINE`, `PROVISIONING_WIFI_HIDDEN`, `PROVISIONING_SENSORS_PERMISSION_GRANT_OPT_OUT` | true/false |
| `PROVISIONING_LOCAL_TIME` | Milliseconds since 1970 |
| `PROVISIONING_ORGANIZATION_NAME` | Text, up to 100 characters |
| `PROVISIONING_SUPPORT_URL` | An https address, up to 200 characters |

Any other entry named `android.app.extra.NAME`, in capitals, goes in the code as typed when its value is text, a number
or true/false. MDMesh can't check those, and a wrong name or value can stop the device's setup, so the editor and the
Enroll page point them out.

Whether an entry has an effect is up to Android: in a QR code, for instance, Android's own setup ignores
`PROVISIONING_SKIP_EDUCATION_SCREENS`.

### Entries never added

The editor and the Enroll page say so when the field has one of these. They never go in the Enroll page's code:

- Wi-Fi entries. Wi-Fi comes from the setup Wi-Fi above and the Enroll page; only `PROVISIONING_WIFI_HIDDEN` goes in,
  with the Enroll page's network.
- Entries about the agent's package (`PROVISIONING_DEVICE_ADMIN_…`) or a role holder's (`PROVISIONING_ROLE_HOLDER_…`).
- The enrollment extras.
- MDMesh's own defaults (system apps stay enabled, so the Play Store does too; no encryption step).

The legacy launcher's server QR (`LEGACY_DEVICE_API=1`) reads the field in both forms and adds every entry to its own
code, without these checks.

## Legacy launcher settings

Older settings that only the legacy launcher read (collapsed: select **Show settings**). The MDMesh agent doesn't
apply them; they stay stored with the configuration. [Moving from the legacy launcher](LEGACY_LAUNCHER.md) says what
to set again and what replaces each one.

**Next:** [Put devices on a configuration](ASSIGN_CONFIGURATION.md)
