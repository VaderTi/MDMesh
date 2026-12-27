import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { FormattedMessage, defineMessages, useIntl, type NoMessageValues } from 'react-intl';
import { listConfigurationNames, listConfigurations, type ConfigurationSummary } from '../api/configurations';
import type { DeviceView, SyncFilter } from '../api/devices';
import {
  LOAD_DEVICES_FAILED, UNASSIGNED_UNAVAILABLE, sameDeviceScope, useDeviceRefresh, useDevices, type DeviceFilters,
} from '../data/useDevices';
import { useDeviceListReturn } from '../data/deviceListReturn';
import { field, readStorage, useSavedView } from '../data/useSavedView';
import { CORE_ACTION_ACCESS, CORE_PAGE_ACCESS } from '../ext/core/access';
import { useDeviceTotal } from '../ext/core/DeviceCountBadge';
import { withCoreDevicesParts } from '../ext/core/lists';
import { ORDER } from '../ext/core/order';
import {
  BulkActions,
  useBulkActions,
  useDeviceActionHelpers,
  useListColumns,
  useRowMenu,
  type PlacedColumn,
} from '../ext/hosts/lists';
import { useCurrentUser, usePermission } from '../ext/permissions';
import { DASH, orDash } from '../ui/format';
import { paths } from '../routes';
import {
  BulkSelectionBar,
  Button,
  ButtonLink,
  Callout,
  Card,
  ErrorState,
  Field,
  IconFilter,
  Input,
  Popover,
  Select,
  SkeletonRows,
  Tooltip,
  Checkbox,
  Chip,
  ConfigSync,
  DEVICE_KIND_LABEL,
  DeviceIdentity,
  EmptyState,
  IconButton,
  IconCards,
  IconCrossSmall,
  IconDevices,
  IconPlus,
  IconSync,
  IconTable,
  IconWarning,
  Menu,
  Notice,
  PageHeader,
  Pagination,
  PresenceStatus,
  RelativeTime,
  SearchInput,
  Segmented,
  Table,
  cx,
  deriveDeviceKind,
  useMediaQuery,
  useStickyValue,
  type DeviceKind,
  type SortDir,
  type TableProps,
  isRowClick,
  noShiftSelect,
  shiftOf,
  shiftSpace,
} from '../ui';
import { ChangeConfigurationModal, DeleteDevicesModal, RunActionModal } from '../ui/BulkModals';
import { BulkQueueSummary, type BulkReceipt } from '../ui/BulkQueueSummary';
import { revealAndFocus } from '../ui/scrollToProblem';
import { ISSUE_ORDER, ISSUE_REASON, checkedCount, countFleet, issueKind, type IssueKind, type Presence } from '../data/fleetHealth';
import { useSyncNow } from '../data/useSyncNow';
import { useFleetSync } from '../data/useFleetSync';
import { useLanding } from '../data/useLanding';
import { ISSUE_CHIP, syncKind, syncLabel, waitsForCheckIn } from './devicesStatus';
import './DevicesPage.css';
import { apiErrorText, asSentence } from '../api/errorText';

type View = 'table' | 'cards';
type StatusFilter = 'all' | Presence;
type SortKey = 'attention' | 'lastSeen' | 'name' | 'config' | 'android';
interface Sort {
  /** One of core's keys, or an extension column's (table view only). */
  key: SortKey | string;
  dir: SortDir;
}

/** Written, unscoped, by consoles up to 0.6: the first user with nothing saved takes them (useSavedView). */
const OLD_VIEW_KEY = 'mdmesh-v2-devices-view';
const OLD_PAGE_SIZE_KEY = 'mdmesh-v2-devices-page-size';
const OLD_KEYS = [OLD_VIEW_KEY, OLD_PAGE_SIZE_KEY];
const TABLE_PAGE_SIZES = [10, 50, 100] as const;
/** Cards page: 12 fills 2-, 3- and 4-column grids evenly (shows 9 at 3 columns). */
const CARDS_PAGE_SIZE = 12;
/** Below this the table becomes cards and the switch hides. */
const NARROW_QUERY = '(max-width: 900px)';

const SORT_DEFAULT_DIR: Record<SortKey, SortDir> = {
  attention: 'ascending',
  lastSeen: 'descending',
  name: 'ascending',
  config: 'ascending',
  android: 'descending',
};
const SORT_LABEL: Record<SortKey, string> = {
  attention: 'Needs attention first',
  lastSeen: 'Last seen',
  name: 'Name',
  config: 'Configuration',
  android: 'Android version',
};
/** The Sort picker's value for a sort it doesn't list (a reversed column, an extension column). */
const CURRENT_SORT = '';
const SYNC_FILTERS = defineMessages({
  IN_SYNC: { id: 'devices.filter.inSync', defaultMessage: 'In sync' },
  OUT_OF_SYNC: { id: 'devices.filter.outOfSync', defaultMessage: 'Out of sync' },
  UNSUPPORTED: { id: 'devices.filter.unsupported', defaultMessage: 'Agent too old' },
  NEVER_SEEN: { id: 'devices.filter.neverSeen', defaultMessage: 'Not reported' },
  DEFERRED: { id: 'devices.filter.deferred', defaultMessage: 'Deferred settings' },
});
const syncFilterOf = (value: string | null) =>
  value && Object.prototype.hasOwnProperty.call(SYNC_FILTERS, value) ? value as SyncFilter : undefined;
const messages = defineMessages<{
  reversed: { sort: string };
  otherColumn: NoMessageValues;
  filtersOn: { count: number };
  sortedBy: { sort: string };
  checking: NoMessageValues;
  checkFailed: NoMessageValues;
  noneNeedAttention: NoMessageValues;
  notAllChecked: NoMessageValues;
  nameUnknown: { name: string };
  nameAtLeast: { name: string; count: number };
  show: NoMessageValues;
  stateChecking: NoMessageValues;
  stateNotChecked: NoMessageValues;
}>({
  reversed: { id: 'devices.sort.reversed', defaultMessage: '{sort}, reversed' },
  otherColumn: { id: 'devices.sort.otherColumn', defaultMessage: 'Another column' },
  filtersOn: { id: 'devices.filter.on', defaultMessage: '{count} on' },
  sortedBy: { id: 'devices.filter.sortedBy', defaultMessage: 'sorted by {sort}' },
  checking: { id: 'devices.check.pending', defaultMessage: 'Checking which need attention' },
  checkFailed: { id: 'devices.check.failed', defaultMessage: 'Couldn’t check which need attention' },
  noneNeedAttention: { id: 'devices.check.none', defaultMessage: 'None need attention' },
  notAllChecked: { id: 'devices.check.partial', defaultMessage: 'Not all devices were checked' },
  nameUnknown: { id: 'devices.filter.notKnown', defaultMessage: '{name}, not known' },
  nameAtLeast: { id: 'devices.filter.atLeast', defaultMessage: '{name}, at least {count}' },
  show: { id: 'devices.check.show', defaultMessage: 'Show' },
  stateChecking: { id: 'devices.state.checking', defaultMessage: 'Checking' },
  stateNotChecked: { id: 'devices.state.notChecked', defaultMessage: 'Not checked' },
});
/** Table and cards: needs attention first, then the most recently seen. */
const DEFAULT_SORT: Sort = { key: 'attention', dir: SORT_DEFAULT_DIR.attention };
const PRESENCE_RANK: Record<Presence, number> = { attention: 0, online: 1, offline: 2, wiped: 3 };
const isCoreSort = (key: string): key is SortKey => Object.prototype.hasOwnProperty.call(SORT_LABEL, key);

/** What Devices saves (data/useSavedView.ts). `sort` null is the default; an extension column's key is checked at use. */
interface DevicesLook {
  sort: Sort | null;
  view: View;
  pageSize: number;
}
function parseLook(raw: unknown): DevicesLook {
  const stored = raw ?? { view: readStorage(OLD_VIEW_KEY), pageSize: Number(readStorage(OLD_PAGE_SIZE_KEY)) };
  const sort = field(stored, 'sort');
  const key = field(sort, 'key');
  const dir = field(sort, 'dir');
  const view = field(stored, 'view');
  const pageSize = field(stored, 'pageSize');
  return {
    sort: typeof key === 'string' && key !== '' && (dir === 'ascending' || dir === 'descending') ? { key, dir } : null,
    view: view === 'cards' ? 'cards' : 'table',
    pageSize: (TABLE_PAGE_SIZES as readonly unknown[]).includes(pageSize) ? (pageSize as number) : TABLE_PAGE_SIZES[0],
  };
}

const deviceName = (d: DeviceView) => d.description?.trim() || d.number;
const compareText = (a: string, b: string) => a.localeCompare(b, undefined, { numeric: true, sensitivity: 'base' });
const errText = apiErrorText;

/** Interactive descendants handle their own clicks; a click elsewhere on a row or card opens (or selects) it. */

/** Devices, table and cards. Classic: pages/DevicesPage.tsx. */
export function DevicesPage() {
  const intl = useIntl();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const { origin, memory, location } = useDeviceListReturn();
  const restore = useRef(origin);
  const sidebarTotal = useDeviceTotal();
  // Sync now and Enroll write to devices (ext/core/access.ts); the row and bulk actions say so themselves
  // (ext/core/lists.tsx). A role without edit_devices gets the list to read.
  const canEdit = usePermission(CORE_ACTION_ACCESS.editDevices);
  const canRollOut = usePermission(CORE_ACTION_ACCESS.rollout);
  const canSeeConfigs = usePermission(CORE_PAGE_ACCESS.configurations);
  const allDevices = useCurrentUser()?.allDevices;
  const extensionColumns = useListColumns('devices');
  const bulkActions = useBulkActions();

  // The sort, view and page size this user left the page with.
  const [look, saveLook] = useSavedView('devices', parseLook, OLD_KEYS);

  // ---- view: URL ?view=cards wins, then the saved choice; narrow screens always get cards ----
  const narrow = useMediaQuery(NARROW_QUERY);
  const urlView = params.get('view');
  const chosenView: View = urlView === 'cards' || urlView === 'table' ? urlView : look.view;
  const view: View = narrow ? 'cards' : chosenView;
  const setView = (v: View) => {
    saveLook({ view: v });
    setParams(
      (p) => {
        const next = new URLSearchParams(p);
        if (v === 'cards') next.set('view', 'cards');
        else next.delete('view');
        return next;
      },
      { replace: true },
    );
  };

  // ---- filters ----
  const [q, setQ] = useState(origin?.q ?? '');
  // ?status=online|attention|offline|wiped; the Overview legend (and its wiped count) links here with it.
  const urlStatus = params.get('status');
  const status: StatusFilter =
    urlStatus === 'online' || urlStatus === 'attention' || urlStatus === 'offline' || urlStatus === 'wiped'
      ? urlStatus
      : 'all';
  const setStatus = (v: StatusFilter) =>
    setParams(
      (p) => {
        const next = new URLSearchParams(p);
        if (v === 'all') next.delete('status');
        else next.set('status', v);
        return next;
      },
      { replace: true },
    );
  const [issue, setIssue] = useState<IssueKind | null>(origin?.issue ?? null);
  const [type, setType] = useState<'all' | DeviceKind>(origin?.type ?? 'all');
  const [android, setAndroid] = useState(origin?.android ?? 'all');
  const [minimum, setMinimum] = useState(origin?.minimum ?? '');
  const [maximum, setMaximum] = useState(origin?.maximum ?? '');
  const minAndroidUsers = minimum === '' ? undefined : Number(minimum);
  const maxAndroidUsers = maximum === '' ? undefined : Number(maximum);
  const userFilter = minimum !== '' || maximum !== '';
  const validRange = [minimum, maximum].every((v) => !v || (/^\d+$/.test(v) && Number(v) <= 256)) &&
    (minAndroidUsers ?? 0) <= (maxAndroidUsers ?? 256);
  const [dupOnly, setDupOnly] = useState(origin?.dupOnly ?? false);
  const syncFilter = syncFilterOf(params.get('sync'));
  const setSyncFilter = (v?: SyncFilter) => setParams((p) => {
    const next = new URLSearchParams(p);
    if (v) next.set('sync', v);
    else next.delete('sync');
    return next;
  }, { replace: true });
  // ?config=<id> or ?config=none (Unassigned); the Configurations page links here with it.
  const configFilter = params.get('config') ?? 'all';
  // The chosen configuration may have no device among the first 1000 of the whole fleet.
  const configurationId = /^[1-9]\d*$/.test(configFilter) && Number(configFilter) <= 2147483647 ? Number(configFilter) : undefined;
  const range = useMemo<DeviceFilters>(() => ({
    minAndroidUsers, maxAndroidUsers, sync: syncFilter, configurationId,
    unassignedOnly: configFilter === 'none' ? true : undefined,
  }), [minAndroidUsers, maxAndroidUsers, syncFilter, configurationId, configFilter]);
  const { devices, total, fleetTotal, loadedAt, configurations, loading, error, known, query: serverQuery, reload }
    = useDevices(q.trim(), 1000, range);
  const setConfigFilter = (v: string) =>
    setParams(
      (p) => {
        const next = new URLSearchParams(p);
        if (v === 'all') next.delete('config');
        else next.set('config', v);
        return next;
      },
      { replace: true },
    );

  // An extension column's sort applies to the table; the cards then sort as they do by default, and so does the
  // table once that column is gone (a role refresh, a plugin turned off).
  const sortable = (key: string) =>
    isCoreSort(key) || (view === 'table' && extensionColumns.compare(key, 'ascending') !== undefined);
  const sort = look.sort && sortable(look.sort.key) ? look.sort : DEFAULT_SORT;
  const isDefaultSort = sort.key === DEFAULT_SORT.key && sort.dir === DEFAULT_SORT.dir;
  // The default is saved as null, so a user who never changed it follows the default if it ever changes.
  const setSort = (s: Sort) => saveLook({ sort: s.key === DEFAULT_SORT.key && s.dir === DEFAULT_SORT.dir ? null : s });

  const pageSize = view === 'cards' ? CARDS_PAGE_SIZE : look.pageSize;
  const [page, setPage] = useState(origin?.page ?? 1);

  // ---- selection + dialogs ----
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [receipt, setReceipt] = useState<BulkReceipt & { opening: number }>();
  const receiptHeading = useRef<HTMLElement>(null);
  const [dialog, setDialog] = useState<
    | { kind: 'run'; ids: number[]; devices: DeviceView[] }
    | { kind: 'move' | 'delete'; ids: number[]; label?: string; fromSelection: boolean }
    | null
  >(null);
  const [allConfigs, setAllConfigs] = useState<ConfigurationSummary[] | null>(null);
  const [allConfigsError, setAllConfigsError] = useState<string | null>(null);
  // A move must first read the destination's app rules so it can warn about uninstalls. Names alone aren't enough.
  const moveError = !canEdit || !canSeeConfigs
    ? intl.formatMessage({
        id: 'devices.move.requiresAccess',
        defaultMessage: 'Moving devices requires permission to edit devices and access to Configurations to check for app removals.',
      })
    : allConfigsError ?? (allConfigs?.length === 0 ? intl.formatMessage({
        id: 'devices.move.noTargets', defaultMessage: 'No destination configurations are available to your account.',
      }) : null);

  useEffect(() => {
    let active = true;
    setAllConfigs(null);
    setAllConfigsError(null);
    (canSeeConfigs ? listConfigurations() : listConfigurationNames())
      .then((l) => {
        if (active) setAllConfigs([...(l ?? [])].sort((a, b) => compareText(a.name, b.name)));
      })
      .catch((e) => {
        if (!active) return;
        const detail = errText(e);
        setAllConfigsError(`Could not load the configurations${detail ? `: ${asSentence(detail)}` : '.'} Reload the page to try again.`);
      });
    return () => { active = false; };
  }, [canSeeConfigs]);

  // Server-side search (debounced): the list is one request of up to 1000, so the query goes to the API too. Until
  // that answer arrives the loaded list is filtered here; after it, the server's matches are shown as they are (it
  // also matches serial, model, IMEI, group names and other fields this page does not hold).
  // useDevices applies only the latest request's answer and reports which search it answers (serverQuery).
  const requested = useRef<{ value: string; range: DeviceFilters }>({ value: q.trim(), range });
  useEffect(() => {
    if (!validRange) return;
    const value = q.trim();
    if (!sameDeviceScope(requested.current.range, range)) {
      requested.current = { value, range };
      void reload(value, range);
      return;
    }
    if (requested.current.value === value && requested.current.range.minAndroidUsers === range.minAndroidUsers &&
      requested.current.range.maxAndroidUsers === range.maxAndroidUsers) return;
    const t = setTimeout(() => {
      requested.current = { value, range };
      void reload(value, range);
    }, 300);
    return () => clearTimeout(t);
  }, [q, range, validRange, reload]);

  const configName = useCallback(
    (d: DeviceView) =>
      d.configurationId == null
        ? 'Unassigned'
        : (configurations[String(d.configurationId)]?.name ?? `Configuration #${d.configurationId}`),
    [configurations],
  );

  // Type is derived: kiosk mode → kiosk, else hints from the name. The list API has no telemetry and no
  // admin-set type.
  const kindOf = useMemo(() => {
    const m = new Map<number, DeviceKind>();
    for (const d of devices) m.set(d.id, deriveDeviceKind({ kioskMode: d.kioskMode, name: deviceName(d) }));
    return m;
  }, [devices]);
  const kind = useCallback((d: DeviceView): DeviceKind => kindOf.get(d.id) ?? 'phone', [kindOf]);

  // A hardware id shared by more than one row = the same physical device enrolled twice.
  // A wiped row (wipedAt) is left out of All, so it neither counts as a duplicate nor makes its twin one (#137).
  const dupCount = useMemo(() => {
    const m = new Map<string, number>();
    for (const d of devices) if (d.hardwareId && d.wipedAt == null) m.set(d.hardwareId, (m.get(d.hardwareId) ?? 0) + 1);
    return m;
  }, [devices]);
  const dupOf = useCallback((d: DeviceView) => (d.hardwareId && d.wipedAt == null ? (dupCount.get(d.hardwareId) ?? 0) : 0), [dupCount]);
  const dupTotal = useMemo(() => devices.filter((d) => dupOf(d) > 1).length, [devices, dupOf]);
  // ---- filter, sort, page ----
  const needle = q.trim().toLowerCase();
  const textFilter = needle !== '' && needle !== serverQuery.toLowerCase();
  // Everything except presence (which needs the sync state of what is on screen).
  const baseFiltered = useMemo(
    () =>
      devices.filter((d) => {
        if (configFilter === 'none') {
          if (d.configurationId != null) return false;
        } else if (configFilter !== 'all' && String(d.configurationId) !== configFilter) return false;
        if (android !== 'all' && d.androidVersion !== android) return false;
        if (type !== 'all' && kind(d) !== type) return false;
        if (dupOnly && dupOf(d) <= 1) return false;
        if (!validRange || (userFilter && (d.androidUserCount == null || d.androidUserCount < (minAndroidUsers ?? 0)
          || d.androidUserCount > (maxAndroidUsers ?? 256)))) return false;
        if (textFilter) {
          const hay = [d.number, d.description, d.serial, d.androidForegroundUser, d.imei, d.info?.imei, ...(d.reportedImeis ?? []), d.phone, configName(d), ...(d.groups ?? []).map((g) => g.name)]
            .filter(Boolean)
            .join(' ')
            .toLowerCase();
          if (!hay.includes(needle)) return false;
        }
        return true;
      }),
    [devices, configFilter, android, type, kind, dupOnly, dupOf, textFilter, needle, configName,
      validRange, userFilter, minAndroidUsers, maxAndroidUsers],
  );

  const [visible, setVisible] = useState<DeviceView[]>([]);
  // Age the check-in against the snapshot, not a ticking clock while the tab is hidden or the server is down.
  const { syncOf, askFailed, presenceOf, check, asking, refresh } = useFleetSync(devices, loading, visible, baseFiltered, loadedAt ?? undefined);
  const presence = useCallback((d: DeviceView) => presenceOf(d, loadedAt ?? Date.now()), [presenceOf, loadedAt]);

  // The first load lands in one piece: the list, its counts, the attention strip and the subtitle appear together
  // once the sync check has settled (or after a second, whichever comes first), instead of the strip popping in above
  // a table that is already showing. A failed load hasn't landed: its retry does. Later refreshes keep what is on
  // screen.
  const { landed: settled, late, release } = useLanding(known, check);
  // Landed without the answers: they fill in where they belong, but rows don't move under the reader and the strip
  // keeps its one line, until the user asks for something else. A later check that knows nothing yet (a search, all of
  // whose results are new) holds the rows only until it has answered.
  const waiting = check === 'pending';
  const held = (late || waiting) && status !== 'attention' && issue === null;
  // The last finished check left devices out: the strip says so, and still does while the next one runs.
  const [gap, setGap] = useState(false);
  const incomplete = check === 'partial' || check === 'failed';
  if (!asking && gap !== incomplete) setGap(incomplete);

  const counts = useMemo(() => countFleet(baseFiltered, presence, (d) => syncOf(d) !== undefined), [baseFiltered, presence, syncOf]);
  // What "All" shows: a wiped device erased itself and no longer reports, so it shows under Wiped only (#137).
  const active = baseFiltered.length - counts.wiped;
  // The counts are known once a load has landed, and not after a failed one, nor while its retry runs: "—", never 0.
  const countsKnown = settled && known && validRange;
  // Online (and healthy) and Needs attention also rest on the sync check: "—" until it has answered, "3+" when it
  // couldn't cover every device.
  const checkedOf = (n: number) => (countsKnown ? (checkedCount(n, check) ?? DASH) : DASH);
  const statusOption = (value: StatusFilter, label: string, n: number, checked = false) => {
    const count = checked ? checkedOf(n) : countsKnown ? n : DASH;
    // "—" and "3+" in words, for a screen reader.
    const ariaLabel =
      count === DASH
        ? intl.formatMessage(messages.nameUnknown, { name: label })
        : checked && check === 'partial'
          ? intl.formatMessage(messages.nameAtLeast, { name: label, count: n })
          : undefined;
    return { value, label, count, ariaLabel };
  };
  // No devices at all: the status and view choices have nothing to sort, so only the empty state shows.
  const noDevices = countsKnown && devices.length === 0 && !serverQuery && !userFilter && !syncFilter && configFilter === 'all';

  const issues = useMemo(() => {
    const m: Partial<Record<IssueKind, number>> = {};
    for (const d of baseFiltered) {
      if (presence(d) !== 'attention') continue;
      const k = issueKind(syncOf(d));
      if (k) m[k] = (m[k] ?? 0) + 1;
    }
    return m;
  }, [baseFiltered, presence, syncOf]);

  const filtered = useMemo(
    () =>
      baseFiltered.filter((d) => {
        if (status === 'all' ? presence(d) === 'wiped' : presence(d) !== status) return false;
        if (issue && issueKind(syncOf(d)) !== issue) return false;
        return true;
      }),
    [baseFiltered, status, issue, presence, syncOf],
  );

  // Keep the order across background refreshes and paging. Explicit searches, filters or sorting release it.
  const [positions, setPositions] = useState<Map<number, number> | null>(() =>
    origin ? new Map(origin.order.map((id, i) => [id, i])) : null);
  const sorted = useMemo(() => {
    const sign = sort.dir === 'ascending' ? 1 : -1;
    const bySeen = (a: DeviceView, b: DeviceView) => (b.lastUpdate ?? 0) - (a.lastUpdate ?? 0);
    const byName = (a: DeviceView, b: DeviceView) => compareText(deviceName(a), deviceName(b));
    const byExtension = extensionColumns.compare(sort.key, sort.dir);
    const cmp = (a: DeviceView, b: DeviceView): number => {
      if (positions) {
        const diff = (positions.get(a.id) ?? positions.size) - (positions.get(b.id) ?? positions.size);
        if (diff) return diff;
      }
      if (byExtension) return byExtension(a, b) || byName(a, b);
      switch (sort.key) {
        case 'attention': {
          const rank = (d: DeviceView) => PRESENCE_RANK[held && presence(d) === 'attention' ? 'online' : presence(d)];
          const diff = rank(a) - rank(b);
          if (diff !== 0) return sign * diff;
          if (held) return bySeen(a, b) || byName(a, b);
          // Failed applies before other problems, then the most recently seen.
          const fa = syncOf(a)?.tone === 'alert' ? 0 : 1;
          const fb = syncOf(b)?.tone === 'alert' ? 0 : 1;
          return fa - fb || bySeen(a, b) || byName(a, b);
        }
        case 'lastSeen':
          return -sign * bySeen(a, b) || byName(a, b);
        case 'name':
          return sign * byName(a, b);
        case 'config':
          return sign * compareText(configName(a), configName(b)) || byName(a, b);
        case 'android':
          return sign * compareText(a.androidVersion ?? '', b.androidVersion ?? '') || byName(a, b);
        default:
          return byName(a, b); // not reached: `sort` is core's or a live extension column's
      }
    };
    return [...filtered].sort(cmp);
  }, [filtered, sort, held, presence, syncOf, configName, extensionColumns, positions]);

  const currentSearch = requested.current;
  const canPoll = !loading && !asking && validRange && currentSearch.value === q.trim() &&
    sameDeviceScope(currentSearch.range, range) &&
    currentSearch.range.minAndroidUsers === minAndroidUsers && currentSearch.range.maxAndroidUsers === maxAndroidUsers;
  useDeviceRefresh(canPoll, (signal) => {
    setPositions(new Map(sorted.map((d, index) => [d.id, index])));
    return reload(currentSearch.value, currentSearch.range, signal);
  });

  const pages = Math.max(1, Math.ceil(sorted.length / pageSize));
  const current = Math.min(page, pages);
  const pageRows = useMemo(() => sorted.slice((current - 1) * pageSize, current * pageSize), [sorted, current, pageSize]);

  // The sync probe asks about the page on screen; keyed by what it asks, so a re-render alone does not refire it but a
  // row that stays and has moved to another configuration does.
  const pageKey = pageRows.map((d) => `${d.id}:${d.configurationId}`).join(',');
  useEffect(() => {
    setVisible(pageRows);
    // pageKey stands in for pageRows
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pageKey]);

  // Back to the first page when the question changes.
  // Then the list may also be laid out in full, unless the answers are still on their way.
  const answered = useRef(false);
  answered.current = check !== 'pending';
  const criteria = JSON.stringify([q, status, issue, type, configFilter, syncFilter, android, minimum, maximum, dupOnly,
    sort.key, sort.dir, view, pageSize]);
  const previousCriteria = useRef(criteria);
  useEffect(() => {
    if (previousCriteria.current === criteria) return;
    previousCriteria.current = criteria;
    restore.current = null;
    setPage(1);
    setPositions(null);
    if (answered.current) release();
  }, [release, criteria]);

  useLayoutEffect(() => {
    const target = restore.current;
    if (!target || !settled || !known || loading || (asking && (status === 'attention' || issue))) return;
    const index = sorted.findIndex((d) => d.id === target.row);
    if (index >= 0 && Math.floor(index / pageSize) + 1 !== current) {
      setPage(Math.floor(index / pageSize) + 1);
      return;
    }
    restore.current = null;
    const link = document.querySelector<HTMLElement>(`.v2-devices-row-${target.row}`);
    const fallback = document.querySelector<HTMLElement>('.v2-devices-search input');
    (link ?? fallback)?.focus({ preventScroll: true });
    window.scrollTo(0, link ? target.top : 0);
    link?.scrollIntoView?.({ block: 'nearest' });
  }, [settled, known, loading, asking, status, issue, sorted, pageSize, current]);

  // ---- options for the selects (values present in the list) ----
  const typeOptions = useMemo(() => {
    const s = new Set<DeviceKind>();
    for (const d of devices) s.add(kind(d));
    return (Object.keys(DEVICE_KIND_LABEL) as DeviceKind[]).filter((k) => s.has(k) || k === type);
  }, [devices, kind, type]);
  const configOptions = useMemo(() => {
    const m = new Map<string, string>();
    for (const c of allConfigs ?? []) m.set(String(c.id), c.name);
    for (const d of devices) {
      if (d.configurationId != null) m.set(String(d.configurationId), configName(d));
    }
    // A linked configuration with no devices loaded still shows as selected.
    if (configFilter !== 'all' && configFilter !== 'none' && !m.has(configFilter)) {
      const known = configurations[configFilter]?.name;
      m.set(configFilter, known ?? `Configuration #${configFilter}`);
    }
    return [...m.entries()].sort((a, b) => compareText(a[1], b[1]));
  }, [devices, configName, configFilter, configurations, allConfigs]);
  const androidOptions = useMemo(() => {
    const s = new Set<string>();
    for (const d of devices) if (d.androidVersion) s.add(d.androidVersion);
    if (android !== 'all') s.add(android);
    return [...s].sort((a, b) => compareText(b, a));
  }, [devices, android]);

  // ---- selection ----
  // Only rows that match the filters stay selected: a reload, search or filter change drops the rest, so the bar's
  // count, "Select all" and every bulk dialog act on devices the user can see (classic: filtered.every(...)).
  // While the list reloads, or the sync picture a filter depends on (Attention, an issue chip) is still being
  // rebuilt, rows drop out of `filtered` only for a moment: the selection waits rather than being wiped (counts and
  // bulk actions use `selectedIds`, which only ever holds visible rows).
  const syncFiltered = status === 'attention' || issue !== null;
  const settling = loading || (syncFiltered && asking && (check === 'pending' || check === 'partial'));
  useEffect(() => {
    if (settling) return;
    setSelected((prev) => {
      if (prev.size === 0) return prev;
      const shown = new Set(filtered.map((d) => d.id));
      const next = new Set([...prev].filter((id) => shown.has(id)));
      return next.size === prev.size ? prev : next;
    });
  }, [filtered, settling]);
  const selectedIds = useMemo(() => filtered.filter((d) => selected.has(d.id)).map((d) => d.id), [filtered, selected]);
  // What a bulk action gets: the same devices, in the order the list shows them.
  const selectedRows = useMemo(() => sorted.filter((d) => selected.has(d.id)), [sorted, selected]);
  const toggle = (id: number) =>
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  const clearSel = () => setSelected(new Set());
  // Selecting is for the bulk actions, so a role without any gets no checkboxes, and a role refresh that takes the
  // last one away drops the selection, so a row click opens the device again. Wiped devices take no bulk action
  // (#137), and they show under Wiped only, so that view has no checkboxes either and no other view holds one.
  const canSelect = bulkActions.length > 0 && status !== 'wiped';
  useEffect(() => {
    if (!canSelect) setSelected((prev) => (prev.size === 0 ? prev : new Set()));
  }, [canSelect]);
  const selectionActive = canSelect && selectedIds.length > 0;

  // The device last toggled: Shift with the next one selects, or clears, every device between them on this page, in
  // the list's order, to match it.
  const anchor = useRef<number | null>(null);
  // An emptied selection (Clear, a bulk action done, the last box unticked) leaves no range to extend: the next
  // Shift+click starts afresh.
  useEffect(() => {
    if (selected.size === 0) anchor.current = null;
  }, [selected]);
  const pick = (d: DeviceView, shiftKey = false) => {
    const from = anchor.current;
    anchor.current = d.id;
    const ids = pageRows.map((r) => r.id);
    const a = from === null ? -1 : ids.indexOf(from);
    const b = ids.indexOf(d.id);
    if (!shiftKey || a < 0 || b < 0 || a === b) {
      toggle(d.id);
      return;
    }
    const on = selected.has(from as number);
    setSelected((prev) => {
      const next = new Set(prev);
      for (const id of ids.slice(Math.min(a, b), Math.max(a, b) + 1)) {
        if (on) next.add(id);
        else next.delete(id);
      }
      return next;
    });
  };

  // Once a selection is in progress, a click on a row or card (outside its links and buttons) toggles it, Shift+click
  // a range, as in the v0.3 console; otherwise it opens the device (its name link opens it either way). The route
  // takes the number, like the v0.3 links.
  const listState = { deviceList: location.key };
  const remember = (d: DeviceView) => {
    if (memory) memory.current = {
      key: location.key, search: location.search, q, issue, type, android, minimum, maximum, dupOnly, page: current,
      row: d.id, top: window.scrollY, order: sorted.map((row) => row.id),
    };
  };
  const activate = (d: DeviceView, e?: { shiftKey: boolean }) => {
    if (selectionActive) return pick(d, !!e?.shiftKey);
    remember(d);
    void navigate(paths.device(d.number), { state: listState });
  };

  // The latest search asked for (its answer may still be on the way), so a refresh never brings back an older one.
  const refreshList = useCallback(() => reload(requested.current.value, requested.current.range), [reload]);
  const listHelpers = useDeviceActionHelpers(refreshList);

  // ---- per-device actions ----
  const { sending, sync } = useSyncNow();
  async function syncNow(d: DeviceView) {
    if (await sync(d.number)) refresh(d);
  }

  // The row menu and the bulk bar come from the registry: core's actions (ext/core/lists.tsx) pick the page's dialogs
  // out of these helpers, and extensions' get the same helpers' public part.
  const helpers = withCoreDevicesParts(listHelpers, {
    row: {
      move: (d) => ({
        key: 'move',
        label: 'Change configuration',
        onSelect: () => setDialog({ kind: 'move', ids: [d.id], label: d.number, fromSelection: false }),
      }),
      delete: (d) => ({
        key: 'delete',
        label: 'Delete',
        danger: true,
        onSelect: () => setDialog({ kind: 'delete', ids: [d.id], label: d.number, fromSelection: false }),
      }),
    },
    bulk: {
      run: () => setDialog({ kind: 'run', ids: selectedIds, devices: selectedRows }),
      move: () => setDialog({ kind: 'move', ids: selectedIds, fromSelection: true }),
      delete: () => setDialog({ kind: 'delete', ids: selectedIds, fromSelection: true }),
    },
  });
  const rowMenu = useRowMenu('devices', helpers);
  const hasRowActions = canEdit || rowMenu.available;

  const rowActions = (d: DeviceView, size: 'sm' | 'md') => {
    const items = rowMenu.items(d);
    // A wiped device erased itself: there is nothing to wake (core's Lock and Ring are greyed out too).
    const wiped = presence(d) === 'wiped';
    return (
      <div className={cx('v2-rowactions', size === 'sm' && 'v2-devices-actions--card')}>
        {canEdit ? (
          <Tooltip content="Sync now">
            <IconButton
              label={`Sync now: ${d.number}`}
              size={size === 'sm' ? 'sm' : 'xs'}
              disabled={sending(d.number) || wiped}
              onClick={() => void syncNow(d)}
            >
              <IconSync size={14} />
            </IconButton>
          </Tooltip>
        ) : null}
        {items.length ? <Menu label={`More actions for ${d.number}`} iconSize={size === 'sm' ? 'sm' : 'xs'} items={items} /> : null}
      </div>
    );
  };

  // ---- cells ----
  const statusOf = (d: DeviceView) => {
    const p = presence(d);
    const k = issueKind(syncOf(d));
    let reason: ReactNode;
    if (p === 'attention' && k) reason = ISSUE_REASON[k];
    else if (p === 'offline' && !d.lastUpdate) reason = 'Never checked in';
    else if (p === 'wiped') reason = <RelativeTime value={d.wipedAt} prefix="Wiped " />;
    return { status: p, unchecked: syncOf(d) === undefined, reason };
  };

  const configCell = (d: DeviceView, layout: 'stack' | 'row') => {
    const s = syncOf(d);
    const name = configName(d);
    if (s && waitsForCheckIn(s, presence(d))) {
      return (
        <div>
          <ConfigSync
            layout={layout}
            name={name}
            sync="offline"
            syncLabel={intl.formatMessage({ id: 'devices.config.waitingForCheckIn', defaultMessage: 'Waiting for next check-in' })}
          />
          <small className="v2-devices-config-confirmed">
            {s.appliedAt == null
              ? intl.formatMessage({ id: 'devices.config.noConfirmation', defaultMessage: 'No configuration confirmation yet' })
              : intl.formatMessage(
                  { id: 'devices.config.lastConfirmed', defaultMessage: 'Last configuration confirmation {time}' },
                  { time: <RelativeTime value={s.appliedAt} /> },
                )}
          </small>
        </div>
      );
    }
    if (s) return <ConfigSync layout={layout} name={name} sync={syncKind(s)} syncLabel={syncLabel(s)} />;
    // Not known: still being asked, or the question failed.
    const why = intl.formatMessage(askFailed(d) ? messages.stateNotChecked : messages.stateChecking);
    return <ConfigSync layout={layout} name={name} sync="notReported" syncLabel={why} />;
  };

  const identity = (d: DeviceView, variant: 'row' | 'card') => (
    <DeviceIdentity
      variant={variant}
      to={paths.device(d.number)}
      state={listState}
      className={`v2-devices-row-${d.id}`}
      onOpen={() => remember(d)}
      name={deviceName(d)}
      number={d.number}
      kind={kind(d)}
      dupCount={dupOf(d)}
    />
  );

  // Core's columns stay the page's own: their cells and sorting read the page's sync and presence state, and the
  // cards view and its sort menu share them. Extension columns take their places among them (ORDER.devicesColumn).
  const C = ORDER.devicesColumn;
  const usersHeader = intl.formatMessage({ id: 'devices.users.count', defaultMessage: 'Users' });
  const currentHeader = intl.formatMessage({ id: 'devices.users.current', defaultMessage: 'Current user' });
  const foreground = (d: DeviceView) => d.androidForegroundUser || (d.androidForegroundSerial == null ? DASH
    : d.androidForegroundSerial === 0 ? intl.formatMessage({ id: 'device.users.owner', defaultMessage: 'Owner' })
      : intl.formatMessage({ id: 'device.users.fallback', defaultMessage: 'User #{serial}' }, { serial: String(d.androidForegroundSerial) }));
  const coreColumns: PlacedColumn<DeviceView>[] = [
    { key: 'name', order: C.device, header: 'Device', sortable: true, cell: (d) => identity(d, 'row') },
    {
      key: 'attention',
      order: C.status,
      header: 'Status',
      sortable: true,
      className: 'v2-devices-status',
      cell: (d) => <PresenceStatus {...statusOf(d)} />,
    },
    { key: 'config', order: C.configuration, header: 'Configuration', sortable: true, cell: (d) => configCell(d, 'stack') },
    { key: 'android', order: C.android, header: 'Android', sortable: true, mono: true, cell: (d) => orDash(d.androidVersion) },
    { key: 'userCount', order: C.androidUserCount, header: usersHeader, mono: true, cell: (d) => d.androidUserCount ?? DASH },
    { key: 'currentUser', order: C.androidForegroundUser, header: currentHeader, className: 'v2-devices-current',
      cell: (d) => <bdi>{foreground(d)}</bdi> },
    {
      key: 'lastSeen',
      order: C.lastSeen,
      header: 'Last seen',
      sortable: true,
      className: 'v2-devices-seen',
      cell: (d) => <RelativeTime value={d.lastUpdate} />,
    },
  ];
  const columns = extensionColumns.place(
    coreColumns,
    hasRowActions ? [{ key: 'actions', header: 'Actions', headerHidden: true, shrink: true, cell: (d) => rowActions(d, 'md') }] : [],
  );

  const onSort = (key: string) => {
    setSort(
      sort.key === key
        ? { key, dir: sort.dir === 'ascending' ? 'descending' : 'ascending' }
        : { key, dir: isCoreSort(key) ? SORT_DEFAULT_DIR[key] : 'ascending' },
    );
  };

  // ---- header text ----
  // A filtered search can overtake the sidebar's count. Even a capped response knows its full match count.
  const overall = fleetTotal ?? sidebarTotal;
  const minimumTotal = Math.max(total, devices.length);
  const attentionText = checkedCount(counts.attention, check);
  // "1 needs attention", "2 need attention", and "1+ need attention": there may be more.
  const needAttention = (shown: ReactNode) => (
    <FormattedMessage
      id="devices.check.found"
      defaultMessage="{count, plural, one {{shown} needs attention} other {{shown} need attention}}"
      values={{ count: check === 'partial' ? 2 : counts.attention, shown }}
    />
  );
  const mono = (v: number | string) => <span className="v2-num">{v}</span>;
  // Written once the page lands (its line is reserved meanwhile); how many are online and healthy only once the sync
  // check has answered.
  let subtitle: ReactNode = null;
  if (settled && loadedAt != null) {
    subtitle = (
      <>
        {active > 0 && (attentionText === null ? (
          <FormattedMessage id="devices.subtitle.offline" defaultMessage="{offline} of {active} offline."
            values={{ offline: mono(counts.offline), active: mono(active) }} />
        ) : (
          <FormattedMessage id="devices.subtitle.online" defaultMessage="{online} of {active} online."
            values={{ online: mono(checkedOf(counts.online)), active: mono(active) }} />
        ))}{' '}
        <FormattedMessage id="devices.subtitle.updated" defaultMessage="Updated {time}"
          values={{ time: <RelativeTime value={loadedAt} seconds /> }} />
      </>
    );
  }

  const filterCount = [type !== 'all', configFilter !== 'all', syncFilter, android !== 'all', userFilter, dupOnly].filter(Boolean).length;
  const filtersActive = status !== 'all' || issue !== null || filterCount > 0;
  const clearFilters = (includeStatus = false) => {
    if (includeStatus) setIssue(null);
    setType('all');
    // One URL update for both (separate setParams calls would each start from this render's params).
    setParams(
      (p) => {
        const next = new URLSearchParams(p);
        if (includeStatus) next.delete('status');
        next.delete('config');
        next.delete('sync');
        return next;
      },
      { replace: true },
    );
    setAndroid('all');
    setMinimum('');
    setMaximum('');
    setDupOnly(false);
  };

  // The Sort picker offers each core sort in its usual direction. A column header can also reverse one, or sort by an
  // extension column: the picker then names that too, as its current choice.
  const sortPicked = isCoreSort(sort.key) && sort.dir === SORT_DEFAULT_DIR[sort.key];
  const sortName = isCoreSort(sort.key)
    ? intl.formatMessage(messages.reversed, { sort: SORT_LABEL[sort.key] })
    : (extensionColumns.headerText(sort.key) ?? intl.formatMessage(messages.otherColumn));
  const sortLabel = isDefaultSort ? null : intl.formatMessage(messages.sortedBy,
    { sort: sortPicked ? SORT_LABEL[sort.key as SortKey] : sortName });
  const menuLabel = [filterCount ? intl.formatMessage(messages.filtersOn, { count: filterCount }) : null, sortLabel].filter(Boolean);

  const filterButton = useRef<HTMLButtonElement>(null);
  const tag = (key: string, label: string, remove: () => void) => (
    <Chip key={key} tone="outline" className="v2-devices-tag" onClick={() => {
      remove();
      filterButton.current?.focus();
    }}>
      <span className="v2-visually-hidden"><FormattedMessage id="devices.filter.remove" defaultMessage="Remove" /></span>{' '}
      <span className="v2-devices-tag__label">{label}</span>
      <IconCrossSmall />
    </Chip>
  );
  const tags = [
    q.trim() && tag('search', intl.formatMessage({ id: 'devices.filter.search', defaultMessage: 'Search “{value}”' },
      { value: q.trim() }), () => setQ('')),
    type !== 'all' && tag('type', DEVICE_KIND_LABEL[type], () => setType('all')),
    syncFilter && tag('sync', intl.formatMessage(SYNC_FILTERS[syncFilter]), () => setSyncFilter()),
    configFilter !== 'all' && tag('config', intl.formatMessage({ id: 'devices.filter.configuration', defaultMessage: 'Configuration · {name}' },
      { name: configFilter === 'none' ? 'Unassigned' : configOptions.find(([id]) => id === configFilter)?.[1] ?? configFilter }),
      () => setConfigFilter('all')),
    android !== 'all' && tag('android', intl.formatMessage({ id: 'devices.filter.android', defaultMessage: 'Android {version}' },
      { version: android }), () => setAndroid('all')),
    userFilter && tag('users', intl.formatMessage({ id: 'devices.filter.users', defaultMessage: 'Users · {min}–{max}' },
      { min: minimum || '0', max: maximum || '256' }), () => { setMinimum(''); setMaximum(''); }),
    dupOnly && tag('duplicates', intl.formatMessage({ id: 'devices.filter.duplicates', defaultMessage: 'Only duplicates' }), () => setDupOnly(false)),
    issue && tag('issue', ISSUE_REASON[issue], () => setIssue(null)),
    sortLabel && tag('sort', sortLabel, () => setSort(DEFAULT_SORT)),
  ].filter(Boolean);

  const pickIssue = (k: IssueKind) => {
    if (issue === k) {
      setIssue(null);
      return;
    }
    setStatus('attention');
    setIssue(k);
  };

  const bulkBar = canSelect ? (
    <BulkSelectionBar
      open={selectionActive}
      count={selectedIds.length}
      total={filtered.length}
      onSelectAll={() => setSelected(new Set(filtered.map((d) => d.id)))}
      onClear={clearSel}
      hint="Shift-click for a range"
    >
      <BulkActions actions={bulkActions} rows={selectedRows} helpers={helpers} />
    </BulkSelectionBar>
  ) : null;

  const pager =
    sorted.length > 0 ? (
      <Pagination
        variant={view === 'table' ? 'inset' : 'plain'}
        noun="devices"
        page={current}
        pageSize={pageSize}
        total={sorted.length}
        onPageChange={setPage}
        pageSizeOptions={view === 'table' ? TABLE_PAGE_SIZES : undefined}
        onPageSizeChange={
          view === 'table'
            ? (s) => saveLook({ pageSize: s })
            : undefined
        }
        suffix={view === 'cards' && isCoreSort(sort.key) ? `· ${SORT_LABEL[sort.key].toLowerCase()}` : undefined}
      />
    ) : null;

  const clearSearch = <Button onClick={() => setQ('')}>Clear search</Button>;
  const empty =
    devices.length === 0 && (!!serverQuery || noDevices) ? (
      <EmptyState
        icon={<IconDevices />}
        title={serverQuery ? 'No devices match this search' : allDevices ? 'No devices yet' :
          intl.formatMessage({ id: 'devices.noneAccessible', defaultMessage: 'No accessible devices' })}
        action={
          serverQuery ? clearSearch : canEdit ? (
            <ButtonLink to={paths.enroll} variant="primary" size="lg" icon={<IconPlus />}>
              Enroll device
            </ButtonLink>
          ) : undefined
        }
      >
        {!serverQuery && canEdit && allDevices ? 'Enroll one to see it, and manage it, here.' : undefined}
      </EmptyState>
    ) : (
      <EmptyState
        icon={<IconDevices />}
        title="No devices match these filters"
        action={filtersActive ? <Button onClick={() => clearFilters(true)}>Clear filters</Button> : q.trim() ? clearSearch : undefined}
      >
        {status === 'attention' && check === 'failed'
          ? 'The configuration sync state could not be loaded, so devices that need attention can’t be found.'
          : status === 'attention' && check === 'pending'
            ? 'Still checking which devices need attention'
            : status === 'all' && baseFiltered.some((d) => presence(d) === 'wiped')
              ? 'Wiped devices show under Wiped.'
              : undefined}
      </EmptyState>
    );

  const selection: TableProps<DeviceView>['selection'] = canSelect
    ? {
        selected,
        onToggle: (_k, d, how) => pick(d, how?.shiftKey),
        onToggleAll: (select) =>
          setSelected((prev) => {
            const next = new Set(prev);
            for (const d of pageRows) {
              if (select) next.add(d.id);
              else next.delete(d.id);
            }
            return next;
          }),
        rowLabel: (d) => `Select ${d.number}`,
        allLabel: 'Select all on this page',
      }
    : undefined;

  // Needs attention: under the toolbar, at the top of the list, so the toolbar stays put when the first load lands.
  const issueEntries = ISSUE_ORDER.filter((k) => (issues[k] ?? 0) > 0);
  const found = counts.attention > 0 && attentionText !== null;
  const lateText = () => {
    if (waiting || (check === 'partial' && asking)) return messages.checking;
    if (check === 'failed') return messages.checkFailed;
    return check === 'partial' ? messages.notAllChecked : messages.noneNeedAttention;
  };
  // One line, about the check: kept from a late landing, where it says what was found; when devices went unchecked; and
  // while Online lists devices that aren't known to be healthy yet.
  const line = active > 0 && ((late && held) || (gap && !found) || (waiting && status === 'online'));
  const strip = !settled ? null : line ? (
      <Notice
        className="v2-devices-attn"
        tone={found || check === 'failed' ? 'warn' : 'idle'}
        aria-label="Needs attention"
        icon={found || check === 'failed' ? <IconWarning /> : <IconDevices />}
      >
        <div className="v2-notice__row">
          {/* Read out as it changes; not a second role=status beside the selection's count. */}
          <span className="v2-devices-attn__title" aria-live="polite">
            {found ? needAttention(attentionText) : intl.formatMessage(lateText())}
          </span>
          {found ? (
            <Button size="sm" onClick={() => setStatus('attention')}>
              {intl.formatMessage(messages.show)}
            </Button>
          ) : null}
        </div>
      </Notice>
    ) : found ? (
      <Notice
        className="v2-devices-attn"
        aria-label="Needs attention"
        icon={<IconWarning />}
        action={
          canRollOut && (issues.agentTooOld ?? 0) > 0 ? (
            <ButtonLink to={`${paths.settings}#agent-rollout`} size="sm">
              Roll out an agent update
            </ButtonLink>
          ) : undefined
        }
      >
        <div className="v2-notice__row">
          <span className="v2-devices-attn__title">{needAttention(attentionText)}</span>
          {issueEntries.length > 0 ? (
            <span className="v2-devices-attn__chips">
              {issueEntries.map((k) => (
                <Chip key={k} tone={ISSUE_CHIP[k].tone} pressed={issue === k} onClick={() => pickIssue(k)}>
                  {ISSUE_CHIP[k].text(issues[k] ?? 0)}
                </Chip>
              ))}
            </span>
          ) : null}
        </div>
      </Notice>
    ) : null;

  let body: ReactNode;
  if ((!settled || (!known && loading)) && !(error && devices.length === 0)) {
    body = (
      <Card padding="none" clip aria-busy="true">
        <SkeletonRows count={view === 'table' ? Math.min(pageSize, 10) : 6} label="Loading devices" />
      </Card>
    );
  } else if (error && devices.length === 0) {
    body = null;
  } else if (view === 'table') {
    body = (
      <Card as="section" padding="none" clip aria-label="Device list" aria-busy={loading || undefined}>
        {strip}
        {bulkBar}
        {pageRows.length === 0 ? (
          <div className="v2-devices-empty">{empty}</div>
        ) : (
          <Table<DeviceView>
            aria-label="Devices"
            columns={columns}
            rows={pageRows}
            rowKey={(d) => d.id}
            minWidth={860}
            selection={selection}
            sort={{ key: sort.key, dir: sort.dir, onSort }}
            onRowClick={activate}
          />
        )}
        {pager}
      </Card>
    );
  } else {
    body = (
      <>
        {strip}
        {bulkBar}
        {pageRows.length === 0 ? (
          <Card>{empty}</Card>
        ) : (
          <ul className="v2-devices-cards" aria-label="Devices" aria-busy={loading || undefined}>
            {pageRows.map((d) => {
              const on = selected.has(d.id);
              return (
                <li
                  key={d.id}
                  className={cx('v2-devices-card', on && 'is-selected')}
                  onMouseDown={canSelect ? noShiftSelect : undefined}
                  onClick={(e) => {
                    if (isRowClick(e)) activate(d, e);
                  }}
                >
                  <div className="v2-devices-card__top">
                    {identity(d, 'card')}
                    {canSelect ? (
                      <Checkbox
                        className="v2-devices-card__check"
                        aria-label={`Select ${d.number}`}
                        checked={on}
                        onChange={(e) => pick(d, shiftOf(e.nativeEvent))}
                        onKeyDown={(e) => shiftSpace(e, () => pick(d, true))}
                        onKeyUp={(e) => shiftSpace(e)}
                      />
                    ) : null}
                    <PresenceStatus layout="inline" {...statusOf(d)} />
                    {hasRowActions ? rowActions(d, 'sm') : null}
                  </div>
                  <div className="v2-devices-card__config">{configCell(d, 'row')}</div>
                  <dl className="v2-devices-card__facts">
                    <div>
                      <dt>Android</dt>
                      <dd className="v2-num">{orDash(d.androidVersion)}</dd>
                    </div>
                    <div>
                      <dt>Last seen</dt>
                      <dd>
                        <RelativeTime value={d.lastUpdate} />
                      </dd>
                    </div>
                    <div><dt>{usersHeader}</dt><dd className="v2-num">{d.androidUserCount ?? DASH}</dd></div>
                    <div><dt>{currentHeader}</dt><dd title={foreground(d)}><bdi>{foreground(d)}</bdi></dd></div>
                  </dl>
                </li>
              );
            })}
          </ul>
        )}
        {pager}
      </>
    );
  }

  const shown = useStickyValue(dialog);
  // Counts openings (a dialog after none): each opening's dialog is a fresh one. State updated while rendering, from
  // `dialog`: React renders again at once.
  const [opening, setOpening] = useState(0);
  const [wasOpen, setWasOpen] = useState(false);
  if (!!dialog !== wasOpen) {
    setWasOpen(!!dialog);
    if (dialog) setOpening((n) => n + 1);
  }

  return (
    <>
      <PageHeader
        title="Devices"
        titleAdornment={!known || (overall == null && !minimumTotal) ? null : (
          <span className="v2-secondary v2-num">
            {overall == null || overall < minimumTotal ? (
              <FormattedMessage id="devices.fleet.atLeast" defaultMessage="Fleet total · {total, number}+" values={{ total: minimumTotal }} />
            ) : (
              <FormattedMessage id="devices.fleet.total" defaultMessage="Fleet total · {total, number}" values={{ total: overall }} />
            )}
          </span>
        )}
        subtitle={subtitle}
        actions={
          canEdit ? (
            <ButtonLink to={paths.enroll} variant="primary" size="lg" icon={<IconPlus />}>
              Enroll device
            </ButtonLink>
          ) : undefined
        }
      />

      {error ? (
        <ErrorState thing="devices" detail={error === UNASSIGNED_UNAVAILABLE ? intl.formatMessage({
          id: 'devices.unassigned.unavailable',
          defaultMessage: 'The server could not confirm the Unassigned filter. Remove it to see the full device list.',
        }) : error === LOAD_DEVICES_FAILED ? undefined : error}
          note={known ? <FormattedMessage id="devices.refresh.stale" defaultMessage="Showing the last successful result." /> : undefined}
          onRetry={() => void refreshList()} />
      ) : null}

      {total > devices.length && !loading ? (
        <Callout tone="info">
          Showing the first {devices.length} of {total} devices. Search to find the others.
        </Callout>
      ) : null}

      {receipt && canEdit && <BulkQueueSummary key={`receipt-${receipt.opening}`} heading={receiptHeading}
        receipt={receipt} devices={devices} visible={filtered}
        canSelect={canSelect && validRange && !dialog} settling={settling || (!canPoll && validRange)} failed={!!error || !known}
        refresh={refreshList} onDismiss={() => setReceipt(undefined)}
        onSelect={(ids) => {
          setSelected(ids);
          const first = sorted.findIndex((device) => ids.has(device.id));
          if (first >= 0 && !pageRows.some((device) => ids.has(device.id))) setPage(Math.floor(first / pageSize) + 1);
        }} />}

      <div className="v2-devices-toolbar">
        <SearchInput
          className="v2-devices-search"
          aria-label="Search devices"
          placeholder={intl.formatMessage({ id: 'devices.users.search', defaultMessage: 'Name, number, IMEI, config or user alias' })}
          value={q}
          onChange={setQ}
        />
        {noDevices ? null : (
          <Segmented<StatusFilter>
            aria-label="Status"
            value={status}
            onChange={(v) => {
              setStatus(v);
              setIssue(null);
            }}
            options={[
              statusOption('all', 'All', active),
              statusOption('online', 'Online', counts.online, true),
              statusOption('attention', 'Needs attention', counts.attention, true),
              statusOption('offline', 'Offline', counts.offline),
              // Only once there is one (or a link asks for it), like Duplicates.
              ...(counts.wiped > 0 || status === 'wiped' ? [statusOption('wiped', 'Wiped', counts.wiped)] : []),
            ]}
          />
        )}
        <Popover
          label="Filters"
          align="start"
          trigger={
            <Button ref={filterButton} icon={<IconFilter />} aria-label={['Filter', ...menuLabel].join(', ')}>
              Filter
            </Button>
          }
        >
          <div className="v2-devices-filters">
            <Field label="Type">
              <Select value={type} onChange={(e) => setType(e.target.value as 'all' | DeviceKind)}>
                <option value="all">All types</option>
                {typeOptions.map((k) => (
                  <option key={k} value={k}>
                    {DEVICE_KIND_LABEL[k]}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Configuration">
              <Select value={configFilter} onChange={(e) => setConfigFilter(e.target.value)}>
                <option value="all">All configurations</option>
                {configOptions.map(([id, name]) => (
                  <option key={id} value={id}>
                    {name}
                  </option>
                ))}
                <option value="none">Unassigned</option>
              </Select>
            </Field>
            <Field label="Android">
              <Select value={android} onChange={(e) => setAndroid(e.target.value)}>
                <option value="all">All versions</option>
                {androidOptions.map((a) => (
                  <option key={a} value={a}>
                    {a}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label={intl.formatMessage({ id: 'devices.filter.sync', defaultMessage: 'Configuration sync' })}>
              <Select value={syncFilter ?? ''} onChange={(e) => setSyncFilter(syncFilterOf(e.target.value))}>
                <option value="">{intl.formatMessage({ id: 'devices.filter.allSync', defaultMessage: 'All sync states' })}</option>
                {(Object.keys(SYNC_FILTERS) as SyncFilter[]).map((state) => (
                  <option key={state} value={state}>{intl.formatMessage(SYNC_FILTERS[state])}</option>
                ))}
              </Select>
            </Field>
            <div className="v2-devices-users">
              <Field size="sm" label={intl.formatMessage({ id: 'devices.users.min', defaultMessage: 'Minimum users' })}>
                <Input inputMode="numeric" value={minimum} onChange={(e) => setMinimum(e.target.value)} />
              </Field>
              <Field size="sm" label={intl.formatMessage({ id: 'devices.users.max', defaultMessage: 'Maximum users' })}>
                <Input inputMode="numeric" value={maximum} onChange={(e) => setMaximum(e.target.value)} />
              </Field>
            </div>
            {validRange ? <span className="v2-devices-filters__help">{intl.formatMessage({
              id: 'devices.users.includesOwner', defaultMessage: 'User counts include Owner.',
            })}</span> : <Callout tone="alert" role="alert">{intl.formatMessage({
              id: 'devices.users.range', defaultMessage: 'Enter a range from 0 to 256, with the minimum first.',
            })}</Callout>}
            <Field label="Sort">
              <Select
                value={sortPicked ? sort.key : CURRENT_SORT}
                onChange={(e) => {
                  const k = e.target.value;
                  if (isCoreSort(k)) setSort({ key: k, dir: SORT_DEFAULT_DIR[k] });
                }}
              >
                {(Object.keys(SORT_LABEL) as SortKey[]).map((k) => (
                  <option key={k} value={k}>
                    {SORT_LABEL[k]}
                  </option>
                ))}
                {sortPicked ? null : <option value={CURRENT_SORT}>{sortName}</option>}
              </Select>
            </Field>
            {dupTotal > 0 || dupOnly ? (
              <Checkbox
                label={
                  <span className="v2-devices-filters__dup">
                    <span>
                      Only duplicates <span className="v2-num v2-secondary">{dupTotal}</span>
                    </span>
                    <span className="v2-devices-filters__help">
                      Devices that share a hardware ID with another row: likely one device enrolled more than once.
                    </span>
                  </span>
                }
                checked={dupOnly}
                onChange={() => setDupOnly((v) => !v)}
              />
            ) : null}
            {filterCount ? (
              <Button variant="ghost" size="sm" className="v2-devices-filters__clear" onClick={() => clearFilters()}>
                Clear filters
              </Button>
            ) : null}
          </div>
        </Popover>
        <span className="v2-devices-toolbar__spacer" />
        {!narrow && !noDevices ? (
          <Segmented<View>
            aria-label="View"
            value={view}
            onChange={setView}
            options={[
              { value: 'table', label: 'Table', icon: <IconTable /> },
              { value: 'cards', label: 'Cards', icon: <IconCards /> },
            ]}
          />
        ) : null}
      </div>

      {tags.length ? <div className="v2-devices-tags">{tags}</div> : null}

      {body}

      {/* The dialogs stay mounted while they close (their exit motion), showing the last subject; a new opening is a
          fresh dialog (its key), so nothing typed in an earlier one carries over. */}
      {shown?.kind === 'run' ? (
        <RunActionModal
          key={opening}
          open={dialog?.kind === 'run'}
          deviceIds={dialog?.kind === 'run' ? selectedIds : shown.ids}
          devices={dialog?.kind === 'run' ? selectedRows : shown.devices}
          pageRows={pageRows}
          onClose={() => setDialog(null)}
          onDone={(result) => { setReceipt({ ...result, opening }); clearSel(); }}
          focusOnClose={() => {
            if (receipt?.opening !== opening || !receiptHeading.current) return false;
            revealAndFocus(receiptHeading.current, 'nearest');
            return true;
          }}
        />
      ) : null}
      {shown?.kind === 'move' ? (
        <ChangeConfigurationModal
          key={opening}
          open={dialog?.kind === 'move'}
          ids={shown.ids}
          label={shown.label}
          configurations={moveError ? [] : allConfigs ?? []}
          configurationsError={moveError}
          onClose={() => setDialog(null)}
          onDone={async () => {
            if (shown.fromSelection) clearSel();
            await refreshList();
          }}
        />
      ) : null}
      {shown?.kind === 'delete' ? (
        <DeleteDevicesModal
          key={opening}
          open={dialog?.kind === 'delete'}
          ids={shown.ids}
          label={shown.label}
          onClose={() => setDialog(null)}
          onDone={async (remaining = []) => {
            // The devices deleted leave the selection; any not deleted stay selected, to delete again.
            const keep = new Set(remaining);
            setSelected((prev) => {
              const next = shown.fromSelection ? new Set<number>() : new Set(prev);
              for (const id of shown.ids) {
                if (keep.has(id)) next.add(id);
                else next.delete(id);
              }
              return next;
            });
            await refreshList();
          }}
        />
      ) : null}
    </>
  );
}
