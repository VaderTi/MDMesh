import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { fmtDateTime } from '../ui/format';
import { telemetryGroups } from './DeviceDetailTabs';

const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/wifi-telemetry-history.json'), 'utf8'));

const network = (wifiLastObserved: unknown) => telemetryGroups({
  dynamic: { ...vector.background, wifiLastObserved },
})
  .find((group) => group.title === 'Network')!
  .items;

describe('historical Wi-Fi telemetry', () => {
  afterEach(() => vi.restoreAllMocks());

  it('shows a fresh historical SSID and timestamp in its own row', () => {
    const now = vector.now;
    vi.spyOn(Date, 'now').mockReturnValue(now);

    const rows = network(vector.history);
    expect(rows.find((row) => row.label === 'Wi-Fi network')?.value).toBe('—');
    expect(rows.find((row) => row.key === 'dynamic.wifiLastObserved')?.value)
      .toBe(`Office · ${fmtDateTime(vector.observedAt)}`);
  });

  it('hides stale, malformed, and future observations', () => {
    const now = 1_800_000_000_000;
    vi.spyOn(Date, 'now').mockReturnValue(now);

    for (const value of [
      { ssid: 'Old', observedAt: now - 15 * 60_000 - 1 },
      { ssid: 'Future', observedAt: now + 1 },
      { ssid: 'No time' },
      { ssid: '', observedAt: now },
      'Office',
      ['Office', now],
    ]) {
      expect(network(value).find((row) => row.key === 'dynamic.wifiLastObserved')?.value).toBe('—');
    }
  });
});
