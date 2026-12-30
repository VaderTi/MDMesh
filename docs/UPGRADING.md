# Version notes by release

<sub>[← README](../README.md) · [Updating](UPDATING.md) · [How updates work](UPDATE_DETAILS.md) · **Version notes** · [Older version notes](UPGRADING_OLDER.md)</sub>

<a id="upgrading-mdmesh"></a>What to do, or to know, when you move past each release. Read the notes of every release you
are moving past, then follow [Updating](UPDATING.md).

This page follows `main`, which can be ahead of the latest release: **Unreleased** holds the next release's notes.
For the release you update to, read the page at [its tag](https://github.com/MDMesh-app/MDMesh/tags).

## Version notes

### Android 15 required for the new agent

Check Android versions before [rolling out the agent](UPDATE_AGENT.md) or resetting a device for enrollment.
The new APK requires Android 15 (API 35) or later. Upgrade older devices to Android 15 or later before
installing it. Until then, keep their existing agents installed and avoid promoting the rollout to the whole
fleet. Updating the server alone leaves installed agents in place.

### Optional remote support pilot

Update the server and console together, then pilot the matching agent over HTTPS. Keep both sides
of a session on the same server instance. Direct connections require a working route between peers.
For relayed calls, set both `MDM_SUPPORT_TURN_URL` and `MDM_SUPPORT_TURN_SECRET` on the server
as described in [Remote support](../agent-android/remote/README.md). Leave both unset for direct ICE.
Screen sharing requires local approval. Release builds exclude gesture control by default.
For a dedicated pilot, add `-PsupportControlPilot=true` to the release build. Users must enable
the accessibility service locally and approve each control session separately.

### Optional telemetry interval and socket delivery

Deploy the server and console together first. The automatic migrations add optional intervals to
configurations and device overrides, plus a delivery flag to the command queue. Older agents keep
using HTTPS and their original configuration revisions. Upgrade a pilot group of agents and set
[the full telemetry interval](CONFIGURATION_SETTINGS.md#full-telemetry-interval) before rolling out
to the fleet. Leaving the interval blank keeps full reports on every check-in.

Allow WebSocket upgrades and the `X-MDMesh-Sync` header to enable lightweight socket exchanges.
A configured device IP allowlist keeps command delivery on HTTPS. No extra ports or services are
required. Each process owns its live sessions. Check-ins recover missed notifications across nodes.

Check PostgreSQL connection capacity before a fleet rollout. The main pool still opens up to 30
connections per server process, but now keeps those connections for reuse after a burst. Budget
additional slots for plugins, other applications, migrations and administration. Compare
`SHOW max_connections` with peak usage in `pg_stat_activity`, including idle sessions.

Configuration saves notify up to 25 connected devices per second per server process. New agents
share 20 concurrent APK transfers per Tomcat servlet. Provisioning, older agents, external file
servers and the supervisor's agent mirror do not participate in this limit.

### Configuration cards and devices without a configuration

Update the console and server together for app counts and the **Unassigned** filter. An older server cannot
confirm these results. The console then shows unavailable counts and keeps the filtered list empty.

If an earlier release left devices on a deleted configuration, open **Configurations** and follow **Assign**
to find them. Select the devices and choose **Change configuration**. They appear in the new configuration's
sync status after assignment. No database changes are needed.

### Individual app permissions

Deploy the server and console together to save several edits in one request. The server still accepts single
edits from earlier consoles. Update the Device Owner agents for verified writes and reliable retries when removing
a rule. With protocol 1.20, run **Scan now** to collect installed version codes, implicit location permissions and
Android operation restrictions where available. For APKs that declare only precise location, the device editor
requires a matching scan before it can grant access.

For missing apps, update the server and console first, then the Android agent to protocol 1.21. Liquibase adds
the nullable `agentCommand.permissionReport` field for status updates after installation. No existing results
need to be rewritten. The server pauses automatic retries for an older agent when it can verify that only
missing packages failed. A matching installation, a new agent version or a changed configuration can resume
delivery. If you rebuild the agent with the same version name, the first retry with protocol 1.21 can take
up to an hour plus the next check-in. Use **Retry apply** to request it sooner. For
[automatic application after installation](device-permissions.md#when-an-app-is-missing), update the agent
even if retries have already stopped.

On first upgrade, Liquibase creates the empty `deviceAppPermissions` table. The existing configuration rules and
revisions stay unchanged until a device's effective policy changes. Existing one-time changes are never imported.
The server uses the existing `device.configApply` and `app.runtimePermissions` capabilities. Check the first changes
on a test device, wait for configuration sync and [scan again](device-permissions.md).

Before reverting the server, back up device rules and review individual denials. Earlier servers send only shared
rules, which can restore grants on the next sync. Keep the table if you plan to upgrade again.

### Grouped location controls (protocol 1.18)

Update the console and Android agent, then scan each managed profile again.
The Location row stays read-only for older reports. Configuration settings
continue to use the individual Android rules. Update agents before applying
background grants so they apply foreground permissions first.

### Device permissions (protocol 1.17)

Update the console and the Android agent in each managed profile to use
[device permissions](device-permissions.md). Older agents return `unsupported`
for scans and changes. Existing configuration rules remain in effect.
The first report is available after **Devices → Permissions → Scan now**.

### Unreleased

The Android agent now targets Android 17. On Android 17 and later, a Device Owner agent requests
Local network access for enrollment and management on private networks. An explicit policy denial
is preserved. If the server is reachable only over the LAN, allow this permission before updating.

Update the server, console and Android agent to use managed WireGuard. Configure HTTPS and persist
`MDMESH_WIREGUARD_KEY` in the server environment before creating profiles. If an older Docker
deployment keeps its Compose file, add the key to `server.environment` and recreate the server.
Liquibase creates the WireGuard tables on startup. See [Managed WireGuard](WIREGUARD.md).

Update both the server and Android agent to synchronize local WireGuard connect and disconnect
actions with the console (protocol 1.34).

Update the server, console and Android agent to use local diagnostics. The server migration adds a
diagnostics approval permission. Review role assignments before granting access to other operators.
The agent starts collecting the local history after the update. See [Local agent diagnostics](OPERATIONS.md#local-agent-diagnostics).

Update the server and console together, then install the protocol 1.28 agent and run a fresh
**Permissions** scan. No database migration or re-enrollment is required for permission provenance.
The agent checks all visible packages once more, regardless of installer. Only installation-specific
evidence of an automatic grant or denial permits automatic release. Older versions did not normally
record that evidence. Review **Unknown source** entries before releasing any by hand.
See [Review and release old permission locks](device-permissions.md#review-and-release-old-permission-locks).

Update the Android agent on every device to preserve user permission choices. Before updating unattended
kiosks, configure explicit permission rules for apps that must work without prompts. Installation through
MDMesh and kiosk mode no longer automatically grant runtime permissions. The agent unlocks previous
automatic grants on upgrade where it can identify them. It keeps configured rules and the current Android
permission decision. It cannot reconstruct choices overwritten by an older agent. Review existing access
on the device, especially for sensitive permissions.

Update the console and server together for app policy exceptions in Users. The migration creates
an empty overrides table, so existing assignments continue unchanged. Devices use the existing
configuration and Android user app commands. No re-enrollment is needed.

Upgrade the server and console together for per-device location controls. The database migration
runs on startup. Existing devices inherit both settings without any action. Update the Android agent
to protocol 1.27 to see the last reported switch position and reporting mode after check-in.

<details>
<summary>The next release's notes. Open them when you update to it or to one of its release candidates.</summary>

Update the server, then roll out agent 0.7.0 from **Settings → Agent rollout**. Older agents keep working
([Agent compatibility](UPDATE_AGENT.md#agent-compatibility)).

For **Devices → Users**, update all server nodes and the console before deploying the protocol 1.22 agent.
Liquibase adds inventory and alias storage and a limit of one pending or delivered user change per device.
Wait for a complete check-in from the Device Owner in the system user. Older agents can still check in.
Existing secondary users can be labelled in the console without ADB or re-enrollment.

For **Users → Non-system apps**, install the new server and console before the protocol 1.23 agent.
Liquibase creates `android_user_apps`. The Owner list is available after unlock. On Android 12 and later,
unlock each previously created MDMesh user once after the update so its local admin can join the device's
affiliation. Keep the existing registration and users. A stopped user keeps its last successful report.
The feature adds an affiliation shared by this device's MDMesh admins and preserves existing affiliation IDs.
Android also uses affiliation to determine whether enterprise features such as network logging are available.
This update does not enable logging. Review the
[Android enterprise user guide](https://developer.android.com/work/dpc/dedicated-devices/multiple-users)
if you rely on isolation between managed users.

For **Users → Non-system apps → Permissions**, update all server nodes and the console before installing
the protocol 1.25 agent. Liquibase creates a table for the latest per-installation permission report and
extends the command indexes. Unlock existing MDMesh users once after the update and wait for a fresh
app list. No additional enrollment or factory reset is required. Review the
[scope and persistence of these changes](device-permissions.md#permissions-in-users) before granting access.

For **Users → Non-system apps → Install app / Uninstall**, update the server nodes and console before the
protocol 1.24 agent. Liquibase extends the two open-command indexes to serialize changes to users and apps.
Wait for a new scan after unlocking each managed user, including users created before this upgrade.
Until the device advertises support, the console keeps existing reports read-only. No reset or new
registration is needed. A library installation can update the package in other users. Uninstall deletes
the selected user's local app data. Review the [user app guide](../agent-android/GRAPHENEOS-RU.md).

For **Devices → Apps → Permissions overview**, install the server and console before the protocol 1.29 agent.
Choose a managed Android user in Apps. Existing registrations and users stay in place. A running, unlocked
secondary user can return a whole-user report. Older agents keep the single-app scan and edit workflow.
Old device Permissions links open the Owner overview inside Apps.

From 0.6.x, in this order:

1. Make configuration names unique within each customer (the check is below). Each install type's update stops on
   duplicate names.
2. Update the server:
   - **Quick start:** select **Update** in the console. Then start the new supervisor once
     ([Updating from 0.6.x](UPDATING.md#updating-from-06x)), or move to PostgreSQL 18, whose last step starts it.
   - **From source:** run `./setup.sh --update`. It stops until the database is on PostgreSQL 18: run
     `scripts/pg-upgrade-18.sh`, then `./setup.sh --update` again ([PostgreSQL 18](POSTGRESQL_18.md)).
   - **Native:** run `sudo ./setup.sh --update --native`.
3. Roll out agent 0.7.0.

- **Configured app removal requires an updated Android agent.** The new Uninstall action removes the selected app and
  its data on devices using the configuration. Update agents before relying on it, and review affected devices and
  their app data before saving. Existing Remove actions retain their previous meaning. Before rolling back the server,
  remove Uninstall actions from configurations: earlier servers do not understand the new action.
- **Updates move the supervisor too.** From 0.7.0, a one-click update ends with the release's supervisor running, with
  no command on the host. The update from 0.6.x to 0.7.0 is applied by the 0.6.x supervisor, which can't do that:
  afterwards, start the new one once ([Updating from 0.6.x](UPDATING.md#updating-from-06x)).
- **A stalled update or Roll back now ends with an error.** Once the 0.7.0 supervisor runs, an update gets 30 minutes
  to download its images and 5 minutes to start the new server, and a rollback 30 minutes to start the old one (it may
  download its images again). Before, a stalled download or start stayed "running", and Update and Roll back were
  refused until the supervisor restarted. A download that runs out of time changes nothing, and the old server keeps
  running. On a slow link, run the two `docker pull` commands the error shows, then select **Update** again. The
  limits are fixed: `.env` has no setting for them.
- **Docker installs move to PostgreSQL 18, once, by hand.** PostgreSQL 14 is end of life. New installs start on 18;
  an existing one keeps running on 14 until you move it with `scripts/pg-upgrade-18.sh` (a few minutes offline).
  From source, `./setup.sh --update` stops before it changes anything until you have. See
  [PostgreSQL 18](POSTGRESQL_18.md).
- **Quick starts: the `postgres` image line is no longer copied by hand.** The v0.6.0 note below says to copy the
  `cloudflared` and `postgres` `image:` lines from the release's `docker-compose.release.yml` once a year. From 0.7.0
  that file's postgres line is PostgreSQL 18, which does not start on a PostgreSQL 14 volume: copy the `cloudflared`
  line only. `scripts/pg-upgrade-18.sh` writes the postgres line when it moves the database; once it has, a later
  release's `postgres:18.x` line can be copied again.
- **`/update/status` shows the details only to signed-in users.** Without a session it answers the running version and
  an update's progress, without errors, the rollback state or missed releases.

  A script or monitor that reads it without a session sends the recovery token in an `X-Recovery-Token` header. Read
  the token with `docker compose exec supervisor cat /backups/recovery.token`, or on a native install with
  `sudo cat /opt/mdmesh/supervisor/recovery.token`.
- **New: the edge's access log**, off until you turn it on ([OPERATIONS, Access log](OPERATIONS.md#access-log)). A
  quick start keeps the compose file it was set up with: on one from before 0.7.0, add the two `EDGE_ACCESS_LOG` lines
  ([Older installs](OPERATIONS.md#older-installs)) before you turn it on.
- **Bluetooth, USB storage, Wi-Fi settings, Screenshots and Factory reset: Not managed lifts a block.** To keep one of
  these settings blocked, choose Block, not Not managed.

  A block that an older agent kept after a switch to Not managed stays until you choose Allow. The exception is a
  device that updated before it received that configuration, or while that configuration still had a failed setting.
  Agent 0.7.0 lifts the block when it applies the configuration. On a device in kiosk, the Factory reset block stays
  until kiosk ends.
- **Apps with an APK per CPU now install the APK for each phone's CPU.** A 32-bit phone that gave up on such an app
  before the update isn't retried by itself: on its page, run **Install configuration apps**.
- **Going back to 0.6.x** keeps working: it ignores who sent a command, and commands it sends show *sender not
  recorded* after you update again. It also ignores the results of commands 0.7.0 sent, and its console shows those
  results as numbers (`12-1796197387000:done`). A command can run twice, or need a device restart first:
  [Commands after a restore](RECOVERY.md#commands-after-a-restore).
- **Kiosk devices with an unfinished setup wizard leave the kiosk after the agent update**, for 30 to about 45 minutes
  or until their third restart, then return by themselves (devices kiosked over the wizard by agent 0.6.1 or earlier,
  or 0.6.2).

  During the wait the device works as it does outside kiosk, except that a volume lock and the Safe Mode block stay:
  Android asks for permissions, the kiosk apps can be removed, and Factory reset follows the configuration.

  While setup reads unfinished, every restart, even after **Enter kiosk** or **Exit kiosk**, waits again. With an
  agent 0.6.2, its **deferred: setup wizard not finished** outcome stays until the next configuration change or agent
  update. While it does, a kiosk that is off reads **Waiting for setup to finish**, even once setup is done.
- **Configuration names must be unique within a customer before you update.** The rule ignores upper and lower case
  and spaces at either end. On a quick start, run this check before you select **Update**:

  ```sh
  docker compose exec -T postgres psql -U mdmesh -d mdmesh -c "SELECT customerId, string_agg(id || ': ' || name, ', ') FROM configurations WHERE customerId IS NOT NULL GROUP BY customerId, lower(btrim(name)) HAVING count(*) > 1"
  ```

  Rename all but one configuration in each row it prints, on **Configurations**. From source, `./setup.sh --update`
  runs the same check and stops until you have renamed them.

  The native installer runs the same check and stops too. It leaves the server running. If the server doesn't start
  after an update because of duplicate names, rename with SQL, then start it again:

  ```sh
  docker compose exec -T postgres psql -U mdmesh -d mdmesh -c "UPDATE configurations SET name = 'Kiosk 2' WHERE id = 31"
  ```

  On a native install, run the same `UPDATE` with `sudo -u postgres psql mdmesh`. The update stopped before
  configurations changed. Going back to 0.6.x keeps the rule: a 0.6.x save that breaks it fails with a general error.
- **What the update changes in the database.** Configuration names get a unique index per customer. Commands and
  enrollment codes get columns for who made them; earlier rows stay *not recorded*.

  Commands also get columns for Return to configured kiosk, and devices a column for when telemetry was last reported.
  Configurations get a column for blocking accounts (`modifyAccounts`); existing configurations leave accounts
  unmanaged.

  Devices and the configuration for new devices get a key to their configuration (see the next bullet). Where a device
  has more than one install of the same app waiting, the update keeps the newest, ends the others as expired and logs
  how many.
- **A configuration for new devices that can't be used, such as a deleted one, is cleared.** Codes made without a
  configuration are then refused, and the legacy launcher creates no devices without a configuration, until you choose
  one on **Settings**.

  Devices an earlier version left on a deleted configuration stay on it. An API save is refused with
  `error.configuration.not.found` unless it moves the device to another configuration. On current releases, open
  **Configurations** and follow **Assign**. To list them on a quick start with an older console:

  ```sh
  docker compose exec -T postgres psql -U mdmesh -d mdmesh -c "SELECT id, number FROM devices d WHERE configurationId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM configurations c WHERE c.id = d.configurationId)"
  ```

  To move them to a configuration, here the one with id 4 (only the devices of its customer move):

  ```sh
  docker compose exec -T postgres psql -U mdmesh -d mdmesh -c "UPDATE devices d SET configurationId = 4 WHERE customerId = (SELECT customerId FROM configurations WHERE id = 4) AND configurationId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM configurations c WHERE c.id = d.configurationId)"
  ```

  On a native install, run the same commands with `sudo -u postgres psql mdmesh`. Going back to 0.6.x keeps these
  rules: deleting the configuration for new devices there fails with a general error.
- **API clients: the legacy `POST /rest/private/settings/misc` can be refused.** A save that turns creating new devices
  off, or leaves no configuration for new devices, while enrollment codes made without a configuration still work
  answers `error.enrollment.default.codes` with their number, and nothing changes. To clear it and stop those codes in
  one step, send `PUT /rest/private/settings/newDevices` with `{"configurationId": null, "stopCodes": true}`.
- **API clients: Return to configured kiosk is `{"configured": true}`.** Queue `kiosk.enter` with that payload and the
  server sends each device the kiosk its configuration defines. A payload with `"configuredPin": true` still works.
  A device returned to its kiosk from a 0.6 console may offer Return once more; sending it again is harmless.
- **Console extensions: `apiClient` calls give up after 30 seconds.** A call with no answer by then throws an
  `ApiError` with `httpStatus` 0 (`status` `'ERROR'`), as when the server can't be reached; `postForm` uploads get 30
  minutes. If an extension's server endpoint can take longer, make it answer at once and let the page poll. A call
  cancelled through its `signal` now rejects with the signal's reason (an `AbortError`) instead of an `ApiError`:
  check `signal.aborted` rather than waiting for an `ApiError`
  ([web/EXTENDING.md](../web/EXTENDING.md#navitem-and-routepage)).
- **The enrollment QR now uses a configuration's Extra QR parameters.** A configuration carried over from the upstream
  project may hold entries there that the Enroll page's code ignored until now. Open its Enrollment section before
  making codes: the editor says which entries go in the code, which are left out and which it can't check.
- **Extra QR parameters are saved as one JSON object.** A configuration saved in this release keeps the field as an
  object instead of members without braces. This release's legacy launcher QR (`LEGACY_DEVICE_API=1`) reads both
  forms, an earlier release's reads only the members: after going back to an earlier release without restoring its
  database, remove the outer braces from the field of each configuration saved since, or its legacy QR is not valid
  JSON. The MDMesh agent's enrollment is not affected.
- **New installs start with no devices; the update leaves yours as they are.** Earlier releases seeded a device
  that was never enrolled, "My first Android device" (h0001), shown as offline. To delete it, open **Devices**,
  select **⋯** on its row, then **Delete** and **Delete h0001**.
- **Console extensions: `--hover`, `--pressed` and `--row-selected` are translucent.** Whatever is under them shows
  through. Where an extension paints one on a sticky or overlapping element, lay it over `--surface`
  ([Style an extension's pages](../web/EXTENDING.md#style-an-extensions-pages)). In the dark theme, `--elev-2` and
  `--elev-3` no longer draw a 1px ring around the surface. A floating surface with no border of its own takes
  `--elev-float` or `--elev-dialog` instead.
- **The installers check `BASE_URL`'s host as the server does.** They refuse a new address whose host the server can't
  use, such as `192.168.1.010` (a leading zero), `mdm.1x` (the last label starts with a digit) or
  `mdm-.example.com` (a label ends in `-`), and `[` or `]` in its path. If your install already has such an
  address, the update keeps it and shows a warning: enrolled devices use it, so leave it as it is. On a native install,
  you can leave `BASE_URL` out when you update: the installer keeps the current one. If you pass or type an address
  that differs from it, that one is checked as new.

  A malformed IPv6 address, such as `[1:2]`, stops the update before the install changes: the server doesn't
  start with one, in 0.6.x either. With `--update` the clone is already on the new release by then, and
  `git checkout -` takes it back (native: `sudo git checkout -`). Enrolled devices keep the address they have, so if this
  install has any, open an issue before you change `BASE_URL`.
- **Console extensions: the icons are Lucide's.** Every icon `@mdmesh/console` exports is drawn on Lucide's 24-unit
  grid, with round ends and a 1.25-pixel line at any size. What an extension passes keeps its meaning: `size`,
  `className`, and a `strokeWidth` prop or `style.strokeWidth`, which draws the line it drew in 0.6 and scales with the
  icon. A stylesheet that sets `stroke-width` on a console icon draws a different line: the value is now pixels at
  any size, not units of the icon's old 12- to 24-unit grid, and a rule less specific than `.v2-icon` no longer
  applies. Pass `strokeWidth` instead. `IconClose` is 16 pixels by default, not 12: pass `size={12}` to keep it.
  `web/src/sdk/surface.icons.txt` lists each icon's default size and the line its `strokeWidth` draws.

</details>

### v0.6.5

**An install whose first setup never finished has no working `admin` password after this update.** Such an install
has no saved settings and no devices. The update also ends every session and API token of its `admin` and
`superadmin` accounts. A seeded install keeps its passwords and sessions, except an account still stored with the
password `admin` exactly as the server first created it: that account loses the password too.

To give such an install an `admin` password, run its installer again. The installer seeds the database and prints the
new admin password:

- On a from-source Docker install, run `./setup.sh` in the clone.
- On a native install, run `sudo ./setup.sh --update --native` in the clone.
- On a quick start that stopped before it finished, run the quick start again with `MDMESH_DIR` set to its directory,
  as its error says ([The install stopped partway](INSTALL_PROBLEMS.md#the-install-stopped-partway)).

Containers you started yourself on an empty database, without an installer, are in the same state: set the `admin`
password by hand as below.

The seed deletes the database's configurations, and `./setup.sh --update` and `sudo ./setup.sh --update --native`
seed such a database as they update it. If you already use such an install, with configurations or apps you added,
sign in as `admin` before you update, change its password and save the Settings page once: the update then keeps its
data and that password. If it is already updated, set the `admin` password by hand instead:

1. In the clone, or in a quick start's directory, run `. install/lib/db.sh; mdm_pwhash 'NEW-PASSWORD'`. It prints
   the password's hash.
2. Open psql. On Docker, run `docker compose exec postgres psql -U mdmesh -d mdmesh` in the install's directory. If
   `.env` sets `DB_USER` or `DB_NAME`, use those values instead of `mdmesh`. On native, run
   `sudo -u postgres psql -d mdmesh`.
3. In psql, run `UPDATE users SET password = '<the hash>' WHERE login = 'admin';`.
4. Sign in as `admin` and save the Settings page once. Until a settings row exists, every `./setup.sh` run treats the
   database as new and seeds it again, `--update` and `--native` included.

**Check the admin accounts** if an install of yours failed partway, or was made with v0.2.2 to v0.2.6
([notes](UPGRADING_OLDER.md#v022-to-v026)). Sign in once as `admin` with the password `admin`. If that works, change the
password now. Also check that the `admin` account's email address is yours, and look under Users for accounts you didn't
create. From 0.6.5 the server log warns at every start while `admin` or `superadmin` has the password `admin`. An
install with devices but no saved settings keeps that password after this update.

### v0.6.4

Update the server. Devices need no new agent: agent 0.6.4 has no changes from 0.6.3, so rolling it out from
**Settings → Agent rollout** is optional.

- **A Roll back reads as a Roll back** ([What a rollback does](RECOVERY.md#what-a-rollback-does)). /recovery shows it
  right only with the 0.6.4 supervisor, and a one-click update doesn't restart the supervisor.

  On a quick start, run `docker compose pull && docker compose up -d` after the update ([Quick-start
  installs](UPDATING.md#quick-start-installs)). From source, `./setup.sh --update` starts the 0.6.4 supervisor. Until it
  runs, /recovery shows a Roll back that worked as a failed update.
- **After a Roll back to 0.6.3 or earlier**, the console comes back as that release's and reads the Roll back the old
  way. Until the next update, Settings → Updates shows a failed update. The sidebar's update card and the Overview's
  Server card show "Update rolled back" with **Open recovery**. /recovery shows the Roll back right once the 0.6.4
  supervisor runs.

### v0.6.3

- **App permissions outside kiosk.** Outside kiosk, apps MDMesh didn't install now show Android's permission question
  for any permission they don't have yet. On a device nobody uses, the app then waits on that question while the
  console shows the device in sync.

  To have MDMesh grant an app's permissions, MDMesh must install it: its APK must be newer than the version on the
  device, or remove the app first. An app Google Play updates afterwards may ask again for permissions added by the
  update.

  Preinstalled apps can't be given permissions this way: run them in a kiosk
  ([Kiosk settings](KIOSK_SETTINGS.md#app-permissions-outside-kiosk)).
- **Background location and background body sensors.** MDMesh no longer grants these by itself. An app that needs
  either (delivery tracking, for example) needs a Grant rule for it in its configuration's app permissions.
- **Roll back undoes only the last one-click update** ([What a rollback does](RECOVERY.md#what-a-rollback-does)). The
  fix comes with the 0.6.3 supervisor, which starts at your next `docker compose up -d`. Check that 0.6.3 works before
  you run it: until then the 0.6.2 supervisor's Roll back undoes the update as before.

  0.6.3's Roll back doesn't use a backup taken before 0.6.3, because such a backup doesn't record which update it
  undoes. To undo such an update, restore by hand ([Restoring by hand](RECOVERY.md#restoring-by-hand)).

### v0.6.2

- **Kiosk devices over an unfinished setup wizard.** A device whose kiosk covered a setup wizard that never finished
  shows the wizard again once its agent is updated. Finish setup on each such device; the kiosk then enters by
  itself.

### v0.6.1

- **API clients: a device's app settings need their permission.** `GET` and
  `POST /rest/private/devices/{id}/applicationSettings` now answer `PERMISSION_DENIED` unless the user's role has
  `edit_device_app_settings` (seeded for Admin and Super-admin). A script that signs in with any other role (User,
  Observer or a custom role) and uses these routes needs that permission added to the role.
- **Native installs download Tomcat 9.0.124** from `archive.apache.org` during the update. A host that can't reach it
  stops before the server or its data change; allow it and run the update again ([Native installs](UPDATING.md#native-installs)).

### v0.6.0

- **From source, setup.sh backs up the database before an update** (this one included), to `backups/` in the clone. It
  needs free space there of at least the database's size, and stops before it changes the install when it can't take the
  dump; run it again once fixed, or `git checkout -` to go back ([Backups and
  restore](RECOVERY.md#backups-and-restore)).
- **The database update deletes the history of deleted devices.** Before, deleting a device left its commands, state,
  events and locations behind, and a device added later with the same number showed them.

  On its first start the server deletes those rows (no screen showed them), then links each history table to its
  device, so deleting a device deletes its history from then on. Devices that still exist keep everything. To keep the
  old rows, back up the database first.
- **The first start reads each history table twice** (once to delete the old rows, once to check the links).
  Measured on a 6-core test server with 5 million events and 1 million locations (1.3 GB, 9% of it from deleted
  devices): 2.4 seconds, on top of the usual start. Expect longer on slow disks. The server answers once it is done,
  and agents retry their check-ins meanwhile.
- **The database update adds `device_state.reportedImeis`**, filled once from each device's last check-in, so the
  device search finds the IMEIs agents report, also for a device that hasn't checked in since the update.
- **Quick start rolls an update back when the new server isn't healthy within 180 seconds.** With a very large history
  (tens of GB) or very slow storage, this first start could take longer, and the update would be rolled back each
  time. Take a backup first.

  To give it longer, add `HEALTH_TIMEOUT=900` (seconds, at least 30) to `.env` in the install directory.

  The 0.5.x supervisor doesn't read it, so get this release's supervisor first: set `SUPERVISOR_VERSION=latest` in
  `.env`, then, when no update or rollback is running, run
  `docker compose pull supervisor && docker compose up -d supervisor`, then apply the update from **Settings →
  Updates**. That update pins `SUPERVISOR_VERSION` to the release's supervisor by digest again.
  With automatic updates on (`AUTO_UPDATE=1`), do this as soon as you can: until then the old supervisor may apply the
  release itself, with its 180-second limit.
- **The unused two-factor setting is removed.** MDMesh has no second sign-in step, so an organization whose settings
  had two-factor sign-in on (a database carried over from the upstream project, or edited by hand) couldn't sign in at
  all.

  On its first start the server drops the setting. Those accounts then sign in with their password alone (no
  authenticator code is asked for), and get API tokens again. Two-factor sign-in for each user is planned for a later
  release.

  If an organization had it on, have its users change their passwords after the update: the password alone now signs
  in. API tokens issued before the setting was turned on work again until they expire (24 hours after they were
  issued, by default); changing a user's password ends that user's tokens at once.

  **Roll back** restores the old database, setting included, so such an organization can't sign in again until it
  updates again.
- **Going back to 0.5.1 without a restore** (`--allow-downgrade`, or a native install's WAR swapped back) works: 0.5.1
  starts on the new database unchanged. It keeps the links, so in 0.5.1 too, deleting a device deletes its history and
  renaming one carries it.

  A check-in or command that races a delete gets a server error in 0.5.1 (this release answers it as for an unknown
  device). The two-factor setting stays off: 0.5.1 reads it as off once it is gone.
- **The server first, then its agent.** New devices and rollouts get the agent of the release the server runs, never a
  newer one. Update the server, then roll out its agent from **Settings → Agent rollout**.

  After a rollback, a rollout of the newer agent stops: cancel it, or update the server again. A server whose release
  isn't published (a development build), or has no agent in its manifest, gets the latest release's agent.
- **Kiosk devices need agent 0.6.0** (security fix,
  [GHSA-m47r-3wjg-qx79](https://github.com/MDMesh-app/MDMesh/security/advisories/GHSA-m47r-3wjg-qx79)). Once the
  server is updated, roll it out from **Settings → Agent rollout**. Nothing to configure.

  A device updated while in kiosk returns to its kiosk by itself within seconds; if a launcher-grid device may not be
  showing its kiosk after the update, exit kiosk and enter it again from the console.
- **In kiosk, the device protects its kiosk.** It answers app permission requests itself, and the kiosk apps can't be
  stopped, cleared or uninstalled, the device reset, or apps from unknown sources installed, from the device until
  kiosk mode ends ([what changes](KIOSK_SETTINGS.md#while-a-device-is-in-kiosk)).

  Devices already in kiosk get this at the update.

  On Android 12 or later devices set up without letting the admin grant sensor permissions, the agent leaves requests
  for camera, microphone, location, physical activity and body sensors to Android, and denies the kiosk's apps the
  background ones (location and body sensors) they don't already have, unless an app permission rule covers them. This
  case is untested on hardware.
- **Factory reset: Allow waits for kiosk to end.** A configuration applied in kiosk reports it as deferred, so such a
  device shows **In sync (some settings deferred)**. The result shown refreshes with the next configuration change, not
  when a device enters or leaves kiosk by itself. The console's Wipe still works.
- **Don't go back to an older agent.** Agent downgrades aren't supported. On a device that has been in kiosk under
  0.6.0, an older agent (0.5.1 or earlier) leaves the protection in place, through its own kiosk exit and after it: the
  device keeps granting permissions itself, no app can be force-stopped or cleared from Settings, the kiosk apps can't
  be uninstalled (`app.uninstall` fails), installs from unknown sources stay blocked, and factory reset stays blocked
  unless the configuration sets Factory reset to Allow. Updating to 0.6.0 or later again lifts it, at boot or right
  after the update, once the device is out of kiosk.
- **Existing installs keep their hosting mode.** Cloudflare Tunnel and own-domain installs, quick start or from
  source, keep their mode and the `.env` an installer wrote through the update. Answers files and `MDMESH_MODE=1` or
  `2` mean what they meant before; `3` (or `proxy`) is the new mode. Native is unchanged.
- **From source, with `COMPOSE_FILE` or `COMPOSE_PROFILES` edited by hand**: `./setup.sh` and `--update` now start the
  files `COMPOSE_FILE` names (without one, as before). 0.5.x, outside the tunnel, always started `docker-compose.yml`
  and `docker-compose.domain.yml`, whatever it said.

  So on your own domain, with a list that leaves `docker-compose.domain.yml` out and publishes neither port itself,
  the edge would lose ports 80 and 443. Both commands then stop, before any container is touched, and show the line
  for `.env`: your list with the domain file added, for example

  ```bash
  COMPOSE_FILE='docker-compose.yml:docker-compose.override.yml:docker-compose.domain.yml'
  ```

  Set it and run `./setup.sh` (or `./setup.sh --update`) again, before any update or rollback in the console: the
  supervisor keeps the old list until that run recreates it, and would close the ports.
  At the stop the clone is already on the new release, and the containers still run the old one.
  If the edge should give up its ports, `docker compose rm -sf caddy` and run it again (phones can't reach MDMesh
  until that run ends). With such a list, a run that ends with neither port found published says so in its last lines.

  With `COMPOSE_PROFILES` listing `cloudflare` and others (`cloudflare,backup`), 0.5.x published 80/443 as well as
  running the tunnel; now it is a tunnel install, and they close unless the files `COMPOSE_FILE` lists publish them.
- **New: behind your own proxy** (Docker). For a machine where nginx, Apache, Caddy or Traefik already does HTTPS ([Put
  MDMesh behind your own proxy](PROXY.md#put-mdmesh-behind-your-own-proxy)). To move an existing install to it, update
  to 0.6.0 first, then [change the hosting mode](PROXY.md#changing-the-hosting-mode).
- **New: your own edge rules** in `site.d/*.caddy` ([how](PROXY.md#your-own-edge-rules)). From source, the
  first `./setup.sh` run after the update makes `site.d` and adds `MDMESH_SITE_DIR` to `.env`. A quick start keeps
  the compose file it was set up with, so on one from before 0.6.0 add the directory by hand, from the install
  directory: under `caddy:` → `volumes:` in `docker-compose.yml`, indented like the lines there, add
  `- ${MDMESH_SITE_DIR:-caddy_site}:/etc/caddy/site.d:ro`, and under the top-level `volumes:` add `caddy_site:`; then

  ```bash
  mkdir -p site.d && chmod 755 site.d && echo "MDMESH_SITE_DIR=$PWD/site.d" >> .env && docker compose up -d
  ```

  (`up -d` recreates the edge with the directory mounted; updates read both files, so they keep it.)
- **API: `applications` of a configuration.** `GET /configurations/{id}` and the lists now answer `null` where they
  answered an always empty `[]` (`GET /configurations/applications/{id}` has the apps, as before). In a
  `PUT /configurations` that updates one, `applications` left out or `null` keeps the stored apps; before, leaving it
  out removed them all and `null` was refused. Send `[]` to remove them.
- **A rollback below 0.6.0** of an install you moved to the proxy mode is refused by the updater: move it back first
  ([how](PROXY.md#changing-the-hosting-mode)).
- **PostgreSQL and cloudflared run exact images.** Both compose files name them by tag and digest:
  `postgres:14.25-trixie` (the same PostgreSQL 14 and Debian release that `postgres:14` is) and `cloudflared`
  2026.11.2. From source, `./setup.sh --update` pulls them and restarts the database for a few seconds; the data is
  not touched.

  A quick start keeps the compose file it was set up with: one from before 0.6.0 keeps `postgres:14` and
  `cloudflared:latest`, and one from 0.6.0 on keeps its pinned cloudflared until you change that line.

  Cloudflare supports cloudflared releases up to a year old, so at least once a year copy the `cloudflared` and
  `postgres` `image:` lines from the release's `docker-compose.release.yml` (on GitHub, at the release's tag) into
  `docker-compose.yml`, then run `docker compose up -d`. (From 0.7.0, the `cloudflared` line only: see [PostgreSQL
  18](POSTGRESQL_18.md).) Native installs use neither image.

### v0.6.0 for forks

For forks that publish their own releases with `.github/workflows/release.yml` (RELEASING.md). Neither of these
tags or publishes anything, but either may leave untagged images in your GHCR packages:

- **Record your release certificate.** `release/agent-signature-checksum` holds MDMesh's release certificate, and
  the release stops with an error on a signed APK with another one. Put your own there in a PR to your main branch before you tag:
  `release/apk-checksum.sh` prints it for an APK signed with your key, and it is `components.apk.signatureChecksum`
  in your earlier releases' signed manifests.
- **Arm64 runners.** The images are built for linux/amd64 and linux/arm64, each on its own runner; Arm64 on
  `ubuntu-24.04-arm`, which GitHub provides free for public repositories only.
  Without one, the release doesn't fail: its Arm64 `images` jobs wait for a runner that never comes, and GitHub
  cancels them after 24 hours.

  A private fork needs a paid Arm runner under that label, or drops Arm64: remove `arm64` from the `images` job's
  `matrix.arch` and `linux/arm64` from the release job's `PLATFORMS`, in the same commit. Its releases then serve
  x86_64 only, and its quick start and updater say so on Arm64.

For forks with their own server code: `Settings.twoFactor`, `User.twoFactor`, `UnsecureDAO.isTwoFactorRequired` and
`AuthFilter.twoFactorNeeded` are gone, so code that used them no longer compiles. There is no replacement until
two-factor sign-in is built.

`Configuration.getApplications()` is null, not an empty list, on a configuration read from the database or saved
without the list. `ConfigurationDAO` now drops the permission rules for apps a configuration doesn't install, whoever
saves it.

### v0.6.0 for forks that change the console

New text in core console files should be a react-intl message; `npm test` fails on most text that isn't
(`web/src/i18n/literals.test.ts` names the file and lists its strings).

That includes text you added before merging this release: make it a message
([web/README.md](../web/README.md#translatable-text)), or raise that file's count in
`web/src/i18n/literals-baseline.json`.

If you removed core text, it fails with "fewer literals": run `npm run i18n:baseline` in `web/`. Extensions in
`web/src/extensions/` are not checked.

`Configuration.applications` is typed `ConfigApp[] | null`: the server answers null where it answered an empty list
(read the apps with `getConfigurationApps`). Code that checks it only against `undefined` must also handle `null`.

A test that ends with a `stubApi` call still unanswered now fails, and `stubApi`'s answers arrive a moment later: wait
with `findBy…` or `settled()` (in `web/src/test/console.tsx`), not `act(async () => {})`.

### Older releases

The notes for 0.5.1 and older are in [Upgrade notes for 0.5.1 and older](UPGRADING_OLDER.md).

## On other pages

These sections moved. Old links to them land here.

**Backups and recovery**

<a id="recovery-and-rollback"></a>[Recovery and rollback](RECOVERY.md#recovery-and-rollback) ·
<a id="the-recovery-page"></a>[The recovery page](RECOVERY.md#the-recovery-page) ·
<a id="the-updater-isnt-reachable-after-an-update"></a>[The updater isn't reachable after an update](RECOVERY.md#the-updater-isnt-reachable-after-an-update) ·
<a id="what-a-rollback-does"></a>[What a rollback does](RECOVERY.md#what-a-rollback-does) ·
<a id="restoring-by-hand"></a>[Restoring by hand](RECOVERY.md#restoring-by-hand)

**Your own proxy and edge rules**

<a id="changing-the-hosting-mode"></a>[Changing the hosting mode](PROXY.md#changing-the-hosting-mode) ·
<a id="move-to-behind-your-own-proxy"></a>[Move to behind your own proxy](PROXY.md#move-to-behind-your-own-proxy) ·
<a id="move-back-from-behind-your-own-proxy"></a>[Move back from behind your own proxy](PROXY.md#move-back-from-behind-your-own-proxy) ·
<a id="updates-while-behind-your-own-proxy"></a>[Updates while behind your own proxy](PROXY.md#updates-while-behind-your-own-proxy)

**PostgreSQL 18**

<a id="postgresql-18"></a>[PostgreSQL 18](POSTGRESQL_18.md) ·
<a id="what-the-move-needs"></a>[What the move needs](POSTGRESQL_18.md#what-the-move-needs) ·
<a id="what-the-script-does"></a>[What the script does](POSTGRESQL_18.md#what-the-script-does) ·
<a id="if-the-script-stops-part-way"></a>[If the script stops part way](POSTGRESQL_18.md#if-the-script-stops-part-way) ·
<a id="what-the-script-doesnt-move"></a>[What the script doesn't move](POSTGRESQL_18.md#what-the-script-doesnt-move) ·
<a id="why-a-dump-and-restore"></a>[Why a dump and restore](POSTGRESQL_18.md#why-a-dump-and-restore) ·
<a id="move-a-quick-start-to-postgresql-18"></a>[Move a quick start to PostgreSQL 18](POSTGRESQL_18.md#move-a-quick-start-to-postgresql-18) ·
<a id="move-a-from-source-install-to-postgresql-18"></a>[Move a from-source install to PostgreSQL 18](POSTGRESQL_18.md#move-a-from-source-install-to-postgresql-18) ·
<a id="going-back-to-14"></a>[Going back to PostgreSQL 14](POSTGRESQL_18.md#going-back-to-14) ·
<a id="moving-again-after-going-back"></a>[Moving to 18 again after going back](POSTGRESQL_18.md#moving-again-after-going-back) ·
<a id="afterwards"></a>[After the move](POSTGRESQL_18.md#afterwards) ·
<a id="postgresql-on-a-native-install"></a>[PostgreSQL on a native install](POSTGRESQL_18.md#postgresql-on-a-native-install)

**Updating**

<a id="how-updates-work"></a>[How updates work](UPDATE_DETAILS.md) ·
<a id="when-an-update-skips-a-security-fix"></a>[When an update skips a security fix](UPDATE_DETAILS.md#when-an-update-skips-a-security-fix) ·
<a id="quick-start-installs"></a>[Quick-start installs](UPDATING.md#quick-start-installs) ·
<a id="automatic-updates"></a>[Automatic updates](UPDATING.md#automatic-updates) ·
<a id="what-an-update-runs"></a>[What an update runs](UPDATE_DETAILS.md#what-an-update-runs) ·
<a id="the-supervisor-updates-too"></a>[The supervisor updates too](UPDATE_DETAILS.md#the-supervisor-updates-too) ·
<a id="on-04x-get-the-050-supervisor-first"></a>[On 0.4.x, get the 0.5.0 supervisor first](UPDATING.md#on-04x-get-the-050-supervisor-first) ·
<a id="updating-from-06x"></a>[Updating from 0.6.x](UPDATING.md#updating-from-06x) ·
<a id="from-source-docker-installs"></a>[From-source Docker installs](UPDATING.md#from-source-docker-installs) ·
<a id="what---update-does"></a>[What `--update` does](UPDATE_DETAILS.md#what---update-does) ·
<a id="from-04x-or-a-clone-ahead-of-the-release"></a>[From 0.4.x, or a clone ahead of the release](UPDATING.md#from-04x-or-a-clone-ahead-of-the-release) ·
<a id="the-backup-before-an-update"></a>[The backup before an update (from source)](UPDATE_DETAILS.md#the-backup-before-an-update) ·
<a id="when-setupsh-refuses-to-build"></a>[When setup.sh refuses to build](UPDATE_DETAILS.md#when-setupsh-refuses-to-build) ·
<a id="native-installs"></a>[Native installs](UPDATING.md#native-installs) ·
<a id="what-an-update-shows-and-keeps"></a>[What an update shows and keeps](UPDATE_DETAILS.md#what-an-update-shows-and-keeps) ·
<a id="a-run-without---update"></a>[A run without `--update`](UPDATE_DETAILS.md#a-run-without---update) ·
<a id="the-backup-before-an-update-1"></a>[The backup before an update (native)](UPDATE_DETAILS.md#the-backup-before-an-update-1) ·
<a id="what-carries-over"></a>[What carries over](UPDATE_DETAILS.md#what-carries-over) ·
<a id="agent-compatibility"></a>[Agent compatibility](UPDATE_AGENT.md#agent-compatibility)

**Older version notes**

<a id="v051"></a>[v0.5.1](UPGRADING_OLDER.md#v051) ·
<a id="v050"></a>[v0.5.0](UPGRADING_OLDER.md#v050) ·
<a id="v040"></a>[v0.4.0](UPGRADING_OLDER.md#v040) ·
<a id="v040-for-forks"></a>[v0.4.0 for forks](UPGRADING_OLDER.md#v040-for-forks) ·
<a id="v039"></a>[v0.3.9](UPGRADING_OLDER.md#v039) ·
<a id="v038"></a>[v0.3.8](UPGRADING_OLDER.md#v038) ·
<a id="customers-you-didnt-create"></a>[Customers you didn't create](UPGRADING_OLDER.md#customers-you-didnt-create) ·
<a id="v037"></a>[v0.3.7](UPGRADING_OLDER.md#v037) ·
<a id="v036"></a>[v0.3.6](UPGRADING_OLDER.md#v036) ·
<a id="v034"></a>[v0.3.4](UPGRADING_OLDER.md#v034) ·
<a id="v033"></a>[v0.3.3](UPGRADING_OLDER.md#v033) ·
<a id="v031"></a>[v0.3.1](UPGRADING_OLDER.md#v031) ·
<a id="v030"></a>[v0.3.0](UPGRADING_OLDER.md#v030) ·
<a id="v022-to-v026"></a>[v0.2.2 to v0.2.6](UPGRADING_OLDER.md#v022-to-v026)
