# Location

<sub>[← README](../README.md) · [Find a device](DEVICES.md) · [Remote actions](REMOTE_ACTIONS.md) · **Location** · [Update the agent](UPDATE_AGENT.md)</sub>

The configuration sets whether devices report their last known location, a fresh GPS fix or nothing. The device page
shows what they reported on a map.

## Choose what devices report

1. Open **Configurations** and choose the devices' configuration.
2. Under **Network**, set **Location reporting**:

   | Option | What the device reports at each check-in |
   |---|---|
   | **Do not track** | Nothing (agent 0.3.4 or later; the server drops what an older agent still reports). |
   | **Last known (passive)** | The location the device already has. |
   | **GPS (fresh fix)** | A new fix each time: more accurate, and more battery. Without one (indoors, say), and always before Android 11, the last known location. |

3. Select **Save and apply**.

**Location services**, in the same section, is a separate setting: it turns Android's own location on or off
([Network and Security](CONFIGURATION_SETTINGS.md#network-and-security)).

## Location on one device

Open the device's **Control** tab and find **Location**. Each setting starts at **Use configuration**.

* **Location services** controls the Android switch. On and Off require Device Owner on Android 11 or
  later. **User controlled** releases management without changing the current switch position.
* **Location reporting** controls what the agent sends. **Off** stops reporting, **Last known** can
  return an older position, and **GPS** requests a fresh fix. Reporting alone cannot enable Android
  location services or grant permissions. Confirm the exception when enabling reporting over **Do not track**.
* **Location reporting interval** controls the minimum time between coordinate reports to MDMesh. In the
  configuration, leave it blank or set it to **0** to report at each check-in. On a device, leave the
  interval blank to inherit the configuration or enter **0** to explicitly use every check-in.
  The agent sends on the first successful check-in after the interval elapses. Other telemetry and
  commands keep using their usual check-ins. Agents without interval support report at each check-in.

Explicit settings survive configuration edits and reassignment. Choose **Use configuration** in a single
field or use the button to inherit both modes and the interval. Check the preview, then select **Apply** to save
for this device. Changing to a configuration that resumes reporting asks for confirmation. **Discard changes**
restores the saved choices without sending anything. A disconnected phone applies changes after reconnecting.
Once reporting is off on the server, subsequent check-ins cannot add coordinates, even from an older
agent. Existing history is retained. Changes appear in the device event log.


## See where a device has been

Open the device's **Location** tab. The map shows its location history for a time range from the last 30 minutes to the
last 7 days, or all of it. **Last fix** in the facts column shows the latest known point. Above the map,
check the saved service, reporting mode and interval and whether each comes from the configuration
or a device override. **View reporting settings** takes editors to the reporting field in **Control**.
Switching tabs keeps the draft on this device. The map uses saved settings until you apply the draft.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="readme/page-location-dark.webp">
  <img src="readme/page-location-light.webp" alt="The Location history card: a map with a dashed line through the locations, the oldest and the latest labeled with their times, the same locations in a list, and buttons for the last hour, 24 hours, 7 days or all">
</picture>

Pick a location, on the map or in the list, to see its coordinates. **Muted** and **Standard** switch the map's colors.

**Next:** [Update the agent](UPDATE_AGENT.md)
