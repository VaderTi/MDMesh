import { useEffect, useState } from 'react';
import { FormattedMessage, useIntl } from 'react-intl';
import {
  androidUserAccessDenied, getAndroidUserApps, type AndroidUser, type AndroidUserApps,
} from '../api/androidUsers';
import { byLabel, normaliseApps } from '../data/deviceApps';
import {
  Badge, Button, Callout, EmptyState, IconApps, Modal, RelativeTime, SearchInput, SkeletonRows, Table,
} from '../ui';
import { appColumns } from './DeviceDetailApps';

type Report = AndroidUser & { appCount: number; appsCollectedAt: number };
type Props = { number: string; user: Report; name: string; saved: boolean };

const validTime = (time?: number): time is number =>
  time != null && Number.isSafeInteger(time) && time > 0 && time < 253402300800000;

export function hasAppReport(user: AndroidUser): user is Report {
  return Number.isSafeInteger(user.serialNumber) && user.serialNumber >= 0 &&
    user.appCount != null && Number.isSafeInteger(user.appCount) && user.appCount >= 0 && validTime(user.appsCollectedAt);
}

export function UserApps({ number, user, name, saved }: Props) {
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
    {open && <AppList number={number} user={user} name={name} saved={saved} close={() => setOpen(false)} />}
  </>;
}

function AppList({ number, user, name, saved, close }: Props & { close: () => void }) {
  const intl = useIntl();
  const { serialNumber, appsCollectedAt, appCount } = user;
  const [query, setQuery] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [report, setReport] = useState<AndroidUserApps | 'denied' | 'missing' | 'failed'>();

  // Only an open list needs package details. Refresh if polling finds a new scan, keeping the search intact.
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    void getAndroidUserApps(number, serialNumber, signal).then((answer) => {
      if (signal.aborted) return;
      if (answer?.serialNumber !== serialNumber || !validTime(answer.collectedAt) || !Array.isArray(answer.apps)) {
        return setReport('failed');
      }
      const apps = normaliseApps(answer.apps);
      if (apps.length !== answer.apps.length || apps.some((a) => a.system)) return setReport('failed');
      setReport({ ...answer, apps: apps.sort(byLabel) });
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
  const matches = inventory?.apps.filter((app) => !needle ||
    [app.label, app.pkg, app.versionName, app.versionCode].some((value) => value != null && String(value).toLowerCase().includes(needle)));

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
        </div>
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
          <Table aria-label={title} columns={appColumns(intl)} rows={matches} rowKey={(app) => app.pkg}
            empty={<FormattedMessage id="device.users.apps.noMatch" defaultMessage="No apps match this search." />} />
        </> : <EmptyState bare icon={<IconApps />} title={intl.formatMessage({
          id: 'device.users.apps.empty', defaultMessage: 'No non-system apps were found in this scan.',
        })} />}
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
