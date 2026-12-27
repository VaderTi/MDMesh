# Kiosk settings

<sub>[в†ђ README](../README.md) В· [Set up kiosk mode](KIOSK.md) В· **Kiosk settings** В· [Leaving kiosk mode](KIOSK_EXIT.md) В· [Kiosk problems](KIOSK_PROBLEMS.md)</sub>

These settings are in the **Kiosk** section of a [configuration](CONFIGURATIONS.md), and apply while **Kiosk mode** is
on. This page also covers what a kiosk changes on the device while it runs. The exit PIN has its own page: [Leaving
kiosk mode](KIOSK_EXIT.md).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="readme/page-kiosk-dark.webp">
  <img src="readme/page-kiosk-light.webp" alt="The Kiosk section of a configuration: the Kiosk mode switch, then Allow or Block for the home button, recents, notifications and the lock screen">
</picture>

## Buttons and system screens

| Setting | Options | What it does |
|---------|---------|--------------|
| **Home button** | Allow / Block | The Android home button or gesture. |
| **Recents button** | Allow / Block | The app switcher. Needs Home button on. |
| **Notifications** | Allow / Block | Pulling down the notification shade. Needs Home button on. |
| **System info** | Show / Hide | The status bar (time, battery, signal). |
| **Lock screen** | Allow / Block | Whether the lock screen can appear in kiosk. |
| **Lock hardware buttons** | On / Off | Blocks the power menu. |
| **Lock volume buttons (kiosk)** | On / Off | Blocks volume changes (agent 0.3.4 or later). Android mutes the device while volume is locked, so **Ring** is silent on it. The lock is lifted when kiosk ends. |

A kiosk also blocks Safe Mode, which could otherwise bypass it, unless the configuration's **Safe Mode** setting
is **Allow** (agent 0.3.7 or later).

## Edge swipes

When the kiosk app hides Android's status and navigation bars, a swipe in from the screen's edge shows them again.
Android lets that swipe through whatever a device owner sets, so MDMesh can't hide the bars. They hide again after a
few seconds, except after a pull on the status bar while it shows: then they stay until the app closes.

With the [settings above](#buttons-and-system-screens) at their defaults (Home button, Recents button and Notifications
on **Block**), on stock Android, the bars hold nothing but Back, and Back can't leave the kiosk:

- The notification shade doesn't open, and there is no Home or Recents button.
- Back goes to the app first. If the app closes on it, the kiosk opens the app again, as it does after any close.
- With gesture navigation, the bars show no buttons at all, and a swipe from the side is Back.

**Home button**, **Recents button**, **Notifications** and **System info** add what they allow to the bars. Device makers'
own Android versions may add more. An app that shouldn't close on Back should handle Back itself.

## Emergency calls

With **Lock screen** set to **Block**, the default, the kiosk blocks Android's emergency dialer. The power menu's
**Emergency** button opens nothing.

**Lock screen** set to **Allow** lets Android's emergency dialer open over the kiosk. The power menu's **Emergency**
button may still open nothing: where Google's Safety app handles it, as on Pixel phones, the kiosk blocks that app
either way.

The cost: with **Allow**, the kiosk app can also open the phone's full dialer app, where anyone can call any number.

Try an emergency call on your own devices before relying on it.

## Launcher look

**Background color**, **Text color** and **Icon size** (Small, Medium, Large) style the launcher grid. The background
is always solid. If the text color has less than 4.5:1 contrast with the background, devices on agent 0.5.0 or later
use a readable color instead.

**Background image** (agent 0.5.0 or later) puts a PNG, JPEG or WebP photo behind the launcher, with **Fill** or **Fit**
placement. It can be up to 10 MB and 16 megapixels. Devices download it over HTTPS only and keep the background color
if anything goes wrong. The agent checks the file contents for a supported format before decoding the image,
even when the filename has a valid image extension.

## While a device is in kiosk

With agent 0.6.0 or later, while a device is in kiosk mode (from its configuration or a custom kiosk):

- **App permissions** follow explicit permission rules. Android handles any other requests.
  For unattended devices, set the permissions required by the kiosk apps before starting lock task.
- **Kiosk apps are protected:** they can't be stopped, have their storage cleared, or be uninstalled from the
  device. An **Uninstall** from the console of an app that is still in the kiosk is refused: take the app out of the
  kiosk first.
- **Factory reset** can't be started from the device's settings, whatever the configuration's **Factory reset**
  says. The console's **Wipe** still works.
- **Installs from unknown sources** are blocked on the device. Installs from the console still work.
- **Other apps can't draw over the kiosk.** With agent 0.7.0 on Android 12 or later, the kiosk's home screen also
  hides most overlays from preinstalled apps. It can't hide them over a kiosk app, so a single-app kiosk may still
  show them, and a preinstalled system app's overlay may still show on the home screen.
- **A kiosk app can draw over other apps** on Android 10 or later, such as a remote support app, once it has
  **Display over other apps** in Android settings. Turn that on before the kiosk starts, or in the kiosk if Android
  settings is one of its apps.

  While a kiosk app has it, other apps that have it can draw over the kiosk too. On
  Android 9 or earlier, a kiosk app can't.

### When kiosk mode ends

When kiosk mode ends, the apps can be managed again and **Factory reset** follows the configuration.
Entering or leaving kiosk does not grant or deny runtime permissions.

An agent update briefly takes the device out of lock task. From 0.6.0 the agent returns to kiosk by itself within seconds.

## App permissions outside kiosk

The same rules apply inside and outside kiosk. Installing or updating an app through MDMesh does
not automatically grant location, camera, microphone, contacts, SMS or other runtime permissions.
Without a rule, Android keeps the user's decision and handles new requests. A configured **Grant** or
**Deny** continues to apply after installation and updates. Removing a rule returns control to Android
and keeps the current permission decision. See [device permissions](device-permissions.md).

- Android can show a permission prompt when a newly installed app first needs access.
- On Android 11 and 12, Android may take back permissions from an app left unused for months, as it does for any app.

**Next:** [Leaving kiosk mode](KIOSK_EXIT.md)
