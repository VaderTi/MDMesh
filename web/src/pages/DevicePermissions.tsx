import { useIntl } from 'react-intl';
import { useMemo, useState } from 'react';
import type { CommandHistoryItem, QueueCommandRequest } from '../api/commands';
import {
  background, coarse, fine, isLocation, LocationAccess, locationMessages, locationPolicy, locationSummary, type Choice,
} from './LocationAccess';
import { managedAppPermissionLabel } from '../data/managedAppPermissions';
import { Button, Card, CardHeader, Checkbox, IconSync, RelativeTime, SearchInput, Select, Table, type Column } from '../ui';

type Permission = { name: string; granted?: boolean; policy: string; configured?: boolean };
type App = { pkg: string; label: string; system: boolean; permissions: Permission[] };
type Row = { app: App; permission?: Permission; location?: Permission[] };
type Snapshot = { agent: string; locationModes?: boolean; apps: App[] };
const type = 'apps.permissions';
const pageSize = 30;

export function decodePermissions(detail?: string | null): Snapshot | null {
  try {
    const data = JSON.parse(detail || '') as Snapshot;
    if (typeof data.agent !== 'string' || !Array.isArray(data.apps)) return null;
    for (const app of data.apps) {
      if (!app.pkg || typeof app.pkg !== 'string' || typeof app.label !== 'string' ||
          typeof app.system !== 'boolean' || !Array.isArray(app.permissions)) return null;
      for (const p of app.permissions) {
        if (typeof p.name !== 'string' || !['grant', 'deny', 'default', 'unknown'].includes(p.policy) ||
            (p.granted !== undefined && typeof p.granted !== 'boolean')) return null;
      }
    }
    return data;
  } catch { return null; }
}

export function permissionRows(data: Snapshot, search: string, system: boolean, title = ''): Row[] {
  const q = search.trim().toLowerCase();
  const rows: Row[] = [];
  for (const app of [...data.apps].sort((a, b) => a.label.localeCompare(b.label))) {
    if (!system && app.system) continue;
    const match = (app.label + ' ' + app.pkg).toLowerCase().includes(q);
    if (match && !app.permissions.length) rows.push({ app });
    const location = app.permissions.filter(p => isLocation(p.name));
    if (location.length && (match || title.toLowerCase().includes(q) ||
        location.some(p => (p.name + ' ' + managedAppPermissionLabel(p.name)).toLowerCase().includes(q)))) {
      rows.push({ app, location });
    }
    for (const permission of app.permissions) {
      if (isLocation(permission.name)) continue;
      if (match || (permission.name + ' ' + managedAppPermissionLabel(permission.name)).toLowerCase().includes(q)) {
        rows.push({ app, permission });
      }
    }
  }
  return rows;
}

type Props = {
  history: readonly CommandHistoryItem[];
  canEdit: boolean;
  queue: (label: string, request: () => QueueCommandRequest) => Promise<boolean>;
};

export function DevicePermissions({ history, canEdit, queue }: Props) {
  const intl = useIntl();
  const [query, setQuery] = useState('');
  const [system, setSystem] = useState(true);
  const [page, setPage] = useState(0);
  const [sending, setSending] = useState(false);
  const [draft, setDraft] = useState<{ pkg: string; id: string | number } &
    ({ location: Choice } | { permission: string; state: string })>();
  const latest = history.find(c => c.type === type);
  const scan = history.find(c => c.type === type && c.status === 'done');
  const data = useMemo(() => decodePermissions(scan?.detail), [scan?.detail]);
  const title = intl.formatMessage(locationMessages.title);
  const rows = useMemo(() => data ? permissionRows(data, query, system, title) : [], [data, query, system, title]);
  const last = Math.max(0, Math.ceil(rows.length / pageSize) - 1);
  const current = Math.min(page, last);
  const failed = latest && ['failed', 'unsupported', 'expired'].includes(latest.status);
  const pending = sending || (!!latest && !failed && latest.status !== 'done');
  const change = draft && draft.id === scan?.id ? draft : undefined;

  async function send(payload?: string) {
    setSending(true);
    try {
      if (await queue(intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' }), () => ({ type, payload }))) setDraft(undefined);
    } finally { setSending(false); }
  }

  const columns: Column<Row>[] = [
    { key: 'app', header: intl.formatMessage({ id: 'device.permissions.app', defaultMessage: 'App' }), className: 'v2-device-apps__name', cell: ({ app }) => <>
      {app.label}{app.system ? intl.formatMessage({ id: 'device.permissions.system', defaultMessage: ' · System' }) : ''}<div className="v2-device-meta">{app.pkg}</div>
    </> },
    { key: 'permission', header: intl.formatMessage({ id: 'device.permissions.permission', defaultMessage: 'Runtime permission' }), className: 'v2-device-apps__name',
      cell: ({ permission: p, location }) => location ? title : p ? managedAppPermissionLabel(p.name) : intl.formatMessage({ id: 'device.permissions.none', defaultMessage: 'None requested' }) },
    { key: 'access', header: intl.formatMessage({ id: 'device.permissions.access', defaultMessage: 'On device' }), cell: ({ permission: p, location }) => {
      if (location) {
        const granted = (name: string) => location.find(x => x.name === name)?.granted;
        if (location.some(x => x.granted === undefined)) return intl.formatMessage(locationMessages.unknown);
        const precise = !!granted(fine);
        const mode = precise || granted(coarse) ? (granted(background) ? 'always' : 'foreground') : 'deny';
        return locationSummary(intl, { mode, precise }, true);
      }
      return !p ? '—' : p.granted === undefined ? intl.formatMessage({ id: 'device.permissions.unknown', defaultMessage: 'Unknown' }) : p.granted ? intl.formatMessage({ id: 'device.permissions.allowed', defaultMessage: 'Allowed' }) : intl.formatMessage({ id: 'device.permissions.denied', defaultMessage: 'Denied' });
    } },
    { key: 'policy', header: intl.formatMessage({ id: 'device.permissions.policy', defaultMessage: 'Admin policy' }), cell: ({ app, permission: p, location }) => {
      if (!scan) return '—';
      if (location) {
        const names = location.map(x => x.name);
        const policy = locationPolicy(names, name => location.find(x => x.name === name)!.policy);
        const summary = locationSummary(intl, policy);
        if (location.some(x => x.configured)) return summary + intl.formatMessage({ id: 'device.permissions.config', defaultMessage: ' · Configuration' });
        if (app.pkg === data?.agent) return summary + intl.formatMessage({ id: 'device.permissions.protected', defaultMessage: ' · Protected' });
        if (!canEdit || policy.mode === 'unknown') return summary;
        if (data?.locationModes !== true) return <>{summary}<div className="v2-device-meta">{intl.formatMessage(locationMessages.update)}</div></>;
        const selected = change?.pkg === app.pkg && 'location' in change ? change.location : undefined;
        return <>
          <LocationAccess names={names} label={app.pkg} value={selected ?? policy} disabled={pending}
            onChange={next => setDraft(next.mode === policy.mode && next.precise === policy.precise
              ? undefined : { id: scan.id, pkg: app.pkg, location: next })} />
          {selected && <Button size="sm" disabled={pending} onClick={() => void send(JSON.stringify({
            pkg: app.pkg, locationMode: selected.mode, precise: selected.precise, permissions: names,
          }))}>{intl.formatMessage({ id: 'device.permissions.apply', defaultMessage: 'Apply' })}</Button>}
        </>;
      }
      if (!p) return '—';
      if (p.configured) return p.policy + intl.formatMessage({ id: 'device.permissions.config', defaultMessage: ' · Configuration' });
      if (app.pkg === data?.agent) return p.policy + intl.formatMessage({ id: 'device.permissions.protected', defaultMessage: ' · Protected' });
      if (!canEdit || p.policy === 'unknown') return p.policy;
      const selected = change?.pkg === app.pkg && 'permission' in change && change.permission === p.name;
      return <>
        <Select size="sm" aria-label={app.pkg + ' ' + p.name} disabled={pending}
          value={selected ? change.state : p.policy}
          onChange={e => setDraft(e.target.value === p.policy ? undefined :
            { pkg: app.pkg, permission: p.name, state: e.target.value, id: scan.id })}>
          <option value="default">{intl.formatMessage({ id: 'device.permissions.standard', defaultMessage: 'Default' })}</option>
          <option value="grant">{intl.formatMessage({ id: 'device.permissions.grant', defaultMessage: 'Grant' })}</option>
          <option value="deny">{intl.formatMessage({ id: 'device.permissions.deny', defaultMessage: 'Deny' })}</option>
        </Select>
        {selected && <Button size="sm" disabled={pending} onClick={() => void send(JSON.stringify({
          pkg: app.pkg, permission: p.name, state: change.state,
        }))}>{intl.formatMessage({ id: 'device.permissions.apply', defaultMessage: 'Apply' })}</Button>}
      </>;
    } },
  ];

  return <Card padding="list" clip className="v2-device-apps">
    <CardHeader inset spacing={8} title={intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' })}
      subtitle={intl.formatMessage({ id: 'device.permissions.subtitle', defaultMessage: 'Runtime grants in this Android profile. Default releases the policy and may leave access unchanged.' })}
      actions={canEdit && <Button size="sm" icon={<IconSync />} disabled={pending}
        onClick={() => void send()}>{intl.formatMessage({ id: 'device.permissions.scan', defaultMessage: 'Scan now' })}</Button>} />
    <div className="v2-device-apps__body">
      {pending && <p role="status">{intl.formatMessage({ id: 'device.permissions.wait', defaultMessage: 'Waiting for the device…' })}</p>}
      {failed && <p role="alert">{latest.status === 'unsupported' ? intl.formatMessage({ id: 'device.permissions.update', defaultMessage: 'Update the Android agent to scan permissions.' }) :
        latest.detail || latest.status}</p>}
      {!data && !pending && <p>{scan ? intl.formatMessage({ id: 'device.permissions.invalid', defaultMessage: 'Invalid permission report. Scan again.' }) : intl.formatMessage({ id: 'device.permissions.empty', defaultMessage: 'No permission scan yet.' })}</p>}
      {data && <>
        <div className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.count', defaultMessage: '{apps} apps · {rows} rows' }, { apps: data.apps.length, rows: rows.length })}
          {scan?.completedAt && <> · <RelativeTime value={scan.completedAt} /></>}
        </div>
        <div className="v2-device-apps__tools">
          <SearchInput className="v2-device-apps__search" aria-label={intl.formatMessage({ id: 'device.permissions.search', defaultMessage: 'Search permissions' })}
            placeholder={intl.formatMessage({ id: 'device.permissions.hint', defaultMessage: 'App, package or permission' })} value={query} onChange={q => { setQuery(q); setPage(0); }} />
          <Checkbox label={intl.formatMessage({ id: 'device.permissions.show', defaultMessage: 'Show system apps' })} checked={system} onChange={e => { setSystem(e.target.checked); setPage(0); }} />
          {last > 0 && <>
            <Button size="sm" disabled={!current} onClick={() => setPage(current - 1)}>{intl.formatMessage({ id: 'device.permissions.previous', defaultMessage: 'Previous' })}</Button>
            {current + 1} / {last + 1}
            <Button size="sm" disabled={current === last} onClick={() => setPage(current + 1)}>{intl.formatMessage({ id: 'device.permissions.next', defaultMessage: 'Next' })}</Button>
          </>}
        </div>
      </>}
    </div>
    {data && <Table aria-label={intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' })} columns={columns} minWidth={620}
      rows={rows.slice(current * pageSize, (current + 1) * pageSize)}
      rowKey={r => r.app.pkg + '/' + (r.location ? 'location' : r.permission?.name ?? '')} empty={intl.formatMessage({ id: 'device.permissions.noMatch', defaultMessage: 'No matching apps or permissions' })} />}
  </Card>;
}
