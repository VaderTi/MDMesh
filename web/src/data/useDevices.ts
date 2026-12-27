import { useCallback, useEffect, useEffectEvent, useRef, useState } from 'react';
import {
  searchDevices,
  unassignedTotal,
  type DeviceView,
  type DeviceSearchRequest,
  type ConfigurationLookup,
} from '../api/devices';
import { ApiError } from '../api/client';
import { apiErrorText } from '../api/errorText';

export type DeviceFilters = Pick<DeviceSearchRequest, 'minAndroidUsers' | 'maxAndroidUsers' | 'sync' | 'configurationId' | 'unassignedOnly'>;

/** A server-only filter changed: the previous rows cannot stand in for the new slice. */
export const sameDeviceScope = (a: DeviceFilters | null, b: DeviceFilters) =>
  a?.sync === b.sync && a?.configurationId === b.configurationId && a?.unassignedOnly === b.unassignedOnly;

export const UNASSIGNED_UNAVAILABLE = 'devices.unassigned.unavailable';

export interface DevicesState {
  devices: DeviceView[];
  total: number;
  /** The current response's fleet total, only when this query was unfiltered. */
  fleetTotal: number | null;
  loadedAt: number | null;
  configurations: Record<string, ConfigurationLookup>;
  loading: boolean;
  error: string | null;
  /** Whether we have a successful answer for this query, even if a refresh failed. */
  known: boolean;
  /** The search value the shown list answers (the latest request's, once its answer is in). */
  query: string;
  /** Loads the list for `value`; an answer that arrives after a newer request's is dropped. */
  reload: (value?: string, range?: DeviceFilters, background?: AbortSignal) => Promise<void>;
}

export const DEVICES_REFRESH_MS = 60_000;

/** Only an idle, visible list polls. Returning to the tab refreshes it immediately. */
export function useDeviceRefresh(enabled: boolean, refresh: (signal: AbortSignal) => Promise<void>) {
  const run = useEffectEvent(refresh);
  useEffect(() => {
    if (!enabled) return;
    let active: AbortController | null = null;
    let timer: ReturnType<typeof setTimeout>;
    const schedule = () => {
      if (!document.hidden) timer = setTimeout(poll, DEVICES_REFRESH_MS);
    };
    const poll = async () => {
      if (document.hidden || active) return;
      clearTimeout(timer);
      const request = new AbortController();
      active = request;
      await run(request.signal);
      if (request.signal.aborted) return;
      active = null;
      schedule();
    };
    const pause = () => {
      clearTimeout(timer);
      active?.abort();
      active = null;
    };
    const visibility = () => document.hidden ? pause() : void poll();
    schedule();
    document.addEventListener('visibilitychange', visibility);
    return () => {
      pause();
      document.removeEventListener('visibilitychange', visibility);
    };
  }, [enabled]);
}

/** The generic load failure (no reason known): ErrorState says "Couldn't load …" without repeating it. */
export const LOAD_DEVICES_FAILED = 'Failed to load devices.';
const EMPTY: DeviceView[] = [];

function messageFor(err: unknown): string {
  if (err instanceof ApiError) {
    if (err.httpStatus === 401 || err.httpStatus === 403)
      return 'Your session has expired. Sign in again.';
    return apiErrorText(err) || LOAD_DEVICES_FAILED;
  }
  return LOAD_DEVICES_FAILED;
}

export function useDevices(
  initialValue = '',
  pageSize = 1000,
  filters: DeviceFilters = {},
): DevicesState {
  const [devices, setDevices] = useState<DeviceView[]>([]);
  const [total, setTotal] = useState(0);
  const [fleetTotal, setFleetTotal] = useState<number | null>(null);
  const [loadedAt, setLoadedAt] = useState<number | null>(null);
  const last = useRef<DeviceSearchRequest | null>(null);
  const [configurations, setConfigurations] = useState<
    Record<string, ConfigurationLookup>
  >({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [known, setKnown] = useState(false);
  const [query, setQuery] = useState(initialValue);
  // Every request takes the next number; only the latest one's answer is applied, so a slow earlier search can
  // never overwrite a newer one (or a list loaded after unmount, which bumps it too).
  const seq = useRef(0);
  useEffect(() => () => void (seq.current += 1), []);

  const reload = useCallback(
    async (value = '', range: DeviceFilters = {}, background?: AbortSignal) => {
      const mine = ++seq.current;
      if (!background) {
        setLoading(true);
        setError(null);
      }
      const request = { value, pageSize, ...range };
      try {
        const res = await searchDevices(request, background);
        if (mine !== seq.current || background?.aborted) return;
        if (range.unassignedOnly && unassignedTotal(res) === null) throw new Error(UNASSIGNED_UNAVAILABLE);
        last.current = request;
        setDevices(res.devices?.items ?? []);
        setTotal(res.devices?.totalItemsCount ?? 0);
        const unfiltered = !value && !range.sync && range.configurationId == null && !range.unassignedOnly &&
          range.minAndroidUsers == null && range.maxAndroidUsers == null;
        setFleetTotal(unfiltered ? res.devices?.totalItemsCount ?? null : null);
        setLoadedAt(Date.now());
        setError(null);
        setConfigurations(res.configurations ?? {});
        setQuery(value);
        setKnown(true);
      } catch (err) {
        if (mine !== seq.current || background?.aborted) return;
        const unsupported = err instanceof Error && err.message === UNASSIGNED_UNAVAILABLE;
        setError(unsupported ? UNASSIGNED_UNAVAILABLE : messageFor(err));
        // A failed refresh can keep the snapshot of this search, never another query or a revoked view.
        const previous = last.current;
        const denied = err instanceof ApiError &&
          (err.httpStatus === 401 || err.httpStatus === 403 || err.message === 'error.permission.denied');
        if (!denied && !unsupported && previous?.value === value && sameDeviceScope(previous, range) &&
          previous.minAndroidUsers === range.minAndroidUsers &&
          previous.maxAndroidUsers === range.maxAndroidUsers) return;
        setFleetTotal(null);
        last.current = null;
        setLoadedAt(null);
        setKnown(false);
        setDevices([]);
        setTotal(0);
        setQuery(value);
      } finally {
        if (mine === seq.current) setLoading(false);
      }
    },
    [pageSize],
  );

  useEffect(() => {
    void reload(initialValue, filters);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [reload]);

  // Text and Android user ranges can be narrowed locally. A new server-only slice must never act on the old rows.
  if (known && !sameDeviceScope(last.current, filters)) {
    return { devices: EMPTY, total: 0, fleetTotal: null, loadedAt: null, configurations,
      loading: true, error: null, known: false, query, reload };
  }
  return { devices, total, fleetTotal, loadedAt, configurations, loading, error, known, query, reload };
}
