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

1. Choose **New profile** on the WireGuard page. Give each device its own profile, key and tunnel address.
   Use the structured editor or import a WireGuard `.conf`.
   In the structured editor, enter the server hostname or IP address, its UDP port and public
   key, and the addresses or CIDR ranges to route through that peer. The optional device UDP
   listen port, DNS and MTU are under **Device options**. **Peer options** has persistent keepalive
   and the preshared key. Android supports up to 16 peers per interface.
   **Generate device keys** uses the browser's X25519 support over HTTPS. Copy the device public
   key into that device's peer on your WireGuard server. Use the show-key checkboxes under
   **Device options** or **Peer options** to enter existing keys. The editor masks them by default.
   To use a `.conf` as a template, paste it or import the file and leave **Generate a device
   private key on save** selected. The console inserts or replaces the interface's `PrivateKey`
   and keeps the supplied peer settings. Clear the option to import a configuration with an
   existing device key. The structured editor also generates a key when the private key is blank.
2. Add the peer on the WireGuard server. For MikroTik, open **MikroTik setup** on the saved profile,
   choose **Copy MikroTik command**, and replace
   `YOUR_WIREGUARD_INTERFACE` before running it in RouterOS. The command uses the device public
   key and its host addresses (`/32` for IPv4, `/128` for IPv6).
3. Use **Assign a profile** to choose a device by name or enter its number manually.
   When the server peer is ready, you can also select **Send to a device after saving** in the editor
   and use **Save and apply**. For a group, choose one profile per current accessible member.
   A profile belongs to one device at a time. Group apply queues an independent command for
   each current member and returns an outcome for each device.
4. Choose **Bring up after apply** or apply the profile down for later activation.
   An active assignment stays active on a subsequent Apply. **Lock on first apply** also starts it.
5. Check the recorded tunnel state, last handshake, RX/TX counters and time of the agent's last report.
   The command status shows separately whether the agent received a queued action or reported a failure.
   **Refresh device** requests an immediate report. Regular check-ins also update the state and counters.

A device stores up to 24 profiles and keeps one active WireGuard tunnel. Stop the active tunnel
before bringing up another one. Use **Unlock** before stopping or removing a locked tunnel.
When changing several tunnels, check the devices and profiles in the confirmation. If the targets change or a
tunnel becomes ineligible, review the current list and select the action again.
Open **Edit** in a profile's menu to change its saved settings. The editor loads the current fields and
the server reuses the saved device private key, including when you import a `.conf` while editing.
For a peer with the same public key, a blank preshared-key field keeps the saved key. A changed peer
public key uses its own preshared key, if supplied.
After saving, use **Reapply** to send the changes to the device. Changes to a profile's default lock
only affect its first assignment.

Use **Reveal configuration** or **Export .conf** to read the full configuration. These actions
require fleet-wide device edit access plus the `settings` permission. The server records each
request under `reveal` in `wg_audit`. The console masks imported private and preshared keys
until the operator shows the imported text.

On small screens, each tunnel shows its device and status together. Expand **Connection details** for
addresses and handshake information. Open **Actions** for other commands, including removal.

## Android and connectivity

MDMesh advertises `vpn.wireguard` for the unlocked Android system user when the agent is Device
Owner and the configured server uses HTTPS. Agents without that capability keep checking in
normally. Unknown Agent v1 commands still return `unsupported`.

The agent uses WireGuard's `GoBackend` with Android `VpnService` on API 35 and later. The published
AAR already strips the native backend, so the Android SDK is sufficient to package it.
The agent configures its own always-on VPN when a profile is active. Android authorizes that package via
`DevicePolicyManager.setAlwaysOnVpnPackage`. `VpnService.prepare` must then confirm the
authorization. Lock Task can hide Settings, while lock protection also applies the Android
`DISALLOW_CONFIG_VPN` restriction. Android always-on networking lockdown is left off so device
management can recover if the tunnel fails. Networking can continue outside the tunnel during a
restart, an outage or on split routes.

On the Android agent's status screen, the **VPN** card shows the current connection and
opens the VPN screen. The VPN screen shows saved WireGuard profiles, tunnel addresses, endpoints,
DNS, the latest handshake for the running tunnel and its received and sent traffic.
Use **Disconnect** or **Connect** on an unlocked profile. Disconnecting keeps the profile and keys
on the device and stops automatic restoration. Connecting uses the saved profile and still verifies
that the management server is reachable through the tunnel before keeping it. A locked profile
shows its status and can only be unlocked by an administrator.

After a local change the agent opens a fresh connection for its check-in. This avoids reusing
a connection from before the VPN changed the network path. That check-in leaves any fresh GPS fix
for an ordinary report. The agent reports console commands
at the end of their batch. The console updates the tunnel on its next refresh. It shows a locally stopped
tunnel as **Down** and lets an administrator start a different profile. A tunnel that is still
selected but whose VPN backend is down shows **Reconnecting**. These states depend on the
server and agent supporting WireGuard activation intent.

A device can use one VPN service per Android user. MDMesh refuses to replace another visible VPN
or another managed active tunnel. Detection of third-party VPNs depends on what Android exposes to
the agent. The last confirmed profile is restored after the first unlock following reboot, VPN
service recreation and connectivity changes. Unlock and remove managed profiles before transferring
a device to a different enrollment. The Keystore state is bound to the enrollment's device ID
and credential.

To route all IPv4 traffic through WireGuard, set AllowedIPs to `0.0.0.0/0`. Add `::/0` to route all
IPv6 traffic when the tunnel has an IPv6 address and the hub routes IPv6. The hub needs to
forward traffic for the chosen families, including to the MDMesh server. Configure a DNS resolver
reachable over the tunnel if DNS from the underlying network is unavailable through it.

The agent permits a management address to be routed over WireGuard when its address family has
an explicit default route. A split route covering a management address still fails when that family
has no default route. Before activation the agent parses the profile and resolves peer endpoints.
It resolves the management host before activation only if there are split routes to check.
After activation it makes a fresh, authenticated HTTPS check-in without claiming
commands. The first attempt has a shorter timeout so the agent can retry while Android switches
routes. If no check-in succeeds within the configured 5–120-second window, it stops the candidate
and restores the previous confirmed configuration and lock. Check the handshake and tunnel traffic
separately, especially when the management server is outside the tunnel's address family.

## API examples

Use your admin session and the prefix `/rest/private/wireguard`.

| Request | JSON body |
| --- | --- |
| `POST /profiles` | `{"name":"Office","locked":false,"configContent":"[Interface]…"}` |
| `GET /profiles/{profileId}` | |
| `GET /profiles/{profileId}/settings` | |
| `PUT /profiles/{profileId}` | `{"name":"Office","locked":true}` |
| `PUT /profiles/{profileId}` | `{"name":"Office","configContent":"[Interface]…","preserveKeys":true}` |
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

The settings endpoint returns `interfaceFields`, `peers` and `devicePublicKey` for the editor.
It omits private and preshared key values. With `preserveKeys`, the server ignores any supplied device private key.

## Manual verification

- On a test Device Owner, apply a split-tunnel profile. Verify traffic through the peer and
  ordinary MDMesh check-ins. Check the handshake timestamp and byte counters in both registries.
- Bring up a second tunnel while the first is running. Check for the conflict in the console
  and at the API. Stop the first and confirm that the second can start.
- Lock an active tunnel. Try **Down**, **Remove** and the Android VPN settings. Reboot and
  unlock the device, then switch between Wi-Fi and mobile data. Verify recovery and **Unlock**,
  followed by **Down** and **Remove**.
- Apply a profile with a split route covering the management address and verify the agent keeps the
  previous tunnel. Then test a full-tunnel default route on the test device. Verify internet traffic
  exits through the hub and MDMesh check-ins continue. In a separate test, temporarily block the
  validation HTTPS request during an Apply and verify rollback and its audit event.
- Verify that an older agent remains online and that its WireGuard action is refused. Confirm
  that an observer can read scoped assignments and an authorized operator can export only after
  the reveal request is audited.
