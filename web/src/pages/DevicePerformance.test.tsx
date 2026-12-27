import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { render } from '../test/render';
import { TelemetryTab } from './DeviceDetailTabs';

const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/agent-performance.json'), 'utf8'));
const card = () => screen.queryByRole('region', { name: 'Agent performance' });
const value = (label: string) => within(card()!).getByText(label, { selector: 'dt' }).nextElementSibling?.textContent;

describe('agent performance telemetry', () => {
  it('renders the shared snapshot once, with separate timing and counter windows', () => {
    render(<TelemetryTab telemetry={vector} loaded />);
    expect(screen.getByText(/128 recent successes.*24 hours/)).toBeTruthy();
    expect(value('Check-ins sampled')).toBe('20');
    expect(value('Successful check-ins')).toBe('24');
    expect(value('Failed check-ins')).toBe('1');
    expect(value('Requests combined')).toBe('2');
    expect(value('WebSocket reconnections')).toBe('3');
    expect(value('VPN recoveries')).toBe('0');
    expect(value('Last successful check-in')).toBe('190 ms');
    expect(value('Average check-in time')).toBe('204 ms');
    expect(value('Check-in time (P95)')).toBe('330 ms');
    expect(value('Device state collection')).toBe('12 ms');
    expect(value('Telemetry collection')).toBe('91 ms');
    expect(value('Location collection')).toBe('30 ms');
    expect(value('VPN status collection')).toBe('5 ms');
    expect(value('HTTP request')).toBe('74 ms');
    expect(screen.queryByText('performance', { selector: 'dt' })).toBeNull();
    expect(screen.getByRole('region', { name: 'Battery' })).toBeTruthy();
  });

  it('keeps zeroes, marks absent or invalid timings and never displays unknown performance fields', () => {
    const performance = {
      samples: 128, successes: 2_147_483_647, failures: 0, coalesced: 0, reconnects: 0, vpnRestores: 0,
      vpnMs: 0, lastMs: null, httpMs: -2, averageMs: 3.2, locationMs: '30', p95Ms: 2_147_483_648,
      lastError: 'private error',
    };
    render(<TelemetryTab telemetry={{ performance }} loaded />);
    expect(value('Check-ins sampled')).toBe('128');
    expect(value('Successful check-ins')).toBe('2,147,483,647');
    expect(value('VPN status collection')).toBe('0 ms');
    expect(within(card()!).getAllByText('—')).toHaveLength(7);
    expect(screen.queryByText(/private error/)).toBeNull();
  });

  it('hides the panel for older agents or malformed required fields without removing unrelated telemetry', () => {
    const { rerender } = render(<TelemetryTab telemetry={vector} loaded />);
    expect(card()).not.toBeNull();
    for (const performance of [
      undefined, null, [], 'not a record', 0,
      { ...vector.performance, samples: 129 }, { ...vector.performance, vpnRestores: undefined },
      { ...vector.performance, successes: -1 }, { ...vector.performance, failures: 1.5 },
      { ...vector.performance, coalesced: '12' }, { ...vector.performance, reconnects: 2_147_483_648 },
    ]) {
      rerender(<TelemetryTab telemetry={{ ...vector, performance }} loaded />);
      expect(card()).toBeNull();
      expect(screen.queryByText('performance', { selector: 'dt' })).toBeNull();
      expect(screen.getByRole('region', { name: 'Battery' })).toBeTruthy();
    }
  });
});
