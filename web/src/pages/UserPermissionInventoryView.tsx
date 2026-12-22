import { useEffect, useState } from 'react';
import { defineMessages, FormattedMessage, useIntl } from 'react-intl';
import { getUserPermissionInventory, queueUserPermissionInventory, type AndroidUser, type AndroidUserApp, type UserPermissionInventory } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { managedAppPermissionLabel, reportedAppPermissionLabel, validPermission } from '../data/managedAppPermissions';
import { hasInstallIdentity } from '../data/androidUserApps';
import { permissionAccess } from './PermissionAccess';
import { Button, Callout, RelativeTime, SearchInput } from '../ui';

const messages = defineMessages({
  fallback: { id: 'device.users.inventory.fallback', defaultMessage: 'This agent supports per-app scans only. Open an app to scan its permissions.' },
  failed: { id: 'device.users.inventory.failed', defaultMessage: 'Could not load a valid permission report. Try scanning again.' },
  scan: { id: 'device.users.inventory.scan', defaultMessage: 'Scan user permissions' },
  complete: { id: 'device.users.inventory.complete', defaultMessage: 'Complete' },
  partial: { id: 'device.users.inventory.partial', defaultMessage: 'Partial' },
  stale: { id: 'device.users.inventory.stale', defaultMessage: 'Report may be outdated; scan again' },
  pending: { id: 'device.users.inventory.pending', defaultMessage: 'Waiting for the user permission scan.' },
  loading: { id: 'device.users.inventory.loading', defaultMessage: 'Loading permission report…' },
  empty: { id: 'device.users.inventory.empty', defaultMessage: 'No whole-user permission report yet.' },
  search: { id: 'device.users.inventory.search', defaultMessage: 'Search apps or permissions' },
  historical: { id: 'device.users.inventory.historical', defaultMessage: 'Historical permission report. This app was removed or reinstalled after the scan.' },
  newerApps: { id: 'device.users.inventory.newerApps', defaultMessage: 'Installed app information is newer than this permission report. Scan again to confirm current access.' },
  open: { id: 'device.users.inventory.open', defaultMessage: 'Open app permissions' },
  missing: { id: 'device.users.inventory.missing', defaultMessage: 'Permissions not covered; open app to scan' },
});

export function validUserPermissionInventory(value: UserPermissionInventory, serial: number) {
  return value?.serialNumber === serial && Number.isSafeInteger(value.collectedAt) && value.collectedAt > 0 &&
    Number.isSafeInteger(value.totalApps) && value.totalApps >= value.apps?.length && typeof value.complete === 'boolean' &&
    Array.isArray(value.apps) && value.apps.every(a => a && typeof a.pkg === 'string' && !!a.pkg && typeof a.label === 'string' &&
      Array.isArray(a.permissions) && a.permissions.every(validPermission)) &&
    value.complete === (value.totalApps === value.apps.length) &&
    new Set(value.apps.map(a => a.pkg)).size === value.apps.length;
}

type Props = {
  number: string; user: AndroidUser; history: CommandHistoryItem[]; refresh: () => void;
  supported: boolean; canScan?: boolean; invalidatedAt?: number; inventoryKnown?: boolean; apps: AndroidUserApp[]; selectedPackage?: string; onEdit: (app: AndroidUserApp) => void;
};

export function UserPermissionInventoryView({ number, user, history, refresh, supported, canScan = true, invalidatedAt = 0, inventoryKnown = true, apps, selectedPackage, onEdit }: Props) {
  const intl = useIntl();
  const latest = history.find(c => c.type === 'users.apps.permissions.inventory' && c.serialNumber === user.serialNumber);
  const latestId = latest?.id;
  const latestStatus = latest?.status;
  const [queuedId, setQueuedId] = useState<string>();
  const pending = !!latest && ['pending', 'accepted', 'delivered'].includes(latest.status);
  const waitingHistory = queuedId !== undefined && !history.some(c => String(c.id) === queuedId);
  useEffect(() => setQueuedId(undefined), [number, user.serialNumber]);
  const [snapshot, setSnapshot] = useState<UserPermissionInventory | null>();
  const [error, setError] = useState(false);
  const [busy, setBusy] = useState(false);
  const [query, setQuery] = useState(selectedPackage ?? '');
  useEffect(() => setQuery(selectedPackage ?? ''), [selectedPackage]);
  useEffect(() => {
    setSnapshot(undefined); setError(false);
    if (!supported) return;
    const request = new AbortController();
    void getUserPermissionInventory(number, user.serialNumber, request.signal).then(result => {
      if (!request.signal.aborted) {
        if (result && !validUserPermissionInventory(result, user.serialNumber)) setError(true);
        else setSnapshot(result);
      }
    }).catch(() => { if (!request.signal.aborted) setError(true); });
    return () => request.abort();
  }, [number, user.serialNumber, supported, latestId, latestStatus]);
  const q = query.trim().toLowerCase();
  const visible = apps.filter(a => !a.system);
  const matches = (pkg: string, label: string) => `${pkg} ${label}`.toLowerCase().includes(q);
  const scan = async () => {
    if (!canScan || busy || pending || waitingHistory) return;
    setBusy(true); setError(false);
    try {
      const command = await queueUserPermissionInventory(number, user.serialNumber);
      setQueuedId(String(command.id));
      refresh();
    }
    catch { setError(true); }
    finally { setBusy(false); }
  };
  const scanning = busy || pending || waitingHistory;
  return <section>
    {!supported && <Callout>{intl.formatMessage(messages.fallback)}</Callout>}
    {!scanning && latestStatus && ['failed', 'unsupported', 'expired'].includes(latestStatus) && <Callout tone="warn" role="alert">
      <FormattedMessage id="device.users.inventory.scanFailed" defaultMessage="The latest permission scan did not complete. Any report shown is from an earlier scan." />
    </Callout>}
    {error && <Callout>{intl.formatMessage(messages.failed)}</Callout>}
    {supported && <Button disabled={!canScan || busy || pending || waitingHistory} onClick={() => void scan()}>{intl.formatMessage(messages.scan)}</Button>}
    {snapshot && <p>{intl.formatMessage({ id: 'device.users.inventory.coverage', defaultMessage: '{count} of {total} apps reported' }, { count: snapshot.apps.length, total: snapshot.totalApps })} · {snapshot.complete ? intl.formatMessage(messages.complete) : intl.formatMessage(messages.partial)} · <RelativeTime value={snapshot.collectedAt} />
      {(invalidatedAt > snapshot.collectedAt || Date.now() - snapshot.collectedAt >= 15 * 60_000) && <> · {intl.formatMessage(messages.stale)}</>}</p>}
    {scanning && <p role="status">{intl.formatMessage(messages.pending)}</p>}
    {supported && !scanning && snapshot === undefined && !error && <p>{intl.formatMessage(messages.loading)}</p>}
    {supported && !scanning && snapshot === null && <p>{intl.formatMessage(messages.empty)}</p>}
    <SearchInput value={query} onChange={setQuery} placeholder={intl.formatMessage(messages.search)}
      aria-label={intl.formatMessage(messages.search)} />
    {snapshot?.apps.map(app => {
      const permissions = app.permissions.filter(p => matches(app.pkg, app.label) || `${p.name} ${managedAppPermissionLabel(p.name)}`.toLowerCase().includes(q));
      if (!permissions.length && !matches(app.pkg, app.label)) return null;
      const installed = visible.find(a => a.pkg === app.pkg);
      const newerApps = !!user.appsCollectedAt && user.appsCollectedAt > snapshot.collectedAt;
      const historical = inventoryKnown && newerApps && (!installed || (installed.firstInstallTime ?? 0) > snapshot.collectedAt);
      return <article key={app.pkg}><h3>{app.label || app.pkg}</h3><div>{app.pkg}</div>
        {historical && <Callout>{intl.formatMessage(messages.historical)}</Callout>}
        {newerApps && !historical && <p>{intl.formatMessage(messages.newerApps)}</p>}
        {permissions.map(p => <p key={p.name} title={p.name}>{reportedAppPermissionLabel(intl, p.name)} · {permissionAccess(intl, p)}</p>)}
        {installed && hasInstallIdentity(installed) && <Button onClick={() => onEdit(installed)}>{intl.formatMessage(messages.open)}</Button>}
      </article>;
    })}
    {visible.filter(app => !snapshot?.apps.some(a => a.pkg === app.pkg) && matches(app.pkg, app.label ?? '')).map(app => <p key={app.pkg}>
      {hasInstallIdentity(app) ? <Button onClick={() => onEdit(app)}>{app.label || app.pkg}</Button> : app.label || app.pkg} · {intl.formatMessage(messages.missing)}
    </p>)}
  </section>;
}
