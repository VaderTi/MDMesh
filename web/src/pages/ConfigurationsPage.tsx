import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { FormattedMessage, useIntl } from 'react-intl';
import { Link, useLocation, useNavigate } from 'react-router';
import {
  configReachMessages,
  getConfigurationAppSummary,
  getConfigurations,
  type ConfigurationAppSummary,
  type Configuration,
} from '../api/configurations';
import { getSyncSummary, type ConfigSyncSummary } from '../api/configSync';
import { apiErrorText } from '../api/errorText';
import { countUnassignedDevices } from '../api/devices';
import { hasDefaultPin, hasLegacyPin, hasNoPin, isLocked } from '../data/configurationRules';
import {
  Badge,
  Button,
  Card,
  EmptyState,
  ErrorState,
  IconConfigurations,
  IconCopy,
  IconLockSmall,
  IconPencil,
  IconPlus,
  IconSearch,
  IconTrash,
  Menu,
  PageHeader,
  SearchInput,
  Segmented,
  Skeleton,
  StackedBar,
  Grid,
  GridCell,
  MetaGrid,
  ButtonLink,
  type MenuEntry,
} from '../ui';
import { CORE_ACTION_ACCESS } from '../ext/core/access';
import { usePermission } from '../ext/permissions';
import { paths } from '../routes';
import { cx } from '../ui/cx';
import { DASH } from '../ui/format';
import { useRefocusAfterRemove } from '../ui/useRefocusAfterRemove';
import { CopyConfigModal, DeleteConfigModal, NewConfigChooser } from './configurations/modals';
import { devicesBlockingDelete, syncLine } from './configurations/sync';
import type { ConfigWatch } from './configurations/watch';
import './ConfigurationsPage.css';

/** Custom: made on this server (by any admin), as opposed to the built-in templates the server seeds. */
type Show = 'all' | 'custom' | 'builtin';

const POLL_MS = 10_000;
const byName = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

/** Configurations list. Classic: pages/ConfigurationsPage.tsx. */
export function ConfigurationsPage() {
  const intl = useIntl();
  const navigate = useNavigate();
  const location = useLocation();
  const [configs, setConfigs] = useState<Configuration[] | null>(null);
  /** Why the list didn't load ('' without a reason); null when it did. */
  const [error, setError] = useState<string | null>(null);
  const [appSummaries, setAppSummaries] = useState<Map<number, ConfigurationAppSummary> | null>(null);
  const [sync, setSync] = useState<Record<number, ConfigSyncSummary>>({});
  const [syncFailed, setSyncFailed] = useState(false);
  const [syncLoaded, setSyncLoaded] = useState(false);
  const [unassigned, setUnassigned] = useState<number | null>();
  const [q, setQ] = useState('');
  const [show, setShow] = useState<Show>('all');
  const [chooserOpen, setChooserOpen] = useState(false);
  const [copyOf, setCopyOf] = useState<Configuration | null>(null);
  const [deleting, setDeleting] = useState<Configuration | null>(null);
  // After a delete, focus goes to the next card rather than falling to the page with the deleted card's "…".
  const deleteFocus = useRefocusAfterRemove();
  // Creating needs add_config; duplicating and deleting copy_config (ext/core/access.ts). Opening one needs neither.
  const canAdd = usePermission(CORE_ACTION_ACCESS.addConfig);
  const canCopy = usePermission(CORE_ACTION_ACCESS.copyConfig);
  const canAssign = usePermission(CORE_ACTION_ACCESS.editDevices) && !!configs?.length && error === null;
  // Set by the editor after a save (location state), so the list follows that configuration's devices catching up.
  const [watch, setWatch] = useState<ConfigWatch | null>(() => {
    const w = (location.state as { watch?: ConfigWatch } | null)?.watch;
    return w && Date.now() < w.until ? w : null;
  });
  // The card just saved settles into place once as the list first shows it, and its sync bar glides as its devices
  // report, the last one too (the poll that sees them all in sync also ends the watch).
  const [savedId] = useState(watch?.id ?? null);
  const [settled, setSettled] = useState(false);

  const applySync = (rows: ConfigSyncSummary[]) => setSync(Object.fromEntries(rows.map((r) => [r.configurationId, r])));

  const [revision, setRevision] = useState(0);
  const reload = () => setRevision((n) => n + 1);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setError(null);
    setUnassigned(undefined);
    countUnassignedDevices(signal)
      .catch(() => null)
      .then((count) => {
        if (!signal.aborted) setUnassigned(count);
      });

    // A card needs only the two summaries. Keep the editor's full app matrix off the list, even on retry.
    getConfigurations(signal).then(
      (list) => {
        if (signal.aborted) return;
        setConfigs(list);
        if (!list.length) return;
        setAppSummaries(null);
        getConfigurationAppSummary(signal)
          .then((rows) => new Map(rows.map((row) => [row.configurationId, row])))
          .catch(() => new Map<number, ConfigurationAppSummary>())
          .then((byId) => {
            if (signal.aborted) return;
            // A concurrent edit can change the main version between the two reads.
            for (const c of list) {
              if (c.id != null && (byId.get(c.id)?.mainAppId ?? null) !== (c.mainAppId ?? null)) byId.delete(c.id);
            }
            setAppSummaries(byId);
          });
        getSyncSummary(signal)
          .then((rows) => {
            if (signal.aborted) return;
            applySync(rows);
            setSyncFailed(false);
          })
          .catch(() => {
            if (!signal.aborted) setSyncFailed(true);
          })
          .finally(() => {
            if (!signal.aborted) setSyncLoaded(true);
          });
      },
      (e) => {
        if (signal.aborted) return;
        setConfigs((prev) => prev ?? []);
        setError(apiErrorText(e));
      },
    );
    return () => controller.abort();
  }, [revision]);

  const missingApps = appSummaries && configs?.some((c) => c.id != null && !appSummaries.has(c.id));

  // A save returns before devices have applied the new desired state, so poll the saved configuration's sync
  // summary for a short window: stop once its devices catch up or after two minutes (powered-off devices stay out
  // of sync). Self-scheduling: the next tick is armed only after the current one finishes; stops on leave.
  useEffect(() => {
    if (!watch) return;
    let on = true;
    let t: ReturnType<typeof setTimeout>;
    const poll = async () => {
      const rows = await getSyncSummary().catch(() => null);
      if (!on) return;
      if (rows) applySync(rows);
      const row = rows?.find((r) => r.configurationId === watch.id);
      if ((rows && !row?.outOfSync) || Date.now() >= watch.until) {
        setWatch(null);
        return;
      }
      t = setTimeout(() => void poll(), POLL_MS);
    };
    t = setTimeout(() => void poll(), POLL_MS);
    return () => {
      on = false;
      clearTimeout(t);
    };
  }, [watch]);

  const counts = useMemo(() => {
    const all = configs ?? [];
    const builtin = all.filter(isLocked).length;
    return { all: all.length, builtin, custom: all.length - builtin };
  }, [configs]);
  // Filtering by kind only helps when there are both: with one kind empty the filter is hidden, and shows everything.
  const bothKinds = counts.builtin > 0 && counts.custom > 0;
  const kind: Show = bothKinds ? show : 'all';

  // Custom configurations first, the most used first, then the built-in templates; equal counts by name.
  const shown = useMemo(() => {
    const needle = q.trim().toLowerCase();
    const used = (c: Configuration) => (c.id != null ? (sync[c.id]?.total ?? 0) : 0);
    return (configs ?? [])
      .filter((c) => (kind === 'all' ? true : kind === 'builtin' ? isLocked(c) : !isLocked(c)))
      .filter((c) => !needle || `${c.name} ${c.description ?? ''}`.toLowerCase().includes(needle))
      .sort((a, b) => Number(isLocked(a)) - Number(isLocked(b)) || used(b) - used(a) || byName.compare(a.name, b.name));
  }, [configs, q, kind, sync]);

  const templates = useMemo(() => (configs ?? []).filter(isLocked), [configs]);
  // With no template the chooser would offer one option (Blank): create directly instead (K7).
  const chooses = templates.length > 0;
  const newConfig = () => (chooses ? setChooserOpen(true) : navigate(paths.configuration('new')));
  const newLabel = 'New configuration';
  // Whether there are templates (and so the chooser) is known once the list is in: until then New configuration
  // waits. After a failed load it opens a blank one, as nothing else can be offered.
  const listing = configs === null && error === null;

  // The cards land once, in their final order: they wait for the device counts they sort by, for 2s at most.
  const listed = configs !== null;
  const [waitedForCounts, setWaitedForCounts] = useState(false);
  useEffect(() => {
    if (!listed) return;
    const t = window.setTimeout(() => setWaitedForCounts(true), 2000);
    return () => window.clearTimeout(t);
  }, [listed]);

  let body: ReactNode = null;
  if (configs === null || (configs.length > 0 && !syncLoaded && !waitedForCounts)) {
    body = error !== null ? null : (
      <div role="status">
        <span className="v2-visually-hidden">Loading configurations</span>
        <Grid stretch aria-hidden="true" className="v2-configs__grid">
          {[0, 1, 2].map((i) => (
            <GridCell span={4} key={i}>
              <ConfigCardSkeleton />
            </GridCell>
          ))}
        </Grid>
      </div>
    );
  } else if (configs.length === 0) {
    body = error !== null ? null : (
      <Card>
        <EmptyState
          icon={<IconConfigurations />}
          title="No configurations yet"
          action={
            canAdd ? (
              <Button variant="primary" icon={<IconPlus />} onClick={newConfig}>
                {newLabel}
              </Button>
            ) : undefined
          }
        >
          {canAdd ? 'Create one to set the apps and rules your devices follow.' : undefined}
        </EmptyState>
      </Card>
    );
  } else {
    body =
      shown.length === 0 ? (
        <Card>
          <EmptyState
            bare
            icon={<IconSearch />}
            title="No configurations match"
            action={
              <Button
                size="sm"
                onClick={() => {
                  setQ('');
                  setShow('all');
                }}
              >
                Show all configurations
              </Button>
            }
          >
            Try another name or description.
          </EmptyState>
        </Card>
      ) : (
        // Cards on the page grid, three to a row on wide screens; each row's cards end level (comparable content).
        <Grid as="ul" stretch aria-label="Configurations" className="v2-configs__grid">
          {shown.map((c) => (
            <GridCell as="li" span={4} key={c.id ?? c.name}>
              <ConfigCard
                c={c}
                summary={appSummaries && c.id != null ? appSummaries.get(c.id) ?? null : undefined}
                sync={c.id != null ? sync[c.id] : undefined}
                syncFailed={syncFailed}
                syncLoaded={syncLoaded}
                watched={c.id != null && c.id === savedId}
                settle={c.id != null && c.id === savedId && !settled}
                onSettled={() => setSettled(true)}
                onCopy={canCopy ? () => setCopyOf(c) : undefined}
                onDelete={
                  canCopy
                    ? () => {
                        deleteFocus.remember();
                        setDeleting(c);
                      }
                    : undefined
                }
              />
            </GridCell>
          ))}
        </Grid>
      );
  }

  return (
    <>
      <PageHeader
        title="Configurations"
        subtitle={intl.formatMessage(configReachMessages.listSubtitle)}
        subtitleMaxCh={72}
        actions={
          canAdd ? (
            <Button variant="primary" size="lg" icon={<IconPlus />} onClick={newConfig} disabled={listing}>
              {newLabel}
            </Button>
          ) : undefined
        }
      />

      {/* Errors sit under the header, before the toolbar, as on Devices. */}
      {error !== null ? <ErrorState thing="configurations" detail={error || undefined} onRetry={reload} /> : null}
      {missingApps && error === null ? (
        <ErrorState
          thing={intl.formatMessage({ id: 'configuration.list.appSummary', defaultMessage: 'all app counts and main apps' })}
          onRetry={reload}
        />
      ) : null}

      <div className="v2-configs-toolbar">
        <SearchInput
          className="v2-configs-toolbar__search"
          value={q}
          onChange={setQ}
          placeholder="Search configurations"
          aria-label="Search configurations"
        />
        {/* Shown while the list loads (counts unknown), as most servers have both kinds. */}
        {bothKinds || configs === null ? (
          <Segmented<Show>
            aria-label="Show"
            value={show}
            onChange={setShow}
            options={[
              { value: 'all', label: 'All', count: configs ? counts.all : DASH },
              { value: 'custom', label: 'Custom', count: configs ? counts.custom : DASH },
              { value: 'builtin', label: 'Built-in', count: configs ? counts.builtin : DASH },
            ]}
          />
        ) : null}
        <span className="v2-configs-toolbar__spacer" />
        {unassigned === null ? (
          <span role="status">
            <FormattedMessage id="configuration.list.countUnavailable" defaultMessage="Unassigned device count unavailable" />
          </span>
        ) : unassigned ? (
          <Link className="v2-configs-toolbar__unassigned" to={`${paths.devices}?config=none`}>
            <span aria-hidden="true" className="v2-configs-toolbar__ring" />
            <FormattedMessage
              id="configuration.list.unassigned"
              defaultMessage="{count, plural, one {# device has no configuration} other {# devices have no configuration}} · {action, select, assign {Assign} other {View}}"
              values={{ count: unassigned, action: canAssign ? 'assign' : 'view' }}
            />
          </Link>
        ) : null}
      </div>

      {body}

      <NewConfigChooser
        open={chooserOpen}
        templates={templates}
        onClose={() => setChooserOpen(false)}
        onPick={(base) => {
          setChooserOpen(false);
          navigate(base?.id != null ? `${paths.configuration('new')}?from=${base.id}` : paths.configuration('new'));
        }}
      />
      <CopyConfigModal
        source={copyOf}
        onClose={() => setCopyOf(null)}
        onDone={(_name, id) => {
          setCopyOf(null);
          // Open the copy ("Duplicate to edit"), or show it in the list when its id could not be found.
          if (id != null) navigate(paths.configuration(id));
          else reload();
        }}
      />
      <DeleteConfigModal
        target={deleting}
        deviceCount={devicesBlockingDelete(deleting?.id != null ? sync[deleting.id] : undefined)}
        wipedCount={deleting?.id != null ? sync[deleting.id]?.wiped : undefined}
        onClose={() => {
          // Cancelled: the card stays.
          deleteFocus.forget();
          setDeleting(null);
        }}
        onDeleted={() => {
          setDeleting(null);
          reload();
        }}
      />
    </>
  );
}

/** Name (the card's link), its tags, and the description in full. */
function ConfigIdentity({ c }: { c: Configuration }) {
  const locked = isLocked(c);
  const description = c.description ? String(c.description) : '';
  return (
    <div className="v2-configs-id">
      <div className="v2-configs-id__line">
        <Link to={paths.configuration(c.id ?? '')} className="v2-configs-id__name">
          {c.name}
        </Link>
        {locked ? (
          <Badge tone="neutral" icon={<IconLockSmall />}>
            Built-in
          </Badge>
        ) : null}
        {c.kioskMode ? <Badge>Kiosk</Badge> : null}
        {/* Each warning says what to do in its own words: a tooltip never shows on a phone. */}
        {hasDefaultPin(c) ? <Badge tone="warn">Default PIN: change it</Badge> : null}
        {hasNoPin(c) ? <Badge tone="warn">No PIN: set one</Badge> : null}
        {hasLegacyPin(c) ? <Badge tone="warn">Old PIN: set a new one</Badge> : null}
      </div>
      {description ? (
        <span className="v2-configs-id__desc">{description}</span>
      ) : null}
    </div>
  );
}

function mainAppLabel(summary: ConfigurationAppSummary | null | undefined) {
  const name = summary?.mainAppName ?? summary?.mainAppPkg;
  if (!name) return DASH;
  return summary?.mainAppVersion ? `${name} ${summary.mainAppVersion}` : name;
}

/** The sync bar and its line: how many of the configuration's devices run it. */
function SyncCell({ row, failed, loaded, grow }: { row?: ConfigSyncSummary; failed: boolean; loaded: boolean; grow?: boolean }) {
  if (!loaded) return <Skeleton width="60%" />;
  const line = syncLine(row, failed);
  return (
    <div className="v2-configs-sync">
      {/* Nothing to show while no device uses it: no empty track. */}
      {line.segments.length > 0 ? <StackedBar segments={line.segments} track grow={grow} /> : null}
      <span className={`v2-configs-sync__text is-${line.tone}`}>{line.text}</span>
    </div>
  );
}

/**
 * The card's "…" menu: only what its footer doesn't show (one place per surface), so for now Delete, kept out of
 * reach of a stray click and the home for the card's later actions. None for a built-in or a role without
 * copy_config.
 */
function RowMenu({ c, onDelete }: { c: Configuration; onDelete?: () => void }) {
  if (isLocked(c) || !onDelete) return null;
  const menu: MenuEntry[] = [
    { key: 'delete', label: 'Delete', textValue: 'Delete', icon: <IconTrash />, danger: true, onSelect: onDelete },
  ];
  return <Menu items={menu} label={`More for ${c.name}`} iconSize="xs" align="end" />;
}

/** A card's facts, named the same while it loads. */
const FACTS = { main: 'Main app', apps: 'Apps', devices: 'Devices' };

/** A configuration card's shape (name, description, facts, sync bar, buttons) while the list loads. */
function ConfigCardSkeleton() {
  const fact = (key: string, label: string, width: string) => ({ key, label, value: <Skeleton width={width} /> });
  return (
    <Card className="v2-configs-card">
      <div className="v2-configs-id">
        <Skeleton width="50%" />
        <Skeleton width="85%" />
      </div>
      <MetaGrid
        boxed
        className="v2-configs-card__meta"
        columns="minmax(0, 1.6fr) repeat(2, minmax(0, 1fr))"
        cells={[fact('main', FACTS.main, '70%'), fact('apps', FACTS.apps, '2ch'), fact('devices', FACTS.devices, '2ch')]}
      />
      <div className="v2-configs-sync">
        <Skeleton height="6px" radius="full" />
        <Skeleton width="45%" />
      </div>
      <div className="v2-configs-card__foot">
        <Skeleton width="4em" height="control" />
        <Skeleton width="6em" height="control" />
      </div>
    </Card>
  );
}

/**
 * One configuration as a card: name, tags and description with its "…" menu (Delete); main app, apps and devices;
 * the sync bar; and its actions (Edit or View, Duplicate).
 */
function ConfigCard({
  c,
  summary,
  sync,
  syncFailed,
  syncLoaded,
  onCopy,
  onDelete,
  watched,
  settle,
  onSettled,
}: {
  c: Configuration;
  /** undefined = loading, null = failed. */
  summary: ConfigurationAppSummary | null | undefined;
  sync?: ConfigSyncSummary;
  syncFailed: boolean;
  syncLoaded: boolean;
  /** Duplicate and Delete, left out for a role without copy_config. */
  onCopy?: () => void;
  onDelete?: () => void;
  /** Just saved: its sync bar glides as its devices report. */
  watched?: boolean;
  /** Just saved and back on the list: the card settles into place once. */
  settle?: boolean;
  onSettled?: () => void;
}) {
  const locked = isLocked(c);
  const to = paths.configuration(c.id ?? '');
  const devices = sync?.total ?? (syncFailed ? '—' : syncLoaded ? 0 : undefined);
  return (
    <Card
      as="article"
      aria-label={c.name}
      className={cx('v2-configs-card', settle && 'v2-configs-card--settle')}
      onAnimationEnd={settle ? (e) => e.target === e.currentTarget && onSettled?.() : undefined}
    >
      <div className="v2-configs-card__top">
        <ConfigIdentity c={c} />
        <RowMenu c={c} onDelete={onDelete} />
      </div>
      <MetaGrid
        boxed
        className="v2-configs-card__meta"
        columns="minmax(0, 1.6fr) repeat(2, minmax(0, 1fr))"
        cells={[
          { key: 'main', label: FACTS.main, value: <span className="v2-configs-main">{mainAppLabel(summary)}</span> },
          {
            key: 'apps',
            label: FACTS.apps,
            value: summary === undefined ? <Skeleton width="2ch" /> : summary?.assignedCount ?? DASH,
          },
          { key: 'devices', label: FACTS.devices, value: devices === undefined ? <Skeleton width="2ch" /> : devices },
        ]}
      />
      <SyncCell row={sync} failed={syncFailed} loaded={syncLoaded} grow={watched} />
      <div className="v2-configs-card__foot">
        <ButtonLink to={to} size="sm" icon={locked ? undefined : <IconPencil />}>
          {locked ? 'View' : 'Edit'}
        </ButtonLink>
        {c.id != null && (sync?.total ?? 0) > 0 && (
          <ButtonLink to={`${paths.devices}?config=${c.id}`} size="sm">
            <FormattedMessage id="configuration.sync.viewDevices" defaultMessage="Device status" />
          </ButtonLink>
        )}
        {onCopy ? (
          <Button size="sm" icon={<IconCopy />} onClick={onCopy}>
            {locked ? 'Duplicate to edit' : 'Duplicate'}
          </Button>
        ) : null}
      </div>
    </Card>
  );
}
