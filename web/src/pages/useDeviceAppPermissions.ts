import { useCallback, useEffect, useRef, useState } from 'react';
import { useIntl } from 'react-intl';
import { ApiError, isUnreachable } from '../api/client';
import type { CommandHistoryItem } from '../api/commands';
import {
  getDeviceAppPermissions, saveDeviceAppPermissions, type DeviceAppPermissions, type DevicePermissionChange,
} from '../api/deviceAppPermissions';
import { useToast } from '../ui';

type Read = DeviceAppPermissions | 'denied' | 'unavailable';
type Draft = { version: string; changes: Map<string, DevicePermissionChange>; stale?: boolean };
const maxChanges = 256;

export function useDeviceAppPermissions(number: string, history: readonly CommandHistoryItem[], refresh: () => void) {
  const intl = useIntl();
  const toast = useToast();
  const [read, setRead] = useState<Read>();
  const [draft, setDraft] = useState<Draft>();
  const [saving, setSaving] = useState(false);
  const request = useRef<AbortController | null>(null);
  const writing = useRef(false);
  const active = useRef(true);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
      request.current?.abort();
      request.current = null;
    };
  }, [number]);
  const load = useCallback(async () => {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    try {
      const policy = await getDeviceAppPermissions(number, controller.signal);
      if (!controller.signal.aborted) setRead(policy?.version && Array.isArray(policy.apps) ? policy : 'unavailable');
    } catch (err) {
      if (!controller.signal.aborted) setRead(err instanceof ApiError && err.message === 'error.permission.denied'
        ? 'denied' : 'unavailable');
    } finally {
      if (request.current === controller) request.current = null;
    }
  }, [number]);

  // The tab is mounted only while open, keyed by device. Each successful round of the page's
  // visibility-aware poll replaces history, even when the command list is unchanged.
  useEffect(() => {
    if (!writing.current) void load();
  }, [load, history]);

  const policy = typeof read === 'object' ? read : undefined;
  const count = draft?.changes.size ?? 0;
  const atLimit = count >= maxChanges;
  // Keep the first edit's version across polls. A new snapshot must never silently rebase a pending batch.
  const stale = !!draft && (draft.stale || (!!policy && draft.version !== policy.version));
  function select(key: string, change?: DevicePermissionChange) {
    if (!policy?.canEdit || stale || writing.current) return;
    setDraft(previous => {
      const changes = new Map(previous?.changes);
      if (change) {
        if (changes.size >= maxChanges && !changes.has(key)) return previous;
        changes.set(key, change);
      } else changes.delete(key);
      return changes.size ? { version: previous?.version ?? policy.version, changes } : undefined;
    });
  }

  async function save() {
    if (!draft || !policy?.canEdit || stale || writing.current) return;
    writing.current = true;
    request.current?.abort();
    request.current = null;
    setSaving(true);
    try {
      const updated = await saveDeviceAppPermissions(number, draft.version, [...draft.changes.values()]);
      if (!active.current) return;
      if (!updated?.version || !Array.isArray(updated.apps)) throw new Error();
      setRead(updated);
      setDraft(undefined);
      toast.push('ok', intl.formatMessage({ id: 'device.permissions.saved', defaultMessage: 'Permissions saved for {number}' }, { number }),
        !updated.changed ? intl.formatMessage({ id: 'device.permissions.unchanged', defaultMessage: 'The effective policy is unchanged.' })
          : updated.supported ? intl.formatMessage({ id: 'device.permissions.sync', defaultMessage: 'The device will apply the configuration at check-in. Scan again afterwards to verify access.' })
          : intl.formatMessage({ id: 'device.permissions.unsupported', defaultMessage: 'This agent has not reported support for app permission rules.' }));
      refresh();
    } catch (err) {
      if (!active.current) return;
      void load();
      if (isUnreachable(err)) {
        toast.push('warn',
          intl.formatMessage({ id: 'device.permissions.saveUnconfirmed', defaultMessage: 'Could not confirm the permission changes for {number}' }, { number }),
          intl.formatMessage({ id: 'device.permissions.recheck', defaultMessage: 'The server may have saved your changes. Check the latest rules before retrying.' }));
        return;
      }
      const stale = err instanceof ApiError && err.message === 'error.device.permissions.stale';
      if (stale) setDraft({ ...draft, stale: true });
      toast.push('err', intl.formatMessage({ id: 'device.permissions.saveError', defaultMessage: 'Could not save permissions for {number}' }, { number }),
        stale ? intl.formatMessage({ id: 'device.permissions.stale', defaultMessage: 'The rules changed. Review the latest settings and try again.' })
          : intl.formatMessage({ id: 'device.permissions.refused', defaultMessage: 'Check the current assignment, permission and your access before retrying.' }));
    } finally {
      writing.current = false;
      setSaving(false);
    }
  }

  return { policy, denied: read === 'denied', unavailable: read === 'unavailable',
    saving, save, count, changes: draft?.changes, stale, atLimit, select, discard: () => setDraft(undefined) };
}
