import { useCallback, useEffect, useRef, useState } from 'react';
import { useIntl } from 'react-intl';
import { ApiError } from '../api/client';
import type { CommandHistoryItem } from '../api/commands';
import {
  getDeviceAppPermissions, saveDeviceAppPermission, type DeviceAppPermissions, type DevicePermissionChange,
} from '../api/deviceAppPermissions';
import { useToast } from '../ui';

type Read = DeviceAppPermissions | 'denied' | 'unavailable';

export function useDeviceAppPermissions(number: string, history: readonly CommandHistoryItem[], refresh: () => void) {
  const intl = useIntl();
  const toast = useToast();
  const [read, setRead] = useState<Read>();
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

  async function save(change: DevicePermissionChange) {
    if (writing.current) return;
    writing.current = true;
    request.current?.abort();
    request.current = null;
    setSaving(true);
    try {
      const updated = await saveDeviceAppPermission(number, change);
      if (!active.current) return;
      if (!updated?.version || !Array.isArray(updated.apps)) throw new Error();
      setRead(updated);
      toast.push('ok', intl.formatMessage({ id: 'device.permissions.saved', defaultMessage: 'Permissions saved for {number}' }, { number }),
        !updated.changed ? intl.formatMessage({ id: 'device.permissions.unchanged', defaultMessage: 'The effective policy is unchanged.' })
          : updated.supported ? intl.formatMessage({ id: 'device.permissions.sync', defaultMessage: 'The device will apply the configuration at check-in. Scan again afterwards to verify access.' })
          : intl.formatMessage({ id: 'device.permissions.unsupported', defaultMessage: 'This agent has not reported support for app permission rules.' }));
      refresh();
    } catch (err) {
      if (!active.current) return;
      const stale = err instanceof ApiError && err.message === 'error.device.permissions.stale';
      toast.push('err', intl.formatMessage({ id: 'device.permissions.saveError', defaultMessage: 'Could not save permissions for {number}' }, { number }),
        stale ? intl.formatMessage({ id: 'device.permissions.stale', defaultMessage: 'The rules changed. Review the latest settings and try again.' })
          : intl.formatMessage({ id: 'device.permissions.refused', defaultMessage: 'Check the current assignment, permission and your access before retrying.' }));
      void load();
    } finally {
      writing.current = false;
      setSaving(false);
    }
  }

  return { policy: typeof read === 'object' ? read : undefined, denied: read === 'denied',
    unavailable: read === 'unavailable', saving, save };
}
