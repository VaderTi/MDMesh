import { useEffect, useState } from 'react';
import { FormattedMessage, useIntl } from 'react-intl';
import { androidUserAccessDenied, type AndroidUserApp, type AndroidUserApps, type InstalledUserApp } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { hasInstallIdentity, matchesApp, readUserApps, type Report, type Source } from '../data/androidUserApps';
import { commandDetail, commandName } from '../data/deviceActivity';
import {
  Badge, Button, Callout, Card, CardHeader, EmptyState, IconApps, IconPlus, IconShield, IconSync, IconTrash,
  SearchInput, SkeletonRows, StatusPill, Table, type Column,
} from '../ui';
import { CompactActions, useCompactTable } from '../ui/CompactActions';
import { appColumns, compactAppColumn } from './DeviceDetailApps';
import { commandStatus } from './deviceDetailFormat';
import { UserAppDialog } from './UserAppDialog';
import { UserAppPolicyDialog } from './UserAppPolicy';
import { UserAppPermissions } from './UserAppPermissions';
import { UserPermissionInventoryView } from './UserPermissionInventoryView';

type Props = {
  number: string; deviceName?: string; configurationId?: number; user: Report; name: string; saved: boolean;
  now: number; otherUsers: { serialNumber: number; name: string }[]; last?: CommandHistoryItem; permissionCommands: CommandHistoryItem[];
  overview?: { supported: boolean; selectedPackage?: string; refresh: () => void };
  management?: {
    sources: Source[]; pending: boolean; saved: (command?: CommandHistoryItem) => void;
  };
};


export function waitingForApps(command: CommandHistoryItem | undefined, collected?: number) {
  return command?.status === 'done' && (command.deliveredAt ?? command.createdAt ?? 0) > (collected ?? 0);
}

export function UserOperation({ command, waiting, live }: { command: CommandHistoryItem; waiting?: boolean; live?: boolean }) {
  const intl = useIntl();
  const status = commandStatus(command.status, intl);
  const detail = commandDetail({ ...command, serialNumber: undefined }, intl);
  return <div className="v2-device-meta" role={live ? "status" : undefined}>
    <StatusPill status={status.kind} label={status.label} dot={false} />{' '}
    {commandName(command.type, intl)}{detail && <> · <bdi>{detail}</bdi></>}
    {waiting && <div><FormattedMessage id="device.users.apps.awaitingReport" defaultMessage="Waiting for a new app report." /></div>}
  </div>;
}

export function UserApps({ number, deviceName, configurationId, otherUsers, last, user, name, saved, management, permissionCommands, now, overview }: Props) {
  const intl = useIntl();
  const narrow = useCompactTable();
  const { serialNumber, appsCollectedAt, appCount } = user;
  const [policyOpen, setPolicyOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [report, setReport] = useState<AndroidUserApps | 'denied' | 'missing' | 'failed'>();
  const [dialog, setDialog] = useState<{ target: Source; remove?: AndroidUserApp }>();
  const [permissions, setPermissions] = useState<{ app: InstalledUserApp; name: string }>();
  const [invalidatedAt, setInvalidatedAt] = useState(0);
  const recentEdit = permissionCommands.find(command => command.type === 'users.apps.permissions.set' &&
    (command.status === 'done' || command.status === 'failed'));

  // Only an open list needs package details. Refresh if polling finds a new scan, keeping the search intact.
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    void readUserApps(number, serialNumber, signal).then((answer) => {
      if (!signal.aborted) setReport(answer);
    }).catch((error) => {
      if (signal.aborted) return;
      setReport(androidUserAccessDenied(error) ? 'denied'
        : error instanceof Error && error.message === 'error.agent.androidUsers.unavailable' ? 'missing' : 'failed');
    });
    return () => controller.abort();
  }, [number, serialNumber, appsCollectedAt, appCount, attempt]);

  const title = intl.formatMessage({ id: 'device.users.apps', defaultMessage: 'Non-system apps' });
  const inventory = typeof report === 'object' ? report : undefined;
  const needle = query.trim().toLowerCase();
  const matches = inventory?.apps.filter((app) => matchesApp(app, needle));
  const target = management?.sources.find((u) => u.serialNumber === serialNumber);
  // The result and the new inventory can arrive in one check-in. Completion on the server follows the scan.
  const waiting = waitingForApps(last, appsCollectedAt);
  const current = !saved && inventory?.collectedAt === appsCollectedAt && inventory.apps.length === appCount;
  const available = !!target?.available && current;
  const busy = management?.pending || waiting;
  const appActions = (app: AndroidUserApp) => {
    if (!hasInstallIdentity(app)) return null;
    const uninstall = intl.formatMessage({ id: 'device.users.apps.uninstall', defaultMessage: 'Uninstall',
      description: 'DESTRUCTIVE: Removes this app and its local data for one user.' });
    const remove = () => { if (target && available && !busy) setDialog({ target, remove: app }); };
    return <div className={narrow ? 'v2-device-compact__line' : 'v2-device-users__actions'}>
      <Button size="sm" icon={<IconShield />} onClick={() => setPermissions({ app, name })} aria-haspopup="dialog">
        <FormattedMessage id="device.users.permissions.open" defaultMessage="Permissions" />
      </Button>
      {target && available && (narrow ? <CompactActions target={app.pkg} items={[
        { key: 'uninstall', label: uninstall, icon: <IconTrash />, danger: true, disabled: busy, onSelect: remove },
      ]} /> : <Button variant="danger" size="sm" icon={<IconTrash />}
        disabled={busy} onClick={remove} aria-haspopup="dialog">{uninstall}</Button>)}
    </div>;
  };
  const columns: Column<AndroidUserApp>[] = narrow ? [compactAppColumn(intl, appActions)] : appColumns(intl);
  if (!narrow && inventory?.apps.some(hasInstallIdentity)) columns.push({
    key: 'actions', shrink: true, headerHidden: true, align: 'right',
    header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
    cell: appActions,
  });

  return <Card className="v2-user-app-list" aria-label={title}>
    <CardHeader title={title} subtitle={intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
      { device: deviceName || number, user: name, serial: String(serialNumber) })}
      actions={!overview && management && <Button size="sm" icon={<IconShield />} aria-haspopup="dialog" onClick={() => setPolicyOpen(true)}>
        <FormattedMessage id="device.users.policy.title" defaultMessage="App policy exceptions" />
      </Button>} />
    {policyOpen && management && <UserAppPolicyDialog number={number} serial={serialNumber} name={name}
      owner={user.type === 'owner'} installed={inventory?.apps ?? []} allowed={available && !busy} close={() => setPolicyOpen(false)} />}
    {!report ? <SkeletonRows count={4} label={title} />
      : inventory && matches ? <div className="v2-device-users__stack">
        <div className="v2-device-apps__tools">
          {(saved || inventory.collectedAt < appsCollectedAt) &&
            <Badge tone="neutral"><FormattedMessage id="device.users.apps.savedList" defaultMessage="Saved list" /></Badge>}
          <span className="v2-device-meta"><FormattedMessage id="device.users.apps.scanned" defaultMessage="Last scan {when}"
            values={{ when: <time dateTime={new Date(inventory.collectedAt).toISOString()}>
              {intl.formatDate(inventory.collectedAt, { day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit' })}
            </time> }} /></span>
          <Button size="sm" icon={<IconSync />} onClick={() => { setReport(undefined); setAttempt((n) => n + 1); }}>
            <FormattedMessage id="device.users.apps.reload" defaultMessage="Reload report" />
          </Button>
          {target && available && <Button size="sm" variant="primary" icon={<IconPlus />} disabled={busy}
            onClick={() => setDialog({ target })} aria-haspopup="dialog">
            <FormattedMessage id="device.users.apps.install" defaultMessage="Install app" />
          </Button>}
        </div>
        {last && <UserOperation command={last} waiting={waiting} live />}
        {management && !waiting && (!available || busy) && <Callout role="status">
          {busy ? <FormattedMessage id="device.users.wait" defaultMessage="Wait for the current user command to finish." />
            : <FormattedMessage id="device.users.apps.readOnly" defaultMessage="App changes require a current report from a supported agent in a running, unlocked user session." />}
        </Callout>}
        {overview ? <UserPermissionInventoryView number={number} user={user} history={permissionCommands}
          refresh={overview.refresh} supported={overview.supported}
          invalidatedAt={Math.max(invalidatedAt, recentEdit?.completedAt ?? 0)}
          canScan={!!management && !saved && !busy && user.canScanPermissionInventory === true}
          apps={inventory.apps} selectedPackage={overview.selectedPackage}
          onEdit={app => { if (hasInstallIdentity(app)) setPermissions({ app, name }); }} />
          : inventory.apps.length ? <>
          <div className="v2-device-apps__tools">
            <SearchInput className="v2-device-apps__search"
              aria-label={intl.formatMessage({ id: 'device.users.apps.search', defaultMessage: 'Search apps' })}
              placeholder={intl.formatMessage({ id: 'device.users.apps.fields', defaultMessage: 'Name, package or version' })}
              value={query} onChange={setQuery} />
            <span className="v2-device-meta" role="status">
              <FormattedMessage id="device.users.apps.matches" defaultMessage="{shown} of {total, plural, one {# app} other {# apps}}"
                values={{ shown: matches.length, total: inventory.apps.length }} />
            </span>
          </div>
          <Table aria-label={title} columns={columns} rows={matches} rowKey={(app) => app.pkg} headless={narrow} edge={narrow ? 0 : 16}
            empty={<FormattedMessage id="device.users.apps.noMatch" defaultMessage="No apps match this search." />} />
        </> : <EmptyState bare icon={<IconApps />} title={intl.formatMessage({
          id: 'device.users.apps.empty', defaultMessage: 'No non-system apps were found in this scan.',
        })} />}
        {dialog && management && <UserAppDialog number={number} deviceName={deviceName} configurationId={configurationId}
          otherUsers={otherUsers} {...dialog} sources={management.sources}
          inventory={inventory} close={() => setDialog(undefined)} saved={management.saved}
          allowed={available && !busy && target?.name === dialog.target.name && dialog.target.appsCollectedAt === appsCollectedAt} />}
        {permissions && <UserAppPermissions number={number} deviceName={deviceName} serial={serialNumber} {...permissions} now={now}
          command={permissionCommands.find((c) => c.subject === permissions.app.pkg)}
          sameInstall={permissions.name === name && inventory.apps.some((a) => a.pkg === permissions.app.pkg &&
            a.versionCode === permissions.app.versionCode && a.firstInstallTime === permissions.app.firstInstallTime &&
            a.signerSha256 === permissions.app.signerSha256)}
          canManage={current && user.canManageAppPermissions === true}
          pending={!!busy} saved={management && ((command) => {
            if (!command || command.type === 'users.apps.permissions.set') setInvalidatedAt(Date.now());
            management.saved(command);
          })} close={() => setPermissions(undefined)} />}
      </div> : <Callout role="alert" tone="warn">
        {report === 'denied'
          ? <FormattedMessage id="device.users.apps.denied" defaultMessage="You don’t have access to this user’s apps." />
          : report === 'missing'
            ? <FormattedMessage id="device.users.apps.unavailable" defaultMessage="This user’s app report is no longer available." />
            : <FormattedMessage id="device.users.apps.failed" defaultMessage="Couldn’t load this user’s apps." />}{' '}
        <Button size="sm" onClick={() => { setReport(undefined); setAttempt((n) => n + 1); }}>
          <FormattedMessage id="device.users.retry" defaultMessage="Retry" />
        </Button>
      </Callout>}
  </Card>;
}
