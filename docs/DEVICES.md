# Find a device

<sub>[← README](../README.md) · **Find a device** · [Remote actions](REMOTE_ACTIONS.md) · [Location](LOCATION.md) · [Update the agent](UPDATE_AGENT.md)</sub>

<a id="devices"></a>Once a device is enrolled ([enrolling devices](ENROLL.md)), the console shows what it reports and lets you act on it.
The **Devices** page lists every device with its status. Search, filters and sorting narrow the list.
The status counts describe the current selection of filters. **Fleet total** includes all devices you can see.
Remove individual filters to widen the results. The list refreshes about once a minute while visible and when
you return to the tab. If a refresh fails, check the last successful update and retry before acting.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="readme/page-devices-dark.webp">
  <img src="readme/page-devices-light.webp" alt="The Devices page: search and filters above a list of devices, each with its status, configuration, Android version and when it was last seen">
</picture>

**Overview** checks online devices for issues. The configuration counts include offline devices with a last
known result. Select an out-of-sync count to see the corresponding devices. Deferred settings are included
in the in-sync count. Check the coverage and time of the last check before interpreting a partial result.
**Retry missing activity** requests the failed event feeds again.

Open a device and use the **Devices** breadcrumb to return to the same search, filters, page and row.
The console holds the search in memory for that visit. Reloading the page discards it. A previous bulk
selection stays cleared. Clearing the search keeps the other filters.

## The device page

Select a device to open its page. It has tabs for remote actions, telemetry (hardware, battery, storage, network),
apps, users, VPN, activity and location. When the strip overflows, **All sections** shows the current tab
and lets you open any section. On small screens the **Actions** menu sits beside the user, app or tunnel.

In **Activity**, **Events** and **Commands** show up to 200 recent entries each, 25 per page. A command result
in **Overview** or **Events** opens **Commands** with the corresponding ID. Search and the result filter cover
all loaded commands. To approve diagnostics, open **Diagnostics** and enter the eight digits shown on the phone.
Only accounts with the diagnostics permission see this action.

Selecting a recent event opens its row or explains that it falls outside the available history. If telemetry,
events or commands fail to load, use **Retry** or wait for the next automatic check. A warning marks retained
data with the time of the last successful load.

The **Apps** tab lists the device's apps that have a launcher icon, from its latest scan. It has a search and a CSV
export.

To limit who can act on which devices, see [Accounts](USER_MANAGEMENT.md). The
[audit log](OPERATIONS.md#server-logs) holds what each console user did, and from where.

## Reported devices

These are devices people named in an issue. The list isn't a compatibility test: a device that isn't here may work
just as well.

| Model | Android | Reported | Issue | Status |
|---|---|---|---|---|
| iiyama TW1025LASC | 16 | RustDesk doesn't start after a reboot with kiosk mode on | [#336](https://github.com/MDMesh-app/MDMesh/issues/336) | Open |
| Samsung Galaxy S21 Ultra | 14 | Fresh-fix location kept sending a day-old position indoors | [#335](https://github.com/MDMesh-app/MDMesh/issues/335) | Open |
| Lenovo Tab TB311XU | 16 | In a one-app kiosk, Android's app handle shows and Back leaves the app | [#300](https://github.com/MDMesh-app/MDMesh/issues/300) | Open |
| Samsung Galaxy A17 | 16 | No phone calls, Quick Settings or hidden apps in a multi-app kiosk | [#278](https://github.com/MDMesh-app/MDMesh/issues/278) | Open |
| Xiaomi Redmi Pad 2 Pro | 16 | A factory reset got stuck in recovery | [#222](https://github.com/MDMesh-app/MDMesh/issues/222) | Fixed in 0.5.1 |
| Acer A8-11 | 14 | Healthy devices showed as offline between check-ins | [#185](https://github.com/MDMesh-app/MDMesh/issues/185) | Fixed in 0.6.1 |
| Lenovo TB305FU | 15 | Healthy devices showed as offline between check-ins | [#185](https://github.com/MDMesh-app/MDMesh/issues/185) | Fixed in 0.6.1 |
| Samsung, One UI | 16 | Alerts didn't show on devices enrolled by QR code | [#128](https://github.com/MDMesh-app/MDMesh/issues/128) | Fixed in 0.4.0 |
| Samsung Galaxy Tab A11+ | Not given | Enrollment stopped at "Getting ready for work setup" | [#26](https://github.com/MDMesh-app/MDMesh/issues/26) | Solved by the reporter |
| Multilaser M8 | 13 | Apps weren't installed after enrolling by QR code | [#5](https://github.com/MDMesh-app/MDMesh/issues/5) | Fixed in 0.2.5 |

**Fixed in** names the release with the fix. **Open** means no release has it yet.

**Next:** [Remote actions](REMOTE_ACTIONS.md)

## On other pages

These sections moved. Old links to them land here.

<a id="where-to-go-next"></a><a id="remote-actions"></a>[Remote actions](REMOTE_ACTIONS.md) ·
<a id="location"></a>[Location](LOCATION.md) ·
<a id="update-the-agent"></a>[Update the agent](UPDATE_AGENT.md)
