# Managed WireGuard on Android

MDMesh delivers a WireGuard profile to its Android Device Owner agent. Open **WireGuard** for the
fleet registry and profiles, or **Devices → device → WireGuard** for one device.

## Configure the server

Use an HTTPS `BASE_URL` and provide `MDMESH_WIREGUARD_KEY`, a persistent Base64-encoded 32-byte
secret. Generate it with `openssl rand -base64 32`. Put it in the server service environment and
keep a copy with your encrypted backups. Restoring database data requires the same key. Changing
the key alone makes existing profiles unreadable.

Current Docker Compose files pass the key from `.env`. Native installs load it from the Tomcat
service environment, for example a systemd `EnvironmentFile` with restricted file permissions.
For self-managed TLS termination, configure the trusted proxy and have it overwrite
`X-Forwarded-Proto` with the public scheme. Restrict direct access to the Tomcat port.

Liquibase change set `26.12.23-wireguard` creates `wg_profiles`, `wg_assignments` and `wg_audit`.
Assignments hold the latest sanitized device snapshot. The command queue stores a device-bound
encrypted copy of each applied configuration. The server decrypts that copy only while assembling
an authenticated HTTPS check-in response. The encrypted data and operational audit contain
separate records.

## Deploy profiles

1. Configure a peer for each device on the WireGuard server. Give each device its own key and
   tunnel address.
2. Choose **New profile** at the top of the WireGuard page. Use the structured editor or import a WireGuard `.conf`. Android support
   covers one interface, up to 16 peers, addresses, DNS, MTU, listen port, peer endpoints,
   AllowedIPs, preshared keys and persistent keepalive.
   In the structured editor, enter the server hostname or IP address, its UDP port and public
   key, and the addresses or CIDR ranges to route through that peer. The optional device UDP
   listen port applies to the device interface. AllowedIPs matches IP addresses and CIDR ranges.
   **Generate device keys** uses the browser's X25519 support over HTTPS. Copy the device public
   key into that device's peer on your WireGuard server. Use **Show and edit private and preshared keys**
   to enter an existing key. The editor masks these keys by default and sends them with the
   configuration when you save. The device public key is also available on
   saved profiles. For a profile saved before this update, re-import or replace its configuration
   to show its device public key.
   To use a `.conf` as a template, paste it or import the file and leave **Generate a device
   private key on save** selected. The console inserts or replaces the interface's `PrivateKey`
   and keeps the supplied peer settings. Clear the option to import a configuration with an
   existing device key. The structured editor also generates a key when the private key is blank.
   For MikroTik, use **Copy MikroTik command** on the saved profile and replace
   `YOUR_WIREGUARD_INTERFACE` before running it in RouterOS. The command uses the device public
   key and its host addresses (`/32` for IPv4, `/128` for IPv6).
   When the server peer is ready, you can enter the device number in the editor and use
   **Save and apply** to queue the agent command from the same form.
3. Assign it to a device. For a group, choose one profile per current accessible member.
   A profile belongs to one device at a time. Group apply queues an independent command for
   each current member and returns an outcome for each device.
4. Choose **Bring up after apply** or apply the profile down for later activation.
   An active assignment stays active on a subsequent Apply. **Lock on first apply** also starts it.
5. Check the recorded state, last handshake, RX/TX counters and recent errors. **Refresh**
   requests an immediate report. The regular check-in also updates observed state and counters.

A device stores up to 24 profiles and keeps one active WireGuard tunnel. Stop the active tunnel
before bringing up another one. Use **Unlock** before stopping or removing a locked tunnel.
Changes to a profile's default lock only affect its first assignment. Edits to the profile
configuration reach a device on **Apply**.

Use **Reveal configuration** or **Export .conf** to read the full configuration. These actions
require fleet-wide device edit access plus the `settings` permission. The server records each
request under `reveal` in `wg_audit`. The console masks imported private and preshared keys
until the operator shows the imported text.

## Android and connectivity

MDMesh advertises `vpn.wireguard` for the unlocked Android system user when the agent is Device
Owner and the configured server uses HTTPS. Agents without that capability keep checking in
normally. Unknown Agent v1 commands still return `unsupported`.

The agent uses WireGuard's `GoBackend` with Android `VpnService` on API 28 and later. The published
AAR already strips the native backend, so the Android SDK is sufficient to package it.
The agent configures its own always-on VPN when a profile is active. Android authorizes that package via
`DevicePolicyManager.setAlwaysOnVpnPackage`. `VpnService.prepare` must then confirm the
authorization. Lock Task can hide Settings, while lock protection also applies the Android
`DISALLOW_CONFIG_VPN` restriction. Android always-on networking lockdown is left off so device
management can recover if the tunnel fails. Networking can continue outside the tunnel during a
restart, an outage or on split routes.

A device can use one VPN service per Android user. MDMesh refuses to replace another visible VPN
or another managed active tunnel. Detection of third-party VPNs depends on what Android exposes to
the agent. The last confirmed profile is restored after the first unlock following reboot, VPN
service recreation and connectivity changes. Unlock and remove managed profiles before transferring
a device to a different enrollment. The Keystore state is bound to the enrollment's device ID
and credential.

Use split tunneling. The agent rejects any AllowedIPs prefix that contains a resolved address
of the MDMesh server, including full-tunnel default routes. Before bringing the profile up,
the agent parses it and resolves the management host and peer endpoints. After activation it makes
a fresh, authenticated HTTPS check-in without claiming commands. If no check-in succeeds within
the configured 5–120-second window, it stops the candidate and restores the previous confirmed
configuration and lock. The route check uses the current DNS answers. The management check can
succeed even when the WireGuard peer has yet to complete a handshake, so check the handshake
and tunnel traffic separately.

## API examples

Use your admin session and the prefix `/rest/private/wireguard`.

| Request | JSON body |
| --- | --- |
| `POST /profiles` | `{"name":"Office","locked":false,"configContent":"[Interface]…"}` |
| `GET /profiles/{profileId}` | |
| `PUT /profiles/{profileId}` | `{"name":"Office","locked":true}` |
| `POST /devices/{device}/apply` | `{"profileId":"…","autoStart":true,"rollbackTimeoutSec":30}` |
| `POST /groups/{groupId}/apply` | `{"profiles":{"Phone-01":"…","Phone-02":"…"},"autoStart":true}` |
| `POST /devices/{device}/tunnels/{tunnelId}/lock` | `{}` |
| `POST /devices/{device}/tunnels/{tunnelId}/{unlock,up,down,remove}` | `{}` |
| `POST /devices/{device}/status` | `{}` |
| `GET /tunnels?device=Phone-01` | |
| `POST /profiles/{profileId}/export` | `{}` |
| `DELETE /profiles/{profileId}` | |

Device actions return a queued command ID. The registry reports progress after the device checks
in. The generic agent command endpoint refuses `vpn.wg.*`.

## Manual verification

- On a test Device Owner, apply a split-tunnel profile. Verify traffic through the peer and
  ordinary MDMesh check-ins. Check the handshake timestamp and byte counters in both registries.
- Bring up a second tunnel while the first is running. Check for the conflict in the console
  and at the API. Stop the first and confirm that the second can start.
- Lock an active tunnel. Try **Down**, **Remove** and the Android VPN settings. Reboot and
  unlock the device, then switch between Wi-Fi and mobile data. Verify recovery and **Unlock**,
  followed by **Down** and **Remove**.
- Apply a profile whose AllowedIPs contain the management address. Verify the agent keeps the
  previous tunnel. In a separate test, temporarily block the validation HTTPS request during an
  Apply without blocking subsequent check-ins. Verify rollback and its audit event.
- Verify that an older agent remains online and that its WireGuard action is refused. Confirm
  that an observer can read scoped assignments and an authorized operator can export only after
  the reveal request is audited.
