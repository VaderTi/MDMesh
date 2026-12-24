import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { Link } from 'react-router';
import { describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import type { CommandHistoryItem } from '../api/commands';
import type { ConfigStatus } from '../api/configSync';
import type { DeviceAppPermissions, DevicePermissionApp } from '../api/deviceAppPermissions';
import { renderInConsole, settled, stubApi } from '../test/console';
import { chooseOption, selectValue } from '../test/select';
import { coarse, fine, background, locationPolicy } from './LocationAccess';
import { DevicePermissions, decodePermissions, permissionRows } from './DevicePermissions';

const names = [fine, coarse, background];
const app = { pkg: 'com.android.system', label: 'Service', system: false,
  permissions: names.map(name => ({ name, granted: false, policy: 'default' })) };
const data = { agent: 'agent', locationModes: true, apps: [app, { pkg: 'empty', label: 'Empty', system: false, permissions: [] }] };
const history = [{ id: 1, type: 'apps.permissions', status: 'done', detail: JSON.stringify(data) }];
const camera = 'android.permission.CAMERA';
const assigned: DevicePermissionApp = {
  applicationId: 6, packageName: app.pkg, requestedPermissions: [camera], name: 'Service',
  configuration: { [camera]: 'grant' }, overrides: {}, effective: { [camera]: 'grant' }, inactive: false, conflict: false,
};
const policy: DeviceAppPermissions = {
  version: 'v1', configurationId: 3, canEdit: true, supported: true, kiosk: false, wifiRadioOff: false, apps: [assigned],
};
const noApps = { ...policy, apps: [] };
const target = { packageName: app.pkg, applicationId: 6 };
const path = '/rest/private/agent/v1/devices/A/appPermissions';
const batch = (version: string, ...changes: object[]) => ({ url: path, body: { version, changes } });
const save = () => fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));
const error = (message: string) => new Response(JSON.stringify({ status: 'ERROR', message, data: null }));
const report = (permissions: object[], versionCode?: number) => [{ ...history[0],
  detail: JSON.stringify({ ...data, apps: [{ ...app, permissions, versionCode }] }) }];
const cameraScan = (configured: boolean) => report([{ name: camera, granted: true, policy: 'grant', configured }]);

async function open({
  rules = noApps, scans = history, canEdit = true, status = null,
  write = rules, saveError = '', readError = '',
}: {
  rules?: DeviceAppPermissions; scans?: CommandHistoryItem[]; canEdit?: boolean; status?: ConfigStatus | null;
  write?: DeviceAppPermissions; saveError?: string; readError?: string;
} = {}) {
  const queue = vi.fn(async (_label: string, _request: () => { payload?: string }) => true);
  const refresh = vi.fn();
  const retry = vi.fn();
  const fetch = stubApi((url, init) => url === path ? init?.method === 'PUT' ? write : rules : null);
  const answer = fetch.getMockImplementation()!;
  fetch.mockImplementation(async (url, init) => {
    const key = init?.method === 'PUT' ? saveError : readError;
    return key && url === path ? error(key) : answer(url, init);
  });
  renderInConsole(<DevicePermissions number="A" history={scans} queue={queue} canEdit={canEdit}
    refresh={refresh} status={status} retry={retry} />);
  await settled();
  return { queue, refresh, retry, fetch, puts: () => fetch.mock.calls.filter(([, init]) => init?.method === 'PUT')
    .map(([url, init]) => ({ url, body: JSON.parse(String(init?.body)) })) };
}

describe('Device permissions', () => {
  it('finds local network access by label or Android identifier', async () => {
    const name = 'android.permission.ACCESS_LOCAL_NETWORK';
    await open({ scans: report([{ name, granted: true, policy: 'default' }]) });
    const search = screen.getByRole('searchbox', { name: 'Search permissions' });
    for (const value of ['local network', name]) {
      fireEvent.change(search, { target: { value } });
      expect(screen.getByText('Local network access').getAttribute('title')).toBe(name);
    }
  });

  it('groups permissions by app and recalculates evidence counts when searching', async () => {
    const [scan] = report([
      { name: camera, granted: true, policy: 'deny', fixed: true },
      { name: 'android.permission.RECORD_AUDIO', policy: 'unknown' },
    ]);
    const snapshot = decodePermissions(scan.detail)!;
    await open({ scans: [{ ...scan, detail: JSON.stringify({ ...snapshot,
      apps: [...snapshot.apps, { pkg: 'other', label: 'Work app', system: false, permissions: [{ name: camera, policy: 'default' }] }],
    }) }] });
    const group = () => within(screen.getByRole('region', { name: /Service/ }));
    const second = screen.getByRole('region', { name: 'Work app' });
    const details = second.querySelector('details')!;
    expect(details.open).toBe(false);
    expect(second.querySelector('table')).toBeNull();
    fireEvent.click(second.querySelector('summary')!);
    expect(details.open).toBe(true);
    expect(await within(second).findByRole('table')).toBeTruthy();
    expect(group().getByRole('columnheader', { name: 'Current access' })).toBeTruthy();
    expect(group().getByRole('columnheader', { name: 'Reported admin policy' })).toBeTruthy();
    expect(group().getByText('2 permissions · 1 fixed · 1 conflict · 1 unknown')).toBeTruthy();
    fireEvent.change(screen.getByRole('searchbox', { name: 'Search permissions' }), { target: { value: 'microphone' } });
    expect(group().getByText('1 permission · 0 fixed · 0 conflicts · 1 unknown')).toBeTruthy();
    expect(group().queryByText('Camera')).toBeNull();
  });

  it('shows the shared agent report with restricted audio and implicit approximate location', async () => {
    const detail = readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/apps-permissions.json'), 'utf8');
    const photos = { ...assigned, packageName: 'org.example.photos', assignedVersionCode: 2,
      requestedPermissions: [...names, 'android.permission.RECORD_AUDIO'], configuration: {}, effective: {} };
    await open({ rules: { ...policy, apps: [photos] }, scans: [{ ...history[0], detail }] });
    expect(screen.getByText('Blocked by AppOps')).toBeTruthy();
    expect(screen.getByText('Unknown')).toBeTruthy();
    expect(screen.queryByText('Allowed')).toBeNull();
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    expect(screen.getByText(/Android added approximate location/)).toBeTruthy();
    expect(screen.queryByText(/Location requests differ/)).toBeNull();
  });

  it('keeps services, empty packages and local search', () => {
    expect(permissionRows(data, 'background location')).toHaveLength(1);
    expect(permissionRows({ ...data, apps: data.apps.map(a => ({ ...a, system: a.pkg === app.pkg })) }, '').map(r => r.app.pkg)).toEqual(['empty']);
    expect(decodePermissions('{"apps":[null],"agent":"a"}')).toBeNull();
  });

  it('reports actual access separately and keeps observers read-only', async () => {
    await open({ canEdit: false });
    expect(screen.getByText('Access denied')).toBeTruthy();
    expect(screen.getByText('Default')).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
  });

  it.each([
    [undefined, 'Conflicting reports'], ['allowed', 'Conflicting reports'], ['default', 'Conflicting reports'],
    ['ignored', 'Blocked by AppOps'], ['errored', 'Blocked by AppOps'], ['foreground', 'Foreground only'],
  ])('never shows an unconditional grant under admin denial (AppOps %s)', async (appOp, text) => {
    await open({ rules: policy, scans: report([{ name: camera, granted: true, policy: 'deny', appOp }]) });
    expect(screen.getByText(text!)).toBeTruthy();
    if (text === 'Conflicting reports') expect(screen.getByText(/grant flag is set while DPM reports Deny/)).toBeTruthy();
    expect(screen.getByText('Unknown')).toBeTruthy();
    expect(screen.queryByText('Allowed')).toBeNull();
  });

  it.each([false, true])('queues an explicit denial of an ambiguous report (location %s)', async location => {
    const name = location ? fine : camera;
    const { queue } = await open({ scans: report([
      { name, granted: true, policy: 'deny', appOp: 'ignored', canGrant: false },
    ]) });
    const select = screen.getByRole('combobox', { name: location ? app.pkg + ' · Location' : app.pkg + ' ' + camera });
    expect(selectValue(select)).toBe('unchanged');
    expect(screen.queryByRole('button', { name: 'Apply' })).toBeNull();
    chooseOption(select, { value: 'deny' });
    fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
    await waitFor(() => expect(queue).toHaveBeenCalledOnce());
    expect(queue.mock.calls[0][1]()).toEqual({ type: 'apps.permissions', payload: JSON.stringify(location
      ? { pkg: app.pkg, locationMode: 'deny', precise: false, permissions: [fine] }
      : { pkg: app.pkg, permission: camera, state: 'deny' }) });
  });

  it('uses the same restrictions in one-time rows, including grouped precise and background access', async () => {
    await open({ scans: report([
      { name: camera, granted: true, policy: 'deny' },
      { name: fine, granted: true, policy: 'deny', appOp: 'ignored' },
      { name: coarse, granted: true, policy: 'grant', appOp: 'foreground' },
      { name: background, granted: true, policy: 'grant' },
    ]) });
    expect(screen.getByText('Conflicting reports')).toBeTruthy();
    expect(screen.queryByText('Allowed')).toBeNull();
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    expect(screen.getByText(/Precise location · Blocked by AppOps/)).toBeTruthy();
    expect(screen.getByText(/Approximate location · Foreground only/)).toBeTruthy();
  });

  it('previews individual, app and filtered releases without including active rules or protected apps', async () => {
    const time = Date.now();
    const fixed = { policy: 'deny', fixed: true, origin: 'legacy' };
    const mic = 'android.permission.RECORD_AUDIO';
    const scans = [{ ...history[0], completedAt: time, detail: JSON.stringify({ ...data, releaseVersion: 1, apps: [
      { ...app, firstInstallTime: time, permissions: [
        { ...fixed, name: camera, origin: 'configuration' },
        { ...fixed, name: mic },
        { ...fixed, name: fine, origin: 'unknown', restriction: 'location_off' },
      ] },
      { ...app, pkg: 'agent', firstInstallTime: time, permissions: [{ ...fixed, name: camera }] },
      { ...app, pkg: 'shared', releaseProtected: true, firstInstallTime: time, permissions: [{ ...fixed, name: camera }] },
      { ...app, pkg: 'mixed', firstInstallTime: time, permissions: [
        { ...fixed, name: coarse, origin: 'configuration' }, { ...fixed, name: fine },
      ] },
    ] }) }];
    const { queue } = await open({ scans, rules: policy });
    expect(screen.getByText(/Device location is off/)).toBeTruthy();
    const releaseMicrophone = screen.getByRole('button', { name: /Release lock for microphone/i });
    releaseMicrophone.focus();
    fireEvent.click(releaseMicrophone);
    let dialog = screen.getByRole('alertdialog');
    expect(within(dialog).getAllByRole('listitem')).toHaveLength(1);
    expect(dialog.contains(document.activeElement)).toBe(true);
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' });
    await waitFor(() => expect(document.activeElement).toBe(releaseMicrophone));
    chooseOption(screen.getByLabelText('App to release'), { value: app.pkg });
    fireEvent.click(screen.getByRole('button', { name: 'Release app locks' }));
    dialog = screen.getByRole('alertdialog');
    expect(within(dialog).getAllByRole('listitem')).toHaveLength(2);
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    chooseOption(screen.getByLabelText('Rule source'), { value: 'unknown' });
    fireEvent.click(screen.getByRole('button', { name: 'Release matching locks' }));
    dialog = screen.getByRole('alertdialog');
    expect(within(dialog).getAllByRole('listitem')).toHaveLength(1);
    expect(queue).not.toHaveBeenCalled();
    fireEvent.click(within(dialog).getByRole('button', { name: /^Release locks?$/ }));
    await waitFor(() => expect(queue.mock.calls[0]?.[1]()).toEqual({
      type: 'apps.permissions',
      payload: JSON.stringify({ release: [{ pkg: app.pkg, firstInstallTime: time, permission: fine, origin: 'unknown' }] }),
    }));
  });

  it('lets the operator edit a group preview and queues the shared release vector', async () => {
    type Entry = { pkg: string; firstInstallTime: number; permission: string; origin: string };
    const { releaseExample } = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/user-app-permissions.json'), 'utf8')) as {
      releaseExample: { release: Entry[] };
    };
    const [target] = releaseExample.release;
    const scans = [{ ...history[0], completedAt: Date.now(), detail: JSON.stringify({ ...data, releaseVersion: 1, apps: [{
      ...app, pkg: target.pkg, firstInstallTime: target.firstInstallTime,
      permissions: [
        ...releaseExample.release.map(e => ({ name: e.permission, origin: e.origin, fixed: true, policy: 'deny' })),
        { name: 'android.permission.RECORD_AUDIO', origin: 'unknown', fixed: true, policy: 'deny' },
      ],
    }] }) }];
    const { queue } = await open({ scans });
    fireEvent.click(screen.getByRole('button', { name: 'Release matching locks' }));
    const dialog = within(screen.getByRole('alertdialog'));
    for (const box of dialog.getAllByRole('checkbox')) fireEvent.click(box);
    const confirm = dialog.getByRole('button', { name: /^Release locks?$/ }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(true);
    fireEvent.click(dialog.getByRole('checkbox', { name: /Camera/ }));
    fireEvent.click(dialog.getByRole('checkbox', { name: /Approximate location/ }));
    expect(queue).not.toHaveBeenCalled();
    fireEvent.click(confirm);
    await waitFor(() => expect(queue).toHaveBeenCalledOnce());
    const request = queue.mock.calls[0][1]() as { type: string; payload: string };
    expect(request.type).toBe('apps.permissions');
    const body = JSON.parse(request.payload);
    expect(body).toEqual({ release: expect.arrayContaining(releaseExample.release) });
    expect(body.release).toHaveLength(releaseExample.release.length);
    expect((await screen.findByRole('status')).textContent).toBe('Queued');
  });

  it('requires a current successful scan to preview a release', async () => {
    const time = Date.now() - 16 * 60_000;
    await open({ scans: [{ ...history[0], completedAt: time, detail: JSON.stringify({
      ...data, releaseVersion: 1, apps: [{ ...app, firstInstallTime: time, permissions: [
        { name: camera, policy: 'deny', origin: 'unknown', fixed: true },
      ] }],
    }) }] });
    expect(screen.getByText('Unknown source · Fixed')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /^Release .*lock/i })).toBeNull();
    expect(screen.getByText(/Run a new scan before releasing locks/)).toBeTruthy();
  });

  it('breaks down location levels when only precise access is limited to the foreground', async () => {
    await open({ scans: report([
      { name: fine, granted: true, policy: 'grant', appOp: 'foreground' },
      { name: coarse, granted: true, policy: 'grant' },
      { name: background, granted: true, policy: 'grant' },
    ]) });
    expect(screen.getByText('Precise location · Foreground only')).toBeTruthy();
    expect(screen.getByText('Approximate location · Allowed')).toBeTruthy();
    expect(screen.getByText('Background location · Allowed')).toBeTruthy();
  });

  it('sends one explicit change including accuracy and the observed names', async () => {
    const { queue } = await open();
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

  it('keeps the reported grant separate from the policy and protects a configured group', async () => {
    const permissions = app.permissions.map(p => ({ ...p, granted: p.name === coarse, configured: p.name === fine }));
    const detail = JSON.stringify({ ...data, apps: [{ ...app, permissions }] });
    await open({ scans: [{ ...history[0], detail }] });
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    expect(screen.getByText(/Managed/)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('does not send a grouped write to an older agent', async () => {
    const detail = JSON.stringify({ ...data, locationModes: undefined });
    await open({ scans: [{ ...history[0], detail }] });
    expect(screen.getByText(/Update the agent/)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('hides unsupported accuracy and background controls', async () => {
    const detail = JSON.stringify({ ...data, apps: [{ ...app, permissions: [app.permissions[1]] }] });
    await open({ scans: [{ ...history[0], detail }] });
    expect(screen.queryByRole('switch')).toBeNull();
    fireEvent.click(screen.getByRole('combobox'));
    expect(screen.queryByRole('option', { name: 'Allow all the time' })).toBeNull();
  });

  it('recognizes mixed rules, limited precision and English location search', () => {
    expect(locationPolicy(names, n => n === coarse ? 'grant' : 'default').mode).toBe('mixed');
    expect(locationPolicy(names, n => n === fine ? 'deny' : 'grant')).toEqual({ mode: 'always', precise: false });
    expect(permissionRows(data, 'LOCATION', 'Location')).toHaveLength(1);
  });
});

describe('Device permission rules', () => {
  const synced = { configurationId: 3, supported: true, inSync: true, currentRevision: 'current', appliedAt: 200 };
  const rescan = /Scan again to check actual access/;
  const grant = { [camera]: 'grant' } as const;
  const deny = { [camera]: 'deny' } as const;
  const denied = { ...assigned, overrides: deny, effective: deny };
  const location = { ...assigned, requestedPermissions: names,
    configuration: { [coarse]: 'grant', [fine]: 'grant', [background]: 'grant' } } as const;

  it('saves changed rows from multiple pages and apps once, including the final location choice', async () => {
    const other = { ...location, applicationId: 7, packageName: 'com.other', name: 'Other' };
    const filler = Array.from({ length: 29 }, (_, i) => ({
      ...assigned, applicationId: 100 + i, packageName: 'filler.' + i, requestedPermissions: [], configuration: {}, effective: {},
    }));
    const { puts, queue } = await open({ scans: [], rules: { ...policy, apps: [assigned, ...filler, other] } });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fireEvent.click(screen.getByText('Next'));
    chooseOption(screen.getByRole('combobox'), 'While using the app');
    fireEvent.click(screen.getByRole('switch'));
    chooseOption(screen.getByRole('combobox'), 'Allow all the time');
    fireEvent.change(screen.getByLabelText('Search permissions'), { target: { value: camera } });
    expect(selectValue(screen.getByRole('combobox'))).toBe('deny');
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    expect(screen.getByText('1 unsaved change')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Grant');
    expect(screen.getByText('2 unsaved changes')).toBeTruthy();
    expect(puts()).toEqual([]);
    const button = screen.getByRole('button', { name: 'Save changes' });
    fireEvent.click(button);
    fireEvent.click(button);
    await settled();
    expect(puts()).toEqual([batch('v1',
      { applicationId: 7, packageName: other.packageName, locationMode: 'always', precise: true },
      { ...target, permission: camera, state: 'grant' })]);
    expect(screen.queryByText('Save changes')).toBeNull();
    expect(queue).not.toHaveBeenCalled();
  });

  it('retains a failed batch and permits a retry against the same version', async () => {
    const { puts, fetch } = await open({ rules: policy, scans: [] });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fetch.mockImplementationOnce(async () => error('error.internal.server'));
    save();
    await settled();
    expect(selectValue(screen.getByRole('combobox'))).toBe('deny');
    expect(screen.getByText('1 unsaved change')).toBeTruthy();
    save();
    await settled();
    const expected = batch('v1', { ...target, permission: camera, state: 'deny' });
    expect(puts()).toEqual([expected, expected]);
    expect(screen.queryByText('Save changes')).toBeNull();
  });

  it('guards navigation, keeps edits across polls and blocks a stale batch until discarded', async () => {
    let rules = policy;
    const fetch = stubApi(url => url === path ? rules : null);
    function Polls() {
      const [scans, setScans] = useState(cameraScan(true));
      return <>
        <Link to="?tab=apps">Apps</Link>
        <button onClick={() => setScans(cameraScan(true))}>Poll</button>
        <DevicePermissions number="A" history={scans} canEdit queue={vi.fn()} refresh={vi.fn()} status={null} />
      </>;
    }
    renderInConsole(<Polls />);
    await settled();
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fireEvent.click(screen.getByText('Apps'));
    await screen.findByText('Leave without saving?');
    fireEvent.click(screen.getByText('Keep editing'));
    fireEvent.click(screen.getByText('Poll'));
    await settled();
    expect(selectValue(screen.getByRole('combobox'))).toBe('deny');
    expect(screen.getByRole('button', { name: 'Save changes' }).hasAttribute('disabled')).toBe(false);
    rules = { ...policy, version: 'v2', apps: [{ ...assigned, overrides: grant }] };
    fireEvent.click(screen.getByText('Poll'));
    await settled();
    expect(screen.getByRole('alert').textContent).toContain('rules changed');
    save();
    expect(fetch.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false);
    fireEvent.click(screen.getByText('Discard'));
    expect(selectValue(screen.getByRole('combobox'))).toBe('grant');
    expect(screen.queryByText('Save changes')).toBeNull();
  });

  it('overrides a configured grant without a command and preserves the last scan', async () => {
    const { puts, queue, refresh } = await open({
      rules: { ...policy, kiosk: true, wifiRadioOff: true }, scans: cameraScan(true),
      write: { ...policy, version: 'v2', changed: true, apps: [denied] },
    });
    expect(screen.getByText(/Kiosk mode may restart.*Wi-Fi may turn off/)).toBeTruthy();
    const input = screen.getByRole('combobox');
    expect(selectValue(input)).toBe('inherit');
    chooseOption(input, 'Deny');
    expect(puts()).toEqual([]);
    save();
    await settled();
    expect(puts()).toEqual([batch('v1', { ...target, permission: camera, state: 'deny' })]);
    expect(queue).not.toHaveBeenCalled();
    expect(refresh).toHaveBeenCalledOnce();
    const row = within(screen.getByText('Camera').closest('tr')!);
    expect(row.getAllByText('Grant')[0]).toBeTruthy();
    expect(row.getByText('This device')).toBeTruthy();
    expect(row.getByText('Allowed')).toBeTruthy();
    expect(row.getAllByText('Grant')[1]).toBeTruthy();
    expect(screen.getByText('Waiting for configuration sync.')).toBeTruthy();
  });

  it('pins a choice identical to the shared rule without a scan and resets it with the new version', async () => {
    const { puts } = await open({ rules: policy, scans: [], write: {
      ...policy, version: 'v2', changed: false, apps: [{ ...assigned, overrides: grant }],
    } });
    expect(screen.getByText('No permission scan yet.')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Grant');
    save();
    await settled();
    expect(screen.getAllByText(/effective policy is unchanged/).length).toBeGreaterThan(0);
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    save();
    await settled();
    expect(puts()).toEqual([
      batch('v1', { ...target, permission: camera, state: 'grant' }),
      batch('v2', { ...target, permission: camera, state: 'inherit' }),
    ]);
  });

  it('discards an in-flight status and accepts a fresh A after saving A → B → A', async () => {
    const device = { id: 8, number: 'A', configurationId: 3, lastUpdate: Date.now() };
    const current = { configurationId: 3, currentRevision: 'a', appliedRevision: 'a', inSync: true, supported: true };
    let rules = policy;
    let writes = 0;
    const fetch = stubApi((url, init) => {
      if (url.endsWith('/devices/number/A')) return device;
      if (url.endsWith('/devices/search')) return { devices: { items: [device], totalItemsCount: 1 }, configurations: {} };
      if (url.endsWith('/configStatus')) return current;
      if (url === path) {
        if (init?.method === 'PUT') {
          writes++;
          rules = writes === 1 ? { ...policy, version: 'v2', changed: true, apps: [denied] } : { ...policy, changed: true };
        }
        return rules;
      }
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/devices/A?tab=permissions' });
    await screen.findByText(/Configuration in sync/);
    await settled();
    const original = fetch.getMockImplementation()!;
    let finish: () => void;
    const hold = new Promise<void>(resolve => { finish = resolve; });
    let pending = false;
    fetch.mockImplementation(async (url, init) => {
      if (String(url).endsWith('/configStatus') && writes === 1) {
        pending = true;
        await hold;
        return new Response(JSON.stringify({ status: 'OK', data: { ...current, currentRevision: 'b', inSync: false } }));
      }
      return original(url, init);
    });
    const input = () => screen.getByRole('combobox', { name: app.pkg + ' ' + camera });
    chooseOption(input(), 'Deny');
    fireEvent.click(screen.getByRole('tab', { name: 'Control' }));
    await screen.findByText('Leave without saving?');
    fireEvent.click(screen.getByText('Keep editing'));
    await settled();
    expect(selectValue(input())).toBe('deny');
    save();
    await waitFor(() => expect(pending).toBe(true));
    expect(screen.queryByText(/Configuration in sync/)).toBeNull();
    chooseOption(input(), 'Inherit');
    save();
    await waitFor(() => expect(selectValue(input())).toBe('inherit'));
    await waitFor(() => expect(writes).toBe(2));
    await waitFor(() => expect(screen.queryByText('Save changes')).toBeNull());
    finish!();
    await settled();
    expect(screen.getByText(/Configuration in sync/)).toBeTruthy();
  });

  it('sends one group, with accuracy independent of the shared mode, and one reset', async () => {
    const limited = { [coarse]: 'grant', [fine]: 'deny', [background]: 'deny' } as const;
    const { puts } = await open({ rules: { ...policy, apps: [{ ...location, effective: location.configuration }] },
      write: { ...policy, version: 'v2', apps: [{ ...location, overrides: limited, effective: limited }] } });
    const shared = screen.getByRole('columnheader', { name: 'Configuration' }) as HTMLTableCellElement;
    const row = screen.getByText('Location').closest('tr')!;
    expect(row.cells[shared.cellIndex].textContent).toBe('Allow all the time · Precise location');
    chooseOption(screen.getByRole('combobox'), 'While using the app');
    save();
    await settled();
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    save();
    await settled();
    expect(puts()).toEqual([
      batch('v1', { ...target, locationMode: 'foreground', precise: false }),
      batch('v2', { ...target, locationMode: 'inherit', precise: false }),
    ]);
  });

  it('uses the assigned APK levels even when the scan and the recorded group contain extra permissions', async () => {
    const overrides = { [coarse]: 'grant', [fine]: 'deny', [background]: 'deny' } as const;
    await open({ rules: { ...policy, apps: [{ ...location, requestedPermissions: [coarse], overrides, effective: overrides }] } });
    expect(screen.getByText(/Location requests differ/)).toBeTruthy();
    expect(screen.queryByRole('switch')).toBeNull();
    fireEvent.click(screen.getByRole('combobox'));
    expect(screen.queryByRole('option', { name: 'Allow all the time' })).toBeNull();
  });

  it('explains a legacy fine-only APK plus approximate access without guessing additional controls', async () => {
    await open({ rules: { ...policy, apps: [{ ...assigned, requestedPermissions: [fine] }] },
      scans: report([{ name: fine, granted: true, policy: 'deny' }, { name: coarse, granted: true, policy: 'default' }]) });
    expect(screen.getByText(/Precise location · Conflicting reports/)).toBeTruthy();
    expect(screen.getByText(/Android may add approximate location/)).toBeTruthy();
    expect(screen.queryByText(/Location requests differ/)).toBeNull();
    expect(screen.queryByRole('switch')).toBeNull();
  });

  it('edits both confirmed levels for a fine-only APK with implicit approximate access', async () => {
    const { puts } = await open({ rules: { ...policy, apps: [{ ...assigned, requestedPermissions: [fine, coarse], assignedVersionCode: 31 }] },
      scans: report([{ name: fine, granted: false, policy: 'deny' }, { name: coarse, granted: true, policy: 'grant', implicit: true }], 31) });
    expect(screen.getByText(/Android added approximate location/)).toBeTruthy();
    expect(screen.queryByText(/Location requests differ/)).toBeNull();
    expect(screen.getByRole('switch')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Don’t allow');
    save();
    await settled();
    expect(puts()).toEqual([batch('v1', { ...target, locationMode: 'deny', precise: false })]);
  });

  it('explains a partial precise denial even if the agent cannot report implicit permissions', async () => {
    const partial = { [fine]: 'deny' } as const;
    await open({ rules: { ...policy, apps: [{ ...assigned, requestedPermissions: [fine, coarse],
      assignedVersionCode: 31, configuration: partial, effective: partial }] },
      scans: report([{ name: fine, granted: false, policy: 'deny' }, { name: coarse, granted: true, policy: 'default' }], 31) });
    expect(screen.getByText(/Denying precise location alone/)).toBeTruthy();
    expect(screen.getAllByText('Precise location · Deny')).toHaveLength(2);
    expect(screen.getAllByText('Approximate location · Default')).toHaveLength(2);
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
  });

  it('does not hide a version mismatch when the only extra location level is approximate', async () => {
    await open({ rules: { ...policy, apps: [{ ...assigned, requestedPermissions: [fine], assignedVersionCode: 31 }] },
      scans: report([{ name: fine, policy: 'grant' }, { name: coarse, policy: 'grant', implicit: true }], 32) });
    expect(screen.getByText(/Assigned version code 31 · Scanned version code 32/)).toBeTruthy();
    expect(screen.getByText(/Location requests differ.*Approximate location/)).toBeTruthy();
    expect(screen.queryByRole('switch')).toBeNull();
  });

  it('keeps existing location grants visible but only allows denial or inheritance until the scan is verified', async () => {
    const overrides = { [fine]: 'grant', [background]: 'grant' } as const;
    const { puts } = await open({ scans: [], rules: { ...policy, apps: [{ ...assigned, requestedPermissions: [fine, background],
      locationGrantNeedsScan: true, overrides, effective: overrides }] } });
    expect(screen.getByText(/check the installed app version, update the agent and scan again/)).toBeTruthy();
    const input = screen.getByRole('combobox');
    expect(selectValue(input)).toBe('always');
    fireEvent.click(input);
    for (const name of ['While using the app', 'Allow all the time']) {
      expect(screen.getByRole('option', { name }).getAttribute('aria-disabled')).toBe('true');
    }
    fireEvent.click(screen.getByRole('option', { name: 'Don’t allow' }));
    expect(selectValue(input)).toBe('deny');
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
    expect(selectValue(input)).toBe('always');
    expect(screen.queryByText('Save changes')).toBeNull();
    chooseOption(input, 'Inherit');
    save();
    await settled();
    expect(puts()).toEqual([batch('v1', { ...target, locationMode: 'inherit', precise: false })]);
  });

  it.each([
    ['inactive', { ...denied, inactive: true }],
    ['ambiguous', { ...denied, conflict: true }],
    ['missing from APK', { ...denied, requestedPermissions: [] as string[] }],
    ['unsupported', denied],
  ] as const)('allows only a reset for %s rules without a report', async (reason, assignment) => {
    const { puts } = await open({ rules: { ...policy, supported: reason !== 'unsupported', apps: [assignment] }, scans: [] });
    expect(screen.queryByRole('combobox')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Inherit' }));
    expect(puts()).toEqual([]);
    fireEvent.click(screen.getByText('Undo'));
    expect(screen.queryByText('Save changes')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Inherit' }));
    save();
    await settled();
    expect(puts()).toEqual([batch('v1', { ...target, permission: camera, state: 'inherit' })]);
  });

  it('keeps saved rules and scans read-only on a wiped device', async () => {
    await open({ rules: { ...policy, apps: [denied] }, canEdit: false, status: synced,
      scans: [{ ...cameraScan(true)[0], completedAt: 100 }] });
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
    expect(screen.queryByText(rescan)).toBeNull();
    expect(screen.getByText('Allowed')).toBeTruthy();
  });

  it('honours a server refusal to edit while allowing scans', async () => {
    await open({ rules: { ...policy, canEdit: false }, scans: cameraScan(true) });
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.getByText('Scan now')).toBeTruthy();
  });

  it('shows the source of a package override on both conflicting assignments', async () => {
    await open({ scans: [], rules: { ...policy, apps: [
      { ...denied, conflict: true }, { ...assigned, applicationId: 7, effective: deny, conflict: true },
    ] } });
    expect(screen.getAllByText(/Resolve the conflicting/)).toHaveLength(2);
    expect(screen.getAllByText('This device', { selector: 'td div' })).toHaveLength(2);
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('does not enable one-time writes during a policy read failure', async () => {
    await open({ scans: cameraScan(false), readError: 'error.internal.server' });
    expect(screen.getByText(/Could not load permission rules/)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.getByText('Scan now')).toBeTruthy();
  });

  it('protects the agent before the first scan', async () => {
    await open({ rules: { ...policy, apps: [{ ...assigned, packageName: 'com.mdmesh.agent' }] }, scans: [] });
    expect(screen.getByText('Protected')).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
  });

  it('retains scans and one-time commands for a device editor without access to the configuration', async () => {
    const { queue } = await open({ readError: 'error.permission.denied', scans: cameraScan(false) });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fireEvent.click(screen.getByText('Apply'));
    expect(JSON.parse(queue.mock.calls[0][1]().payload!)).toEqual({ pkg: app.pkg, permission: camera, state: 'deny' });
    await settled();
    fireEvent.click(screen.getByText('Scan now'));
    expect(queue.mock.calls[1][1]().payload).toBeUndefined();
  });

  it('releases an old one-time policy separately from Inherit when neither layer controls the pair', async () => {
    const { queue, puts } = await open({ scans: cameraScan(false),
      rules: { ...policy, apps: [{ ...assigned, configuration: {}, effective: {} }] } });
    fireEvent.click(screen.getByText('Use Default once'));
    expect(JSON.parse(queue.mock.calls[0][1]().payload!)).toEqual({ pkg: app.pkg, permission: camera, state: 'default' });
    expect(puts()).toEqual([]);
  });

  it('keeps Default separate after a reset until a new scan reports the old policy as unmanaged', async () => {
    let rules: DeviceAppPermissions = { ...policy, apps: [{ ...denied, configuration: {} }] };
    const queue = vi.fn(async () => true);
    stubApi((url, init) => {
      if (url !== path) return null;
      if (init?.method === 'PUT') rules = { ...policy, apps: [{ ...assigned, configuration: {}, effective: {} }] };
      return rules;
    });
    function Scans() {
      const [scans, setScans] = useState(cameraScan(true));
      return <>
        <button onClick={() => setScans(cameraScan(false))}>New report</button>
        <DevicePermissions number="A" history={scans} canEdit queue={queue} refresh={vi.fn()} status={null} />
      </>;
    }
    renderInConsole(<Scans />);
    await settled();
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    save();
    await settled();
    expect(screen.queryByText('Use Default once')).toBeNull();
    fireEvent.click(screen.getByText('New report'));
    await settled();
    expect(screen.getByText('Use Default once')).toBeTruthy();
    expect(queue).not.toHaveBeenCalled();
  });

  it('keeps the draft and checks the rules once after a timed-out save without resending the batch', async () => {
    const { fetch, puts, queue } = await open({ rules: policy, scans: cameraScan(false) });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fetch.mockRejectedValueOnce(new DOMException('Request timed out', 'TimeoutError'));
    save();
    await settled();
    expect(screen.getByText('Could not confirm the permission changes for A')).toBeTruthy();
    expect(screen.queryByText(/Check the current assignment/)).toBeNull();
    expect(puts()).toHaveLength(1);
    expect(fetch.mock.calls.filter(([url, init]) => url === path && init?.method !== 'PUT')).toHaveLength(2);
    expect(queue).not.toHaveBeenCalled();
    expect(selectValue(screen.getByRole('combobox'))).toBe('deny');
  });

  it('reloads after a conflicting write and never falls back to a one-time command', async () => {
    const { queue, fetch } = await open({ rules: policy, scans: cameraScan(false), saveError: 'error.device.permissions.stale' });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    save();
    await settled();
    expect(screen.getAllByText(/rules changed/).length).toBeGreaterThan(0);
    expect(fetch.mock.calls.filter(([url, init]) => url === path && init?.method !== 'PUT')).toHaveLength(2);
    expect(queue).not.toHaveBeenCalled();
    expect(selectValue(screen.getByRole('combobox'))).toBe('deny');
    expect(screen.getByRole('button', { name: 'Save changes' }).hasAttribute('disabled')).toBe(true);
    fireEvent.click(screen.getByText('Discard'));
    expect(selectValue(screen.getByRole('combobox'))).toBe('inherit');
  });

  it('clears the rescan hint during a scan and after polling a fresh report', async () => {
    stubApi(url => url === path ? policy : null);
    const old = { ...history[0], completedAt: 100 };
    const next = { ...history[0], id: 2, completedAt: 300 };
    function Poll() {
      const [scans, setScans] = useState<CommandHistoryItem[]>([old]);
      return <>
        <button onClick={() => setScans([{ id: 2, type: next.type, status: 'delivered' }, old])}>Start scan</button>
        <button onClick={() => setScans([{ id: 2, type: next.type, status: 'accepted' }, old])}>Accept scan</button>
        <button onClick={() => setScans([next, old])}>Finish scan</button>
        <DevicePermissions number="A" history={scans} queue={vi.fn()} canEdit refresh={vi.fn()} status={synced} />
      </>;
    }
    renderInConsole(<Poll />);
    await screen.findByText(rescan);
    fireEvent.click(screen.getByText('Start scan'));
    await settled();
    expect(screen.getByText('Delivered')).toBeTruthy();
    expect(screen.queryByText(rescan)).toBeNull();
    fireEvent.click(screen.getByText('Accept scan'));
    expect(screen.getByText('Running')).toBeTruthy();
    fireEvent.click(screen.getByText('Finish scan'));
    await settled();
    expect(screen.getByText('Configuration in sync.')).toBeTruthy();
    expect(screen.queryByText(rescan)).toBeNull();
    expect(screen.getByText('Scan now')).toBeTruthy();
  });

  it.each([
    ['current', 250, true], ['current', 300, false], ['current', 350, false], ['old', 250, false],
  ] as const)('checks a reapply of revision %s against a scan at %i', async (revision, completedAt, prompt) => {
    const detail = JSON.stringify({ revision, outcomes: {} });
    await open({ rules: policy, scans: [{ ...history[0], completedAt }], status: {
      ...synced, lastCommand: { id: 2, status: 'done', completedAt: 300, detail },
    } });
    expect(!!screen.queryByText(rescan)).toBe(prompt);
  });

  it.each([
    ['no scan', []], ['undated scan', history], ['invalid report', [{ ...history[0], completedAt: 100, detail: '{}' }]],
    ['failed scan', [{ ...history[0], id: 2, status: 'failed', detail: 'Scan failed' }, { ...history[0], completedAt: 100 }]],
  ] as const)('keeps the sync message neutral with %s', async (_, scans) => {
    await open({ rules: policy, scans: [...scans], status: synced });
    expect(screen.getByText('Configuration in sync.')).toBeTruthy();
    expect(screen.queryByText(rescan)).toBeNull();
  });

  it.each(['current', 'old'])('explains deferred permission rules only on the current revision (%s)', async revision => {
    const detail = JSON.stringify({ revision, outcomes: { [`appPermissions.${app.pkg}.${camera}`]: 'deferred: app not installed' } });
    await open({ rules: policy, scans: [{ ...history[0], completedAt: 100 }], status: {
      ...synced, lastCommand: { id: 1, status: 'done', detail },
    } });
    expect(!!screen.queryByText(rescan)).toBe(revision === 'old');
    expect(!!screen.queryByText(/when its app is installed/)).toBe(revision === 'current');
    expect(!!screen.queryByText(/Deferred · app not installed/)).toBe(revision === 'current');
    expect(screen.queryByText('Retry apply')).toBeNull();
  });

  it.each(['stale', 'current'])('only displays failures and retries for the matching revision (%s)', async revision => {
    const detail = JSON.stringify({ revision, outcomes: { ['appPermissions.' + app.pkg + '.' + fine]: 'failed: DPM rejected' } });
    const { retry } = await open({ rules: { ...policy, apps: [location] }, status: {
      configurationId: 3, supported: true, inSync: false, currentRevision: 'current', lastCommand: { id: 1, status: 'failed', detail },
    } });
    expect(!!screen.queryByText(/Precise location · Failed · DPM rejected/)).toBe(revision === 'current');
    if (revision === 'current') fireEvent.click(screen.getByText('Retry apply'));
    else expect(screen.queryByText('Retry apply')).toBeNull();
    expect(retry).toHaveBeenCalledTimes(revision === 'current' ? 1 : 0);
  });

  it('drops a late read when switching registrations and stops exposing rules after access is lost', async () => {
    const other = '/rest/private/agent/v1/devices/B/appPermissions';
    const fetch = stubApi(url => url === other ? policy : null);
    const answer = fetch.getMockImplementation()!;
    fetch.mockImplementation((url, init) => url === path ? new Promise<Response>(() => {}) : answer(url, init));
    function Devices() {
      const [number, setNumber] = useState('A');
      const [scans, setScans] = useState(history);
      return <>
        <button onClick={() => setNumber('B')}>Switch</button>
        <button onClick={() => setScans([...history])}>Poll</button>
        <DevicePermissions key={number} number={number} history={scans} queue={vi.fn()} canEdit refresh={vi.fn()} status={null} />
      </>;
    }
    renderInConsole(<Devices />);
    fireEvent.click(screen.getByText('Switch'));
    await settled();
    expect(fetch.mock.calls.find(([url]) => url === path)?.[1]?.signal?.aborted).toBe(true);
    expect(fetch.mock.calls.some(([url]) => url === other)).toBe(true);
    expect(screen.getByText('Effective policy')).toBeTruthy();
    fetch.mockImplementationOnce(async () => error('error.permission.denied'));
    fireEvent.click(screen.getByText('Poll'));
    await settled();
    expect(screen.queryByText('Effective policy')).toBeNull();
    expect(screen.getByText(/configuration is restricted/)).toBeTruthy();
  });
});
