import { useIntl } from 'react-intl';
import { useId, useMemo, useState } from 'react';
import type { CommandHistoryItem, QueueCommandRequest } from '../api/commands';
import { appInstallPause, appInstallWait, configResult, waitsForApp, type ConfigStatus } from '../api/configSync';
import type { DevicePermissionApp } from '../api/deviceAppPermissions';
import { classifyOutcome } from '../data/configOutcomes';
import { isAgentPackage } from '../data/deviceApps';
import { useNow } from '../data/useNow';
import { commandStatus } from './deviceDetailFormat';
import { useDeviceAppPermissions } from './useDeviceAppPermissions';
import { PermissionOverride, policyLabel, ruleLabel } from './PermissionOverride';
import {
  ambiguousPolicy, locationNotice, permissionAccess, permissionEvidence, permissionOrigin, permissionOriginLabel, reportedPolicy,
} from './PermissionAccess';
import {
  isLocation, LocationAccess, locationMessages, locationPolicy, locationSummary, type Choice,
} from './LocationAccess';
import { managedAppPermissionLabel, permissionOrigins, validPermission, type Permission, type PermissionOrigin } from '../data/managedAppPermissions';
import {
  Button, Callout, Card, CardHeader, Checkbox, IconSync, Modal, RelativeTime, SearchInput, Select,
  StickySaveBar, Table, useLeaveGuard, type Column,
} from '../ui';

type App = { pkg: string; label: string; system: boolean; versionCode?: number; firstInstallTime?: number;
  releaseProtected?: boolean; permissions: Permission[] };
type Row = { app: App; permission?: Permission; location?: Permission[]; assignment?: DevicePermissionApp };
type ManagedRow = Row & { assignment: DevicePermissionApp };
type Snapshot = { agent: string; locationModes?: boolean; releaseVersion?: number; apps: App[] };
type ReleaseEntry = { pkg: string; firstInstallTime: number; permission: string; origin: 'legacy' | 'unknown' };
type Source = PermissionOrigin | 'device';
const type = 'apps.permissions';
const pageSize = 30;
const releaseLimit = 100;
const releaseAge = 15 * 60_000;
const rowKey = (r: Row) => [r.assignment?.applicationId, r.app.pkg, r.location ? 'location' : r.permission?.name].join('/');
const members = (r: Row) => r.location ?? (r.permission ? [r.permission] : []);
const releaseKey = (pkg: string, permission: string) => pkg + '/' + permission;
const fresh = (scan?: CommandHistoryItem, now = Date.now()) => !!scan?.completedAt && now - scan.completedAt < releaseAge;

// A location override can include protective denials for levels the APK doesn't request.
// Only the assigned APK's levels belong in the picker.
function namesOf({ assignment, location, permission }: ManagedRow) {
  if (!location) return permission ? [permission.name] : [];
  const requested = assignment.requestedPermissions.filter(isLocation);
  return requested.length ? requested : location.map(p => p.name);
}

export function decodePermissions(detail?: string | null): Snapshot | null {
  try {
    const data = JSON.parse(detail || '') as Snapshot;
    if (typeof data.agent !== 'string' || !Array.isArray(data.apps)) return null;
    for (const app of data.apps) {
      if (!app.pkg || typeof app.pkg !== 'string' || typeof app.label !== 'string' ||
          (app.versionCode !== undefined && (!Number.isSafeInteger(app.versionCode) || app.versionCode <= 0)) ||
          typeof app.system !== 'boolean' || !Array.isArray(app.permissions)) return null;
      if (!app.permissions.every(validPermission)) return null;
    }
    return data;
  } catch { return null; }
}

export function permissionRows(data: Snapshot | null, search: string, system: boolean, title = '', assignments: DevicePermissionApp[] = []): Row[] {
  const q = search.trim().toLowerCase();
  const rows: Row[] = [];
  const scanned = new Map(data?.apps.map(app => [app.pkg, app]));
  const installed = new Set<string>();
  function add(app: App, permissions: Permission[], assignment?: DevicePermissionApp) {
    if (!system && app.system) return;
    const match = [app.label, app.pkg, assignment?.name].join(' ').toLowerCase().includes(q);
    if (match && !permissions.length) rows.push({ app, assignment });
    const location = permissions.filter(p => isLocation(p.name));
    if (location.length && (match || title.toLowerCase().includes(q) ||
        location.some(p => (p.name + ' ' + managedAppPermissionLabel(p.name)).toLowerCase().includes(q)))) {
      rows.push({ app, location, assignment });
    }
    for (const permission of permissions) {
      if (isLocation(permission.name)) continue;
      if (match || (permission.name + ' ' + managedAppPermissionLabel(permission.name)).toLowerCase().includes(q)) {
        rows.push({ app, permission, assignment });
      }
    }
  }
  for (const assignment of assignments) {
    const pkg = assignment.packageName;
    const app = scanned.get(pkg) ?? { pkg, label: assignment.name || pkg, system: false, permissions: [] };
    const names = new Set<string>();
    if (!assignment.inactive) {
      installed.add(pkg);
      for (const name of [...assignment.requestedPermissions, ...Object.keys(assignment.configuration),
        ...Object.keys(assignment.effective), ...app.permissions.map(p => p.name)]) names.add(name);
    }
    for (const name of Object.keys(assignment.overrides)) names.add(name);
    add(app, [...names].map(name => app.permissions.find(p => p.name === name) ?? { name, policy: 'unknown' }), assignment);
  }
  for (const app of [...scanned.values()].sort((a, b) => a.label.localeCompare(b.label))) {
    if (!installed.has(app.pkg)) add(app, app.permissions);
  }
  return rows;
}

type Props = {
  number: string;
  history: readonly CommandHistoryItem[];
  canEdit: boolean;
  status: ConfigStatus | null;
  refresh: () => void;
  retry?: () => void;
  queue: (label: string, request: () => QueueCommandRequest) => Promise<boolean>;
};

export function DevicePermissions({ number, history, canEdit, queue, status, refresh, retry }: Props) {
  const intl = useIntl();
  const now = useNow();
  const groupId = useId();
  const [disclosures, setDisclosures] = useState<Record<string, boolean>>({});
  const { policy, denied, unavailable, saving, save, count, changes, select, discard, stale, atLimit } =
    useDeviceAppPermissions(number, history, refresh);
  const guard = useLeaveGuard(count > 0, count);
  const statusCurrent = policy && policy.configurationId === status?.configurationId ? status : null;
  const result = configResult(statusCurrent);
  const currentResult = result?.revision && result.revision === statusCurrent?.currentRevision ? result : null;
  const outcomes = currentResult?.outcomes ?? {};
  const failedApply = statusCurrent?.lastCommand?.status === 'failed' && Object.keys(outcomes).some(k => k.startsWith('appPermissions.'));
  const missingApp = statusCurrent?.lastCommand?.status === 'done' && statusCurrent.inSync &&
    Object.entries(outcomes).some(([key, value]) => waitsForApp(key, value));
  const [query, setQuery] = useState('');
  const [origin, setOrigin] = useState<Source | ''>('');
  const [releaseApp, setReleaseApp] = useState('');
  const [preview, setPreview] = useState<{ scan: CommandHistoryItem['id']; entries: ReleaseEntry[]; excluded: Set<string> }>();
  const [queuedRelease, setQueuedRelease] = useState<CommandHistoryItem['id']>();
  const [system, setSystem] = useState(true);
  const [page, setPage] = useState(0);
  const [sending, setSending] = useState(false);
  const [draft, setDraft] = useState<{ pkg: string; id: string | number } &
    ({ location: Choice } | { permission: string; state: string })>();
  const latest = history.find(c => c.type === type);
  const scan = history.find(c => c.type === type && c.status === 'done');
  const data = useMemo(() => decodePermissions(scan?.detail), [scan?.detail]);
  const title = intl.formatMessage(locationMessages.title);
  function source(r: Row, p: Permission): Source {
    const active = policy?.apps.filter(a => a.packageName === r.app.pkg && !a.inactive);
    if (active?.some(a => a.overrides[p.name])) return 'device';
    if (active?.some(a => a.configuration[p.name])) return 'configuration';
    return permissionOrigin(p);
  }
  const configuration = intl.formatMessage({ id: 'device.permissions.configuration', defaultMessage: 'Configuration' });
  const device = intl.formatMessage({ id: 'device.permissions.device', defaultMessage: 'This device' });
  const sourceLabel = (value: Source) => value === 'device' ? device : permissionOriginLabel(intl, value);
  const allRows = useMemo(() => permissionRows(data, query, system, title, policy?.apps), [data, query, system, title, policy]);
  const rows = origin ? allRows.filter(r => members(r).some(p => source(r, p) === origin)) : allRows;
  const groups = new Map<string, Row[]>();
  for (const row of rows) {
    const group = groups.get(row.app.pkg);
    if (group) group.push(row);
    else groups.set(row.app.pkg, [row]);
  }
  const last = Math.max(0, Math.ceil(groups.size / pageSize) - 1);
  const current = Math.min(page, last);
  const visible = [...groups.values()].slice(current * pageSize, (current + 1) * pageSize);
  const firstWithPermissions = Math.max(0, visible.findIndex(group => group.some(row => members(row).length > 0)));
  function evidenceCounts(rows: Row[]) {
    const permissions = new Map<string, Permission>();
    for (const row of rows) {
      for (const p of members(row)) {
        if (origin && source(row, p) !== origin) continue;
        permissions.set(releaseKey(row.app.pkg, p.name), row.app.permissions.find(seen => seen.name === p.name) ?? p);
      }
    }
    const values = [...permissions.values()];
    return intl.formatMessage({ id: 'device.permissions.evidenceCounts',
      defaultMessage: '{permissions, plural, one {# permission} other {# permissions}} · {fixed} fixed · {conflicts, plural, one {# conflict} other {# conflicts}} · {unknown} unknown' }, {
      permissions: values.length,
      fixed: values.filter(p => p.fixed === true).length,
      conflicts: values.filter(ambiguousPolicy).length,
      unknown: values.filter(p => !ambiguousPolicy(p) && (p.policy === 'unknown' || p.granted === undefined)).length,
    });
  }
  const failed = latest && ['failed', 'unsupported', 'expired'].includes(latest.status);
  const pending = sending || (queuedRelease !== undefined && latest?.id === queuedRelease) ||
    (!!latest && !failed && latest.status !== 'done');
  const pendingLabel = pending && !sending
    ? commandStatus(latest?.status === 'done' ? 'pending' : latest?.status ?? 'pending', intl).label
    : undefined;
  // Reapplying the same revision leaves appliedAt unchanged.
  const completedApply = currentResult && statusCurrent?.lastCommand?.status === 'done'
    ? statusCurrent.lastCommand.completedAt : undefined;
  const needsRescan = canEdit && !pending && !failed && data && scan?.completedAt != null &&
    scan.completedAt < Math.max(statusCurrent?.appliedAt ?? 0, completedApply ?? 0);
  const change = draft && draft.id === scan?.id ? draft : undefined;
  const editable = canEdit && (!!policy || denied);
  const protectedApp = (pkg: string) => isAgentPackage(pkg, data?.agent);
  const releaseEnabled = canEdit && !!policy && data?.releaseVersion === 1 && scan?.id === latest?.id && fresh(scan, now) && !needsRescan;
  const releaseEntries = new Map<string, ReleaseEntry>();
  if (releaseEnabled) {
    for (const app of data.apps) {
      if (protectedApp(app.pkg) || app.releaseProtected || !app.firstInstallTime ||
          !Number.isSafeInteger(app.firstInstallTime) || app.firstInstallTime < 0) continue;
      const active = policy.apps.filter(a => a.packageName === app.pkg && !a.inactive);
      const locationManaged = app.permissions.some(p => isLocation(p.name) && (p.configured || p.origin === 'configuration' || p.origin === 'user')) ||
        active.some(a => [a.effective, a.configuration, a.overrides].some(rules => Object.keys(rules).some(isLocation)));
      for (const p of app.permissions) {
        if (p.fixed !== true || p.configured || (p.origin !== 'legacy' && p.origin !== 'unknown') ||
            (isLocation(p.name) && locationManaged) ||
            active.some(a => a.conflict || a.effective[p.name] || a.configuration[p.name] || a.overrides[p.name])) continue;
        releaseEntries.set(releaseKey(app.pkg, p.name), {
          pkg: app.pkg, firstInstallTime: app.firstInstallTime, permission: p.name, origin: p.origin,
        });
      }
    }
  }
  const filteredEntries = [...new Set(rows.flatMap(r => members(r).flatMap(p => {
    const entry = releaseEntries.get(releaseKey(r.app.pkg, p.name));
    return entry && (!origin || source(r, p) === origin) ? [entry] : [];
  })))];
  const appEntries = [...releaseEntries.values()].filter(e => e.pkg === releaseApp);
  const selectedEntries = preview?.entries.filter(e => !preview.excluded.has(releaseKey(e.pkg, e.permission))) ?? [];
  const validPreview = !!preview && preview.scan === scan?.id && releaseEnabled && selectedEntries.every(e => {
    const current = releaseEntries.get(releaseKey(e.pkg, e.permission));
    return current?.firstInstallTime === e.firstInstallTime && current.origin === e.origin;
  });
  const canRelease = !pending && !saving && !count;
  function prepareRelease(entries: ReleaseEntry[]) {
    if (scan && fresh(scan) && entries.length > 0) setPreview({ scan: scan.id, entries, excluded: new Set() });
  }

  async function send(payload?: string, releaseScan?: CommandHistoryItem['id']) {
    setSending(true);
    try {
      const queued = await queue(intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' }), () => ({ type, payload }));
      if (queued) {
        if (releaseScan !== undefined) setQueuedRelease(releaseScan);
        setDraft(undefined);
        setPreview(undefined);
      }
    } finally { setSending(false); }
  }

  function evidence(r: Row, permissions = members(r)) {
    return permissions.map(p => {
      const entry = releaseEntries.get(releaseKey(r.app.pkg, p.name));
      return <div key={p.name}>
        {permissionEvidence(intl, p, r.location ? managedAppPermissionLabel(p.name) : undefined, sourceLabel(source(r, p)))}
        {entry && <Button size="sm" disabled={!canRelease} onClick={() => prepareRelease([entry])}>
          {intl.formatMessage({ id: 'device.permissions.releaseOne', defaultMessage: 'Release lock for {permission}' },
            { permission: managedAppPermissionLabel(p.name) })}
        </Button>}
      </div>;
    });
  }

  const permissionColumn: Column<Row> = { key: 'permission', header: intl.formatMessage({ id: 'device.permissions.permission', defaultMessage: 'Runtime permission' }), className: 'v2-device-apps__name',
      cell: ({ permission: p, location, assignment }) => location ? title : p ? managedAppPermissionLabel(p.name) :
        assignment ? intl.formatMessage({ id: 'device.permissions.noMetadata', defaultMessage: 'No known permissions. Scan the device after installation.' })
          : intl.formatMessage({ id: 'device.permissions.none', defaultMessage: 'None requested' }) };
  const access: Column<Row> = { key: 'access', header: intl.formatMessage({ id: 'device.permissions.access', defaultMessage: 'Current access' }),
    cell: r => permissionAccess(intl, r.permission, r.location) };
  const adminHeader = intl.formatMessage({ id: 'device.permissions.admin', defaultMessage: 'Reported admin policy' });
  function adminEvidence(row: Row, seen = members(row)) {
    if (!seen.length) return '—';
    const reported = row.location
      ? locationSummary(intl, locationPolicy(seen.map(p => p.name), name => reportedPolicy(seen.find(p => p.name === name)!)))
      : ruleLabel(intl, reportedPolicy(seen[0]));
    return <>{reported}{evidence(row, seen)}</>;
  }
  const columns: Column<Row>[] = [
    permissionColumn, access,
    { key: 'reported', header: adminHeader, cell: row => adminEvidence(row) },
    { key: 'policy', header: intl.formatMessage({ id: 'device.permissions.once', defaultMessage: 'One-time change' }), cell: ({ app, permission: p, location }) => {
      if (!scan) return '—';
      if (location) {
        const names = location.map(x => x.name);
        const policy = locationPolicy(names, name => location.find(x => x.name === name)!.policy);
        const ambiguous = location.some(ambiguousPolicy);
        const summary = locationSummary(intl, locationPolicy(names, name => reportedPolicy(location.find(x => x.name === name)!)));
        if (location.some(p => p.configured || p.origin === 'configuration' || p.origin === 'user')) {
          return summary + intl.formatMessage({ id: 'device.permissions.managed', defaultMessage: ' · Managed' });
        }
        if (protectedApp(app.pkg) || app.releaseProtected) {
          return summary + intl.formatMessage({ id: 'device.permissions.protected', defaultMessage: ' · Protected' });
        }
        if (!editable || policy.mode === 'unknown') return '—';
        if (data?.locationModes !== true) return <>{summary}<div className="v2-device-meta">{intl.formatMessage(locationMessages.update)}</div></>;
        const selected = change?.pkg === app.pkg && 'location' in change ? change.location : undefined;
        return <>
          {ambiguous && <div className="v2-device-meta">{summary}</div>}
          <LocationAccess names={names} label={app.pkg} value={selected ?? policy} disabled={pending} unchanged={ambiguous && !selected}
            canGrant={name => location.find(p => p.name === name)?.canGrant !== false}
            onChange={next => setDraft(!ambiguous && next.mode === policy.mode && next.precise === policy.precise
              ? undefined : { id: scan.id, pkg: app.pkg, location: next })} />
          {selected && <Button size="sm" disabled={pending} onClick={() => void send(JSON.stringify({
            pkg: app.pkg, locationMode: selected.mode, precise: selected.precise, permissions: names,
          }))}>{intl.formatMessage({ id: 'device.permissions.apply', defaultMessage: 'Apply' })}</Button>}
        </>;
      }
      if (!p) return '—';
      const ambiguous = ambiguousPolicy(p);
      const summary = ambiguous ? intl.formatMessage(locationMessages.unknown) : p.policy;
      if (p.configured || p.origin === 'configuration' || p.origin === 'user') {
        return summary + intl.formatMessage({ id: 'device.permissions.managed', defaultMessage: ' · Managed' });
      }
      if (protectedApp(app.pkg) || app.releaseProtected) {
        return summary + intl.formatMessage({ id: 'device.permissions.protected', defaultMessage: ' · Protected' });
      }
      if (!editable || p.policy === 'unknown') return '—';
      const selected = change?.pkg === app.pkg && 'permission' in change && change.permission === p.name;
      return <>
        {ambiguous && <div className="v2-device-meta">{summary}</div>}
        <Select size="sm" aria-label={app.pkg + ' ' + p.name} disabled={pending}
          value={selected ? change.state : ambiguous ? 'unchanged' : p.policy}
          onChange={e => setDraft(!ambiguous && e.target.value === p.policy ? undefined :
            { pkg: app.pkg, permission: p.name, state: e.target.value, id: scan.id })}>
          {ambiguous && !selected && <option value="unchanged" disabled>{intl.formatMessage(locationMessages.unchanged)}</option>}
          <option value="default">{intl.formatMessage({ id: 'device.permissions.standard', defaultMessage: 'Default' })}</option>
          <option value="grant" disabled={p.canGrant === false}>{intl.formatMessage({ id: 'device.permissions.grant', defaultMessage: 'Grant' })}</option>
          <option value="deny">{intl.formatMessage({ id: 'device.permissions.deny', defaultMessage: 'Deny' })}</option>
        </Select>
        {selected && <Button size="sm" disabled={pending} onClick={() => void send(JSON.stringify({
          pkg: app.pkg, permission: p.name, state: change.state,
        }))}>{intl.formatMessage({ id: 'device.permissions.apply', defaultMessage: 'Apply' })}</Button>}
      </>;
    } },
  ];

  const rules: Column<ManagedRow>[] = [
    { ...permissionColumn, className: 'v2-device-permission-name', cell: row => <>
      <div>{permissionColumn.cell(row)}</div>
      {row.assignment.inactive && <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.inactive', defaultMessage: 'Inactive · no matching Install assignment' })}</div>}
      {row.assignment.conflict && <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.conflict', defaultMessage: 'Resolve the conflicting app assignments first.' })}</div>}
    </> },
    { key: 'configuration', header: configuration, cell: r => r.assignment.inactive ? '—' :
      policyLabel(intl, namesOf(r), r.assignment.configuration) },
    { key: 'override', header: device, cell: r => {
      if (!policy || !namesOf(r).length) return '—';
      if (protectedApp(r.app.pkg)) return intl.formatMessage({ id: 'device.permissions.agent', defaultMessage: 'Protected' });
      const key = rowKey(r);
      const draft = changes?.get(key);
      return <PermissionOverride app={r.assignment} names={namesOf(r)} policy={policy} canEdit={canEdit}
        disabled={saving || stale || (atLimit && !draft)} draft={draft} select={edit => select(key, edit)} />;
    } },
    { key: 'effective', header: intl.formatMessage({ id: 'device.permissions.effective', defaultMessage: 'Effective policy' }),
      className: 'v2-device-apps__name', cell: r => {
        const { assignment, location, app } = r;
        if (assignment.inactive) return '—';
        const names = namesOf(r);
        const keys = location ? location.map(p => p.name) : names;
        const pinned = keys.some(k => assignment.overrides[k]) || (assignment.conflict && policy?.apps.some(other =>
          !other.inactive && other.packageName === app.pkg && keys.some(k => other.overrides[k])));
        const source = pinned ? device : keys.some(k => assignment.configuration[k]) ? configuration : null;
        return <>
          {policyLabel(intl, names, assignment.effective)}
          {source && <div className="v2-device-meta">{source}</div>}
          {keys.map(name => {
            const key = 'appPermissions.' + app.pkg + '.' + name;
            const raw = outcomes[key];
            if (!policy?.supported || typeof raw !== 'string' || raw === 'applied') return null;
            const outcome = classifyOutcome(key, raw);
            return <div key={key}>{location && managedAppPermissionLabel(name) + ' · '}{outcome.text}{outcome.reason && ' · ' + outcome.reason}</div>;
          })}
        </>;
      } },
    { ...access, cell: ({ app, location, permission }) => {
      const seen = app.permissions.filter(p => location ? isLocation(p.name) : p.name === permission?.name);
      return seen.length ? permissionAccess(intl, seen[0], location ? seen : undefined) : '—';
    } },
    { key: 'reported', header: adminHeader, cell: r => {
      const { assignment, app, location, permission } = r;
      const seen = app.permissions.filter(p => location ? isLocation(p.name) : p.name === permission?.name);
      if (!seen.length) return '—';
      const names = seen.map(p => p.name);
      const release = data?.releaseVersion !== 1 && canEdit && !protectedApp(app.pkg) && !app.releaseProtected && !assignment.inactive && !assignment.conflict &&
        (!location || data?.locationModes === true) && seen.some(p => p.policy === 'grant' || p.policy === 'deny') &&
        !seen.some(p => p.configured || p.policy === 'unknown') &&
        !(location ? Object.keys(assignment.effective).some(isLocation) : assignment.effective[names[0]]);
      return <>
        {adminEvidence(r, seen)}
        {location && locationNotice(intl, assignment, seen, app.versionCode)}
        {release && <Button size="sm" disabled={pending || saving || changes?.has(rowKey(r))} onClick={() => void send(JSON.stringify(location ?
          { pkg: app.pkg, locationMode: 'default', precise: false, permissions: names } :
          { pkg: app.pkg, permission: names[0], state: 'default' }))}>
          {intl.formatMessage({ id: 'device.permissions.release', defaultMessage: 'Use Default once' })}
        </Button>}
      </>;
    } },
  ];
  const hasPolicy = !!policy?.apps.length;
  const empty = intl.formatMessage({ id: 'device.permissions.noMatch', defaultMessage: 'No matching apps or permissions' });
  const saveBlocked = stale ? intl.formatMessage({ id: 'device.permissions.expired', defaultMessage: 'The rules changed. Discard your unsaved changes and edit the latest rules.' }) :
    count && (!policy?.canEdit || !canEdit) ? intl.formatMessage({ id: 'device.permissions.paused', defaultMessage: 'Saving is paused until the current rules are available for editing.' }) : undefined;
  return <><Card padding="list" clip className="v2-device-apps">
    <CardHeader inset spacing={8} title={intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' })}
      subtitle={intl.formatMessage({ id: 'device.permissions.subtitle', defaultMessage: 'Inherit follows the shared configuration. Default releases the policy and may leave access unchanged. Choose Deny to block access.' })}
      actions={canEdit && <Button size="sm" icon={<IconSync />} disabled={pending}
        onClick={() => void send()}>{intl.formatMessage({ id: 'device.permissions.scan', defaultMessage: 'Scan now' })}</Button>} />
    <div className="v2-device-apps__body">
      <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.ownerScope',
        defaultMessage: 'Applies to the Android Owner. Open Users to inspect other users and profiles.' })}</div>
      {saveBlocked && <Callout tone="warn" role="alert">{saveBlocked}</Callout>}
      {atLimit && <Callout tone="warn">{intl.formatMessage({ id: 'device.permissions.limit', defaultMessage: 'Save or discard these 256 changes before editing more permissions.' })}</Callout>}
      {unavailable && <Callout tone="warn" role="alert">{intl.formatMessage({ id: 'device.permissions.unavailable', defaultMessage: 'Could not load permission rules. Changes are paused until the next successful refresh.' })}</Callout>}
      {denied && <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.restricted', defaultMessage: 'The shared configuration is restricted. Only scan results are shown.' })}</div>}
      {hasPolicy && policy && <>
        {!policy.supported ? <Callout tone="warn">{intl.formatMessage({ id: 'device.permissions.unsupported', defaultMessage: 'This agent has not reported support for app permission rules.' })}</Callout> :
          failedApply ? <Callout tone={statusCurrent?.awaitingAppInstall ? 'warn' : 'alert'} role="alert">
            {statusCurrent?.awaitingAppInstall ? intl.formatMessage(appInstallPause) :
              intl.formatMessage({ id: 'device.permissions.failed', defaultMessage: 'The configuration did not fully apply. Check the permission results below.' })}
            {retry && <Button size="sm" onClick={retry}>{intl.formatMessage({ id: 'device.permissions.retry', defaultMessage: 'Retry apply' })}</Button>}
          </Callout> :
          <div className="v2-device-meta" role="status">{missingApp ? intl.formatMessage(appInstallWait) : statusCurrent?.inSync ?
            needsRescan
              ? intl.formatMessage({ id: 'device.permissions.inSync', defaultMessage: 'Configuration in sync. Scan again to check actual access.' })
              : intl.formatMessage({ id: 'device.permissions.synced', defaultMessage: 'Configuration in sync.' }) :
            statusCurrent?.lastCommand?.status === 'delivered' ?
              intl.formatMessage({ id: 'device.permissions.applying', defaultMessage: 'Applying configuration…' }) :
              intl.formatMessage({ id: 'device.permissions.waiting', defaultMessage: 'Waiting for configuration sync.' })}</div>}
        {canEdit && policy.canEdit && (policy.kiosk || policy.wifiRadioOff) && <Callout tone="warn">
          {intl.formatMessage({ id: 'device.permissions.reapply', defaultMessage: 'Changing the effective policy reapplies the entire configuration.' })}
          {policy.kiosk && ' ' + intl.formatMessage({ id: 'device.permissions.kiosk', defaultMessage: 'Kiosk mode may restart.' })}
          {policy.wifiRadioOff && ' ' + intl.formatMessage({ id: 'device.permissions.wifi', defaultMessage: 'Wi-Fi may turn off.' })}
        </Callout>}
      </>}
      {pending && <p role="status">{pendingLabel ?? intl.formatMessage({ id: 'device.permissions.wait', defaultMessage: 'Waiting for the device…' })}</p>}
      {failed && <p role="alert">{latest.status === 'unsupported' ? intl.formatMessage({ id: 'device.permissions.update', defaultMessage: 'Update the Android agent to scan permissions.' }) :
        latest.detail || latest.status}</p>}
      {!data && !pending && <p>{scan ? intl.formatMessage({ id: 'device.permissions.invalid', defaultMessage: 'Invalid permission report. Scan again.' }) : intl.formatMessage({ id: 'device.permissions.empty', defaultMessage: 'No permission scan yet.' })}</p>}
      {(data || hasPolicy) && <>
        <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.filteredSummary',
          defaultMessage: '{apps, plural, one {# app} other {# apps}} · {counts}' }, { apps: groups.size, counts: evidenceCounts(rows) })}
          {data && ' · ' + intl.formatMessage({ id: 'device.permissions.lastScan', defaultMessage: 'Last scan' })}
          {scan?.completedAt && <> · <RelativeTime value={scan.completedAt} /></>}
        </div>
        <div className="v2-device-apps__tools">
          <SearchInput className="v2-device-apps__search" aria-label={intl.formatMessage({ id: 'device.permissions.search', defaultMessage: 'Search permissions' })}
            placeholder={intl.formatMessage({ id: 'device.permissions.hint', defaultMessage: 'App, package or permission' })} value={query} onChange={q => { setQuery(q); setPage(0); }} />
          <Checkbox label={intl.formatMessage({ id: 'device.permissions.show', defaultMessage: 'Show system apps' })} checked={system} onChange={e => { setSystem(e.target.checked); setPage(0); }} />
          {data?.releaseVersion === 1 && <Select size="sm" aria-label={intl.formatMessage({ id: 'device.permissions.origin', defaultMessage: 'Rule source' })}
            value={origin} onChange={e => { setOrigin(e.target.value as Source | ''); setPage(0); }}>
            <option value="">{intl.formatMessage({ id: 'device.permissions.allOrigins', defaultMessage: 'All rule sources' })}</option>
            {(['device', ...permissionOrigins] as const).map(value => <option key={value} value={value}>{sourceLabel(value)}</option>)}
          </Select>}
          {last > 0 && <>
            <Button size="sm" disabled={!current} onClick={() => setPage(current - 1)}>{intl.formatMessage({ id: 'device.permissions.previous', defaultMessage: 'Previous' })}</Button>
            {current + 1} / {last + 1}
            <Button size="sm" disabled={current === last} onClick={() => setPage(current + 1)}>{intl.formatMessage({ id: 'device.permissions.next', defaultMessage: 'Next' })}</Button>
          </>}
        </div>
        {releaseEntries.size > 0 && <div className="v2-device-apps__tools">
          <Select size="sm" value={releaseApp} onChange={e => setReleaseApp(e.target.value)}
            aria-label={intl.formatMessage({ id: 'device.permissions.releaseApp', defaultMessage: 'App to release' })}>
            <option value="">{intl.formatMessage({ id: 'device.permissions.chooseApp', defaultMessage: 'Choose app' })}</option>
            {[...new Set([...releaseEntries.values()].map(e => e.pkg))].map(pkg => <option key={pkg} value={pkg}>{pkg}</option>)}
          </Select>
          <Button size="sm" disabled={!canRelease || !appEntries.length}
            onClick={() => prepareRelease(appEntries)}>
            {intl.formatMessage({ id: 'device.permissions.releaseAppPreview', defaultMessage: 'Release app locks' })}
          </Button>
          <Button size="sm" disabled={!canRelease || !filteredEntries.length}
            onClick={() => prepareRelease(filteredEntries)}>
            {intl.formatMessage({ id: 'device.permissions.releaseGroup', defaultMessage: 'Release matching locks' })}
          </Button>
        </div>}
        {canEdit && data?.releaseVersion === 1 && (failed || !fresh(scan, now)) && <Callout tone="warn">
          {intl.formatMessage({ id: 'device.permissions.releaseRescan', defaultMessage: 'Run a new scan before releasing locks. A previous release may have changed some permissions.' })}
        </Callout>}
      </>}
    </div>
    {visible.map((group, index) => {
      const { app } = group[0];
      const id = groupId + '-' + index;
      const expanded = disclosures[app.pkg] ?? (index === firstWithPermissions || !!query.trim() || !!origin);
      const managed = group.filter((r): r is ManagedRow => !!r.assignment);
      const oneTime = group.filter(r => !r.assignment);
      return <section key={app.pkg} aria-labelledby={id}>
        <details open={expanded} onToggle={event => {
          const open = event.currentTarget.open;
          if (open !== expanded) setDisclosures(previous => ({ ...previous, [app.pkg]: open }));
        }}>
          <summary className="v2-device-permission-group">
            <strong id={id}>{app.label}{app.system ? intl.formatMessage({ id: 'device.permissions.system', defaultMessage: ' · System' }) : ''}</strong>
            {app.pkg !== app.label && <span className="v2-device-meta">{app.pkg}</span>}
            <span className="v2-device-meta">{evidenceCounts(group)}</span>
          </summary>
          {expanded && managed.length > 0 && <Table aria-label={intl.formatMessage({ id: 'device.permissions.rules', defaultMessage: 'App permission rules' })}
            columns={rules} minWidth={704} rows={managed} rowKey={rowKey} />}
          {expanded && oneTime.length > 0 && <Table aria-label={intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' })}
            columns={columns} minWidth={620} rows={oneTime} rowKey={rowKey} />}
        </details>
      </section>;
    })}
    {(data || hasPolicy) && !rows.length && <div className="v2-device-apps__body">{empty}</div>}
  </Card>
    <Modal open={!!preview} onClose={() => { if (!sending) setPreview(undefined); }} role="alertdialog"
      title={intl.formatMessage({ id: 'device.permissions.releaseTitle', defaultMessage: 'Release permission locks' })}
      description={intl.formatMessage({ id: 'device.permissions.releaseDescription', defaultMessage: 'This sets the listed permissions to Default. Access may stay the same.' })}
      footer={<>
        <Button size="sm" disabled={sending} onClick={() => setPreview(undefined)}>{intl.formatMessage({ id: 'device.permissions.releaseCancel', defaultMessage: 'Cancel' })}</Button>
        <Button size="sm" variant="primary" pending={sending} disabled={!validPreview || !canRelease || !selectedEntries.length || selectedEntries.length > releaseLimit}
          onClick={() => {
          if (preview && validPreview && canRelease && fresh(scan)) void send(JSON.stringify({ release: selectedEntries }), preview.scan);
        }}>{intl.formatMessage({ id: 'device.permissions.releaseConfirm', defaultMessage: '{count, plural, one {Release lock} other {Release locks}}' }, { count: selectedEntries.length })}</Button>
      </>}>
      {!validPreview && <Callout tone="warn">
        {intl.formatMessage({ id: 'device.permissions.releaseChanged', defaultMessage: 'The scan or rule list changed. Close this preview and review the current report.' })}
      </Callout>}
      {selectedEntries.length > releaseLimit && <Callout tone="warn">
        {intl.formatMessage({ id: 'device.permissions.releaseLimit', defaultMessage: 'Select at most {count} locks.' }, { count: releaseLimit })}
      </Callout>}
      <ul>{preview?.entries.map(e => {
        const key = releaseKey(e.pkg, e.permission);
        const label = [e.pkg, managedAppPermissionLabel(e.permission), permissionOriginLabel(intl, e.origin)].join(' · ');
        return <li key={key}>{preview.entries.length === 1 ? label :
          <Checkbox label={label} checked={!preview.excluded.has(key)} disabled={sending} onChange={event => {
            const excluded = new Set(preview.excluded);
            if (event.target.checked) excluded.delete(key);
            else excluded.add(key);
            setPreview({ ...preview, excluded });
          }} />}
        </li>;
      })}</ul>
    </Modal>
    <StickySaveBar count={count} busy={saving} saveDisabled={!!saveBlocked} saveDisabledReason={saveBlocked}
      message={saveBlocked ?? intl.formatMessage({ id: 'device.permissions.batch', defaultMessage: 'Includes changes on other pages and in filtered apps.' })}
      saveLabel={intl.formatMessage({ id: 'device.permissions.save', defaultMessage: 'Save changes' })}
      onDiscard={discard} onSave={() => void save()} />
    {guard.dialog}
  </>;
}
