import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fireEvent, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderInConsole } from '../test/console';
import { ConfigPanel } from './DeviceDetailControl';
import { outcomeKeyLabel } from '../data/configOutcomes';
import { SOME_DEFERRED_LABEL, summarizeStatus, type ConfigStatus } from '../api/configSync';

const { waiting, installed } = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/deferred-permissions.json'), 'utf8'));

function panel(config: ConfigStatus) {
  renderInConsole(<ConfigPanel status={config} configName="Work" isDeviceOwner androidSdkInt={35}
    busy={false} now={Date.now()} onRetry={() => {}} />);
  return summarizeStatus(config).label;
}

function show(status: string, revision: string, inSync = false) {
  const detail = JSON.stringify({ revision, outcomes: { 'policies.usbStorage': 'applied', kiosk: 'failed: blocked' } });
  const config = { configurationId: 9, currentRevision: 'current', inSync, supported: true, lastCommand: { id: 10, status, detail } };
  return panel(config);
}

describe('configuration progress', () => {
  it('names every applied setting when the in-sync panel is expanded', () => {
    const keys = [
      'policies.appInstallSources', 'policies.factoryReset', 'policies.locationServices', 'policies.usbStorage',
      'location', 'connectivity', 'appPermissions.org.example.maps.android.permission.ACCESS_FINE_LOCATION',
    ];
    const detail = JSON.stringify({ revision: 'r1', outcomes: Object.fromEntries(keys.map(key => [key, 'applied'])) });
    panel({ configurationId: 9, currentRevision: 'r1', inSync: true, supported: true,
      lastCommand: { id: 123, status: 'done', detail } });
    fireEvent.click(screen.getByText('Show 7 settings'));
    const rows = screen.getAllByRole('listitem');
    expect(rows).toHaveLength(7);
    for (const key of keys) {
      const label = screen.getByText(outcomeKeyLabel(key));
      expect(label.textContent?.trim()).toBeTruthy();
      expect(within(label.closest('li')!).getByText('Applied')).toBeTruthy();
    }
    expect(screen.getByText('Install apps outside MDMesh')).toBeTruthy();
  });

  it('accepts missing packages without suggesting that the entire configuration needs a retry', () => {
    expect(panel({ configurationId: 9, currentRevision: 'r1', inSync: true, supported: true,
      lastCommand: { id: 123, status: 'done', detail: JSON.stringify(waiting) } })).toBe(SOME_DEFERRED_LABEL);
    expect(screen.getByText(/when its app is installed/)).toBeTruthy();
    expect(screen.getByText('app not installed')).toBeTruthy();
    expect(screen.queryByText(/next configuration change/)).toBeNull();
    expect(screen.queryByText('Retry apply')).toBeNull();
  });

  it('separates the installation trigger from other deferred settings', () => {
    const detail = JSON.stringify({ ...waiting, outcomes: { ...waiting.outcomes, 'kiosk.guard': 'deferred: setup' } });
    expect(panel({ configurationId: 9, currentRevision: 'r1', inSync: true, supported: true,
      lastCommand: { id: 123, status: 'done', detail } })).toBe(SOME_DEFERRED_LABEL);
    expect(screen.getByText(/when its app is installed/)).toBeTruthy();
    expect(screen.getByText(/Other deferred settings/)).toBeTruthy();
  });

  it('clears the waiting message for a late install on the same command', () => {
    expect(panel({ configurationId: 9, currentRevision: 'r1', inSync: true, supported: true,
      lastCommand: { id: 123, status: 'done', detail: JSON.stringify(installed) } })).toBe('In sync');
    expect(screen.queryByText(/when its app is installed/)).toBeNull();
  });

  it('keeps manual retry available for a paused legacy failure without claiming sync', () => {
    const detail = JSON.stringify(waiting).replace('deferred:', 'failed:');
    expect(panel({ configurationId: 9, currentRevision: 'r1', inSync: false, supported: true,
      awaitingAppInstall: true, lastCommand: { id: 123, status: 'failed', detail } })).toBe('Out of sync');
    expect(screen.getByText('Waiting for app installation')).toBeTruthy();
    expect(screen.getByText(/Automatic retries are paused/)).toBeTruthy();
    expect(screen.getByText('Retry apply')).toBeTruthy();
  });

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
