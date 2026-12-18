import { screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderInConsole } from '../test/console';
import { ConfigPanel } from './DeviceDetailControl';
import { summarizeStatus } from '../api/configSync';

function show(status: string, revision: string, inSync = false) {
  const detail = JSON.stringify({ revision, outcomes: { 'policies.usbStorage': 'applied', kiosk: 'failed: blocked' } });
  const config = { configurationId: 9, currentRevision: 'current', inSync, supported: true, lastCommand: { id: 10, status, detail } };
  renderInConsole(<ConfigPanel status={config} configName="Work" isDeviceOwner androidSdkInt={35}
    busy={false} now={Date.now()} onRetry={() => {}} />);
  return summarizeStatus(config).label;
}

describe('configuration progress', () => {
  it.each([true, false])('keeps partial failures in progress when inSync is %s', inSync => {
    expect(show('delivered', 'current', inSync)).toBe('Applying…');
    expect(screen.getByText('Applying configuration')).toBeTruthy();
    expect(screen.getByText('Applied')).toBeTruthy();
    expect(screen.getByText(/Blocked/)).toBeTruthy();
    expect(screen.queryByText('Retry apply')).toBeNull();
  });

  it.each([['delivered', 'old'], ['pending', 'current']])('ignores %s details for %s', (status, revision) => {
    show(status, revision);
    expect(screen.queryByText('Applied')).toBeNull();
    expect(screen.queryByText(/Blocked/)).toBeNull();
  });

  it('keeps the final failure and retry action', () => {
    expect(show('failed', 'current')).toBe('Apply failed');
    expect(screen.getByText('Configuration didn’t fully apply')).toBeTruthy();
    expect(screen.getByText('Retry apply')).toBeTruthy();
  });
});
