import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import type { AndroidUsers } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { renderInConsole, ROLES, settled, stubApi, usable } from '../test/console';
import { DeviceUsers } from './DeviceUsers';

const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/android-users.json'), 'utf8'));
const snapshot: AndroidUsers = { ...vector.androidUsers, reportedAt: Date.now(), canManage: true };
const path = '/rest/private/agent/v1/devices/A/android-users';
const button = (name: string) => screen.getByRole('button', { name });
const userTable = () => within(screen.getByRole('table', { name: 'Android users' }));

async function open(data = snapshot, commands: CommandHistoryItem[] = []) {
  const refresh = vi.fn();
  const fetch = stubApi((url) => {
    if (url === path) return data;
    if (url.startsWith(path + '/')) return { id: 8, type: 'users.' + url.split('/').pop(), status: 'pending' };
    return null;
  });
  renderInConsole(<DeviceUsers number="A" history={commands} canEdit loaded refresh={refresh} now={Date.now()} />);
  await settled();
  const writes = () => fetch.mock.calls.filter(([, init]) => init?.method === 'POST')
    .map(([url, init]) => [url, JSON.parse(String(init?.body))]);
  return { fetch, refresh, writes };
}

describe('Device Owner users', () => {
  it('creates a named user through its dedicated route, then tracks the returned command', async () => {
    const { writes, refresh } = await open();
    expect(userTable().getByText('Owner')).toBeTruthy();
    expect(userTable().getByText('Foreground')).toBeTruthy();
    expect(userTable().getByText('Stopped')).toBeTruthy();
    fireEvent.click(button('Add user'));
    const dialog = within(screen.getByRole('dialog'));
    const submit = dialog.getByRole('button', { name: 'Add user' });
    const name = dialog.getByRole('textbox');
    for (const invalid of [' ', 'x'.repeat(65), 'Work\tuser', '\uD800']) {
      fireEvent.change(name, { target: { value: invalid } });
      expect(usable(submit)).toBe(false);
    }
    fireEvent.change(name, { target: { value: '  Work  ' } });
    fireEvent.click(submit);
    await screen.findByText('Create Android user');
    await settled();
    expect(usable(button('Add user'))).toBe(false);
    expect(refresh).toHaveBeenCalledOnce();
    expect(writes()).toEqual([[path + '/create', vector.create]]);
  });

  it('keeps the original name and resets only the console alias on blank input', async () => {
    const { writes } = await open({ ...snapshot, users: snapshot.users.map((u) => u.serialNumber ? { ...u, alias: 'Driver' } : u) });
    const row = userTable().getByRole('row', { name: /Driver/ });
    expect(row.textContent).toContain('Work');
    fireEvent.click(within(row).getByRole('button', { name: 'Edit alias' }));
    fireEvent.change(screen.getByLabelText('Console alias'), { target: { value: ' ' } });
    fireEvent.click(button('Save alias'));
    await screen.findByText('User alias saved');
    await settled();
    expect(writes()).toEqual([[path + '/rename', { serialNumber: 12, alias: '' }]]);
  });

  it('requires an exact typed serial, describes the data loss and never offers to remove Owner', async () => {
    const { writes } = await open();
    fireEvent.click(button('Delete user'));
    const dialog = within(screen.getByRole('alertdialog'));
    expect(dialog.getByText(/permanently deletes all apps and data/)).toBeTruthy();
    const submit = dialog.getByRole('button', { name: 'Delete user' });
    const field = dialog.getByRole('textbox');
    for (const value of ['0', '012', '12 ', '12.0', '11']) {
      fireEvent.change(field, { target: { value } });
      expect(usable(submit)).toBe(false);
    }
    fireEvent.change(field, { target: { value: '12' } });
    fireEvent.click(submit);
    await screen.findByText('Delete Android user');
    await settled();
    expect(writes()).toEqual([[path + '/remove', vector.remove]]);
  });

  it('displays a deletion refusal without retrying the command', async () => {
    const { fetch, writes } = await open();
    const normal = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (url, init) => init?.method === 'POST'
      ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.agent.androidUsers.unsafe', data: null }))
      : normal(url, init));
    fireEvent.click(button('Delete user'));
    const dialog = within(screen.getByRole('alertdialog'));
    fireEvent.change(dialog.getByRole('textbox'), { target: { value: '12' } });
    fireEvent.click(dialog.getByRole('button', { name: 'Delete user' }));
    await dialog.findByText(/Android cannot safely remove this user/);
    await settled();
    expect(writes()).toEqual([[path + '/remove', vector.remove]]);
  });

  it.each([
    { sessionState: 'foreground' }, { alias: 'New alias' }, { canRemove: false },
  ])('blocks an open confirmation when the target changes to %j', async (patch) => {
    const data = structuredClone(snapshot);
    const { writes } = await open(data);
    fireEvent.click(button('Delete user'));
    const dialog = within(screen.getByRole('alertdialog'));
    fireEvent.change(dialog.getByRole('textbox'), { target: { value: '12' } });
    const submit = dialog.getByRole('button', { name: 'Delete user' });
    expect(usable(submit)).toBe(true);
    Object.assign(data.users[1], patch);
    fireEvent(document, new Event('visibilitychange'));
    await waitFor(() => expect(usable(submit)).toBe(false));
    await settled();
    expect(writes()).toHaveLength(0);
  });

  it('shows the command result but waits for a new report before permitting another change', async () => {
    const data = structuredClone(snapshot);
    const completedAt = data.reportedAt! + 1;
    await open(data, [{ id: 8, type: 'users.create', status: 'done', completedAt }]);
    expect(screen.getByText(/Waiting for the next user list/, { selector: ':not([hidden])' })).toBeTruthy();
    expect(usable(button('Add user'))).toBe(false);
    data.reportedAt = completedAt + 1;
    fireEvent(document, new Event('visibilitychange'));
    await waitFor(() => expect(usable(button('Add user'))).toBe(true));
    expect(screen.queryByText(/Waiting for the next user list/)).toBeNull();
    await settled();
  });

  it.each([
    ['incomplete', { complete: false }], ['unsupported', { canManage: false }],
    ['stale', { reportedAt: Date.now() - 16 * 60_000 }],
  ] as const)('makes a %s report read-only', async (_, patch) => {
    await open({ ...snapshot, ...patch });
    expect(usable(button('Add user'))).toBe(false);
    expect(usable(button('Delete user'))).toBe(false);
    expect(userTable().queryByText('Foreground')).toBeNull();
    expect(userTable().getAllByText('Unknown')).toHaveLength(2);
  });

  it('requires positive removal eligibility and shows the latest command result', async () => {
    await open({ ...snapshot, users: snapshot.users.map((u) => ({ ...u, canRemove: false })) },
      [{ id: 8, type: 'users.remove', status: 'failed', detail: 'User still running' }]);
    expect(usable(button('Delete user'))).toBe(false);
    expect(screen.getByText('Failed')).toBeTruthy();
    expect(screen.getByText(/User still running/)).toBeTruthy();
  });

  it('recognises an older agent and avoids reporting zero users', async () => {
    await open({ users: [], complete: false, canManage: false });
    expect(screen.getByText(/No user list has been reported/)).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
  });

  it.each(['observer', 'wiped'] as const)('uses the role and device guard for %s and fetches only on the active tab', async (mode) => {
    const device = { number: 'A', id: 7, wipedAt: mode === 'wiped' ? Date.now() : undefined };
    const fetch = stubApi((url) => {
      if (url.endsWith('/devices/number/A')) return device;
      if (url.endsWith('/devices/search')) return { devices: { items: [device], totalItemsCount: 1 } };
      if (url === path) return snapshot;
      if (url.includes('/events?')) return [{ id: 2, ts: Date.now(), type: 'android_user_started', detail: 'serialNumber=12' }];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/devices/A', user: mode === 'wiped' ? ROLES.admin : ROLES.observer });
    const users = await screen.findByRole('tab', { name: 'Users' });
    await settled();
    expect(fetch.mock.calls.some(([url]) => url === path)).toBe(false);
    fireEvent.click(users);
    await screen.findByRole('table', { name: 'Android users' });
    expect(screen.queryByRole('button', { name: 'Add user' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Edit alias' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Delete user' })).toBeNull();
    fireEvent.click(screen.getByRole('tab', { name: /Activity/ }));
    await screen.findByText('Android user started');
    expect(screen.getByText('User serial 12')).toBeTruthy();
    await settled();
  });
});
