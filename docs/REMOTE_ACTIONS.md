# Remote actions

<sub>[← README](../README.md) · [Find a device](DEVICES.md) · **Remote actions** · [Location](LOCATION.md) · [Update the agent](UPDATE_AGENT.md)</sub>

You can send an alert or a lock-screen message, ring, lock, reboot, enter or exit kiosk mode, reset the passcode or
factory-reset a device. Open the device from **Devices**: **Lock** is at the top of its page, and the other actions
are on its **Control** tab.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="readme/page-remote-actions-dark.webp">
  <img src="readme/page-remote-actions-light.webp" alt="The Remote actions card: messages, kiosk and apps, reboot, power use, and Reset and wipe closed at the end">
</picture>

- Passcode reset and factory reset are under **Reset and wipe**, at the end of the card, and ask you to confirm.
- An alert that can't show, because notifications are off on the device, is reported as failed.
- The kiosk actions are explained in [Leaving kiosk mode](KIOSK_EXIT.md#from-the-console).

To act on many devices, select them on **Devices** and choose **Run action**.
Before a group action such as **Lock** or **Exit kiosk**, check the device count and the list, including selections
on other pages. Cancel to leave the devices unchanged. If the selection changes, review the targets again.

The queue summary lists the outcome for each device. **Queued** means the server accepted the request.
Check **Activity → Commands** for the agent's result. **Select skipped** refreshes availability before
selecting the remaining targets. Check any **Unconfirmed** outcome individually before sending again.
These devices may already have a queued command and stay out of the retry selection.

## Reach a locked device right away

For commands to reach a locked device right away, set **Connectivity** to Always-on in its configuration
([Location reporting and Connectivity](CONFIGURATION_SETTINGS.md#location-reporting-and-connectivity)).

**Next:** [Location](LOCATION.md)
