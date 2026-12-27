import { useMemo, useState, type ReactNode } from 'react';
import { Link, useSearchParams } from 'react-router';
import { defineMessages, FormattedMessage, useIntl, type NoMessageValues } from 'react-intl';
import type { ConfigSyncSummary } from '../api/configSync';
import type { ConfigurationLookup, DeviceView, SyncFilter } from '../api/devices';
import type { ActiveRollout } from '../api/rollout';
import type { UpdateStatus } from '../api/updates';
import { useAuth } from '../auth/AuthContext';
import { rolloutStalledOn } from '../data/rollout';
import { isOnline } from '../data/presence';
import { useSyncNow } from '../data/useSyncNow';
import { LOAD_DEVICES_FAILED } from '../data/useDevices';
import { useNow } from '../data/useNow';
import { useLanding } from '../data/useLanding';
import { CORE_ACTION_ACCESS, CORE_PAGE_ACCESS } from '../ext/core/access';
import { CoreOverviewProvider } from '../ext/core/overview';
import { OverviewRows, OverviewStats, useHasExtensionStats } from '../ext/hosts/OverviewCards';
import { useCurrentUser, usePermission } from '../ext/permissions';
import { paths } from '../routes';
import {
  ActivityList,
  ActivityRow,
  AttentionList,
  Button,
  ButtonLink,
  Card,
  CardHeader,
  CountMeta,
  DeviceIdentity,
  EmptyState,
  ErrorState,
  FleetSummary,
  NumberedSteps,
  Grid,
  GridCell,
  IconCheck,
  IconButton,
  IconCopy,
  Popover,
  IconPlus,
  PageHeader,
  RelativeTime,
  Segmented,
  StackedBar,
  StatCell,
  StatGrid,
  Skeleton,
  SkeletonRows,
  deriveDeviceKind,
  type AttentionItem,
  type BarSegment,
  type StatNote,
} from '../ui';
import { CopyText } from '../ui/CopyField';
import { compactDeviceNumbers } from '../ui/format';
import { eventView } from './overview/eventView';
import { commandActivityPath } from '../data/deviceActivity';
import { Freshness } from './overview/Freshness';
import { ServerCard } from './overview/ServerCard';
import { countFleet, isCleanSummary, type FleetCounts, type SyncCheck } from '../data/fleetHealth';
import { wipedOnlyLine } from './configurations/sync';
import { bucketOf, reasonFor, topReason, type ConfigIssue } from './overview/attention';
import { ACTIVITY_KEEP, useOverviewData, type OverviewData } from './overview/useOverviewData';
import './OverviewPage.css';

/** Rows in "Needs attention" and "Recent activity". */
const ATTENTION_ROWS = 6;
const ACTIVITY_ROWS = 8;
/** Settings sections the Overview links to (Settings side-nav anchors). */
const SETTINGS_ROLLOUT = `${paths.settings}#agent-rollout`;

const plural = (n: number, one: string, many: string) => (n === 1 ? one : many);
const Num = ({ children }: { children: ReactNode }) => <span className="v2-num">{children}</span>;

const messages = defineMessages<{
  offlineChecking: { count: number };
  offlineCheckFailed: { count: number };
  offlinePartly: { count: number };
  moreChecking: NoMessageValues;
  moreFailed: NoMessageValues;
  morePartly: NoMessageValues;
  moreNone: NoMessageValues;
  moreFound: { count: number; shown: string };
  allOnline: NoMessageValues;
  show: NoMessageValues;
  checking: NoMessageValues;
  allInSync: NoMessageValues;
  fromLast: NoMessageValues;
}>({
  offlineChecking: {
    id: 'overview.subtitle.offlineChecking',
    defaultMessage: '{count, plural, one {# device is} other {# devices are}} offline. Checking configuration sync on the others',
  },
  offlineCheckFailed: {
    id: 'overview.subtitle.offlineCheckFailed',
    defaultMessage: '{count, plural, one {# device is} other {# devices are}} offline. Configuration sync could not be checked.',
  },
  offlinePartly: {
    id: 'overview.subtitle.offlinePartly',
    defaultMessage: '{count, plural, one {# device is} other {# devices are}} offline. Configuration sync was only partly checked.',
  },
  moreChecking: { id: 'overview.attention.checking', defaultMessage: 'Checking the online devices' },
  moreFailed: { id: 'overview.attention.checkFailed', defaultMessage: 'Couldn’t check the online devices' },
  morePartly: { id: 'overview.attention.partly', defaultMessage: 'Not all online devices were checked' },
  moreNone: { id: 'overview.attention.none', defaultMessage: 'No online device needs attention' },
  moreFound: { id: 'overview.attention.found', defaultMessage: '{count, plural, one {{shown} online needs attention} other {{shown} online need attention}}' },
  allOnline: { id: 'overview.attention.allOnline', defaultMessage: 'Every device is online.' },
  show: { id: 'overview.attention.show', defaultMessage: 'Show' },
  checking: { id: 'overview.byConfiguration.checking', defaultMessage: 'Checking sync' },
  allInSync: { id: 'overview.sync.all', defaultMessage: 'All in sync' },
  fromLast: { id: 'overview.sync.fromLast', defaultMessage: 'From the last check' },
});

/** Overview. Classic: pages/DashboardPage.tsx. */
export function OverviewPage() {
  const data = useOverviewData();
  const now = useNow(30_000);
  const intl = useIntl();
  // Enrolling writes to devices (ext/core/access.ts).
  const canEnroll = usePermission(CORE_ACTION_ACCESS.editDevices);
  const canSeeConfigs = usePermission(CORE_PAGE_ACCESS.configurations);
  const { devices, issues, isChecked } = data;

  const counts = useMemo(() => countFleet(devices, (d) => bucketOf(d, issues, now), isChecked), [devices, issues, isChecked, now]);
  // What the counts can claim: with no device online there is nothing to check, and one that has come online or moved
  // to another configuration since the last check isn't covered by it.
  const live = counts.online + counts.attention + counts.unchecked;
  const syncCheck: SyncCheck =
    data.loadedAt === null
      ? data.syncCheck
      : live === 0
        ? 'complete'
        : data.syncCheck === 'complete' && counts.unchecked > 0
          ? 'partial'
          : data.syncCheck;

  const needsAttention = useMemo(
    () =>
      devices
        .filter((d) => bucketOf(d, issues, now) === 'attention')
        .sort((a, b) => (a.lastUpdate ?? 0) - (b.lastUpdate ?? 0)),
    [devices, issues, now],
  );

  // The first load failed: nothing is known, so the cards say so instead of showing an empty fleet.
  const unknown = data.loadedAt === null && !!data.error;
  // The fleet, its subtitle and Needs attention appear together, once the sync check has answered or after a second.
  // Landed without it, the card keeps one line for what the check finds, so no row moves; Show, or the next list, lays
  // it out in full.
  const { loadedAt } = data;
  const { landed, late, release } = useLanding(loadedAt !== null, syncCheck);
  const [seen, setSeen] = useState(loadedAt);
  if (loadedAt !== seen) {
    setSeen(loadedAt);
    if (syncCheck !== 'pending') release();
  }
  const loadingList = data.loading && loadedAt === null;
  const firstLoad = loadingList || (loadedAt !== null && !landed);
  // Nothing enrolled yet: the first-run steps instead of a fleet of zeros.
  // Only for someone who sees the whole fleet (a scoped user's empty view says nothing about the fleet) and may enroll;
  // anyone else gets the cards' own "No devices yet".
  const user = useCurrentUser();
  const emptyTitle = user?.allDevices ? 'No devices yet' :
    intl.formatMessage({ id: 'devices.noneAccessible', defaultMessage: 'No accessible devices' });
  const limited = data.total > devices.length;
  // Applying and never reported are not incidents, but neither proves the desired revision was applied.
  const confirmed = useMemo(() => {
    if (limited || data.error || data.summaryFailed || !data.summary || data.summaryAt == null ||
      loadedAt == null || data.summaryAt < loadedAt) return false;
    const synced = new Map(data.summary.filter(isCleanSummary).map((s) => [s.configurationId, s.inSync]));
    for (const d of devices) {
      if (d.wipedAt != null) continue;
      if (d.configurationId == null) return false;
      const available = synced.get(d.configurationId);
      if (!available) return false;
      synced.set(d.configurationId, available - 1);
    }
    return true;
  }, [limited, data.error, data.summary, data.summaryFailed, data.summaryAt, loadedAt, devices]);
  const firstRun = !firstLoad && !unknown && data.total === 0 && canEnroll && !!user?.allDevices;
  const extensionStats = useHasExtensionStats();
  // Online (and healthy) and Needs attention rest on the sync check: unknown until it has answered.
  const claimed = (n: number) => (syncCheck === 'pending' || syncCheck === 'failed' ? null : n);
  const atLeast = limited || syncCheck === 'partial';

  // Core's cards, which the contributions in ext/core/overview.tsx pick out; extensions' cards are placed among them.
  const core = {
    sync: <SyncStat summary={data.summary} failed={data.summaryFailed} at={data.summaryAt} />,
    rollout: data.rollout ? <RolloutStat rollout={data.rollout} update={data.update} /> : null,
    needsAttention: (
      <NeedsAttention
        now={now}
        loading={firstLoad}
        unknown={unknown}
        rows={needsAttention}
        issues={issues}
        offline={counts.offline}
        syncCheck={syncCheck}
        partly={data.syncCheck === 'partial'}
        found={counts.attention}
        late={late}
        onShow={release}
        hasDevices={devices.length > 0}
        emptyTitle={emptyTitle}
        limited={limited}
        confirmed={confirmed}
        scope={live}
        checkedAt={data.checkedAt}
        onRetry={data.refresh}
        allWiped={devices.length > 0 && counts.wiped === devices.length}
      />
    ),
    byConfiguration: (
      <ByConfiguration
        devices={devices}
        configurations={data.configurations}
        summary={data.summary}
        summaryFailed={data.summaryFailed}
        summaryAt={data.summaryAt}
        canSeeConfigs={canSeeConfigs}
        emptyTitle={emptyTitle}
        loading={loadingList}
        unknown={unknown}
      />
    ),
    recentActivity: <RecentActivity data={data} unknown={unknown} />,
    server: data.update ? <ServerCard status={data.update} /> : null,
  };

  return (
    <CoreOverviewProvider parts={core}>
      <PageHeader
        title="Overview"
        className="v2-ov-header"
        titleAdornment={
          <Freshness
            loadedAt={data.loadedAt}
            nextAt={data.nextAt}
            error={data.error}
            loaded={devices.length}
            online={live}
            syncCheck={syncCheck}
          />
        }
        subtitle={landed ? <Subtitle data={data} counts={counts} syncCheck={syncCheck} now={now}
          emptyTitle={emptyTitle} confirmed={confirmed} /> : null}
        actions={
          canEnroll ? (
            <ButtonLink to={paths.enroll} variant="primary" size="lg" icon={<IconPlus />}>
              Enroll device
            </ButtonLink>
          ) : null
        }
      />

      {data.error ? (
        <ErrorState
          thing="the fleet"
          detail={data.error === LOAD_DEVICES_FAILED ? undefined : data.error}
          note={data.loadedAt !== null ? 'Showing the last data loaded.' : undefined}
          onRetry={data.refresh}
        />
      ) : null}

      {/* First run: no device yet, so no dashboard of zeros, the three steps to the first one instead. */}
      {firstRun ? (
        <Card aria-labelledby="v2-ov-first" className="v2-ov-first">
          <CardHeader
            title="Enroll your first device"
            titleId="v2-ov-first"
            subtitle="The fleet, its health and its activity show here once a device reports in."
          />
          <NumberedSteps
            steps={[
              ...(canSeeConfigs ? [<>
                Pick what new devices get in <Link to={paths.configurations}>Configurations</Link> (the default one works to start).
              </>] : []),
              <>Make an enrollment code on the Enroll page.</>,
              <>Factory-reset the device and scan the code at its welcome screen, or type the token on a device that's set up.</>,
            ]}
          />
          <div>
            <ButtonLink to={paths.enroll} variant="primary" icon={<IconPlus />}>
              Enroll device
            </ButtonLink>
          </div>
        </Card>
      ) : null}
      {/* First run hides the fleet and core's stats (all zeros), not an extension's: those may be about anything. */}
      {firstRun && extensionStats ? (
        <Card aria-label="Fleet status" className="v2-ov-stats">
          <StatGrid>
            <OverviewStats extensionsOnly />
          </StatGrid>
        </Card>
      ) : null}

      {/* The 12-column page grid: the fleet and its stats as one even row, then the cards in two columns (8 and 4,
          ext/hosts/OverviewCards), so card edges line up down the page. */}
      {firstRun ? null : (
        <Grid stretch>
          <GridCell span={8}>
            <FleetSummary
              headingId="v2-ov-fleet"
              loading={firstLoad}
              total={unknown ? null : data.total}
              caption={
                <>
                  {user?.allDevices ? plural(data.total, 'device enrolled', 'devices enrolled') :
                    <FormattedMessage id="overview.accessible" defaultMessage="{count, plural, one {accessible device} other {accessible devices}}" values={{ count: data.total }} />}
                  {data.total > devices.length && devices.length > 0 ? (
                    <>
                      {' '}
                      · status of the first <Num>{devices.length}</Num>
                    </>
                  ) : null}
                  {/* Beside the total, not in the bar and legend: a wiped device is enrolled but no longer reports. */}
                  {counts.wiped > 0 ? (
                    <>
                      {' · '}
                      <Link to={`${paths.devices}?status=wiped`}>
                        <Num>{counts.wiped}</Num> wiped
                      </Link>
                    </>
                  ) : null}
                </>
              }
              stats={loadedAt !== null ? (
                <span className="v2-ov-scope">
                  <FormattedMessage id="overview.presence.scope" defaultMessage="Needs attention only counts online devices. Status checked {time}."
                    values={{ time: <RelativeTime value={loadedAt} /> }} />
                </span>
              ) : null}
              legend={[
                { key: 'online', label: 'Online', count: claimed(counts.online), atLeast, tone: 'ok', to: `${paths.devices}?status=online` },
                {
                  key: 'attention',
                  label: 'Needs attention',
                  count: claimed(counts.attention),
                  atLeast,
                  tone: 'warn',
                  to: `${paths.devices}?status=attention`,
                },
                { key: 'offline', label: 'Offline', count: counts.offline, atLeast: limited, tone: 'idle', to: `${paths.devices}?status=offline` },
              ]}
            />
          </GridCell>
          <GridCell span={4}>
            <Card aria-label="Fleet status" className="v2-ov-stats">
              <StatGrid>
                <OverviewStats />
              </StatGrid>
            </Card>
          </GridCell>
        </Grid>
      )}
      <OverviewRows />
    </CoreOverviewProvider>
  );
}

/* ---- header ------------------------------------------------------------------------------------------------------ */

/** "Most of the fleet is healthy. 14 devices need attention, mostly for an out-of-date agent." from real counts. */
function Subtitle({ data, counts, syncCheck, now, emptyTitle, confirmed }: {
  data: OverviewData; counts: FleetCounts; syncCheck: SyncCheck; now: number; emptyTitle: string; confirmed: boolean;
}) {
  const intl = useIntl();
  const { devices, issues } = data;
  // Wiped devices are left out: they no longer report, so they are neither healthy nor offline.
  const shown = devices.length - counts.wiped;
  if (data.total > devices.length) return <FormattedMessage id="overview.partialFleet"
    defaultMessage="Showing status for {loaded, number} of {total, number} devices. Updated {time}."
    values={{ loaded: devices.length, total: data.total, time: <RelativeTime value={data.loadedAt} /> }} />;
  if (devices.length === 0) return <>{emptyTitle}</>;
  if (shown === 0) return <>Every enrolled device was wiped.</>;

  if (counts.attention === 0 && counts.offline === 0) {
    if (syncCheck === 'complete') return confirmed ? <>Every device is online and in sync.</> : <>{intl.formatMessage(messages.allOnline)}</>;
    if (syncCheck === 'pending') return <>Every device is online. Checking configuration sync</>;
    if (syncCheck === 'failed') return <>Every device is online. Configuration sync could not be checked.</>;
    return <>Every device is online. Configuration sync was only partly checked.</>;
  }

  // Without the check's answer nothing says the devices that are online are healthy.
  if (counts.offline > 0 && (syncCheck === 'pending' || syncCheck === 'failed')) {
    const m = syncCheck === 'pending' ? messages.offlineChecking : messages.offlineCheckFailed;
    return <>{intl.formatMessage(m, { count: counts.offline })}</>;
  }
  if (counts.attention === 0 && syncCheck === 'partial') return <>{intl.formatMessage(messages.offlinePartly, { count: counts.offline })}</>;

  const lead = counts.online * 2 > shown && (confirmed || devices.every((d) => d.configurationId == null))
    ? 'Most of the fleet is healthy. ' : '';
  if (counts.attention === 0) {
    return (
      <>
        {lead}
        <Num>{counts.offline}</Num> {plural(counts.offline, 'device is', 'devices are')} offline.
      </>
    );
  }
  const n = counts.attention;
  const reason = topReason(devices, issues, now);
  const why = reason ? `, ${reason.share === 'all' ? 'all' : 'mostly'} for ${reason.phrase}` : '';
  return (
    <>
      {lead}
      {syncCheck === 'partial' ? 'At least ' : null}
      <Num>{n}</Num> {plural(n, 'device needs', 'devices need')} attention{why}
      {counts.offline > 0 ? (
        <>
          , and <Num>{counts.offline}</Num> {plural(counts.offline, 'is', 'are')} offline
        </>
      ) : null}
      .
    </>
  );
}

/* ---- stats beside the fleet bar ---------------------------------------------------------------------------------- */

function syncLink(state: SyncFilter, label: ReactNode, config?: number) {
  const search = new URLSearchParams({ sync: state });
  if (config != null) search.set('config', String(config));
  return <Link key={state} className="v2-ov-statlink" to={`${paths.devices}?${search}`}>{label}</Link>;
}

function SyncStat({ summary, failed, at }: { summary: ConfigSyncSummary[] | null; failed: boolean; at: number | null }) {
  const intl = useIntl();
  if (!summary) {
    return (
      <StatCell
        label="Configuration in sync"
        value="—"
        notes={[failed ? { text: 'Could not be checked', tone: 'alert' } : { text: 'Checking' }]}
      />
    );
  }
  const t = summary.reduce(
    (a, s) => ({
      total: a.total + s.total,
      inSync: a.inSync + s.inSync,
      outOfSync: a.outOfSync + s.outOfSync,
      unsupported: a.unsupported + s.unsupported,
      neverSeen: a.neverSeen + s.neverSeen,
    }),
    { total: 0, inSync: 0, outOfSync: 0, unsupported: 0, neverSeen: 0 },
  );
  const notes: StatNote[] = [];
  // The last check failed: these are an earlier one's numbers, so nothing here says the fleet is in sync now.
  if (failed) notes.push({ text: intl.formatMessage(messages.fromLast) });
  if (t.outOfSync > 0) notes.push({ text: syncLink('OUT_OF_SYNC', `${t.outOfSync} out of sync`), tone: 'warn' });
  if (t.unsupported > 0) notes.push({ text: syncLink('UNSUPPORTED', `${t.unsupported} agent too old`), tone: 'warn' });
  if (t.neverSeen > 0) notes.push({ text: syncLink('NEVER_SEEN', `${t.neverSeen} not reported`) });
  if (t.total === 0) notes.push({ text: 'No device has a configuration' });
  else if (t.inSync === t.total) notes.push({ text: intl.formatMessage(messages.allInSync), tone: failed ? undefined : 'ok' });
  notes.push({ text: <FormattedMessage id="overview.sync.scope" defaultMessage="Assigned devices, including offline · {time}"
    values={{ time: <RelativeTime value={at} /> }} /> });
  return <StatCell label="Configuration in sync" value={syncLink('IN_SYNC', t.inSync)} of={`/${t.total}`} notes={notes} />;
}

/** While an agent rollout runs: devices updated in its current stage (Settings → Agent rollout has the controls). */
function RolloutStat({ rollout, update }: { rollout: ActiveRollout; update: UpdateStatus | null }) {
  const intl = useIntl();
  const canRollOut = usePermission(CORE_ACTION_ACCESS.rollout);
  const fleet = rollout.stage === 'fleet' ? rollout.progress.fleet : null;
  const c = fleet ?? rollout.progress.canary;
  // Stalled, nothing installs, so the reason replaces the stage and counts.
  const stalledOn = rolloutStalledOn(rollout, update);
  const notes: StatNote[] = [];
  if (stalledOn) {
    const text = intl.formatMessage(
      { id: 'overview.rollout.stalled', defaultMessage: 'Stalled: newer than the server ({server})' },
      { server: stalledOn },
    );
    notes.push({ text, tone: 'alert' });
  }
  else {
    notes.push({ text: fleet ? 'Rolling out to the fleet' : 'Canary devices first' });
    if (c.pending > 0) notes.push({ text: `${c.pending} installing`, tone: 'warn' });
    else if (c.outstanding > 0) notes.push({ text: `${c.outstanding} queued` });
    else if (c.ineligible > 0) notes.push({ text: `${c.ineligible} too old to update` });
  }
  return (
    <StatCell
      label={canRollOut ? (
        <Link to={SETTINGS_ROLLOUT} className="v2-ov-statlink">
          Agent {rollout.targetVersion} rollout
        </Link>
      ) : <FormattedMessage id="overview.rollout.version" defaultMessage="Agent {version} rollout" values={{ version: rollout.targetVersion }} />}
      value={c.updated}
      of={`/${Math.max(c.total - c.ineligible, 0)}`}
      notes={notes}
    />
  );
}

/* ---- Needs attention ---------------------------------------------------------------------------------------------- */

function NeedsAttention({
  now,
  loading,
  unknown,
  rows,
  issues,
  offline,
  syncCheck,
  partly,
  found,
  late,
  onShow,
  hasDevices,
  allWiped,
  limited,
  confirmed,
  scope,
  checkedAt,
  emptyTitle,
  onRetry,
}: {
  loading: boolean;
  unknown?: boolean;
  rows: DeviceView[];
  now: number;
  issues: Record<number, ConfigIssue>;
  offline: number;
  syncCheck: SyncCheck;
  /** The last check left some devices out. */
  partly: boolean;
  /** Online devices the check found a problem on. */
  found: number;
  /** Shown before the check had answered: what it finds is offered in the last line, not inserted among the rows. */
  late: boolean;
  onShow: () => void;
  hasDevices: boolean;
  /** Every enrolled device was wiped: none is online, so "All clear" would say the opposite. */
  allWiped: boolean;
  limited: boolean;
  confirmed: boolean;
  scope: number;
  checkedAt: number | null;
  emptyTitle: string;
  onRetry: () => void;
}) {
  const intl = useIntl();
  const { sending, sync } = useSyncNow();
  // Syncing and rolling out write to devices (ext/core/access.ts): a role without edit_devices opens the device.
  const canEdit = usePermission(CORE_ACTION_ACCESS.editDevices);
  const canRollOut = usePermission(CORE_ACTION_ACCESS.rollout);

  const listed = late ? rows.filter((d) => !isOnline(d.lastUpdate, now)) : rows;
  const shown = listed.slice(0, ATTENTION_ROWS);
  const items: AttentionItem[] = shown.map((d) => {
    const r = reasonFor(issues[d.id]);
    const to = paths.device(d.number);
    const name = d.description || d.number;
    let action: ReactNode;
    if (r.action === 'sync' && canEdit) {
      action = (
        <Button
          size="sm"
          pending={sending(d.number)}
          pendingLabel="Syncing"
          aria-label={`Sync now: ${name}`}
          onClick={() => void sync(d.number)}
        >
          Sync now
        </Button>
      );
    } else if (r.action === 'agent' && canRollOut) {
      action = (
        <ButtonLink size="sm" to={SETTINGS_ROLLOUT} aria-label={`Update agent: ${name}`}>
          Update agent
        </ButtonLink>
      );
    }
    return {
      key: d.id,
      device: (
        <DeviceIdentity
          variant="attention"
          to={to}
          name={name}
          number={d.number}
          kind={deriveDeviceKind({ kioskMode: d.kioskMode, name: d.description })}
        />
      ),
      reason: r.text,
      tone: r.tone,
      when: <RelativeTime value={d.lastUpdate} />,
      action,
    };
  });

  // Known to be fine, also when the answer came late: its tick then takes the place of the line about the check.
  const clear = items.length === 0 && syncCheck === 'complete' && found === 0;
  let body: ReactNode;
  if (loading) body = <SkeletonRows count={5} label="Loading devices that need attention" />;
  else if (unknown)
    body = (
      <EmptyState bare title="Not known">
        The devices couldn’t be loaded, so it isn’t known which need attention.
      </EmptyState>
    );
  else if (limited && items.length === 0)
    body = (
      <EmptyState bare title={intl.formatMessage({ id: 'overview.attention.sample', defaultMessage: 'Partial fleet coverage' })}>
        {found > 0 || scope === 0 || (late && !clear) ? null : syncCheck === 'complete' ? intl.formatMessage({ id: 'overview.attention.sampleNone',
          defaultMessage: 'No issues found on the online devices checked.' }) : intl.formatMessage(
          syncCheck === 'pending' ? messages.moreChecking : syncCheck === 'failed' ? messages.moreFailed : messages.morePartly)}
      </EmptyState>
    );
  else if (!hasDevices)
    body = (
      <EmptyState bare title={emptyTitle}>
        {intl.formatMessage({
          id: 'overview.attention.emptyFleet',
          defaultMessage: 'Devices with configuration issues show up here.',
        })}
      </EmptyState>
    );
  else if (allWiped)
    body = (
      <EmptyState bare title="No active devices">
        Every enrolled device was wiped.
      </EmptyState>
    );
  else if (items.length === 0 && offline > 0)
    body = (
      <EmptyState
        bare
        title={
          syncCheck === 'complete'
            ? intl.formatMessage({ id: 'overview.attention.noIssues', defaultMessage: 'No configuration issues on online devices' })
            : intl.formatMessage({ id: 'overview.attention.noKnownIssues', defaultMessage: 'No known configuration issues on online devices' })
        }
      >
        <Link to={`${paths.devices}?status=offline`}>
          {intl.formatMessage(
            { id: 'overview.attention.offlineCount', defaultMessage: '{count, plural, one {# device is offline} other {# devices are offline}}' },
            { count: offline },
          )}
        </Link>
      </EmptyState>
    );
  else if (items.length === 0)
    body = (
      <EmptyState
        bare
        icon={clear && confirmed ? <IconCheck /> : undefined}
        title={clear && confirmed ? 'All clear' : 'All online'}
      >
        {clear
          ? confirmed ? 'Every device is online and in sync.' : intl.formatMessage(messages.moreNone)
          : late
          ? intl.formatMessage(messages.allOnline)
          : syncCheck === 'pending'
            ? 'Every device is online. Checking configuration sync'
            : syncCheck === 'failed'
              ? 'Every device is online. Configuration sync could not be checked.'
              : 'Every device is online. Configuration sync was only partly checked.'}
      </EmptyState>
    );
  else body = <AttentionList aria-label="Devices that need attention" items={items} />;

  // What the list leaves out, on a line of its own: where the check's answer is offered when it comes late.
  let more: ReactNode = null;
  if (!loading && !unknown && hasDevices && !allWiped && !clear) {
    if (late && found > 0 && syncCheck !== 'failed')
      more = (
        <>
          <span>{intl.formatMessage(messages.moreFound, syncCheck === 'partial' ? { count: 2, shown: `${found}+` } : { count: found, shown: String(found) })}</span>
          <Button size="sm" onClick={onShow}>
            {intl.formatMessage(messages.show)}
          </Button>
        </>
      );
    else if (late || ((items.length > 0 || offline > 0) && (syncCheck === 'failed' || partly)))
      more = intl.formatMessage(
        syncCheck === 'pending'
          ? messages.moreChecking
          : syncCheck === 'failed'
            ? messages.moreFailed
            : syncCheck === 'partial'
              ? messages.morePartly
              : messages.moreNone,
      );
  }

  return (
    <Card padding="list" clip aria-labelledby="v2-ov-att" className="v2-ov-att">
      <CardHeader
        inset
        title="Needs attention"
        titleId="v2-ov-att"
        subtitle={!loading && !unknown && hasDevices ? (
          <FormattedMessage id="overview.attention.scope"
            defaultMessage="{count, plural, one {Among # online device} other {Among # online devices}}{limited, select, yes { in the loaded sample} other {}} · {time}"
            values={{ count: scope, limited: limited ? 'yes' : 'no', time: <RelativeTime value={checkedAt} /> }} />
        ) : null}
        actions={
          !loading && syncCheck !== 'pending' && rows.length > 0 ? (
            <CountMeta shown={shown.length} total={rows.length} to={`${paths.devices}?status=attention`} />
          ) : null
        }
      />
      {body}
      {!loading && !unknown && (syncCheck === 'partial' || syncCheck === 'failed') && (
        <div className="v2-ov-more">
          <Button size="sm" onClick={onRetry}><FormattedMessage id="overview.retryCheck" defaultMessage="Retry sync check" /></Button>
        </div>
      )}
      {more ? (
        <div className="v2-ov-more" role="status">
          {more}
        </div>
      ) : null}
    </Card>
  );
}

/* ---- By configuration ---------------------------------------------------------------------------------------------- */

interface ConfigRow {
  key: string;
  name: string;
  to?: string;
  count: number;
  segments: BarSegment[];
  note: ReactNode;
  tone: 'ok' | 'warn' | 'muted';
}

function ByConfiguration({
  devices,
  configurations,
  summary,
  summaryFailed,
  summaryAt,
  canSeeConfigs,
  emptyTitle,
  loading,
  unknown,
}: {
  devices: DeviceView[];
  configurations: Record<string, ConfigurationLookup>;
  summary: ConfigSyncSummary[] | null;
  summaryFailed: boolean;
  summaryAt: number | null;
  canSeeConfigs: boolean;
  emptyTitle: string;
  loading: boolean;
  unknown?: boolean;
}) {
  const intl = useIntl();
  const checking = !summary && !summaryFailed ? intl.formatMessage(messages.checking) : null;
  // Seeing a device doesn't grant access to the profile it uses. Restricted users can open the same devices here.
  const { user } = useAuth();
  const canOpenProfile = canSeeConfigs && user?.allConfigAvailable !== false;
  const rows = useMemo<ConfigRow[]>(() => {
    // Devices per configuration from the device list (the classic card); sync detail from the summary when loaded.
    const byId = new Map<number, number>();
    let none = 0;
    for (const d of devices) {
      if (d.configurationId == null) none++;
      else byId.set(d.configurationId, (byId.get(d.configurationId) ?? 0) + 1);
    }
    const sums = new Map<number, ConfigSyncSummary>((summary ?? []).map((s) => [s.configurationId, s]));
    const ids = new Set<number>(byId.keys());
    for (const s of sums.values()) if (s.total > 0) ids.add(s.configurationId);
    const out: ConfigRow[] = [...ids].map((id) => {
      const s = sums.get(id);
      const name = configurations[String(id)]?.name ?? `Configuration ${id}`;
      const to = canOpenProfile ? paths.configuration(id) : `${paths.devices}?config=${id}`;
      if (!s || s.total === 0) {
        return {
          key: String(id),
          name,
          to,
          count: byId.get(id) ?? 0,
          // The bar's place is kept while the summary is on its way.
          segments: checking ? [{ value: 1, tone: 'track' }] : [],
          note: checking ?? wipedOnlyLine(s) ?? (summary ? 'Sync not reported' : 'Sync status unavailable'),
          tone: 'muted',
        };
      }
      const parts = [syncLink('IN_SYNC', s.inSync === s.total ? intl.formatMessage(messages.allInSync) : `${s.inSync} in sync`, id)];
      if (s.deferred) parts.push(syncLink('DEFERRED', intl.formatMessage(
        { id: 'overview.sync.deferred', defaultMessage: 'including {count} with deferred settings' }, { count: s.deferred }), id));
      if (s.outOfSync) parts.push(syncLink('OUT_OF_SYNC', `${s.outOfSync} out of sync`, id));
      if (s.unsupported) parts.push(syncLink('UNSUPPORTED', `${s.unsupported} agent too old`, id));
      if (s.neverSeen) parts.push(syncLink('NEVER_SEEN', `${s.neverSeen} not reported`, id));
      const state = parts.flatMap((part, i) => i ? [' · ', part] : [part]);
      return {
        key: String(id),
        name,
        to,
        count: s.total,
        segments: [
          // The last check failed: what an earlier one said isn't shown as healthy now.
          { value: s.inSync, tone: summaryFailed ? 'idle' : 'ok' },
          { value: s.outOfSync + s.unsupported, tone: 'warn' },
          { value: s.neverSeen, tone: 'pending' },
        ],
        note: summaryFailed ? <FormattedMessage id="overview.byConfiguration.atLast" defaultMessage="{state} at the last check" values={{ state }} /> : state,
        tone: s.outOfSync || s.unsupported || s.deferred ? 'warn' : s.inSync === s.total && !summaryFailed ? 'ok' : 'muted',
      };
    });
    out.sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
    if (none > 0) {
      out.push({
        key: 'none',
        name: 'No configuration',
        count: none,
        segments: [{ value: none, tone: 'pending' }],
        note: `${none} ${plural(none, 'device has', 'devices have')} nothing assigned`,
        tone: 'muted',
      });
    }
    return out;
  }, [devices, configurations, summary, summaryFailed, checking, intl, canOpenProfile]);

  return (
    <Card aria-labelledby="v2-ov-cfg">
      <CardHeader
        spacing={8}
        title="By configuration"
        titleId="v2-ov-cfg"
        subtitle={summaryAt ? <FormattedMessage id="overview.sync.scope" defaultMessage="Assigned devices, including offline · {time}"
          values={{ time: <RelativeTime value={summaryAt} /> }} /> : null}
        actions={canSeeConfigs ? <Link to={paths.configurations}>Manage</Link> : null}
      />
      {loading ? (
        // The rows' own shape (name and count, bar, note), so the card keeps its height when they arrive.
        <div role="status">
          <span className="v2-visually-hidden">Loading configurations</span>
          <ul className="v2-ov-cfgs" aria-hidden="true">
            {[44, 56, 36].map((w) => (
              <li key={w} className="v2-ov-cfg">
                <div className="v2-ov-cfg__head">
                  <Skeleton width={`${w}%`} />
                  <Skeleton width="2ch" />
                </div>
                <Skeleton height="6px" radius="full" />
                <Skeleton width={`${w + 20}%`} />
              </li>
            ))}
          </ul>
        </div>
      ) : unknown ? (
        <EmptyState bare title="Not known">
          The devices couldn’t be loaded.
        </EmptyState>
      ) : rows.length === 0 ? (
        <EmptyState bare title={emptyTitle}>
          Devices are counted here by the configuration they use.
        </EmptyState>
      ) : (
        <ul className="v2-ov-cfgs">
          {rows.map((r) => (
            <li key={r.key} className="v2-ov-cfg">
              <div className="v2-ov-cfg__head">
                {r.to ? (
                  <Link to={r.to} className="v2-ov-cfg__name">
                    {r.name}
                  </Link>
                ) : (
                  <span className="v2-ov-cfg__name">{r.name}</span>
                )}
                <span className="v2-ov-cfg__count">{r.count}</span>
              </div>
              {r.segments.length > 0 ? <StackedBar segments={r.segments} /> : null}
              <span className={`v2-ov-cfg__note is-${r.tone}`}>{r.note}</span>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}

/* ---- Recent activity ---------------------------------------------------------------------------------------------- */

type ActivityFilter = 'all' | 'commands' | 'events';


const FILTERS: ReadonlyArray<{ value: ActivityFilter; label: string }> = [
  { value: 'all', label: 'All' },
  { value: 'commands', label: 'Commands' },
  { value: 'events', label: 'Device events' },
];

function RecentActivity({ data, unknown }: { data: OverviewData; unknown: boolean }) {
  const { activity, activityCoverage: coverage, appNames } = data;
  const [params, setParams] = useSearchParams();
  const feed = params.get('feed');
  const filter: ActivityFilter = feed === 'events' || feed === 'commands' ? feed : 'all';
  const setFilter = (value: ActivityFilter) => setParams((p) => {
    const next = new URLSearchParams(p);
    if (value === 'all') next.delete('feed');
    else next.set('feed', value);
    return next;
  }, { replace: true, preventScrollReset: true });
  const intl = useIntl();
  const rows = (activity ?? [])
    .filter((a) =>
      filter === 'all' ? true : filter === 'commands' ? a.ev.type === 'commandResult' : a.ev.type !== 'commandResult',
    )
    .slice(0, ACTIVITY_ROWS);
  const numbers = compactDeviceNumbers(rows.map((a) => a.device));
  const failed = coverage && coverage.failed > 0;
  const unavailable = failed && coverage.failed === coverage.devices;

  let body: ReactNode;
  if (unknown)
    body = (
      <EmptyState bare title="Not known">
        The devices couldn’t be loaded, so their recent activity isn’t known.
      </EmptyState>
    );
  else if (activity === null) body = <SkeletonRows count={6} compact label="Loading activity" />;
  else if (failed && rows.length === 0)
    body = <EmptyState bare title={unavailable
      ? intl.formatMessage({ id: 'overview.feed.failed', defaultMessage: 'Couldn’t load recent activity' })
      : intl.formatMessage({ id: 'overview.feed.partialEmpty', defaultMessage: 'No matches in the available events' })} />;
  else if (rows.length === 0)
    body = (
      <EmptyState bare title={filter === 'commands' ? 'No command results' : 'No recent events'}>
        {filter === 'commands'
          ? 'Results of commands run by the most recently seen devices show up here.'
          : 'Events from the most recently seen devices show up here.'}
      </EmptyState>
    );
  else
    body = (
      <ActivityList aria-label="Recent activity">
        {rows.map((a, i) => {
          const v = eventView(a.ev, appNames, a.commands, intl);
          const name = a.device.description?.trim();
          const number = a.device.number;
          const full = intl.formatMessage({ id: 'overview.feed.number', defaultMessage: 'Full device number for {device}' },
            { device: numbers[i] });
          return (
            <ActivityRow
              key={a.key}
              icon={v.icon}
              tone={v.tone}
              who={<>{name && name !== number ? <><bdi className="v2-ov-device-name">{name}</bdi>{' · '}</> : null}
                <bdi title={number}>{numbers[i]}</bdi></>}
              whoTo={commandActivityPath(number, a.ev) ?? `${paths.device(number)}?tab=activity&activity=events&event=${a.ev.id}`}
              what={v.what}
              detail={v.detail}
              when={<span className="v2-ov-feed-time">
                <Popover label={full} align="end" trigger={<IconButton label={full} size="xs"><IconCopy size={14} /></IconButton>}>
                  <CopyText value={number} aria-label={full} />
                </Popover>
                <RelativeTime value={a.ev.ts} />
              </span>}
            />
          );
        })}
      </ActivityList>
    );

  return (
    <Card padding="list" clip aria-labelledby="v2-ov-act">
      <CardHeader
        inset
        title="Recent activity"
        titleId="v2-ov-act"
        subtitle={!unknown && coverage && coverage.devices > 0 ? (
          <FormattedMessage id="overview.feed.coverage"
            defaultMessage="{ok} of {total} recently seen devices checked · up to {kept} events before filtering · showing {shown} · {time}"
            values={{ ok: coverage.devices - coverage.failed, total: coverage.devices, kept: ACTIVITY_KEEP,
              shown: rows.length, time: <RelativeTime value={coverage.at} /> }} />
        ) : null}
        actions={<Segmented size="sm" aria-label="Filter activity" options={FILTERS} value={filter} onChange={setFilter} />}
      />
      {failed && !unknown && (
        <div className="v2-ov-more" role="status">
          <span><FormattedMessage id="overview.feed.missing"
            defaultMessage="{count, plural, one {Events unavailable for # device.} other {Events unavailable for # devices.}}"
            values={{ count: coverage.failed }} /></span>
          <Button size="sm" onClick={data.retryActivity} pending={coverage.retrying}>
            <FormattedMessage id="overview.feed.retry" defaultMessage="Retry missing activity" />
          </Button>
        </div>
      )}
      {body}
    </Card>
  );
}

