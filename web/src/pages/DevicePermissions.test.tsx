import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import type { ConfigStatus } from '../api/configSync';
import type { DeviceAppPermissions, DevicePermissionApp } from '../api/deviceAppPermissions';
import { renderInConsole, settled, stubApi } from '../test/console';
import { chooseOption, selectValue } from '../test/select';
import { coarse, fine, background, locationPolicy } from './LocationAccess';
import { DevicePermissions, decodePermissions, permissionRows } from './DevicePermissions';

const names = [fine, coarse, background];
const app = { pkg: 'com.android.system', label: 'Service', system: true,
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
const target = { version: 'v1', packageName: app.pkg, applicationId: 6 };
const path = '/rest/private/agent/v1/devices/A/appPermissions';
const error = (message: string) => new Response(JSON.stringify({ status: 'ERROR', message, data: null }));
const cameraScan = (configured: boolean) => [{ ...history[0], detail: JSON.stringify({ ...data, apps: [
  { ...app, permissions: [{ name: camera, granted: true, policy: 'grant', configured }] },
] }) }];

async function open({
  rules = noApps, scans = history, canEdit = true, status = null,
  write = rules, saveError = '', readError = '',
}: {
  rules?: DeviceAppPermissions; scans?: typeof history; canEdit?: boolean; status?: ConfigStatus | null;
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
  it('keeps services, empty packages and local search', () => {
    expect(permissionRows(data, 'background location', true)).toHaveLength(1);
    expect(permissionRows(data, '', false).map(r => r.app.pkg)).toEqual(['empty']);
    expect(decodePermissions('{"apps":[null],"agent":"a"}')).toBeNull();
  });

  it('reports actual access separately and keeps observers read-only', async () => {
    await open({ canEdit: false });
    expect(screen.getByText('Access denied')).toBeTruthy();
    expect(screen.getByText('Default')).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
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
    expect(permissionRows(data, 'LOCATION', true, 'Location')).toHaveLength(1);
  });
});

describe('Device permission rules', () => {
  const grant = { [camera]: 'grant' } as const;
  const deny = { [camera]: 'deny' } as const;
  const denied = { ...assigned, overrides: deny, effective: deny };
  const location = { ...assigned, requestedPermissions: names,
    configuration: { [coarse]: 'grant', [fine]: 'grant', [background]: 'grant' } } as const;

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
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(puts()).toEqual([{ url: path, body: { ...target, permission: camera, state: 'deny' } }]);
    expect(queue).not.toHaveBeenCalled();
    expect(refresh).toHaveBeenCalledOnce();
    const row = within(screen.getByText('Camera').closest('tr')!);
    expect(row.getByText('Grant')).toBeTruthy();
    expect(row.getByText('This device')).toBeTruthy();
    expect(row.getByText('Allowed')).toBeTruthy();
    expect(row.getByText('Admin policy · grant')).toBeTruthy();
    expect(screen.getByText('Waiting for configuration sync.')).toBeTruthy();
  });

  it('pins a choice identical to the shared rule without a scan and resets it with the new version', async () => {
    const { puts } = await open({ rules: policy, scans: [], write: {
      ...policy, version: 'v2', changed: false, apps: [{ ...assigned, overrides: grant }],
    } });
    expect(screen.getByText('No permission scan yet.')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Grant');
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(screen.getAllByText(/effective policy is unchanged/).length).toBeGreaterThan(0);
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(puts()).toEqual([
      { url: path, body: { ...target, permission: camera, state: 'grant' } },
      { url: path, body: { ...target, version: 'v2', permission: camera, state: 'inherit' } },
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
    fireEvent.click(screen.getByText('Save'));
    await waitFor(() => expect(pending).toBe(true));
    expect(screen.queryByText(/Configuration in sync/)).toBeNull();
    chooseOption(input(), 'Inherit');
    fireEvent.click(screen.getByText('Save'));
    await waitFor(() => expect(selectValue(input())).toBe('inherit'));
    await waitFor(() => expect(writes).toBe(2));
    await waitFor(() => expect(screen.queryByText('Save')).toBeNull());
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
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(screen.getByText('While using the app · Approximate location')).toBeTruthy();
    chooseOption(screen.getByRole('combobox'), 'Inherit');
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(puts()).toEqual([
      { url: path, body: { ...target, locationMode: 'foreground', precise: false } },
      { url: path, body: { ...target, version: 'v2', locationMode: 'inherit', precise: false } },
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

  it.each([
    ['inactive', { ...denied, inactive: true }],
    ['ambiguous', { ...denied, conflict: true }],
    ['missing from APK', { ...denied, requestedPermissions: [] as string[] }],
    ['unsupported', denied],
  ] as const)('allows only a reset for %s rules without a report', async (reason, assignment) => {
    const { puts } = await open({ rules: { ...policy, supported: reason !== 'unsupported', apps: [assignment] }, scans: [] });
    expect(screen.queryByRole('combobox')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Inherit' }));
    await settled();
    expect(puts()).toEqual([{ url: path, body: { ...target, permission: camera, state: 'inherit' } }]);
  });

  it('keeps saved rules and scans read-only on a wiped device', async () => {
    await open({ rules: { ...policy, apps: [denied] }, canEdit: false, scans: cameraScan(true) });
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText('Scan now')).toBeNull();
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
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(screen.queryByText('Use Default once')).toBeNull();
    fireEvent.click(screen.getByText('New report'));
    await settled();
    expect(screen.getByText('Use Default once')).toBeTruthy();
    expect(queue).not.toHaveBeenCalled();
  });

  it('reloads after a conflicting write and never falls back to a one-time command', async () => {
    const { queue, fetch } = await open({ rules: policy, scans: cameraScan(false), saveError: 'error.device.permissions.stale' });
    chooseOption(screen.getByRole('combobox'), 'Deny');
    fireEvent.click(screen.getByText('Save'));
    await settled();
    expect(screen.getAllByText(/rules changed/).length).toBeGreaterThan(0);
    expect(fetch.mock.calls.filter(([url, init]) => url === path && init?.method !== 'PUT')).toHaveLength(2);
    expect(queue).not.toHaveBeenCalled();
    expect(selectValue(screen.getByRole('combobox'))).toBe('inherit');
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
