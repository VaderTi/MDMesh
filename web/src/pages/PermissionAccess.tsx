import { defineMessages, type IntlShape } from 'react-intl';
import type { DevicePermissionApp } from '../api/deviceAppPermissions';
import { managedAppPermissionLabel, type Permission, type PermissionOrigin } from '../data/managedAppPermissions';
import { background, coarse, fine, isLocation, locationSummary } from './LocationAccess';

const labels = defineMessages({
  allowed: { id: 'device.permissions.allowed', defaultMessage: 'Allowed' },
  denied: { id: 'device.permissions.denied', defaultMessage: 'Denied' },
  unknown: { id: 'device.permissions.unknown', defaultMessage: 'Unknown' },
  blocked: { id: 'device.permissions.blocked', defaultMessage: 'Blocked by Android' },
  operation: { id: 'device.permissions.operationBlocked', defaultMessage: 'Blocked by AppOps' },
  locationOff: { id: 'device.permissions.locationOff', defaultMessage: 'Device location is off' },
  foreground: { id: 'device.permissions.foreground', defaultMessage: 'Foreground only' },
  conflict: { id: 'device.permissions.disagreement', defaultMessage: 'Conflicting reports' },
});

export function ambiguousPolicy(p: Permission) {
  return p.ambiguous === true || (p.policy === 'deny' && p.granted === true);
}

export function reportedPolicy(p: Permission) {
  return ambiguousPolicy(p) ? 'unknown' : p.policy;
}

// The runtime grant flag can stay set when Android restricts the associated operation.
// A reported admin denial alone does not tell us how Android enforces it on this device.
function access(p: Permission) {
  if (p.restriction === 'location_off') return 'locationOff';
  if (p.appOp === 'ignored' || p.appOp === 'errored') return 'operation';
  if (p.restriction === 'android') return 'blocked';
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
  if (!precise && !granted(coarse) &&
      states.some(state => state === 'blocked' || state === 'operation' || state === 'locationOff')) return null;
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
      if (!summary || (location && (state === 'blocked' || state === 'operation' || state === 'locationOff' || state === 'foreground'))) {
        notes.push(intl.formatMessage(labels[state]));
      }
      if (p.granted && p.policy === 'deny' && state === 'conflict') {
        notes.push(intl.formatMessage({ id: 'device.permissions.grantConflict', defaultMessage: 'The grant flag is set while DPM reports Deny.' }));
      } else if (p.granted && (ambiguousPolicy(p) || state === 'blocked' || state === 'operation' || state === 'locationOff')) {
        notes.push(intl.formatMessage({ id: 'device.permissions.grantFlag', defaultMessage: 'The permission flag is still granted.' }));
      }
      return notes.length ? <div key={p.name} className="v2-device-meta">
        {location && managedAppPermissionLabel(p.name) + ' · '}{notes.join(' · ')}
      </div> : null;
    })}
  </>;
}

const sourceLabels = defineMessages({
  configuration: { id: 'device.permissions.configuration', defaultMessage: 'Configuration' },
  manual: { id: 'device.users.permissions.manual', defaultMessage: 'Manual' },
  user: { id: 'device.users.permissions.saved', defaultMessage: 'User rule' },
  legacy: { id: 'device.permissions.origin.legacy', defaultMessage: 'Legacy lock' },
  unknown: { id: 'device.permissions.origin.unknown', defaultMessage: 'Unknown source' },
  unmanaged: { id: 'device.permissions.origin.unmanaged', defaultMessage: 'Unmanaged' },
});

export function permissionOrigin(p: Permission & { rule?: string }): PermissionOrigin {
  return p.configured ? 'configuration' : p.rule ? 'user' : p.origin ?? 'unknown';
}

export function permissionOriginLabel(intl: IntlShape, origin: PermissionOrigin) {
  return intl.formatMessage(sourceLabels[origin]);
}

export function permissionEvidence(intl: IntlShape, p: Permission & { rule?: string }, name?: string, source?: string) {
  const fixed = p.fixed === true
    ? intl.formatMessage({ id: 'device.permissions.fixed', defaultMessage: 'Fixed' })
    : p.fixed === false
      ? intl.formatMessage({ id: 'device.permissions.notFixed', defaultMessage: 'Not fixed' })
      : intl.formatMessage({ id: 'device.permissions.unknownFixed', defaultMessage: 'Fixation unknown' });
  return <div key={p.name} className="v2-device-meta">
    {[name, source ?? permissionOriginLabel(intl, permissionOrigin(p)), fixed,
      ambiguousPolicy(p) && intl.formatMessage({ id: 'device.permissions.ambiguous', defaultMessage: 'Policy evidence is ambiguous' })]
      .filter(Boolean).join(' · ')}
  </div>;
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
