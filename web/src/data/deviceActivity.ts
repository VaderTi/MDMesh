// Device activity wording shared by the Overview feed and the device page: command names, the detail line of a
// command, and device event labels. Pure, no React.
import { defineMessage, defineMessages, type IntlShape, type MessageDescriptor } from 'react-intl';
import type { CommandHistoryItem } from '../api/commands';
import { paths } from '../routes';
import { classifyOutcome, outcomeSummary } from './configOutcomes';

const COMMAND_NAMES: Record<string, string> = {
  'config.apply': 'Apply configuration',
  'config.sync': 'Sync configuration',
  'device.lock': 'Lock',
  'device.reboot': 'Reboot',
  'device.wipe': 'Factory reset',
  'device.passcodeReset': 'Reset passcode',
  'device.alert': 'Send alert',
  'device.lockscreenMessage': 'Lock-screen message',
  'device.ring': 'Ring',
  'device.ringStop': 'Stop ringing',
  'device.powerMode': 'Connection mode',
  'device.locationMode': 'Location mode',
  'kiosk.enter': 'Enter kiosk',
  'kiosk.exit': 'Exit kiosk',
  'kiosk.clearPinLockout': 'Clear PIN lockout',
  'app.install': 'Install app',
  'app.uninstall': 'Uninstall app',
  'apps.scan': 'Scan apps',
  'apps.permissions': defineMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' }).defaultMessage,
  'apps.icons': 'Fetch app icons',
  'policy.apply': 'Apply policy',
  'remote.startSession': 'Start remote session',
  'remote.stopSession': 'Stop remote session',
};

const userCommands: Record<string, MessageDescriptor> = defineMessages({
  'users.create': { id: 'device.users.createCommand', defaultMessage: 'Create Android user' },
  'users.remove': { id: 'device.users.removeCommand', defaultMessage: 'Delete Android user', description: 'DESTRUCTIVE: Removes a user and all user data.' },
  'users.apps.installExisting': { id: 'device.users.apps.existingCommand', defaultMessage: 'Install on-device app for user' },
  'users.apps.install': { id: 'device.users.apps.installCommand', defaultMessage: 'Install library app for user' },
  'users.apps.permissions.scan': { id: 'device.users.permissions.scanCommand', defaultMessage: 'Scan app permissions for user' },
  'users.apps.permissions.inventory': { id: 'device.users.inventory.command', defaultMessage: 'Scan permissions for all user apps' },
  'users.apps.permissions.set': { id: 'device.users.permissions.setCommand', defaultMessage: 'Change app permissions for user' },
  'users.apps.uninstall': {
    id: 'device.users.apps.uninstallCommand', defaultMessage: 'Uninstall app for user',
    description: 'DESTRUCTIVE: Removes the selected app and its local data for one Android user.',
  },
});

export function commandName(type: string, intl?: IntlShape): string {
  const message = userCommands[type];
  if (message) return intl ? intl.formatMessage(message) : String(message.defaultMessage);
  return COMMAND_NAMES[type] ?? type;
}

/** The time a command row shows: when it finished, else when it was delivered, else queued. */
export function commandTime(c: CommandHistoryItem): number | undefined {
  return c.completedAt || c.deliveredAt || c.createdAt || undefined;
}

/** Who created a command, as far as the server lets this viewer see. */
export type CommandBy =
  | { kind: 'person'; login: string; as?: string }
  | { kind: 'support'; as: string }
  | { kind: 'user' }
  | { kind: 'server' }
  | { kind: 'unrecorded' };

export function commandBy(c: CommandHistoryItem): CommandBy {
  switch (c.origin) {
    case 'server':
      return { kind: 'server' };
    case 'support':
      return c.createdAs ? { kind: 'support', as: c.createdAs } : { kind: 'user' };
    case 'user':
      return c.createdByLogin ? { kind: 'person', login: c.createdByLogin, as: c.createdAs } : { kind: 'user' };
    default: // a row from before 0.7.0, or an origin newer than this console
      return { kind: 'unrecorded' };
  }
}

/**
 * The detail line for a command: JSON results are summarised (config.apply outcomes, app scans, icon batches);
 * everything else is the agent's text. App commands lead with their package.
 */
export function commandDetail(c: CommandHistoryItem, intl?: IntlShape): string | undefined {
  const parts: string[] = [];
  if (c.serialNumber != null && Number.isSafeInteger(c.serialNumber) && c.serialNumber >= 0) {
    const serial = String(c.serialNumber);
    parts.push(intl ? intl.formatMessage({ id: 'devices.event.userSerial', defaultMessage: 'User serial {serial}' }, { serial }) : `#${serial}`);
  }
  if (c.subject) parts.push(c.subject);
  // The user-specific report belongs only in its access-checked dialog, even if an older server returns it here.
  const d = c.type.startsWith('users.apps.permissions.') ? undefined : c.detail?.trim();
  if (d) {
    let summary: string | undefined;
    if (d.startsWith('{')) {
      try {
        const j = JSON.parse(d) as Record<string, unknown>;
        if (j.outcomes && typeof j.outcomes === 'object') {
          const list = Object.entries(j.outcomes as Record<string, string>).map(([k, v]) => classifyOutcome(k, String(v)));
          const bad = list.filter((o) => o.kind === 'failed');
          summary = bad.length
            ? bad.map((o) => (o.reason ? `${o.label}: ${o.reason}` : `${o.label} failed`)).join('; ')
            : outcomeSummary(list).replace(/\.$/, '');
        } else if (Array.isArray(j.apps)) {
          summary = `${j.apps.length} app${j.apps.length === 1 ? '' : 's'} found`;
        } else if (Array.isArray(j.icons)) {
          summary = `${j.icons.length} icon${j.icons.length === 1 ? '' : 's'}`;
        }
      } catch {
        /* not JSON after all: show the text */
      }
    }
    parts.push(summary ?? d);
  }
  return parts.length ? parts.join(' · ') : undefined;
}

/** Device event type → label (the device page's event list, the v0.3 console's EventTimeline wording). */
export const EVENT_LABELS: Record<string, string> = {
  boot: 'Booted',
  appInstalled: 'App installed',
  appUninstalled: 'App uninstalled',
  commandResult: 'Command',
  connectivityChange: 'Network change',
  lowBattery: 'Low battery',
  enrolled: 'Enrolled',
  kioskPinLockout: 'Exit PIN locked',
  kioskCrashLoop: 'Kiosk app keeps closing',
  kioskExit: 'Left kiosk mode',
  kioskReturn: 'Returned to kiosk mode',
  wipeNotStarted: 'Factory reset didn’t start',
  storageRecovered: 'Storage recovered',
  configReapplyFailed: 'Config re-apply failed',
  eventsDropped: 'Events dropped',
};

/** Labels written as messages: new events start here, and the ones above move over as the console is translated. */
export const eventLabelMessages: Record<string, MessageDescriptor> = defineMessages({
  android_user_added: { id: 'devices.event.userAdded', defaultMessage: 'Android user added' },
  android_user_started: { id: 'devices.event.userStarted', defaultMessage: 'Android user started' },
  android_user_switched: { id: 'devices.event.userSwitched', defaultMessage: 'Android user switched' },
  android_user_stopped: { id: 'devices.event.userStopped', defaultMessage: 'Android user stopped' },
  android_user_removed: { id: 'devices.event.userRemoved', defaultMessage: 'Android user removed' },
  appsNotHidden: { id: 'devices.event.appsNotHidden', defaultMessage: 'Apps not hidden at enrollment' },
  launchersUnhidden: { id: 'devices.event.launchersUnhidden', defaultMessage: 'Hidden launchers shown again' },
});

/** An event's label, or its raw type for an event this console doesn't know. */
export function eventLabel(intl: IntlShape, type: string): string {
  const message = eventLabelMessages[type];
  return message ? intl.formatMessage(message) : (EVENT_LABELS[type] ?? type);
}

const userVerbs: Record<string, MessageDescriptor> = defineMessages({
  android_user_added: { id: 'devices.activity.userAdded', defaultMessage: 'added an Android user' },
  android_user_started: { id: 'devices.activity.userStarted', defaultMessage: 'started an Android user' },
  android_user_switched: { id: 'devices.activity.userSwitched', defaultMessage: 'switched Android users' },
  android_user_stopped: { id: 'devices.activity.userStopped', defaultMessage: 'stopped an Android user' },
  android_user_removed: { id: 'devices.activity.userRemoved', defaultMessage: 'removed an Android user' },
});

/** The same events as a verb phrase after the device name ("KIOSK-FRONT booted"), the v0.3 console's Dashboard wording. */
export const EVENT_VERBS: Record<string, string> = {
  ...Object.fromEntries(Object.entries(userVerbs).map(([key, message]) => [key, String(message.defaultMessage)])),
  boot: 'booted',
  appInstalled: 'installed an app',
  appUninstalled: 'removed an app',
  commandResult: 'ran a command',
  connectivityChange: 'changed network',
  lowBattery: 'reported low battery',
  enrolled: 'enrolled',
  kioskPinLockout: 'locked the exit PIN',
  kioskCrashLoop: 'reported the kiosk app keeps closing',
  kioskExit: 'left kiosk mode',
  kioskReturn: 'returned to kiosk mode',
  wipeNotStarted: 'didn’t start its factory reset',
  storageRecovered: 'recovered damaged storage',
  configReapplyFailed: 'failed to re-apply its configuration',
  eventsDropped: 'dropped events it could not send',
  appsNotHidden: 'kept apps its enrollment QR asked it to hide',
  launchersUnhidden: 'showed launchers its enrollment QR hid again, as no other was left',
};

export function eventVerb(type: string, intl?: IntlShape): string {
  const message = userVerbs[type];
  return intl && message ? intl.formatMessage(message) : EVENT_VERBS[type] ?? type;
}

/**
 * A commandResult event's detail is "<commandId>:<status>" (agent CheckInCoordinator); null for anything else. The
 * commandId is "<id>-<createdAt>", or the bare id from a server before 0.7.0.
 */
export function parseCommandResult(
  detail: string | null | undefined,
): { id: string; createdAt?: string; status: string } | null {
  const m = detail?.match(/^(\d+)(?:-(\d+))?:([\w.-]+)$/);
  return m ? { id: m[1], createdAt: m[2], status: m[3] } : null;
}

/** Keep the creation time in the link. Restoring a database can reuse a numeric ID. */
export function commandActivityPath(device: string | number, event: { type: string; detail?: string | null }) {
  if (event.type !== 'commandResult') return undefined;
  const command = parseCommandResult(event.detail?.trim());
  const params = new URLSearchParams({ tab: 'activity', activity: 'commands' });
  if (command) {
    params.set('command', command.id);
    if (command.createdAt) params.set('created', command.createdAt);
  }
  return `${paths.device(device)}?${params}`;
}

export const ACTIVITY_PAGE_SIZE = 25;

/** A command's reported step, as words after its name ("Lock: done"). */
const STEP_WORDS: Record<string, string> = {
  done: 'done',
  failed: 'failed',
  expired: 'expired',
  unsupported: 'not supported',
  accepted: 'running',
  delivered: 'delivered',
  pending: 'pending',
};

/** The agent's fixed sentences for the on-device kiosk exit and return (KioskLauncherActivity, StatusViewModel). */
const KIOSK_DETAILS: Record<string, string> = {
  'exited on-device': 'With the exit PIN, on the device',
  'returned on-device': 'From the device',
};

/**
 * An event's detail line, in words. A command result names its command and step ("Lock: done", "Install app:
 * failed · com.x · checksum mismatch") from the device's command history, when `commands` has it; an app event
 * shows the library's name for the package (`appNames`); the on-device kiosk exit and return say so plainly.
 * Anything else is the agent's detail as sent (network type, battery level and the like, when it sends them).
 */
export function eventDetail(
  ev: { type: string; detail?: string | null },
  { commands, appNames, intl }: { commands?: readonly CommandHistoryItem[]; appNames?: Record<string, string>; intl?: IntlShape } = {},
): string | undefined {
  const raw = ev.detail?.trim() || undefined;
  if (ev.type.startsWith('android_user_')) {
    const serial = raw?.match(/^serialNumber=(\d+|unknown)$/)?.[1];
    if (!serial || serial === 'unknown') return undefined;
    return intl ? intl.formatMessage({ id: 'devices.event.userSerial', defaultMessage: 'User serial {serial}' }, { serial })
      : `#${serial}`;
  }
  switch (ev.type) {
    case 'commandResult': {
      const r = parseCommandResult(raw);
      if (!r) return raw;
      const status = r.status.toLowerCase();
      const step = STEP_WORDS[status] ?? status;
      // After a database restore a new command can have an earlier one's id: the creation time tells them apart.
      const c = commands?.find((x) => String(x.id) === r.id && (!r.createdAt || String(x.createdAt) === r.createdAt));
      if (!c) return `Command #${r.id}: ${step}`;
      // The history holds the command's last result: its detail belongs to this event only when this is that step.
      const more = commandDetail(c.status === status ? c : { ...c, detail: undefined }, intl);
      return `${commandName(c.type, intl)}: ${step}${more ? ` · ${more}` : ''}`;
    }
    case 'appInstalled':
    case 'appUninstalled':
      return raw && (appNames?.[raw] ?? raw);
    case 'kioskExit':
    case 'kioskReturn':
      return raw && (KIOSK_DETAILS[raw] ?? raw);
    default:
      return raw;
  }
}
