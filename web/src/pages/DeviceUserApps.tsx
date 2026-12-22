import { useEffect, useState } from 'react';
import { FormattedMessage, useIntl } from 'react-intl';
import { androidUserAccessDenied, type AndroidUserApp, type AndroidUserApps } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { matchesApp, readUserApps, uninstallable, type Report, type Source } from '../data/androidUserApps';
import { commandDetail, commandName } from '../data/deviceActivity';
import {
  Badge, Button, Callout, EmptyState, IconApps, IconPlus, IconSync, IconTrash, Modal, RelativeTime,
  SearchInput, SkeletonRows, StatusPill, Table, type Column,
} from '../ui';
import { appColumns } from './DeviceDetailApps';
import { commandStatus } from './deviceDetailFormat';
import { UserAppDialog } from './UserAppDialog';

type Props = {
  number: string; user: Report; name: string; saved: boolean;
  management?: {
    sources: Source[]; pending: boolean; last?: CommandHistoryItem; saved: (command?: CommandHistoryItem) => void;
  };
};

export function UserApps(props: Props) {
  const { user, name, saved } = props;
  const intl = useIntl();
  const [open, setOpen] = useState(false);
  return <>
    <Button size="sm" icon={<IconApps />} aria-haspopup="dialog" onClick={() => setOpen(true)}
      aria-label={intl.formatMessage({ id: 'device.users.apps.view',
        defaultMessage: 'View {count, plural, one {# app} other {# apps}} for {user}, serial {serial}' },
        { count: user.appCount, user: name, serial: String(user.serialNumber) })}>
      {intl.formatNumber(user.appCount)}
    </Button>
    <div className="v2-device-meta">
      {saved ? <FormattedMessage id="device.users.apps.saved" defaultMessage="Saved {when}"
        values={{ when: <RelativeTime value={user.appsCollectedAt} /> }} /> : <RelativeTime value={user.appsCollectedAt} />}
    </div>
    {open && <AppList {...props} close={() => setOpen(false)} />}
  </>;
}

function AppList({ number, user, name, saved, close, management }: Props & { close: () => void }) {
  const intl = useIntl();
  const { serialNumber, appsCollectedAt, appCount } = user;
  const [query, setQuery] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [report, setReport] = useState<AndroidUserApps | 'denied' | 'missing' | 'failed'>();
  const [dialog, setDialog] = useState<{ target: Source; remove?: AndroidUserApp }>();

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
  const last = management?.last;
  const status = last && commandStatus(last.status);
  // The result and the new inventory can arrive in one check-in. Completion on the server follows the scan.
  const waiting = last?.status === 'done' && (last.deliveredAt ?? last.createdAt ?? 0) > appsCollectedAt;
  const available = !!target?.available && !saved && inventory?.collectedAt === appsCollectedAt &&
    inventory.apps.length === appCount;
  const busy = management?.pending || waiting;
  const columns: Column<AndroidUserApp>[] = appColumns(intl);
  if (target && available) columns.push({
    key: 'uninstall', shrink: true, headerHidden: true, align: 'right',
    header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
    cell: (app) => uninstallable(app) && <Button variant="danger" size="sm" icon={<IconTrash />}
      disabled={busy} onClick={() => setDialog({ target, remove: app })} aria-haspopup="dialog">
      <FormattedMessage id="device.users.apps.uninstall" defaultMessage="Uninstall"
        description="DESTRUCTIVE: Removes this app and its local data for one user." />
    </Button>,
  });

  return <Modal open onClose={close} size="lg" title={title}
    description={intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
      { device: number, user: name, serial: String(serialNumber) })}>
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
        {last && status && <div className="v2-device-apps__tools" role="status">
          <StatusPill status={status.kind} label={status.label} dot={false} />
          <span>{commandName(last.type, intl)} · {commandDetail(last, intl)}</span>
        </div>}
        {management && (!available || busy) && <Callout role="status">
          {waiting ? <FormattedMessage id="device.users.apps.awaiting" defaultMessage="Command completed. Waiting for a new app report." />
            : busy ? <FormattedMessage id="device.users.wait" defaultMessage="Wait for the current user command to finish." />
            : <FormattedMessage id="device.users.apps.readOnly" defaultMessage="App changes require a current report from a supported agent in a running, unlocked user session." />}
        </Callout>}
        {inventory.apps.length ? <>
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
          <Table aria-label={title} columns={columns} rows={matches} rowKey={(app) => app.pkg}
            empty={<FormattedMessage id="device.users.apps.noMatch" defaultMessage="No apps match this search." />} />
        </> : <EmptyState bare icon={<IconApps />} title={intl.formatMessage({
          id: 'device.users.apps.empty', defaultMessage: 'No non-system apps were found in this scan.',
        })} />}
        {dialog && management && <UserAppDialog number={number} {...dialog} sources={management.sources}
          inventory={inventory} close={() => setDialog(undefined)} saved={management.saved}
          allowed={available && !busy && target?.name === dialog.target.name && dialog.target.appsCollectedAt === appsCollectedAt} />}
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
  </Modal>;
}
