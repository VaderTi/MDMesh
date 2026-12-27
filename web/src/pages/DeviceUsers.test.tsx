import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import type { AndroidUser, AndroidUserApps, AndroidUsers } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { mobileLayout, renderInConsole, role, ROLES, settled, stubApi, usable } from '../test/console';
import { chooseOption, selectValue } from '../test/select';
import { activeUserCommand, DeviceUsers, inventoryDelay, userPollDelay } from './DeviceUsers';
import { useSearchParams } from 'react-router';

const readVector = (name: string) => JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors', name), 'utf8'));
const vector = readVector('android-users.json');
const snapshot: AndroidUsers = { ...vector.androidUsers, reportedAt: Date.now(), canManage: true };
const path = '/rest/private/agent/v1/devices/A/android-users';
const button = (name: string) => screen.getByRole('button', { name });
const userTable = () => within(screen.getByRole('table', { name: 'Android users' }));

async function open(data = snapshot, commands: CommandHistoryItem[] = [], reports: Record<string, AndroidUserApps> = {},
  canEdit = true, user = ROLES.superAdmin) {
  const refresh = vi.fn();
  const fetch = stubApi((url) => {
    if (url === path) return data;
    if (url.endsWith('/apps')) return reports[url];
    if (url.includes('/apps/')) {
      const [, serial, action] = url.match(/\/(\d+)\/apps\/(\w+)$/)!;
      return { id: 8, type: 'users.apps.' + action, serialNumber: Number(serial), subject: 'org.example.notes', status: 'pending' };
    }
    if (url.startsWith(path + '/')) return { id: 8, type: 'users.' + url.split('/').pop(), status: 'pending' };
    return null;
  });
  function TestPage() {
    const [params] = useSearchParams();
    const apps = params.get('tab') === 'apps' ? { installedFallback: null, ownerPermissions: null } : undefined;
    return <DeviceUsers key={apps ? 'apps' : 'users'} number="A" deviceName="Dispatch phone" configurationId={7}
      history={commands} canEdit={canEdit} loaded refresh={refresh} now={Date.now()} apps={apps} />;
  }
  renderInConsole(<TestPage />, { user, path: '/devices/A?tab=users' });
  await settled();
  const writes = () => fetch.mock.calls.filter(([, init]) => init?.method === 'POST')
    .map(([url, init]) => [url, JSON.parse(String(init?.body))]);
  return { fetch, refresh, writes };
}

describe('Device Owner users', () => {
  it('keeps state, serial and actions together on phones and still requires the exact serial', async () => {
    mobileLayout();
    const alias = 'A'.repeat(60);
    const { writes } = await open({ ...snapshot, users: snapshot.users.map((u) => u.serialNumber ? { ...u, alias } : u) });
    const row = within(userTable().getByRole('row', { name: /Stopped/ }));
    expect(row.getAllByRole('cell')).toHaveLength(1);
    expect(row.getByText(alias)).toBeTruthy();
    expect(row.queryByRole('button', { name: 'Delete user' })).toBeNull();
    fireEvent.keyDown(row.getByRole('button', { name: `Actions for ${alias} · #12` }), { key: 'Enter' });
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Delete user' }));
    const dialog = within(screen.getByRole('alertdialog'));
    const submit = dialog.getByRole('button', { name: 'Delete user' });
    expect(usable(submit)).toBe(false);
    fireEvent.change(dialog.getByRole('textbox'), { target: { value: '12' } });
    expect(usable(submit)).toBe(true);
    expect(writes()).toEqual([]);
  });

  it('refreshes only until the roster or targeted app list catches up to the fast acknowledgement', () => {
    const done = { id: 1, type: 'users.create', status: 'done', deliveredAt: 100, completedAt: 110 };
    expect(inventoryDelay({ ...snapshot, reportedAt: 100 }, done, 0)).toBe(1000);
    expect(inventoryDelay({ ...snapshot, reportedAt: 105 }, done, 0)).toBe(5000);
    const install = { ...done, type: 'users.apps.install', serialNumber: 12 };
    const inventory = { ...snapshot, users: snapshot.users.map(u => ({ ...u, appsCollectedAt: u.serialNumber ? 90 : 120 })) };
    expect(inventoryDelay(inventory, install, 0)).toBe(1000);
    expect(inventoryDelay(inventory, install, 60_000)).toBe(5000);
    expect(inventoryDelay(inventory, { ...install, serialNumber: 0 }, 0)).toBe(5000);
  });

  it('only accelerates active Users commands and backs off on long operations', () => {
    const scan = { id: 1, type: 'users.apps.permissions.scan', status: 'pending' };
    for (const status of ['pending', 'delivered', 'accepted']) {
      expect(activeUserCommand([{ ...scan, status }])?.id).toBe(1);
    }
    expect(activeUserCommand([{ ...scan, type: 'config.apply' }, { ...scan, status: 'done' }])).toBeUndefined();
    expect([0, 29_999, 30_000, 60_000].map(userPollDelay)).toEqual([1000, 1000, 2000, 5000]);
  });

  it('separates time to delivery from time to confirmation using server timestamps', async () => {
    await open({ ...snapshot, wakeConnected: true }, [
      { id: 1, type: 'users.apps.permissions.scan', status: 'done', createdAt: 1000, deliveredAt: 1430, completedAt: 12290 },
      { id: 2, type: 'users.create', status: 'failed', createdAt: 900, deliveredAt: 800, completedAt: 700 },
    ]);
    expect(screen.getByText('Device connected for immediate delivery')).toBeTruthy();
    expect(screen.getByText(/Delivery 0.43 s · Delivery to result 10.86 s/)).toBeTruthy();
    expect(screen.getAllByText(/Delivery to result/)).toHaveLength(1);
  });

  it('distinguishes a disconnected wake socket from a stale user report', async () => {
    await open({ ...snapshot, wakeConnected: false });
    expect(screen.getByText(/Commands will be sent the next time the device checks in/)).toBeTruthy();
    expect(usable(button('Add user'))).toBe(true);
  });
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

  it.each([
    { type: 'users.create', deliveryKnown: true },
    { type: 'users.remove', deliveryKnown: true },
    { type: 'users.create', deliveryKnown: false },
  ])('waits for the first fresh roster after $type (delivery known: $deliveryKnown)', async ({ type, deliveryKnown }) => {
    const data = structuredClone(snapshot);
    const completedAt = Date.now();
    data.reportedAt = completedAt - 100;
    const deliveredAt = deliveryKnown ? data.reportedAt : undefined;
    await open(data, [{ id: 8, type, status: 'done', deliveredAt, completedAt }]);
    expect(screen.getByText(/Waiting for the next user list/, { selector: ':not([hidden])' })).toBeTruthy();
    expect(usable(button('Add user'))).toBe(false);
    data.reportedAt = deliveryKnown ? completedAt - 1 : completedAt;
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

describe('Non-system apps for each Android user', () => {
  const owner = path + '/0/apps';
  const work = path + '/12/apps';
  const modal = () => within(screen.getByRole('region', { name: 'Non-system apps' }));
  const appLink = (name: string) => screen.getByRole('link', { name });

  // The list endpoint gives summaries. Only the selected user’s report is sent by the detail endpoint.
  function inventory() {
    const reports: Record<string, AndroidUserApps> = {};
    const rows: (AndroidUser & { appInventory: Omit<AndroidUserApps, 'serialNumber'> })[] =
      readVector('android-user-apps.json').androidUsers.users;
    const users = rows.map(({ appInventory, ...user }) => {
      const { serialNumber } = user;
      reports[`${path}/${serialNumber}/apps`] = { serialNumber, ...appInventory };
      return { ...user, appCount: appInventory.apps.length, appsCollectedAt: appInventory.collectedAt };
    });
    return { data: { ...snapshot, users }, reports };
  }

  const [existing, removal, install] = readVector('user-app-commands.json').commands.map((c: { payload: object }) => c.payload);
  function managed() {
    const { data: base, reports } = inventory();
    const now = Date.now();
    const data: AndroidUsers = { ...base, reportedAt: now, users: base.users.map((u) => ({
      ...u, appsCollectedAt: now, canManageApps: true, sessionState: u.serialNumber ? 'background' : 'foreground',
    })) };
    reports[owner].collectedAt = reports[work].collectedAt = now;
    Object.assign(reports[owner].apps[0], {
      signerSha256: removal.signerSha256, firstInstallTime: removal.firstInstallTime, versionCode: removal.versionCode,
    });
    return { data, reports };
  }

  const picker = () => within(screen.getByRole('dialog', { name: 'Install app' }));
  it('stacks app identity and permissions on phones, with uninstall behind the named menu and confirmation', async () => {
    mobileLayout();
    const { data, reports } = managed();
    const { writes } = await open(data, [], reports);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    const row = within(modal().getByRole('row', { name: /org.example.notes/ }));
    expect(row.getAllByRole('cell')).toHaveLength(1);
    expect(row.getByText(/Version/)).toBeTruthy();
    expect(row.getByRole('button', { name: 'Permissions' })).toBeTruthy();
    fireEvent.click(row.getByRole('button', { name: 'Actions for org.example.notes' }));
    fireEvent.click(screen.getByRole('menuitem', { name: 'Uninstall' }));
    const confirm = within(screen.getByRole('alertdialog'));
    expect(confirm.getByText(/Owner · Serial 0/)).toBeTruthy();
    expect(confirm.getByText('org.example.notes')).toBeTruthy();
    expect(writes()).toEqual([]);
  });

  async function pickApp() {
    fireEvent.click(appLink('Apps (0) for Work, serial 12'));
    await settled();
    fireEvent.click(button('Install app'));
    await settled();
  }

  it('links to the correct user in Apps and shows when completed work needs a report', async () => {
    const { data, reports } = managed();
    const command = {
      id: 21, type: 'users.apps.install', status: 'done', serialNumber: 12,
      subject: 'org.example.notes', deliveredAt: data.reportedAt! + 1,
    };
    await open(data, [command], reports);
    const apps = appLink('Apps (0) for Work, serial 12');
    expect(apps.textContent).toBe('Apps (0)');
    const workRow = within(userTable().getByRole('row', { name: /Work/ }));
    expect(workRow.getByText('Waiting for a new app report.')).toBeTruthy();
    expect(apps.getAttribute('href')).toBe('/devices/A?tab=apps&user=12');
    fireEvent.click(apps);
    await settled();
    expect(modal().getByText(/Dispatch phone · Work · Serial 12/)).toBeTruthy();
  });

  it('installs an existing app for a background user with an empty list without requesting an APK', async () => {
    const { data, reports } = managed();
    const { fetch, refresh, writes } = await open(data, [], reports);
    await pickApp();
    expect(picker().queryByText('Sync Service')).toBeNull();
    expect(picker().getByText(/Owner \(#0\)/)).toBeTruthy();
    fireEvent.click(picker().getByRole('button', { name: 'Select' }));
    expect(picker().getByText(/without copying accounts/)).toBeTruthy();
    expect(picker().getByText(/Dispatch phone.*Work.*Serial 12/)).toBeTruthy();
    fireEvent.click(picker().getByRole('button', { name: 'Install app' }));
    await settled();
    expect(writes()).toEqual([[work + '/installExisting', {
      confirmSerialNumber: existing.serialNumber, sourceSerialNumber: existing.sourceSerialNumber,
      packageName: existing.packageName, versionCode: existing.versionCode, signerSha256: existing.signerSha256,
    }]]);
    expect(fetch.mock.calls.some(([url]) => String(url).includes('/applications'))).toBe(false);
    expect(refresh).toHaveBeenCalledOnce();
    expect(within(modal().getAllByRole('status').find((status) => status.textContent?.includes('org.example.notes'))!).getByText('org.example.notes')).toBeTruthy();
    expect(usable(button('Install app'))).toBe(false);
  });

  it('confirms each library version and posts the chosen identity without URLs or APK checksums', async () => {
    const { data, reports } = managed();
    const { fetch, writes } = await open(data, [], reports);
    const answer = fetch.getMockImplementation()!;
    const app = { id: 7, name: 'Notes', pkg: install.packageName, versionCode: 44 };
    const versions = [
      { id: 25, applicationId: 7, versionCode: install.versionCode, url: install.url },
      { id: 26, applicationId: 7, versionCode: 44, parts: '[{"url":"base.apk"}]' },
    ];
    fetch.mockImplementation(async (url, init) => {
      const data = url === '/rest/private/applications/search' ? [app, { ...app, id: 8, system: true, name: 'System' }]
        : url === '/rest/private/applications/7/versions' ? versions : undefined;
      return data ? new Response(JSON.stringify({ status: 'OK', data })) : answer(url, init);
    });
    await pickApp();
    fireEvent.click(picker().getByRole('radio', { name: 'MDMesh library' }));
    await settled();
    expect(picker().queryByText('System')).toBeNull();
    fireEvent.click(picker().getByRole('button', { name: 'Select' }));
    await settled();
    const submit = picker().getByRole('button', { name: 'Install app' });
    const version = picker().getByRole('combobox');
    expect(selectValue(version)).toBe('26');
    expect(usable(submit)).toBe(false);
    expect(picker().getByText(/one version across/)).toBeTruthy();
    expect(picker().getByText('Owner (#0)')).toBeTruthy();
    fireEvent.click(picker().getByRole('checkbox'));
    expect(usable(submit)).toBe(true);
    chooseOption(version, { value: 25 });
    expect(usable(submit)).toBe(false);
    fireEvent.click(picker().getByRole('checkbox'));
    fireEvent.click(submit);
    await settled();
    expect(writes()).toEqual([[work + '/install', {
      confirmSerialNumber: install.serialNumber, applicationId: 7, versionId: 25, confirmSharedUpdate: true,
      packageName: install.packageName, versionCode: install.versionCode,
    }]]);
  });

  it('uninstalls only the confirmed installation in Owner, including serial zero and the installation time', async () => {
    const { data, reports } = managed();
    const { writes } = await open(data, [], reports);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    fireEvent.click(button('Uninstall'));
    const confirm = within(screen.getByRole('alertdialog'));
    expect(confirm.getByText(/Owner · Serial 0/)).toBeTruthy();
    expect(confirm.getByText(/permanently deletes this app/)).toBeTruthy();
    expect(confirm.getByText(removal.packageName)).toBeTruthy();
    fireEvent.click(confirm.getByRole('button', { name: 'Uninstall' }));
    await settled();
    expect(writes()).toEqual([[owner + '/uninstall', {
      confirmSerialNumber: removal.serialNumber, packageName: removal.packageName, versionCode: removal.versionCode,
      firstInstallTime: removal.firstInstallTime, signerSha256: removal.signerSha256,
    }]]);
    expect(within(modal().getAllByRole('status').find((status) => status.textContent?.includes('org.example.notes'))!).getByText('org.example.notes')).toBeTruthy();
  });

  it('blocks an open uninstall when the agent reports a different scan', async () => {
    const { data, reports } = managed();
    const { writes } = await open(data, [], reports);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    fireEvent.click(button('Uninstall'));
    const submit = within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Uninstall' });
    reports[owner].apps[0].firstInstallTime!++;
    data.users[0].appsCollectedAt = ++reports[owner].collectedAt;
    fireEvent(document, new Event('visibilitychange'));
    await waitFor(() => expect(usable(submit)).toBe(false));
    await settled();
    expect(writes()).toHaveLength(0);
  });

  it('explains a policy refusal without retrying an uninstall', async () => {
    const { data, reports } = managed();
    const { fetch, writes } = await open(data, [], reports);
    const normal = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (url, init) => init?.method === 'POST'
      ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.agent.androidUsers.appProfileInstall' }))
      : normal(url, init));
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    fireEvent.click(button('Uninstall'));
    const confirm = within(screen.getByRole('alertdialog'));
    fireEvent.click(confirm.getByRole('button', { name: 'Uninstall' }));
    await confirm.findByText(/configuration requires this app to be installed/);
    expect(confirm.getByRole('link', { name: /Open configuration app rules/ }).getAttribute('href')).toBe('/configurations/7#apps');
    await settled();
    expect(writes()).toHaveLength(1);
  });

  it('invalidates an existing app choice if its source is no longer available', async () => {
    const { data, reports } = managed();
    const { writes } = await open(data, [], reports);
    await pickApp();
    fireEvent.click(picker().getByRole('button', { name: 'Select' }));
    const submit = picker().getByRole('button', { name: 'Install app' });
    expect(usable(submit)).toBe(true);
    data.users[0].canManageApps = false;
    fireEvent(document, new Event('visibilitychange'));
    await waitFor(() => expect(usable(submit)).toBe(false));
    await settled();
    expect(writes()).toHaveLength(0);
  });

  it('rejects a stopped source and does not expose a library without applications access', async () => {
    const { data, reports } = managed();
    data.users[0].sessionState = 'stopped';
    const { writes } = await open(data, [], reports, true, role(101, ['edit_devices']));
    await pickApp();
    expect(picker().queryByRole('radio', { name: 'MDMesh library' })).toBeNull();
    expect(picker().queryByRole('button', { name: 'Select' })).toBeNull();
    expect(writes()).toHaveLength(0);
  });

  it('allows a verified older user with no switch event, including a scan sent with the previous command result', async () => {
    const { data, reports } = managed();
    Object.assign(data.users[1], { sessionState: 'unknown', canRemove: false, createdName: undefined });
    const collected = reports[work].collectedAt;
    data.reportedAt = collected + 100;
    await open(data, [{ type: 'users.apps.uninstall', id: 8, serialNumber: 12, subject: removal.packageName,
      deliveredAt: collected - 200, completedAt: collected + 200, status: 'done' }], reports);
    fireEvent.click(appLink('Apps (0) for User #12, serial 12'));
    await settled();
    expect(usable(button('Install app'))).toBe(true);
    expect(modal().getByText('Done')).toBeTruthy();
  });

  it.each(['observer', 'stopped', 'unsupported', 'stale'])('keeps %s inventories read-only', async (mode) => {
    const { data, reports } = managed();
    if (mode === 'stopped') data.users[0].sessionState = 'stopped';
    if (mode === 'unsupported') delete data.users[0].canManageApps;
    if (mode === 'stale') reports[owner].collectedAt = data.users[0].appsCollectedAt = Date.now() - 16 * 60_000;
    await open(data, [], reports, mode !== 'observer');
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    expect(modal().queryByRole('button', { name: 'Install app' })).toBeNull();
    expect(modal().queryByRole('button', { name: 'Uninstall' })).toBeNull();
  });

  it('keeps installed apps and the permission overview scoped to the selected user', async () => {
    const { data, reports } = managed();
    const { fetch } = await open(data, [], reports);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    expect(modal().getByText('Sync Service')).toBeTruthy();
    chooseOption(screen.getByRole('combobox', { name: 'Android user' }), 'Work · #12');
    await settled();
    expect(modal().queryByText('Sync Service')).toBeNull();
    expect(modal().getByRole('button', { name: 'Install app' })).toBeTruthy();
    fireEvent.click(screen.getByRole('radio', { name: 'Permissions overview' }));
    await settled();
    expect(modal().getByText(/per-app scans only/i)).toBeTruthy();
    expect(fetch.mock.calls.some(([url]) => url === work)).toBe(true);
    expect(fetch.mock.calls.some(([url]) => String(url).endsWith('/permissions/inventory'))).toBe(false);
  });

  it('fetches apps for the selected serial only, even without editing rights, and searches all fields', async () => {
    const { data, reports } = inventory();
    const { fetch, writes } = await open(data, [], reports, false);
    const reads = () => fetch.mock.calls.filter(([url]) => String(url).endsWith('/apps')).map(([url]) => url);
    expect(reads()).toEqual([]);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    expect(reads()).toEqual([owner]);
    expect(modal().getByText('Личные заметки')).toBeTruthy();
    expect(modal().getByText('2.4.1 (241)')).toBeTruthy();
    expect(modal().getByText('Sync Service')).toBeTruthy();
    const field = modal().getByRole('searchbox');
    for (const value of [' ЗАМЕТКИ ', 'org.example.notes', '2.4.1', '241']) {
      fireEvent.change(field, { target: { value } });
      expect(modal().getByText('Личные заметки')).toBeTruthy();
      expect(modal().queryByText('Sync Service')).toBeNull();
    }
    fireEvent.change(field, { target: { value: 'absent' } });
    expect(modal().getByText(/No apps match/)).toBeTruthy();
    fireEvent(document, new Event('visibilitychange'));
    await settled();
    expect(reads()).toEqual([owner]);
    reports[owner].apps.push({ label: 'Absent before', pkg: 'org.example.new' });
    reports[owner].collectedAt = Date.now();
    data.users[0].appsCollectedAt = reports[owner].collectedAt;
    data.users[0].appCount++;
    fireEvent(document, new Event('visibilitychange'));
    await modal().findByText('Absent before');
    expect(modal().queryByText('Sync Service')).toBeNull();
    expect(reads()).toEqual([owner, owner]);
    expect(writes()).toHaveLength(0);
    await settled();
  });

  it('distinguishes no report from a stopped user’s saved empty scan and shows its actual scan time', async () => {
    const { data, reports } = inventory();
    const { fetch } = await open({ ...data, users: [snapshot.users[0], data.users[1]] }, [], reports);
    expect(userTable().getByText('No report')).toBeTruthy();
    expect(screen.getByText(/Android hasn’t granted access/)).toBeTruthy();
    fireEvent.click(appLink('Apps (0) for Work, serial 12'));
    await settled();
    expect(modal().getByText('Saved list')).toBeTruthy();
    expect(modal().getByText(/No non-system apps were found/)).toBeTruthy();
    expect(modal().getByText(/Last scan/).querySelector('time')?.dateTime).toBe(new Date(reports[work].collectedAt).toISOString());
    expect(fetch.mock.calls.some(([url]) => url === owner)).toBe(false);
  });

  it('marks an old scan as saved, never falls back to Owner and clears the list when the user disappears', async () => {
    const { data, reports } = inventory();
    data.users[1].sessionState = 'background';
    data.users[1].appsCollectedAt = reports[work].collectedAt = Date.now() - 16 * 60_000;
    await open(data, [], reports);
    fireEvent.click(appLink('Apps (0) for Work, serial 12'));
    await settled();
    expect(modal().getByText('Saved list')).toBeTruthy();
    data.users.pop();
    fireEvent(document, new Event('visibilitychange'));
    await waitFor(() => expect(screen.queryByRole('region', { name: 'Non-system apps' })).toBeNull());
    expect(screen.getByRole('combobox', { name: 'Android user' }).textContent).toContain('Selected user unavailable');
    await settled();
  });

  it('drops the open app list and user rows when a poll detects revoked access', async () => {
    const { data, reports } = inventory();
    const { fetch } = await open(data, [], reports);
    fireEvent.click(appLink('Apps (2) for Owner, serial 0'));
    await settled();
    expect(modal().getByText('Sync Service')).toBeTruthy();
    const answer = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (url, init) => url === path
      ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.permission.denied', data: null })) : answer(url, init));
    fireEvent(document, new Event('visibilitychange'));
    await screen.findByText(/access to this device’s users/);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.queryByRole('table')).toBeNull();
    expect(screen.queryByText('Sync Service')).toBeNull();
    await settled();
  });

  it.each([
    ['error.permission.denied', /don’t have access/],
    ['error.agent.androidUsers.unavailable', /no longer available/],
    ['wrong serial', /Couldn’t load/],
  ] as const)('handles %s without exposing another list or displaying zero apps', async (error, message) => {
    const { data, reports } = inventory();
    const { fetch } = await open(data, [], { [work]: reports[owner] });
    const answer = fetch.getMockImplementation()!;
    if (error !== 'wrong serial') fetch.mockImplementation(async (url, init) => url === work
      ? new Response(JSON.stringify({ status: 'ERROR', message: error, data: null })) : answer(url, init));
    fireEvent.click(appLink('Apps (0) for Work, serial 12'));
    await settled();
    expect(modal().getByRole('alert').textContent).toMatch(message);
    expect(modal().queryByText('Sync Service')).toBeNull();
    expect(modal().queryByText(/No non-system apps were found/)).toBeNull();
  });
});
