import { fireEvent, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { renderInConsole } from '../test/console';
import { chooseOption } from '../test/select';
import { coarse, fine, background, locationPolicy } from './LocationAccess';
import { CATALOGS } from '../i18n/locales';
import { DevicePermissions, decodePermissions, permissionRows } from './DevicePermissions';

const names = [fine, coarse, background];
const app = { pkg: 'com.android.system', label: 'Service', system: true,
  permissions: names.map(name => ({ name, granted: false, policy: 'default' })) };
const data = { agent: 'agent', locationModes: true, apps: [app, { pkg: 'empty', label: 'Empty', system: false, permissions: [] }] };
const history = [{ id: 1, type: 'apps.permissions', status: 'done', detail: JSON.stringify(data) }];

describe('Device permissions', () => {
  it('keeps services, empty packages and local search', () => {
    expect(permissionRows(data, 'background location', true)).toHaveLength(1);
    expect(permissionRows(data, '', false).map(r => r.app.pkg)).toEqual(['empty']);
    expect(decodePermissions('{"apps":[null],"agent":"a"}')).toBeNull();
  });

  it('reports actual access separately and keeps observers read-only', () => {
    renderInConsole(<DevicePermissions history={history} queue={vi.fn()} canEdit={false} />);
    expect(screen.getByText('Access denied')).toBeTruthy();
    expect(screen.getByText('Default')).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
  });

  it('sends one explicit change including accuracy and the observed names', () => {
    const queue = vi.fn(async (_label: string, _request: () => { payload?: string }) => true);
    renderInConsole(<DevicePermissions history={history} queue={queue} canEdit />);
    expect(screen.getByText('Location')).toBeTruthy();
    expect(screen.queryByText('Background location')).toBeNull();
    expect((screen.getByRole('switch') as HTMLButtonElement).disabled).toBe(true);
    chooseOption(screen.getByRole('combobox'), { value: 'always' });
    fireEvent.click(screen.getByRole('switch'));
    expect(queue).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('Apply'));
    const request = queue.mock.calls[0][1]();
    expect(JSON.parse(request.payload ?? '')).toEqual({
      pkg: app.pkg, locationMode: 'always', precise: true, permissions: names,
    });
  });

  it('keeps the reported grant separate from the policy and protects a configured group', () => {
    const permissions = app.permissions.map(p => ({ ...p, granted: p.name === coarse, configured: p.name === fine }));
    const detail = JSON.stringify({ ...data, apps: [{ ...app, permissions }] });
    renderInConsole(<DevicePermissions history={[{ ...history[0], detail }]} queue={vi.fn()} canEdit />);
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    expect(screen.getByText(/Configuration/)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('does not send a grouped write to an older agent', () => {
    const detail = JSON.stringify({ ...data, locationModes: undefined });
    renderInConsole(<DevicePermissions history={[{ ...history[0], detail }]} queue={vi.fn()} canEdit />);
    expect(screen.getByText(/Update the agent/)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('hides unsupported accuracy and background controls', () => {
    const detail = JSON.stringify({ ...data, apps: [{ ...app, permissions: [app.permissions[1]] }] });
    renderInConsole(<DevicePermissions history={[{ ...history[0], detail }]} queue={vi.fn()} canEdit />);
    expect(screen.queryByRole('switch')).toBeNull();
    fireEvent.click(screen.getByRole('combobox'));
    expect(screen.queryByRole('option', { name: 'Allow all the time' })).toBeNull();
  });

  it('recognizes mixed rules, limited precision and the Russian label', async () => {
    expect(locationPolicy(names, n => n === coarse ? 'grant' : 'default').mode).toBe('mixed');
    expect(locationPolicy(names, n => n === fine ? 'deny' : 'grant')).toEqual({ mode: 'always', precise: false });
    const ru = await CATALOGS.ru();
    expect(ru['device.locationAccess.title']).toBe('Геоданные');
    expect(permissionRows(data, 'геоданные', true, 'Геоданные')).toHaveLength(1);
  });
});
