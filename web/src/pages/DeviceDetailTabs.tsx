import { useId, useLayoutEffect, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { useNavigationType, useSearchParams } from 'react-router';
import { defineMessages, FormattedMessage, useIntl } from 'react-intl';
import type { CommandHistoryItem } from '../api/commands';
import type { DeviceEvent } from '../api/events';
import type { DeviceLocationPolicy, LocationFix } from '../api/deviceLocations';
import { LocationPolicySummary } from './DeviceLocationPolicyCard';
import type { TelemetrySnapshot } from '../api/telemetry';
import { fmtCoords, fmtDateTime } from '../ui/format';
import {
  ActivityList,
  ActivityRow,
  Button,
  Callout,
  Card,
  CardHeader,
  EmptyState,
  ErrorState,
  IconAlert,
  IconBattery,
  IconControl,
  IconDownload,
  IconEnroll,
  IconEnterKiosk,
  IconExitKiosk,
  IconHistory,
  IconChevronDown,
  IconInfo,
  IconLock,
  IconNetwork,
  IconPin,
  IconPower,
  IconPulse,
  IconTrash,
  IconUsers,
  Grid,
  GridCell,
  KeyValueList,
  Pagination,
  Skeleton,
  SkeletonFacts,
  SkeletonRows,
  RelativeTime,
  Segmented,
  Tabs,
  TabPanel,
  type KeyValueItem,
} from '../ui';
import { CommandsCard } from './DeviceDetailControl';
import { DeviceDiagnosticsApproval } from './DeviceDiagnosticsApproval';
import { LocationMap } from '../ui/LocationMap';
import { field, useSavedView } from '../data/useSavedView';
import { ACTIVITY_PAGE_SIZE, commandActivityPath, eventDetail, eventLabel } from '../data/deviceActivity';
import { setupWaitMessages } from '../data/kiosk';
import {
  DASH,
  capitalise,
  eventTone,
  fixesCount,
  fmtBytes,
  fmtStorage,
  LOCATION_RANGES,
  networkLabel,
  cleanLocation,
  rangePhrase,
  providerLabel,
  teleNum,
  teleObj,
  teleStr,
} from './deviceDetailFormat';

/* ===============================================================================================================
   Telemetry: every key the agent reports, grouped and formatted; unknown keys listed raw so nothing is lost.
   =============================================================================================================== */

type Section = 'hardware' | 'dynamic' | 'security' | 'identity' | 'top';
type Snap = Record<Section, Record<string, unknown>> & { waitsForSetup?: boolean }; // the page's, as for its rail

interface RowSpec {
  label: ReactNode;
  /** Keys this row reads (consumed, so they don't reappear under Other). */
  keys: Array<[Section, string]>;
  render: (s: Snap) => ReactNode | undefined;
  mono?: boolean;
}

const yesNo = (v: unknown, yes = 'Yes', no = 'No') => (v === true ? yes : v === false ? no : undefined);
const list = (v: unknown) =>
  Array.isArray(v) ? (v.length ? v.map((x) => teleStr(x) ?? '?').join(', ') : undefined) : teleStr(v);
const str = (v: unknown) => (Array.isArray(v) ? undefined : teleStr(v));

function duration(ms: number): string {
  const min = Math.floor(ms / 60000);
  const d = Math.floor(min / 1440);
  const h = Math.floor((min % 1440) / 60);
  const m = min % 60;
  if (d) return `${d}d ${h}h`;
  if (h) return `${h}h ${m}m`;
  return `${m}m`;
}

const WIFI_LAST_OBSERVED_MAX_AGE_MS = 15 * 60_000;

function wifiLastObserved(value: unknown, now = Date.now()): string | undefined {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return undefined;
  const record = value as Record<string, unknown>;
  const ssid = typeof record.ssid === 'string' ? record.ssid : '';
  const observedAt = record.observedAt;
  if (!ssid.trim() || typeof observedAt !== 'number' || !Number.isSafeInteger(observedAt)
      || observedAt <= 0 || observedAt > now || now - observedAt >= WIFI_LAST_OBSERVED_MAX_AGE_MS) return undefined;
  return `${ssid} · ${fmtDateTime(observedAt)}`;
}

const CHARGING: Record<string, string> = { none: 'Not charging', ac: 'Charging (AC)', usb: 'Charging (USB)', wireless: 'Charging (wireless)' };

const GROUPS: Array<{ title: string; rows: RowSpec[] }> = [
  {
    title: 'Hardware',
    rows: [
      { label: 'Manufacturer', keys: [['hardware', 'manufacturer']], render: (s) => str(s.hardware.manufacturer) && capitalise(String(s.hardware.manufacturer)) },
      { label: 'Brand', keys: [['hardware', 'brand']], render: (s) => str(s.hardware.brand) },
      { label: 'Model', keys: [['hardware', 'model']], render: (s) => str(s.hardware.model) },
      { label: 'Device code', keys: [['hardware', 'device']], render: (s) => str(s.hardware.device), mono: true },
      { label: 'Android', keys: [['hardware', 'osRelease']], render: (s) => str(s.hardware.osRelease) },
      { label: 'API level', keys: [['hardware', 'sdkInt']], render: (s) => str(s.hardware.sdkInt), mono: true },
      { label: 'Security patch', keys: [['hardware', 'securityPatch']], render: (s) => str(s.hardware.securityPatch), mono: true },
      {
        label: 'Screen',
        keys: [['hardware', 'screenWidthPx'], ['hardware', 'screenHeightPx'], ['hardware', 'densityDpi']],
        render: (s) => {
          const w = teleNum(s.hardware.screenWidthPx);
          const h = teleNum(s.hardware.screenHeightPx);
          const dpi = teleNum(s.hardware.densityDpi);
          if (!w || !h) return dpi ? `${dpi} dpi` : undefined;
          return `${w} × ${h} px${dpi ? ` · ${dpi} dpi` : ''}`;
        },
      },
      { label: 'ABIs', keys: [['hardware', 'abis']], render: (s) => list(s.hardware.abis), mono: true },
      { label: 'Build', keys: [['hardware', 'buildFingerprint']], render: (s) => str(s.hardware.buildFingerprint), mono: true },
    ],
  },
  {
    title: 'Storage and memory',
    rows: [
      {
        label: 'Storage used',
        keys: [['hardware', 'totalStorageBytes']],
        render: (s) => {
          const total = teleNum(s.hardware.totalStorageBytes);
          return total ? fmtStorage(total, teleNum(s.dynamic.freeStorageBytes)) : undefined;
        },
      },
      { label: 'Storage free', keys: [['dynamic', 'freeStorageBytes']], render: (s) => (teleNum(s.dynamic.freeStorageBytes) != null ? fmtBytes(teleNum(s.dynamic.freeStorageBytes)) : undefined) },
      { label: 'Memory', keys: [['hardware', 'totalRamBytes']], render: (s) => (teleNum(s.hardware.totalRamBytes) != null ? fmtBytes(teleNum(s.hardware.totalRamBytes)) : undefined) },
      { label: 'Memory free', keys: [['dynamic', 'freeRamBytes']], render: (s) => (teleNum(s.dynamic.freeRamBytes) != null ? fmtBytes(teleNum(s.dynamic.freeRamBytes)) : undefined) },
    ],
  },
  {
    title: 'Battery',
    rows: [
      { label: 'Level', keys: [['dynamic', 'batteryPct']], render: (s) => (teleNum(s.dynamic.batteryPct) != null && (s.dynamic.batteryPct as number) >= 0 ? `${s.dynamic.batteryPct}%` : undefined) },
      { label: 'Power', keys: [['dynamic', 'chargingSource']], render: (s) => (str(s.dynamic.chargingSource) ? CHARGING[String(s.dynamic.chargingSource)] ?? String(s.dynamic.chargingSource) : undefined) },
      {
        label: 'Health',
        keys: [['dynamic', 'batteryHealth']],
        render: (s) => (str(s.dynamic.batteryHealth) ? capitalise(String(s.dynamic.batteryHealth).replace(/([a-z])([A-Z])/g, '$1 $2').toLowerCase()) : undefined),
      },
      { label: 'Temperature', keys: [['dynamic', 'batteryTempC']], render: (s) => (teleNum(s.dynamic.batteryTempC) != null ? `${(s.dynamic.batteryTempC as number).toFixed(1)} °C` : undefined) },
      { label: 'Voltage', keys: [['dynamic', 'batteryVoltageMv']], render: (s) => (teleNum(s.dynamic.batteryVoltageMv) ? `${((s.dynamic.batteryVoltageMv as number) / 1000).toFixed(2)} V` : undefined) },
    ],
  },
  {
    title: 'Network',
    rows: [
      { label: 'Connection', keys: [['dynamic', 'networkType']], render: (s) => networkLabel(str(s.dynamic.networkType)) },
      { label: 'Wi-Fi network', keys: [['dynamic', 'wifiSsid'], ['dynamic', 'networkType']], render: (s) => str(s.dynamic.wifiSsid) },
      { label: <FormattedMessage id="device.telemetry.lastObservedWifi" defaultMessage="Last observed Wi-Fi" />, keys: [['dynamic', 'wifiLastObserved']], render: (s) => wifiLastObserved(s.dynamic.wifiLastObserved) },
      { label: 'Access point', keys: [['dynamic', 'wifiBssid']], render: (s) => str(s.dynamic.wifiBssid), mono: true },
      { label: 'Wi-Fi signal', keys: [['dynamic', 'wifiRssi']], render: (s) => (teleNum(s.dynamic.wifiRssi) != null ? `${s.dynamic.wifiRssi} dBm` : undefined) },
      { label: 'Link speed', keys: [['dynamic', 'wifiLinkSpeedMbps']], render: (s) => (teleNum(s.dynamic.wifiLinkSpeedMbps) != null ? `${s.dynamic.wifiLinkSpeedMbps} Mbps` : undefined) },
      { label: 'Local IP', keys: [['dynamic', 'ipAddress']], render: (s) => str(s.dynamic.ipAddress), mono: true },
      { label: 'Public IP', keys: [['top', 'publicIp']], render: (s) => str(s.top.publicIp), mono: true },
      { label: 'Mobile operator', keys: [['dynamic', 'cellularOperator'], ['dynamic', 'networkType']], render: (s) => str(s.dynamic.cellularOperator) },
      { label: 'Mobile signal', keys: [['dynamic', 'cellularSignalLevel']], render: (s) => (teleNum(s.dynamic.cellularSignalLevel) != null ? `${s.dynamic.cellularSignalLevel} of 4` : undefined) },
      { label: 'Roaming', keys: [['dynamic', 'roaming']], render: (s) => yesNo(s.dynamic.roaming) },
    ],
  },
  {
    title: 'State',
    rows: [
      { label: 'Screen', keys: [['dynamic', 'screenOn']], render: (s) => yesNo(s.dynamic.screenOn, 'On', 'Off') },
      { label: 'Kiosk', keys: [['dynamic', 'kioskActive'], ['dynamic', 'kioskWaitsFor']], render: (s) => (s.waitsForSetup ? <FormattedMessage {...setupWaitMessages.waiting} /> : yesNo(s.dynamic.kioskActive, 'Running', 'Off')) },
      { label: 'Foreground app', keys: [['dynamic', 'foregroundApp']], render: (s) => str(s.dynamic.foregroundApp), mono: true },
      { label: 'Uptime', keys: [['dynamic', 'uptimeMs']], render: (s) => (teleNum(s.dynamic.uptimeMs) != null ? duration(s.dynamic.uptimeMs as number) : undefined) },
      { label: 'Last boot', keys: [['dynamic', 'lastBootAt']], render: (s) => (teleNum(s.dynamic.lastBootAt) ? fmtDateTime(s.dynamic.lastBootAt as number) : undefined) },
    ],
  },
  {
    title: 'Location',
    rows: [
      {
        label: 'Last fix',
        keys: [['dynamic', 'location']],
        render: (s) => {
          const l = cleanLocation(s.dynamic.location);
          if (!l) return undefined;
          const bits = [fmtCoords(l)];
          if (l.accuracyM != null) bits.push(`±${Math.round(l.accuracyM)} m`);
          if (l.provider) bits.push(providerLabel(l.provider) ?? l.provider);
          if (l.capturedAt) bits.push(fmtDateTime(l.capturedAt));
          return bits.join(' · ');
        },
      },
    ],
  },
  {
    title: 'Security',
    rows: [
      { label: 'Device owner', keys: [['security', 'isDeviceOwner']], render: (s) => yesNo(s.security.isDeviceOwner) },
      { label: 'Storage encrypted', keys: [['security', 'storageEncrypted']], render: (s) => yesNo(s.security.storageEncrypted) },
      { label: 'Screen lock set', keys: [['security', 'deviceSecure']], render: (s) => yesNo(s.security.deviceSecure) },
      { label: 'USB debugging', keys: [['security', 'adbEnabled']], render: (s) => yesNo(s.security.adbEnabled, 'On', 'Off') },
      { label: 'Developer options', keys: [['security', 'devOptionsEnabled']], render: (s) => yesNo(s.security.devOptionsEnabled, 'On', 'Off') },
      { label: 'Unknown sources', keys: [['security', 'unknownSourcesAllowed']], render: (s) => yesNo(s.security.unknownSourcesAllowed, 'Allowed', 'Blocked') },
      {
        label: 'Patch age',
        keys: [['security', 'patchAgeDays']],
        render: (s) => (teleNum(s.security.patchAgeDays) != null ? `${s.security.patchAgeDays} day${s.security.patchAgeDays === 1 ? '' : 's'}` : undefined),
      },
    ],
  },
  {
    title: 'Identity',
    rows: [
      { label: 'Serial', keys: [['identity', 'serial']], render: (s) => str(s.identity.serial), mono: true },
      { label: 'IMEI', keys: [['identity', 'imei']], render: (s) => list(s.identity.imei), mono: true },
      { label: 'IMSI', keys: [['identity', 'imsi']], render: (s) => list(s.identity.imsi), mono: true },
      { label: 'ICCID', keys: [['identity', 'iccid']], render: (s) => list(s.identity.iccid), mono: true },
      { label: 'Phone number', keys: [['identity', 'phoneNumber']], render: (s) => list(s.identity.phoneNumber), mono: true },
    ],
  },
];

/** Raw value as the classic TelemetryCard showed it. */
function raw(v: unknown): string {
  if (v === null || v === undefined) return DASH;
  if (Array.isArray(v)) return v.length ? v.map((x) => (typeof x === 'object' ? JSON.stringify(x) : String(x))).join(', ') : DASH;
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
}

export function telemetryGroups(t: TelemetrySnapshot, waitsForSetup?: boolean): Array<{ title: string; items: KeyValueItem[] }> {
  const top = teleObj(t);
  const s: Snap = {
    hardware: teleObj(top.hardware),
    dynamic: teleObj(top.dynamic),
    security: teleObj(top.security),
    identity: teleObj(top.identity),
    top,
    waitsForSetup,
  };
  const used = new Set<string>();
  const out: Array<{ title: string; items: KeyValueItem[] }> = [];
  for (const g of GROUPS) {
    const items: KeyValueItem[] = [];
    for (const r of g.rows) {
      const present = r.keys.some(([sec, k]) => k in s[sec]);
      r.keys.forEach(([sec, k]) => used.add(`${sec}.${k}`));
      if (!present) continue;
      const v = r.render(s);
      items.push({ key: r.keys[0].join('.'), label: r.label, value: v ?? DASH, mono: r.mono && v != null });
    }
    if (items.length) out.push({ title: g.title, items });
  }
  // Performance has its own allowlisted card. Never echo the original payload in Other.
  used.add('top.performance');
  // Anything else the agent sent (older or newer agents): listed raw, like the classic dump.
  const other: KeyValueItem[] = [];
  for (const sec of ['hardware', 'dynamic', 'security', 'identity'] as const) {
    for (const [k, v] of Object.entries(s[sec])) {
      if (!used.has(`${sec}.${k}`)) other.push({ key: `${sec}.${k}`, label: k, value: raw(v), mono: true });
    }
  }
  for (const [k, v] of Object.entries(top)) {
    if (['hardware', 'dynamic', 'security', 'identity'].includes(k) || used.has(`top.${k}`)) continue;
    other.push({ key: `top.${k}`, label: k, value: raw(v), mono: true });
  }
  if (other.length) out.push({ title: 'Other', items: other });
  return out;
}

type TeleGroup = { title: string; items: KeyValueItem[] };

/**
 * Where each telemetry group sits in the bento grid: the first (Hardware, the longest) is the tall cell, the next two
 * stack beside it, the rest pair up in halves, and an odd last one takes the full width with its rows in two
 * columns. Every row of the grid is filled edge to edge, so there are no holes at any width; below the grid's
 * breakpoints every cell takes the full width (ui/Grid.css).
 */
function telemetryLayout(groups: TeleGroup[]): Array<{ group: TeleGroup; span: 6 | 12; rows: 1 | 2; wide: boolean }> {
  if (groups.length === 1) return [{ group: groups[0], span: 12, rows: 1, wide: true }];
  const out: Array<{ group: TeleGroup; span: 6 | 12; rows: 1 | 2; wide: boolean }> = [];
  let rest = groups;
  if (groups.length >= 3) {
    out.push({ group: groups[0], span: 6, rows: 2, wide: false });
    out.push({ group: groups[1], span: 6, rows: 1, wide: false });
    out.push({ group: groups[2], span: 6, rows: 1, wide: false });
    rest = groups.slice(3);
  }
  rest.forEach((group, i) => {
    const alone = rest.length % 2 === 1 && i === rest.length - 1;
    out.push({ group, span: alone ? 12 : 6, rows: 1, wide: alone });
  });
  return out;
}

const performanceCounters = defineMessages({
  samples: { id: 'device.performance.samples', defaultMessage: 'Check-ins sampled' },
  successes: { id: 'device.performance.successes', defaultMessage: 'Successful check-ins' },
  failures: { id: 'device.performance.failures', defaultMessage: 'Failed check-ins' },
  coalesced: { id: 'device.performance.coalesced', defaultMessage: 'Requests combined' },
  reconnects: { id: 'device.performance.reconnects', defaultMessage: 'WebSocket reconnections' },
  vpnRestores: { id: 'device.performance.vpnRestores', defaultMessage: 'VPN recoveries' },
});

const performanceTimings = defineMessages({
  lastMs: { id: 'device.performance.last', defaultMessage: 'Last successful check-in' },
  averageMs: { id: 'device.performance.average', defaultMessage: 'Average check-in time' },
  p95Ms: { id: 'device.performance.p95', defaultMessage: 'Check-in time (P95)' },
  httpMs: { id: 'device.performance.http', defaultMessage: 'HTTP request' },
  stateMs: { id: 'device.performance.state', defaultMessage: 'Device state collection' },
  telemetryMs: { id: 'device.performance.telemetry', defaultMessage: 'Telemetry collection' },
  locationMs: { id: 'device.performance.location', defaultMessage: 'Location collection' },
  vpnMs: { id: 'device.performance.vpn', defaultMessage: 'VPN status collection' },
});

function metric(value: unknown, maximum = 2_147_483_647): number | undefined {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= maximum ? value : undefined;
}

function AgentPerformanceCard({ data }: { data: Record<string, unknown> }) {
  const intl = useIntl();
  const items: KeyValueItem[] = [];
  for (const [key, message] of Object.entries(performanceCounters)) {
    const n = metric(data[key], key === 'samples' ? 128 : undefined);
    if (n == null) return null;
    items.push({ key, label: intl.formatMessage(message), value: intl.formatNumber(n) });
  }
  for (const [key, message] of Object.entries(performanceTimings)) {
    const ms = metric(data[key]);
    const value = ms == null ? DASH : intl.formatMessage(
      { id: 'device.performance.milliseconds', defaultMessage: '{value, number} ms' }, { value: ms },
    );
    items.push({ key, label: intl.formatMessage(message), value });
  }
  const title = intl.formatMessage({ id: 'device.performance.title', defaultMessage: 'Agent performance' });
  return (
    <GridCell>
      <Card as="section" aria-label={title} className="v2-device-tele__card">
        <CardHeader
          title={title}
          level={3}
          spacing={8}
          subtitle={<FormattedMessage
            id="device.performance.window"
            defaultMessage="Check-in times cover up to 128 recent successes. Counters cover the last 24 hours or the time since the agent started, whichever is shorter."
          />}
        />
        <KeyValueList items={items} columns={2} />
      </Card>
    </GridCell>
  );
}

interface PollFailure { lastSuccess: number | null; retry: () => void }

function RefreshWarning({ lastSuccess, retry }: PollFailure) {
  return (
    <Callout tone="warn" role="alert">
      {lastSuccess === null ? (
        <FormattedMessage id="device.refresh.failed" defaultMessage="Could not load this section. Retrying automatically." />
      ) : (
        <FormattedMessage id="device.refresh.stale" defaultMessage="Data may be out of date. Last loaded {time} ({age})."
          values={{ time: fmtDateTime(lastSuccess), age: <RelativeTime value={lastSuccess} seconds /> }} />
      )}{' '}
      <Button size="sm" onClick={retry}><FormattedMessage id="device.refresh.retry" defaultMessage="Retry" /></Button>
    </Callout>
  );
}

export function TelemetryTab({ failure, telemetry, loaded, reportedAt, waitsForSetup }: {
  failure?: PollFailure; telemetry: TelemetrySnapshot | null; loaded: boolean; reportedAt?: number; waitsForSetup?: boolean;
}) {
  if (!telemetry) {
    if (failure) return <RefreshWarning {...failure} />;
    if (!loaded) {
      return (
        <Grid stretch aria-busy="true">
          {[6, 6, 6, 6].map((span, i) => (
            <GridCell key={i} span={span as 6}>
              <Card>
                <SkeletonFacts count={i === 0 ? 8 : 4} label={i === 0 ? 'Loading telemetry' : undefined} />
              </Card>
            </GridCell>
          ))}
        </Grid>
      );
    }
    return (
      <Card>
        <EmptyState icon={<IconPulse />} title="No telemetry yet">
          The agent reports its hardware, network and battery details at check-in.
        </EmptyState>
      </Card>
    );
  }
  const layout = telemetryLayout(telemetryGroups(telemetry, waitsForSetup));
  return (
    <div className="v2-device-tele">
      {failure && <RefreshWarning {...failure} />}
      {reportedAt && !failure ? (
        <p className="v2-device-meta v2-device-tele__when">
          Reported <RelativeTime value={reportedAt} style="long" seconds />
        </p>
      ) : null}
      <Grid stretch className="v2-device-tele__grid">
        {telemetry.performance != null && <AgentPerformanceCard data={teleObj(telemetry.performance)} />}
        {layout.map(({ group, span, rows, wide }) => (
          <GridCell key={group.title} span={span} rows={rows}>
            <Card as="section" aria-label={group.title} className="v2-device-tele__card">
              <CardHeader title={group.title} level={3} spacing={8} />
              <KeyValueList items={group.items} columns={wide ? 2 : 1} />
            </Card>
          </GridCell>
        ))}
      </Grid>
    </div>
  );
}

/* ===============================================================================================================
   Activity: device events and the full command history
   =============================================================================================================== */

export function EventIcon({ type }: { type: string }) {
  if (type.startsWith('android_user_')) return <IconUsers size={15} />;
  switch (type) {
    case 'boot':
      return <IconPower size={15} />;
    case 'appInstalled':
      return <IconDownload size={15} />;
    case 'appUninstalled':
      return <IconTrash size={15} />;
    case 'commandResult':
      return <IconControl size={15} />;
    case 'connectivityChange':
      return <IconNetwork size={15} />;
    case 'lowBattery':
      return <IconBattery size={15} />;
    case 'enrolled':
      return <IconEnroll size={15} />;
    case 'kioskPinLockout':
      return <IconLock size={15} />;
    case 'kioskCrashLoop':
    case 'wipeNotStarted':
    case 'storageRecovered':
    case 'configReapplyFailed':
    case 'eventsDropped':
    case 'appsNotHidden':
    case 'launchersUnhidden':
      return <IconAlert size={15} />;
    case 'kioskExit':
      return <IconExitKiosk size={15} />;
    case 'kioskReturn':
      return <IconEnterKiosk size={15} />;
    default:
      return <IconInfo size={15} />;
  }
}

export function ActivityTab({
  deviceId,
  canApproveDiagnostics,
  events,
  eventsLoaded,
  eventsFailure,
  commands,
  commandsLoaded,
  commandsFailure,
  now,
}: {
  deviceId: number | string;
  canApproveDiagnostics: boolean;
  events: DeviceEvent[];
  eventsLoaded: boolean;
  eventsFailure?: PollFailure;
  commands: CommandHistoryItem[];
  commandsLoaded: boolean;
  commandsFailure?: PollFailure;
  now: number;
}) {
  const intl = useIntl();
  const titleId = useId();
  const tabId = useId();
  const [params, setParams] = useSearchParams();
  const view = params.get('activity') === 'commands' ? 'commands' : 'events';
  const failure = view === 'commands' ? commandsFailure : eventsFailure;
  const [diagnostics, setDiagnostics] = useState(false);
  const [eventPage, setEventPage] = useState(1);
  const eventId = params.get('event');
  const linkedIndex = eventId ? events.findIndex((e) => String(e.id) === eventId) : -1;
  const page = linkedIndex >= 0 ? Math.floor(linkedIndex / ACTIVITY_PAGE_SIZE) + 1
    : Math.min(eventPage, Math.ceil(events.length / ACTIVITY_PAGE_SIZE) || 1);
  const target = useRef<HTMLSpanElement>(null);
  const found = linkedIndex >= 0;
  useLayoutEffect(() => {
    if (view !== 'events' || !found) return;
    target.current?.focus({ preventScroll: true });
    target.current?.closest('li')?.scrollIntoView?.({ block: 'center' });
  }, [eventId, found, view]);
  const [filter, setFilter] = useState({ search: '', status: '', page: 1 });
  const linkedId = params.get('command');
  const navigation = useNavigationType();
  const eventOrigin = useRef<{ href: string; top: number } | null>(null);
  useLayoutEffect(() => {
    const origin = eventOrigin.current;
    if (!origin || view !== 'events') return;
    eventOrigin.current = null;
    if (navigation !== 'POP') return;
    const links = document.getElementById(titleId)?.closest('.v2-card')?.querySelectorAll('a');
    const link = Array.from(links ?? []).find((a) => a.href === origin.href);
    link?.focus({ preventScroll: true });
    window.scrollTo(0, origin.top);
  }, [view, navigation, titleId]);
  const eventsTitle = intl.formatMessage({ id: 'device.activity.events', defaultMessage: 'Events' });
  const commandsTitle = intl.formatMessage({ id: 'device.activity.commands', defaultMessage: 'Commands' });
  return (
    <>
      <div className="v2-device-activity__views">
        <Tabs<'events' | 'commands'>
          idBase={tabId}
          aria-label={intl.formatMessage({ id: 'device.activity.history', defaultMessage: 'Activity history' })}
          items={[
            { key: 'events', label: eventsTitle, count: eventsLoaded ? events.length : undefined },
            { key: 'commands', label: commandsTitle, count: commandsLoaded ? commands.length : undefined },
          ]}
          value={view}
          onChange={(key, via) => {
            if (key === view) return;
            const next = new URLSearchParams(params);
            next.delete('event');
            if (key === 'commands') next.set('activity', key);
            else next.delete('activity');
            setParams(next, { replace: via === 'keyboard', preventScrollReset: true });
          }}
        />
        {canApproveDiagnostics && (
          <Button size="sm" aria-expanded={diagnostics} onClick={() => setDiagnostics(!diagnostics)}>
            <FormattedMessage id="device.activity.diagnostics" defaultMessage="Diagnostics · Phone code required" />
          </Button>
        )}
      </div>
      {canApproveDiagnostics && diagnostics ? <DeviceDiagnosticsApproval key={deviceId} deviceId={deviceId} /> : null}
      <TabPanel idBase={tabId} tabKey={view}>
        {failure && <RefreshWarning {...failure} />}
        {failure?.lastSuccess === null ? null : view === 'events' ? (
          <Card padding="list" clip aria-labelledby={titleId} onClickCapture={(e) => {
            const link = e.target instanceof Element ? e.target.closest('a') : null;
            if (link) eventOrigin.current = { href: link.href, top: window.scrollY };
          }}>
            <CardHeader
              inset
              title={eventsTitle}
              titleId={titleId}
              actions={<span className="v2-device-meta">
                <FormattedMessage id="device.activity.eventLimit" defaultMessage="Up to 200 recent events" />
              </span>}
            />
            {eventId && eventsLoaded && !found && (
              <div role="status" className="v2-device-cmds__empty">
                <FormattedMessage id="device.activity.missingEvent" defaultMessage="This event is outside the latest 200 events or is no longer available." />
              </div>
            )}
            {events.length > ACTIVITY_PAGE_SIZE && (
              <Pagination page={page} pageSize={ACTIVITY_PAGE_SIZE} total={events.length} noun={eventsTitle} onPageChange={(value) => {
                setEventPage(value);
                if (!eventId) return;
                const next = new URLSearchParams(params);
                next.delete('event');
                setParams(next, { replace: true, preventScrollReset: true });
              }} />
            )}
            {!eventsLoaded && !events.length ? (
              <SkeletonRows compact count={4} label="Loading events" />
            ) : events.length ? (
              <ActivityList aria-label="Device events">
                {events.slice((page - 1) * ACTIVITY_PAGE_SIZE, page * ACTIVITY_PAGE_SIZE).map((e) => {
                  const detail = eventDetail(e, { commands, intl });
                  return (
                    <ActivityRow
                      key={e.id}
                      icon={<EventIcon type={e.type} />}
                      tone={eventTone(e.type)}
                      who={eventId === String(e.id)
                        ? <span ref={target} tabIndex={-1} aria-current="true" className="v2-device-linked-event">{eventLabel(intl, e.type)}</span>
                        : eventLabel(intl, e.type)}
                      whoTo={commandActivityPath(deviceId, e)}
                      what={detail ? <span className="v2-device-evdetail">{detail}</span> : ''}
                      when={<RelativeTime value={e.ts} />}
                    />
                  );
                })}
              </ActivityList>
            ) : (
              <div className="v2-device-cmds__empty">
                <EmptyState bare icon={<IconHistory />} title="No events yet">
                  Boots, app installs, network changes and low battery show up here.
                </EmptyState>
              </div>
            )}
          </Card>
        ) : (
          <CommandsCard
            title={commandsTitle} items={commands} now={now} loaded={commandsLoaded}
            filter={linkedId ? { search: linkedId, status: params.get('result') ?? '', page: 1 } : filter}
            exact={!!linkedId}
            created={linkedId ? params.get('created') : null}
            onFilter={(nextFilter) => {
              setFilter(nextFilter);
              if (linkedId) {
                const next = new URLSearchParams(params);
                if (nextFilter.search !== linkedId) {
                  next.delete('command');
                  next.delete('created');
                  next.delete('result');
                } else if (nextFilter.status) next.set('result', nextFilter.status);
                else next.delete('result');
                setParams(next, { replace: true, preventScrollReset: true });
              }
            }}
          />
        )}
      </TabPanel>
    </>
  );
}

/* ===============================================================================================================
   Location history (classic LocationPanel)
   =============================================================================================================== */

/** The Location tab's saved look: the map's tiles greyed (the default) or in OpenStreetMap's colours. */
type MapBase = 'muted' | 'standard';
const locationMessages = defineMessages({
  muted: { id: 'device.location.tilesMuted', defaultMessage: 'Muted' },
  standard: { id: 'device.location.tilesStandard', defaultMessage: 'Standard' },
  tiles: { id: 'device.location.tiles', defaultMessage: 'Map tiles' },
});
const listMessages = defineMessages<{ title: { count: number } }>({
  title: { id: 'device.location.list', defaultMessage: 'Locations ({count})' },
});
const coordsMessage = defineMessages({
  label: { id: 'device.location.coordinates', defaultMessage: 'Coordinates' },
});
const parseLocationView = (raw: unknown): { base: MapBase } => ({
  base: field(raw, 'base') === 'standard' ? 'standard' : 'muted',
});

const fixKey = (f: LocationFix) => f.id ?? f.capturedAt;

/**
 * Every fix, newest first; picking a row shows its coordinates under it. Up to 500 rows, so they share one tab stop:
 * the arrow keys, Home and End move between them.
 */
function LocationList({ fixes, labelledBy }: { fixes: LocationFix[]; labelledBy: string }) {
  const [picked, setPicked] = useState<number | null>(null);
  const [focused, setFocused] = useState<number | null>(null);
  const stop = fixes.some((f) => fixKey(f) === focused) ? focused : fixKey(fixes[0]);
  const onKeyDown = (e: KeyboardEvent<HTMLOListElement>) => {
    const rows = [...e.currentTarget.querySelectorAll('button')];
    const at = rows.findIndex((r) => r === document.activeElement);
    const to = { ArrowDown: at + 1, ArrowUp: at - 1, Home: 0, End: rows.length - 1 }[e.key];
    if (to === undefined) return;
    e.preventDefault();
    rows[Math.min(Math.max(to, 0), rows.length - 1)].focus();
  };
  return (
    // Focusable: it scrolls, and a keyboard must reach every fix (2.1.1).
    <ol tabIndex={0} aria-labelledby={labelledBy} onKeyDown={onKeyDown}>
      {fixes.map((f, i) => {
        const key = fixKey(f);
        const open = key === picked;
        return (
          <li key={key} className={i === 0 ? 'is-latest' : undefined}>
            <span className="v2-device-loclist__mark" aria-hidden="true" />
            <button
              type="button"
              className="v2-device-loclist__row"
              aria-expanded={open}
              tabIndex={key === stop ? 0 : -1}
              onFocus={() => setFocused(key)}
              onClick={() => setPicked(open ? null : key)}
            >
              <span className="v2-device-loclist__when">{fmtDateTime(f.capturedAt)}</span>
              <span className="v2-device-loclist__meta">
                {[
                  f.accuracy != null ? `±${Math.round(f.accuracy)} m` : null,
                  f.provider || null,
                  i === 0 ? 'Latest' : i === fixes.length - 1 ? 'Oldest' : null,
                ]
                  .filter(Boolean)
                  .join(' · ') || DASH}
              </span>
              <IconChevronDown />
            </button>
            {open ? (
              <span className="v2-device-loclist__coords">
                <span className="v2-visually-hidden">
                  <FormattedMessage {...coordsMessage.label} />{' '}
                </span>
                {fmtCoords(f)}
              </span>
            ) : null}
          </li>
        );
      })}
    </ol>
  );
}

export function LocationTab({
  policy,
  policyChanged,
  policyError,
  onOpenPolicy,
  fixes,
  error,
  doNotTrack,
  onRefresh,
  refreshing,
  range,
  onRangeChange,
}: {
  fixes: LocationFix[] | null;
  policy?: DeviceLocationPolicy | null;
  policyChanged?: boolean;
  policyError?: string | null;
  onOpenPolicy?: () => void;
  error: string | null;
  doNotTrack: boolean | null;
  /** Loads the fixes again: the error's Retry (a check-in reloads them on its own). */
  onRefresh: () => void;
  refreshing: boolean;
  /** Hours back from now; 0 is All. */
  range: number;
  onRangeChange: (hours: number) => void;
}) {
  const intl = useIntl();
  const titleId = useId();
  const listId = useId();
  const inRange = rangePhrase(range);
  const [view, setView] = useSavedView('device-location', parseLocationView);
  const map = fixes && fixes.length > 0;
  return (
    <Card aria-labelledby={titleId} gap={16} className="v2-device-loc">
      {/* No Refresh: the fixes reload on every check-in. The title and the range share a line, the count runs under the
          title, and the map's tiles switch under the range. */}
      <CardHeader
        className="v2-device-loc__head"
        title="Location history"
        titleId={titleId}
        subtitle={
          fixes ? (
            <>
              {fixesCount(fixes.length, range)}
              {fixes[0] ? (
                <>
                  {' · latest '}
                  <RelativeTime value={fixes[0].capturedAt} />
                </>
              ) : null}
            </>
          ) : undefined
        }
        actions={
          <>
            <Segmented
              size="sm"
              aria-label="Time range"
              options={LOCATION_RANGES.map((r) => ({ value: r.value, label: intl.formatMessage(r.label) }))}
              value={range}
              onChange={onRangeChange}
            />
            {map ? (
              <Segmented
                size="sm"
                aria-label={intl.formatMessage(locationMessages.tiles)}
                options={[
                  { value: 'muted', label: intl.formatMessage(locationMessages.muted) },
                  { value: 'standard', label: intl.formatMessage(locationMessages.standard) },
                ]}
                value={view.base}
                onChange={(v) => setView({ base: v as MapBase })}
              />
            ) : null}
          </>
        }
      />
      <LocationPolicySummary policy={policy ?? null} onOpen={onOpenPolicy} changed={policyChanged} error={policyError} />
      {error ? <ErrorState thing="the location history" detail={error} onRetry={onRefresh} retrying={refreshing} /> : null}
      {doNotTrack ? (
        <Callout tone="info" icon={<IconInfo />}>
          <FormattedMessage
            id="device.locationPolicy.historyStopped"
            defaultMessage="Location reporting is effectively off for this device. Existing points may have been reported before this policy took effect."
          />
        </Callout>
      ) : null}
      {!fixes && !error ? (
        <div role="status">
          <span className="v2-visually-hidden">Loading the location history</span>
          <Skeleton className="v2-device-loc__skel" />
        </div>
      ) : null}
      {fixes && fixes.length === 0 && inRange ? (
        <EmptyState bare icon={<IconPin />} title={`No location in ${inRange}`}>
          Pick a longer range, or All.
        </EmptyState>
      ) : null}
      {fixes && fixes.length === 0 && !inRange && !doNotTrack ? (
        <EmptyState bare icon={<IconPin />} title="No location reported yet">
          <FormattedMessage id="device.locationPolicy.noFix" defaultMessage="The first point will appear when the device reports a location." />
        </EmptyState>
      ) : null}
      {map ? (
        // The map's marks open their details on a pointer only; the same fixes as text beside it, for keyboards and
        // screen readers (2.1.1, 1.1.1). From 1100 px the list sits beside the map, as tall as it, and scrolls.
        <div className="v2-device-loc__body">
          <LocationMap
            fixes={fixes}
            fitKey={range}
            muted={view.base === 'muted'}
            label={`Map of the device’s ${inRange ? `locations in ${inRange}` : 'recent locations'}`}
          />
          <section className="v2-device-loclist" aria-labelledby={listId}>
            <h3 id={listId} className="v2-eyebrow">
              <FormattedMessage {...listMessages.title} values={{ count: fixes.length }} />
            </h3>
            <LocationList fixes={fixes} labelledBy={listId} />
          </section>
        </div>
      ) : null}
    </Card>
  );
}
