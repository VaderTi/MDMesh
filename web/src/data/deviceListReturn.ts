import { useState, type RefObject } from 'react';
import { useLocation, useOutletContext } from 'react-router';
import type { DeviceKind } from '../ui/DeviceGlyph';
import type { IssueKind } from './fleetHealth';

/** Only this account's last list → device transition. No query or selection in URLs, history or storage. */
export interface DeviceListReturn {
  key: string;
  search: string;
  q: string;
  issue: IssueKind | null;
  type: 'all' | DeviceKind;
  android: string;
  minimum: string;
  maximum: string;
  dupOnly: boolean;
  page: number;
  row: number;
  top: number;
  order: number[];
}

export function useDeviceListReturn() {
  const memory = useOutletContext<RefObject<DeviceListReturn | null> | null>();
  const location = useLocation();
  // Capture on entry so tab switches and list filter changes can replace their history state independently.
  const [origin] = useState(() => {
    const saved = memory?.current;
    return saved && (location.key === saved.key || location.state?.deviceList === saved.key) ? saved : null;
  });
  return { origin, memory, location };
}
