import { defineMessages, type IntlShape } from 'react-intl';
import type { DevicePermissionApp } from '../api/deviceAppPermissions';
import { managedAppPermissionLabel } from '../data/managedAppPermissions';
import { background, coarse, fine, isLocation, locationSummary } from './LocationAccess';

export const appOps = ['allowed', 'foreground', 'ignored', 'errored', 'default'] as const;
export type Permission = {
  name: string;
  granted?: boolean;
  policy: string;
  configured?: boolean;
  appOp?: typeof appOps[number];
  implicit?: boolean;
};

const labels = defineMessages({
  allowed: { id: 'device.permissions.allowed', defaultMessage: 'Allowed' },
  denied: { id: 'device.permissions.denied', defaultMessage: 'Denied' },
  unknown: { id: 'device.permissions.unknown', defaultMessage: 'Unknown' },
  blocked: { id: 'device.permissions.blocked', defaultMessage: 'Blocked by Android' },
  foreground: { id: 'device.permissions.foreground', defaultMessage: 'Foreground only' },
  conflict: { id: 'device.permissions.disagreement', defaultMessage: 'Conflicting reports' },
});

// The runtime grant flag can stay set when Android restricts the associated operation.
// A reported admin denial alone does not tell us how Android enforces it on this device.
function access(p: Permission) {
  if (p.appOp === 'ignored' || p.appOp === 'errored') return 'blocked';
  if (p.granted === undefined) return 'unknown';
  if (!p.granted) return 'denied';
  if (p.appOp === 'foreground') return 'foreground';
  return p.policy === 'deny' ? 'conflict' : 'allowed';
}

function locationAccess(intl: IntlShape, permissions: Permission[]) {
  const states = permissions.map(access);
  const allowed = (name: string) => permissions.some((p, i) => p.name === name && states[i] === 'allowed');
  // Mixed foreground/background precision and conflicting scans need a breakdown by level.
  if (states.includes('conflict') || states.includes('unknown') ||
      (allowed(background) && states.includes('foreground') && (allowed(fine) || allowed(coarse)))) return null;
  const granted = (name: string) => permissions.some((p, i) => p.name === name &&
    (states[i] === 'allowed' || states[i] === 'foreground'));
  const precise = granted(fine);
  const always = allowed(background) && !states.includes('foreground');
  const mode = precise || granted(coarse) ? (always ? 'always' : 'foreground') : 'deny';
  return locationSummary(intl, { mode, precise }, true);
}

export function permissionAccess(intl: IntlShape, permission?: Permission, location?: Permission[]) {
  if (!permission && !location) return '—';
  const permissions = location ?? [permission!];
  const summary = location ? locationAccess(intl, location) : intl.formatMessage(labels[access(permissions[0])]);
  return <>
    {summary}
    {permissions.map(p => {
      const state = access(p);
      const notes = [];
      if (!summary || (location && (state === 'blocked' || state === 'foreground'))) notes.push(intl.formatMessage(labels[state]));
      if (p.granted && p.policy === 'deny') {
        notes.push(intl.formatMessage({ id: 'device.permissions.grantConflict', defaultMessage: 'Android reports a grant despite the admin denial.' }));
      } else if (p.granted && state === 'blocked') {
        notes.push(intl.formatMessage({ id: 'device.permissions.grantFlag', defaultMessage: 'The permission flag is still granted.' }));
      }
      return notes.length ? <div key={p.name} className="v2-device-meta">
        {location && managedAppPermissionLabel(p.name) + ' · '}{notes.join(' · ')}
      </div> : null;
    })}
  </>;
}

export function locationNotice(intl: IntlShape, assignment: DevicePermissionApp, seen: Permission[], versionCode?: number) {
  if (assignment.inactive) return null;
  const assigned = new Set(assignment.requestedPermissions.filter(isLocation));
  const observed = new Set(seen.map(p => p.name));
  const differentVersion = assignment.assignedVersionCode && versionCode && assignment.assignedVersionCode !== versionCode;
  const missing = [...assigned].filter(name => !observed.has(name));
  const extra = [...observed].filter(name => !assigned.has(name));
  const implicit = seen.some(p => p.name === coarse && p.implicit);
  const precision = intl.formatMessage({ id: 'device.permissions.precision', defaultMessage: 'Denying precise location alone does not block approximate access.' });
  if (!differentVersion && assigned.has(fine) && !missing.length &&
      ((extra.length === 1 && extra[0] === coarse) || (!extra.length && implicit))) {
    return <div className="v2-device-meta">
      {implicit
        ? intl.formatMessage({ id: 'device.permissions.implicit', defaultMessage: 'Android added approximate location.' })
        : intl.formatMessage({ id: 'device.permissions.extra', defaultMessage: 'Android may add approximate location.' })}
      {' '}{precision}
    </div>;
  }
  return <>
    {observed.has(coarse) && assignment.effective[fine] === 'deny' && assignment.effective[coarse] !== 'deny' &&
      <div className="v2-device-meta">{precision}</div>}
    {differentVersion && <div>{intl.formatMessage({ id: 'device.permissions.version', defaultMessage: 'Assigned version code {assigned} · Scanned version code {scanned}' },
      { assigned: String(assignment.assignedVersionCode), scanned: String(versionCode) })}</div>}
    {assignment.requestedPermissions.length > 0 && (missing.length > 0 || extra.length > 0) && <div>
      {intl.formatMessage({ id: 'device.permissions.drift', defaultMessage: 'Location requests differ. Assigned APK · {assigned}. On device · {scanned}.' },
        { assigned: [...assigned].map(managedAppPermissionLabel).join(', ') || '—', scanned: [...observed].map(managedAppPermissionLabel).join(', ') })}
    </div>}
  </>;
}
