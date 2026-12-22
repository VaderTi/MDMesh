import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { useState } from 'react';
import { act, fireEvent, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { AndroidUsers, UserPermissionReport } from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import type { DevicePermissionApp } from '../api/deviceAppPermissions';
import { renderInConsole, settled, stubApi, usable } from '../test/console';
import { chooseOption, selectValue } from '../test/select';
import { DeviceUsers } from './DeviceUsers';
import { background, coarse, fine } from './LocationAccess';

const vector = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/user-app-permissions.json'), 'utf8'));
const { serialNumber, packageName, ...identity } = vector.scan;
const camera = 'android.permission.CAMERA';
const path = '/rest/private/agent/v1/devices/A/android-users';
const modal = () => within(screen.getByRole('dialog', { name: 'App permissions' }));
const button = (name: string) => modal().getByRole('button', { name });
const picker = (name: string) => modal().getByRole('combobox', { name });

async function open({
  owner = false, stopped = false, supported = true, canEdit = true, empty = false, age = 0, patch = {}, ownerPolicy = [],
}: { owner?: boolean; stopped?: boolean; supported?: boolean; canEdit?: boolean; empty?: boolean;
  age?: number; patch?: Partial<UserPermissionReport>; ownerPolicy?: DevicePermissionApp[] } = {}) {
  const serial = owner ? 0 : serialNumber;
  const now = Date.now();
  const app = { ...identity, pkg: packageName, label: 'Notes', versionName: '2.1' };
  const user = {
    serialNumber: serial, type: owner ? 'owner' as const : 'secondary' as const, alias: owner ? 'Main' : 'Work',
    sessionState: stopped ? 'stopped' as const : 'unknown' as const,
    canRemove: false, canManageApps: !stopped, canManageAppPermissions: supported && !stopped,
    appsCollectedAt: now, appCount: 1,
  };
  const roster: AndroidUsers = { users: [user], complete: true, canManage: true, reportedAt: now, collectedAt: now };
  const inventory = { apps: [app], serialNumber: serial, collectedAt: now };
  const report: UserPermissionReport = {
    ...structuredClone(vector.report), serialNumber: serial, commandId: 7, reportedAt: now - age, ...patch,
  };
  const appUrl = path + '/' + serial + '/apps';
  const endpoint = appUrl + '/' + packageName + '/permissions';
  const latest = { id: 8, type: '', status: 'pending', serialNumber: serial, subject: packageName };
  let scanned = !empty;
  const fetch = stubApi((url) => {
    if (url === path) return roster;
    if (url === appUrl) return inventory;
    if (url === endpoint) return scanned ? report : null;
    if (url.endsWith('/appPermissions')) return { apps: ownerPolicy };
    if (url.startsWith(endpoint + '/')) {
      latest.type = 'users.apps.permissions.' + url.split('/').pop();
      return latest;
    }
    return null;
  });
  let receive!: (commands: CommandHistoryItem[]) => void;
  function Page() {
    const [history, update] = useState<CommandHistoryItem[]>([]);
    receive = update;
    return <DeviceUsers number="A" history={history} canEdit={canEdit} loaded refresh={vi.fn()} now={now}
      apps={{ installedFallback: null, ownerPermissions: null }} />;
  }
  renderInConsole(<Page />, { path: `/devices/A?tab=apps&user=${serial}` });
  await settled();
  expect(fetch.mock.calls.some(([url]) => url === endpoint)).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Permissions' }));
  await settled();
  const finish = async (status = 'done') => {
    report.commandId = latest.id;
    scanned = true;
    act(() => receive([{ ...latest, status, completedAt: Date.now() }]));
    await settled();
  };
  const posts = () => fetch.mock.calls.filter(([, init]) => init?.method === 'POST')
    .map(([url, init]) => [url, JSON.parse(String(init?.body))]);
  return { fetch, endpoint, appUrl, posts, finish, app, user, inventory, report };
}

describe('Runtime permissions scoped to an installed app in Apps', () => {
  it('distinguishes Android access, lock evidence and a device override for Owner', async () => {
    await open({ owner: true, patch: { permissions: [{
      name: camera, policy: 'deny', granted: true, appOp: 'ignored', configured: true, canGrant: true,
      fixed: true, origin: 'configuration', ambiguous: true,
    }], results: [] }, ownerPolicy: [{
      applicationId: 2, packageName, requestedPermissions: [camera], configuration: { [camera]: 'grant' },
      overrides: { [camera]: 'deny' }, effective: { [camera]: 'deny' }, inactive: false, conflict: false,
    }] });
    expect(modal().getByText('Blocked by AppOps')).toBeTruthy();
    expect(modal().getByText(/Grant flag · yes/)).toBeTruthy();
    expect(modal().getByText('This device · Fixed · Policy evidence is ambiguous')).toBeTruthy();
  });

  it('queues an explicit Deny for an ambiguous report and preserves untouched permissions', async () => {
    const { endpoint, posts } = await open({ owner: true, patch: { permissions: [
      { name: camera, policy: 'deny', granted: true, appOp: 'ignored', canGrant: false, ambiguous: true },
      { name: fine, policy: 'deny', granted: true, appOp: 'ignored', canGrant: false },
      { name: coarse, policy: 'deny', granted: false, canGrant: true },
      { name: 'android.permission.RECORD_AUDIO', policy: 'grant', granted: true, canGrant: true },
    ], results: [] } });
    const loc = picker(packageName + ' · Location');
    expect(selectValue(picker(camera))).toBe('unchanged');
    expect(selectValue(loc)).toBe('unchanged');
    expect(posts()).toEqual([]);
    chooseOption(picker(camera), { value: 'deny' });
    chooseOption(loc, { value: 'deny' });
    fireEvent.click(button('Apply 2 changes'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/set', expect.objectContaining({ changes: [
      { permission: camera, state: 'deny' },
      { locationMode: 'deny', precise: false, permissions: [fine, coarse] },
    ] })]]);
  });

  it('scans only on request, then refreshes on command completion without a new app list', async () => {
    const { endpoint, appUrl, fetch, posts, finish } = await open({ empty: true });
    expect(posts()).toEqual([]);
    expect(modal().getByText(/No permission scan yet/)).toBeTruthy();
    fireEvent.click(button('Scan now'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/scan', { confirmSerialNumber: serialNumber, ...identity }]]);
    expect(usable(button('Scan now'))).toBe(false);
    await finish();
    expect(selectValue(picker(camera))).toBe('deny');
    expect(modal().getByText(/AppOps · foreground/)).toBeTruthy();
    expect(modal().getByText(/Added by Android/)).toBeTruthy();
    expect(modal().getByText('Sensors')).toBeTruthy();
    expect(modal().getByText(/Grant and Deny save rules/)).toBeTruthy();
    expect(fetch.mock.calls.filter(([url]) => url === appUrl)).toHaveLength(1);
    expect(fetch.mock.calls.filter(([url]) => url === endpoint)).toHaveLength(2);
  });

  it('offers Network only when reported as a runtime permission and warns before revocation', async () => {
    const name = 'android.permission.INTERNET';
    await open({ patch: { permissions: [{ name, policy: 'default', granted: true, canGrant: true }], results: [] } });
    expect(modal().getByText('Network')).toBeTruthy();
    chooseOption(picker(name), { value: 'deny' });
    expect(modal().getByText(/Revoking access can restart/)).toBeTruthy();
  });

  it('sends one revision-bound batch across a filtered list with all three location levels', async () => {
    const permissions = vector.report.permissions.map((p: { name: string }) =>
      ({ ...p, rule: undefined, policy: 'default' }));
    const { endpoint, posts, report, finish } = await open({ patch: { revision: vector.set.revision, permissions, results: [] } });
    chooseOption(picker(camera), { value: 'deny' });
    const search = modal().getByRole('searchbox');
    fireEvent.change(search, { target: { value: fine } });
    expect(modal().queryByText('Camera')).toBeNull();
    for (const name of [coarse, fine, background]) expect(modal().getByText(name)).toBeTruthy();
    chooseOption(picker(packageName + ' · Location'), { value: 'foreground' });
    expect(usable(button('Scan now'))).toBe(false);
    fireEvent.click(button('Apply 2 changes'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/set', {
      confirmSerialNumber: serialNumber, ...identity, revision: vector.set.revision, scanCommandId: 7,
      changes: vector.set.changes,
    }]]);
    expect(usable(button('Scan now'))).toBe(false);
    Object.assign(report, vector.report);
    await finish();
    fireEvent.change(modal().getByRole('searchbox'), { target: { value: '' } });
    expect(selectValue(picker(camera))).toBe('deny');
    expect(modal().getAllByText('Applied')).toHaveLength(2);
    expect(usable(button('Scan now'))).toBe(true);
  });

  it('uses the owner route for manual edits and keeps configured permissions read-only', async () => {
    const { endpoint, posts } = await open({ owner: true, patch: { permissions: [
      { name: camera, policy: 'deny', configured: true, granted: false, canGrant: true },
      { name: 'android.permission.READ_CONTACTS', policy: 'default', granted: true, canGrant: true },
    ], results: [] } });
    expect(modal().getByText(/Owner changes apply once/)).toBeTruthy();
    expect(modal().getByRole('link', { name: 'Open Permissions' }).getAttribute('href')).toContain('tab=apps&view=permissions&user=0');
    expect(modal().queryByRole('combobox', { name: camera })).toBeNull();
    chooseOption(picker('android.permission.READ_CONTACTS'), { value: 'grant' });
    fireEvent.click(button('Apply 1 change'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/set', {
      confirmSerialNumber: 0, ...identity, revision: vector.report.revision, scanCommandId: 7,
      changes: [{ permission: 'android.permission.READ_CONTACTS', state: 'grant' }],
    }]]);
  });

  it('permits releasing a secondary rule when the admin cannot grant sensors or background location', async () => {
    const permissions = vector.report.permissions.map((p: { name: string }) =>
      ({ ...p, canGrant: ![camera, background].includes(p.name) }));
    const { posts, endpoint } = await open({ patch: { permissions } });
    fireEvent.click(picker(packageName + ' · Location'));
    expect(screen.getByRole('option', { name: 'Allow all the time' }).getAttribute('aria-disabled')).toBe('true');
    fireEvent.click(screen.getByRole('option', { name: 'While using the app' }));
    fireEvent.click(picker(camera));
    expect(screen.getByRole('option', { name: 'Grant' }).getAttribute('aria-disabled')).toBe('true');
    fireEvent.click(screen.getByRole('option', { name: 'Default' }));
    fireEvent.click(button('Apply 1 change'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/set', {
      confirmSerialNumber: serialNumber, ...identity, revision: vector.report.revision, scanCommandId: 7,
      changes: [{ permission: camera, state: 'default' }],
    }]]);
  });

  it('can release a policy with no rule and reapply a saved location rule when Android has drifted', async () => {
    const permissions = vector.report.permissions.map((p: { name: string }) =>
      p.name === camera ? { ...p, rule: undefined } : p.name === coarse ? { ...p, policy: 'deny' } : p);
    const { posts, endpoint } = await open({ patch: { permissions } });
    expect(selectValue(picker(camera))).toBe('unchanged');
    expect(selectValue(picker(packageName + ' · Location'))).toBe('unchanged');
    chooseOption(picker(camera), { value: 'default' });
    chooseOption(picker(packageName + ' · Location'), { value: 'foreground' });
    fireEvent.click(button('Apply 2 changes'));
    await settled();
    expect(posts()).toEqual([[endpoint + '/set', {
      confirmSerialNumber: serialNumber, ...identity, revision: vector.report.revision, scanCommandId: 7,
      changes: [{ permission: camera, state: 'default' }, vector.set.changes[1]],
    }]]);
  });

  it.each([{ stopped: true }, { supported: false }, { canEdit: false }])('keeps the saved report read-only for %j', async (mode) => {
    const { posts } = await open(mode);
    expect(modal().getByText(/Read only/)).toBeTruthy();
    expect(modal().getByText('Camera')).toBeTruthy();
    expect(modal().queryByRole('button', { name: 'Scan now' })).toBeNull();
    expect(modal().queryByRole('combobox', { name: camera })).toBeNull();
    expect(posts()).toHaveLength(0);
  });

  it.each([
    { age: 15 * 60_000, expected: /changed or expired/ },
    { patch: { readOnlyReason: 'sharedUid' }, expected: /shares its Android identity/ },
    { patch: { results: [{ permission: camera, status: 'failed' as const, reason: 'unconfirmed' }] }, expected: /did not confirm/ },
  ])('requires another scan for $expected', async ({ expected, ...options }) => {
    await open(options);
    expect(modal().getByText(expected)).toBeTruthy();
    expect(usable(button('Scan now'))).toBe(true);
    expect(modal().queryByRole('combobox', { name: camera })).toBeNull();
  });

  it.each([{ serialNumber: 0 }, { packageName: 'other.package' }, { firstInstallTime: 123 }, { signerSha256: '0'.repeat(64) }])(
    'does not show permissions from a different installation %j', async (patch) => {
      await open({ patch });
      expect(modal().getByText(/Couldn’t load the latest permission report/)).toBeTruthy();
      expect(modal().queryByText('Camera')).toBeNull();
    },
  );

  it('blocks an edit after the same version was reinstalled', async () => {
    const { app, inventory, user, posts } = await open();
    chooseOption(picker(camera), { value: 'grant' });
    app.firstInstallTime++;
    user.appsCollectedAt = ++inventory.collectedAt;
    fireEvent(document, new Event('visibilitychange'));
    await settled();
    expect(modal().getByText(/installation has changed/)).toBeTruthy();
    expect(usable(button('Apply 1 change'))).toBe(false);
    expect(posts()).toHaveLength(0);
  });

  it('does not retry the edit after a stale-report refusal, then allows a fresh scan', async () => {
    const { fetch, endpoint, posts } = await open();
    const normal = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (url, init) => url === endpoint + '/set'
      ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.agent.androidUsers.permissionsStale' })) : normal(url, init));
    chooseOption(picker(camera), { value: 'grant' });
    fireEvent.click(button('Apply 1 change'));
    await settled();
    expect(modal().getByText(/changed or expired/)).toBeTruthy();
    expect(usable(button('Apply 1 change'))).toBe(false);
    fireEvent.click(button('Discard changes'));
    expect(usable(button('Scan now'))).toBe(true);
    expect(posts()).toHaveLength(1);
  });
});
