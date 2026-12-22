import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it, vi } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { IntlProvider } from 'react-intl';
import { getUserPermissionInventory, queueUserPermissionInventory } from '../api/androidUsers';
import { UserPermissionInventoryView, validUserPermissionInventory } from './UserPermissionInventoryView';
import { permissionRows } from './DevicePermissions';

const report = { serialNumber: 10, collectedAt: 123, totalApps: 2, complete: false,
  apps: [{ pkg: 'example.app', label: 'Example', permissions: [{ name: 'android.permission.CAMERA', policy: 'default' }] }] };

describe('user permission inventory', () => {
  it('loads the shared contract report', () => {
    const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/user-permission-inventory.json'), 'utf8'));
    expect(validUserPermissionInventory(vector.report, vector.scan.serialNumber)).toBe(true);
  });
  it('accepts partial coverage and rejects cross-user or malformed reports', () => {
    expect(validUserPermissionInventory(report, 10)).toBe(true);
    expect(validUserPermissionInventory(report, 11)).toBe(false);
    expect(validUserPermissionInventory({ ...report, totalApps: 0 }, 10)).toBe(false);
    expect(validUserPermissionInventory({ ...report, apps: [...report.apps, ...report.apps] }, 10)).toBe(false);
    expect(validUserPermissionInventory({ ...report, apps: [{ ...report.apps[0], permissions: [{ name: 'camera', policy: 'invented' }] }] }, 10)).toBe(false);
  });
  it('never includes system apps even when legacy callers request them', () => {
    expect(permissionRows({ agent: 'agent', apps: [{ ...report.apps[0], system: true }] }, '')).toEqual([]);
  });
});

vi.mock('../api/androidUsers', () => ({ getUserPermissionInventory: vi.fn(), queueUserPermissionInventory: vi.fn() }));
it('explains a failed scan while retaining the last successful report', async () => {
  vi.mocked(getUserPermissionInventory).mockResolvedValue(report);
  render(<IntlProvider locale="en"><UserPermissionInventoryView number="A"
    user={{ serialNumber: 10, type: 'secondary', sessionState: 'foreground', canRemove: false }}
    history={[{ id: 8, type: 'users.apps.permissions.inventory', status: 'failed', serialNumber: 10 }]}
    refresh={vi.fn()} supported apps={[]} onEdit={vi.fn()} /></IntlProvider>);
  expect(await screen.findByText(/1 of 2 apps reported/)).toBeTruthy();
  expect(screen.getByRole('alert').textContent).toContain('The latest permission scan did not complete');
});

it('reads the real report in read-only mode and displays effective access and stale history', async () => {
  const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/user-permission-inventory.json'), 'utf8'));
  vi.mocked(getUserPermissionInventory).mockResolvedValue(vector.report);
  render(<IntlProvider locale="en"><UserPermissionInventoryView number="A" user={{ serialNumber: 12, type: 'secondary', sessionState: 'foreground', canRemove: false, appsCollectedAt: vector.report.collectedAt + 1 }}
    history={[]} refresh={vi.fn()} supported canScan={false} apps={[]} onEdit={vi.fn()} invalidatedAt={vector.report.collectedAt + 1} /></IntlProvider>);
  expect(await screen.findByText(/Microphone · Foreground only/)).toBeTruthy();
  expect((screen.getByRole('button', { name: 'Scan user permissions' }) as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: 'Scan user permissions' }));
  expect(queueUserPermissionInventory).not.toHaveBeenCalled();
  expect(screen.getByText(/Report may be outdated; scan again/)).toBeTruthy();
  expect(screen.getAllByText('Historical permission report. This app was removed or reinstalled after the scan.')).toHaveLength(2);
});
