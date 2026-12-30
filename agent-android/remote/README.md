# Remote support pilot

In the console, open the device's Control tab and request support. On the managed phone's primary
user, outside kiosk mode, open Diagnostics → Remote support. Check the operator name, close private
windows, then approve the system screen-sharing dialog. Anyone who can see the shared display can
see notifications. The agent's own support screen uses FLAG_SECURE, so the operator may see a blank
area until the user opens another app. Either side can end the session.

## Deployment

Deploy a matching server, console and Android 15+ agent. Use HTTPS for both endpoints. Keep both
clients on the same server process. A restart loses invitations and sessions. The server checks
edit_devices and device scope. It allows one operator per device, at most 256 sessions per process,
two minutes to accept and 15 minutes after acceptance. Lifecycle events go to the server log.
Do not enable request or response body logging for the support endpoints.

Without TURN, both peers need a direct ICE route, for example on a LAN or a routed corporate VPN.
For a relay, configure coturn with TURN REST authentication and supply both environment variables
to the MDMesh server. Set MDM_SUPPORT_TURN_URL to the relay URL (for example
turns:relay.example.org:5349?transport=tcp) and MDM_SUPPORT_TURN_SECRET to the relay's shared secret.
Keep that secret exclusively on the servers. The peers receive only temporary credentials.
Check that the relay's peer ACLs protect internal addresses and that firewalls allow relay traffic.

With TURN configured, each peer waits up to eight seconds after setting its local description
for a relay candidate. An early host candidate does not end this wait. If the relay is slow or
unavailable, the peer can send its available direct candidates when the wait expires. Neither
side sends a description without a candidate. A connection still requires a reachable route.
Check the selected video route in the console, especially when testing across mobile networks.

### Dedicated TURN host for a mobile pilot

The optional [generator](../../scripts/prepare-turn.py) targets a separate Linux host with one
public IPv4 assigned directly to its interface, no NAT, a matching DNS A record and no AAAA.
Use Python 3.10+, coturn running as `turnserver`, nftables and a valid certificate for that name.
This profile permits two allocations on the same relay to reach each other. It deliberately
blocks arbitrary peer destinations. Direct ICE can still win when the peers share a route.

1. On a fresh host, keep coturn stopped until the firewall and authentication are ready.
   Install the certificate chain and key as `/etc/coturn/fullchain.pem` and
   `/etc/coturn/privkey.pem`. Restrict key access to root and the service. Arrange renewal
   and a service restart. Check clock synchronization on both servers.
2. From the checkout, set `TURN_HOST` and `TURN_IPV4` to the real DNS name and address.
   As root, stage a new directory outside the checkout. The command refuses to overwrite it.

   ```sh
   python3 scripts/prepare-turn.py "$TURN_HOST" "$TURN_IPV4" /root/mdmesh-turn
   cd /root/mdmesh-turn
   nft -c -f mdmesh-turn.nft
   nft -f mdmesh-turn.nft
   install -o root -g turnserver -m 0640 turnserver.conf /etc/turnserver.conf
   systemctl restart coturn
   systemctl is-active coturn
   ```

3. Persist the separate `inet mdmesh_turn` table before enabling automatic startup.
   Verify that the service actually uses the specified account and configuration.
   Allow inbound TCP 5349. Keep UDP 49160–49559 local to the relay and allow loopback.
   From a different network, check TLS with
   `openssl s_client -connect "$TURN_HOST:5349" -servername "$TURN_HOST" -verify_hostname "$TURN_HOST" -verify_return_error </dev/null`.
4. Transfer only the two values in `mdmesh.env` over a private channel into the MDMesh
   server's protected Compose environment. Never publish resolved Compose output or the
   staged files. Recreate the server with the deployment's normal Compose options and
   `up -d --no-deps server` during a maintenance window. This interrupts active sessions.
   For rollback remove both keys entirely, recreate the server and stop the dedicated relay.
5. Run the mobile checks below. A successful TLS handshake alone does not demonstrate a
   working allocation. Verify TURN on both sides in the console's video route display.
   If it shows a direct or unknown route, record the relay check as inconclusive.

See the [coturn configuration reference](https://github.com/coturn/coturn/blob/master/examples/etc/turnserver.conf)
for listener, relay and peer restrictions. Test staging with `python3 -m unittest discover -s tests/turn`.

## Limits

* WebRTC sends video only. The short edge is capped at 720 pixels and the frame rate at 30 fps.
  The available codecs and connection determine the actual result.
* Keep the browser tab visible. Missing video acknowledgements for five seconds, screen lock,
  loss of connectivity, rotation, local stop or the end of the invitation terminates the session.
* Chat and document exchange use one ordered data channel during the call. Messages are limited
  to 2,000 characters, documents to 5 MiB. The user chooses each document and save location.
  The phone holds one unsaved document and rejects another until the first is saved.
  No server archive or offline delivery.
* A receipt means the receiving app accepted the document. The user must still save it.
  The sender waits up to 15 seconds per completed transfer for a receipt. A missing receipt
  leaves delivery unconfirmed, including with older clients. Check with the recipient before
  retrying. Each side can await up to 16 receipts at once.
* Debug builds and opt-in release pilots allow experimental taps and drags in ordinary third-party apps.
  During a call the phone user must first enable the service in Accessibility settings, return
  to support and approve the named operator's request within 60 seconds. A new approval issues
  a fresh grant. Revoke locally at any time. A stale frame, single-window capture or window
  change can prevent input. Three seconds without a full-frame acknowledgement revoke the grant.
  The first eligible activity window observed after approval becomes the only target.
  A reported change of activity or window ID, or an unrecognized window after that point,
  revokes input. Returning to the original app requires another approval. Opening a document
  picker also revokes control. Window events can lag or miss overlays entirely.
  Validate split-screen, dialogs, keyboards and overlays on dedicated test devices.
* The queued remote.startSession and remote.stopSession commands are still reserved. This pilot
  uses the HTTPS invitation API documented in ../../proto/endpoints.md instead.

## Acceptance checks

Release builds default to viewing, chat and files. To build the controlled pilot, run
`./gradlew -PsupportControlPilot=true :app:assembleRelease` from agent-android with the usual
release signing and version settings. The accessibility component starts disabled. Never
enable it by policy. For rollback, end the session and install a higher version without the flag.
Each agent startup clears an explicit enablement left by an interrupted session, including
after an upgrade to a non-pilot release. An explicitly disabled component stays disabled.
The switch does not configure TURN or change device enrollment.

For a mobile test, disconnect Wi-Fi and USB forwarding, use a reachable TURN service, and verify
the selected ICE pair from WebRTC statistics. Record relay transport, loss, frame rate and RTT.
Choose a 5 MiB document locally, compare bytes after saving in both directions, and try cancelling
the picker and selecting a file one byte over the limit.

On an isolated test device, approve control and tap a counter in test app A. Switch locally
to B, then back to A. Check that the console loses control and both counters stay unchanged.
Repeat with fresh approval for an app dialog and the Android document picker. Check revocation
without sending any input into system UI. Verify video continues and a fresh grant works.

On GrapheneOS, repeat a cold start with local network access already granted. Verify that
the answer includes an ICE candidate even when network discovery finishes late. Record only
the count, never the addresses or SDP. On a continuously animated target, compare changes
in inbound framesDecoded and video presentedFrames over the same interval. A static screen
can send very few frames. Check that a frozen video blocks input even if playback time advances.

Test denial, cancellation, invite expiry, a second operator, privilege revocation and server restart.
On a test owner device verify ICE direct and relay paths separately, and inspect live frame rate
and RTT. Send a UTF-8 message and a document in both directions. Compare the saved bytes, check
oversize rejection, close the tab during transfer and verify no automatic file open. Lock the
phone and verify both the video and the foreground notification disappear. Reconnect and verify
the previous control grant no longer works. Repeat on Android 15 and the target GrapheneOS build.
