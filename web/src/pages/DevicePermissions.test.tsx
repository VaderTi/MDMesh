import { fireEvent, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { renderInConsole } from '../test/console';
import { DevicePermissions, decodePermissions, permissionRows } from './DevicePermissions';

const name = 'android.permission.ACCESS_BACKGROUND_LOCATION';
const app = { pkg: 'com.android.system', label: 'Service', system: true,
  permissions: [{ name, granted: false, policy: 'default' }] };
const data = { agent: 'agent', apps: [app, { pkg: 'empty', label: 'Empty', system: false, permissions: [] }] };
const history = [{ id: 1, type: 'apps.permissions', status: 'done', detail: JSON.stringify(data) }];

describe('Device permissions', () => {
  it('keeps services, empty packages and local search', () => {
    expect(permissionRows(data, 'background location', true)).toHaveLength(1);
    expect(permissionRows(data, '', false).map(r => r.app.pkg)).toEqual(['empty']);
    expect(decodePermissions('{"apps":[null],"agent":"a"}')).toBeNull();
  });

  it('reports actual access separately and keeps observers read-only', () => {
    renderInConsole(<DevicePermissions history={history} queue={vi.fn()} canEdit={false} />);
    expect(screen.getByText('Denied')).toBeTruthy();
    expect(screen.getByText('default')).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
  });

  it('requires foreground access before a grant and explicitly applies a denial', () => {
    const queue = vi.fn(async (_label: string, _request: () => { payload?: string }) => true);
    renderInConsole(<DevicePermissions history={history} queue={queue} canEdit />);
    fireEvent.click(screen.getByRole('combobox'));
    expect(screen.getByRole('option', { name: 'Grant' }).getAttribute('aria-disabled')).toBe('true');
    fireEvent.click(screen.getByRole('option', { name: 'Deny' }));
    expect(queue).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('Apply'));
    const request = queue.mock.calls[0][1]();
    expect(JSON.parse(request.payload ?? '')).toEqual({ pkg: app.pkg, permission: name, state: 'deny' });
  });
});
