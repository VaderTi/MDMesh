import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { useLocation, useNavigate } from 'react-router';
import { AppRoutes } from '../App';
import type { DeviceView } from '../api/devices';
import { renderInConsole, role, ROLES, settled, stubApi } from '../test/console';
import { chooseOption } from '../test/select';

const IMEI = '359881234567890';
const main = () => within(screen.getByRole('main'));
// Where each agent generation puts the IMEI in the device list: set by an admin, legacy agent info, or the IMEIs the
// current agent reported (one per SIM slot).
const imeiFields = {
  manual: { imei: IMEI },
  legacy: { info: { imei: IMEI } },
  current: { reportedImeis: ['359889876543210', IMEI] },
} satisfies Record<string, Partial<DeviceView>>;

function Back() {
  const navigate = useNavigate();
  const { pathname, search, state } = useLocation();
  return <button onClick={() => void navigate(-1)}>Back {pathname}{search} {JSON.stringify(state)}</button>;
}

it.each(['breadcrumb', 'browser back'])('restores a filtered second page via %s without putting an IMEI in history or selecting again', async (via) => {
  const rows = Array.from({ length: 14 }, (_, i) => ({
    id: i + 1, number: `D-${i + 1}`, description: `Desk ${i + 1}`, imei: IMEI, configurationId: 3,
    androidUserCount: 2, androidVersion: '14',
  }));
  const fetch = stubApi((p) => {
    if (p.endsWith('/devices/search')) return { devices: { items: rows, totalItemsCount: rows.length }, configurations: { 3: { id: 3, name: 'HQ' } } };
    if (p.endsWith('/configurations/search')) return [{ id: 3, name: 'HQ' }];
    if (p.includes('events') || p.includes('commands')) return [];
    return null;
  });
  renderInConsole(<><AppRoutes /><Back /></>, { path: '/devices?config=3&status=offline' });
  await main().findByText('Desk 1', {}, { timeout: 10_000 });
  fireEvent.change(main().getByRole('searchbox'), { target: { value: IMEI } });
  fireEvent.click(main().getByRole('button', { name: /^Filter/ }));
  const minimum = screen.getByRole('textbox', { name: 'Minimum users' });
  fireEvent.change(minimum, { target: { value: '2' } });
  fireEvent.keyDown(minimum, { key: 'Escape' });
  const searches = () => fetch.mock.calls.filter(([p, init]) => String(p).endsWith('/devices/search') &&
    JSON.parse(String(init?.body)).minAndroidUsers === 2);
  await waitFor(() => expect(searches()).toHaveLength(1));
  await settled();
  fireEvent.click(main().getByRole('button', { name: 'Next' }));
  fireEvent.click(main().getByRole('checkbox', { name: 'Select D-11' }));
  const top = vi.spyOn(window, 'scrollY', 'get').mockReturnValue(321);
  const scroll = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});
  fireEvent.click(main().getByText('Desk 11'));
  await main().findByRole('tab', { name: /Activity/ }, { timeout: 10_000 });
  expect(screen.getByRole('button', { name: /^Back \/devices\/D-11/ }).textContent).not.toContain(IMEI);
  if (via === 'breadcrumb') {
    fireEvent.click(main().getByRole('tab', { name: /Activity/ }));
    await main().findByRole('tab', { name: /Events/ });
    fireEvent.click(main().getByRole('tab', { name: /Telemetry/ }));
    fireEvent.click(within(main().getByRole('navigation', { name: 'Breadcrumb' })).getByText('Devices'));
  } else fireEvent.click(screen.getByRole('button', { name: /^Back \/devices\/D-11/ }));
  await main().findByText('Desk 11', {}, { timeout: 10_000 });
  await settled();
  expect(main().getByRole('searchbox')).toHaveProperty('value', IMEI);
  expect(main().getByRole('checkbox', { name: 'Select D-11' })).toHaveProperty('checked', false);
  expect(main().getByRole('radio', { name: /Offline/ }).getAttribute('aria-checked')).toBe('true');
  expect(main().getByRole('button', { name: 'Remove Configuration · HQ' })).toBeTruthy();
  expect(document.activeElement).toBe(main().getByText('Desk 11').closest('a'));
  expect(scroll).toHaveBeenCalledWith(0, 321);
  expect(searches()).toHaveLength(2);
  expect(screen.getByRole('button', { name: /^Back \/devices\?/ }).textContent).not.toContain(IMEI);
  top.mockRestore();
  scroll.mockRestore();
}, 20_000);

it('does not send an observer to Enroll from an empty group scope', async () => {
  stubApi((p) => p.endsWith('/devices/search') ? { devices: { items: [], totalItemsCount: 0 } } : null);
  renderInConsole(<AppRoutes />, { path: '/devices', user: { ...ROLES.observer, allDevicesAvailable: false } });
  await main().findByText('No accessible devices');
  await settled();
  expect(main().queryByText(/Enroll/)).toBeNull();
});

it('opens an unassigned device beyond the first thousand and keeps its server filter during search', async () => {
  const found = { id: 1001, number: 'ZZZ', description: 'Unassigned terminal' };
  const fetch = stubApi((p, init) => {
    if (!p.endsWith('/devices/search')) return null;
    const { unassignedOnly, value } = JSON.parse(String(init?.body));
    if (!unassignedOnly) return { devices: { items: [{ id: 1, number: 'A', configurationId: 3 }], totalItemsCount: 1001 } };
    const items = value && value !== 'ZZZ' ? [] : [found];
    return { unassignedOnly: true, devices: { items, totalItemsCount: items.length } };
  });
  renderInConsole(<AppRoutes />, { path: '/devices?config=none', user: ROLES.observer });
  await main().findByText('Unassigned terminal');
  await settled();
  expect(main().getByRole('radio', { name: 'All 1' })).toBeTruthy();
  expect(main().getByText('Fleet total · 1,001')).toBeTruthy();
  expect(main().queryByRole('checkbox', { name: 'Select ZZZ' })).toBeNull();
  fireEvent.change(main().getByRole('searchbox'), { target: { value: 'absent' } });
  await main().findByText('No devices match this search');
  fireEvent.click(main().getByRole('button', { name: 'Clear search' }));
  await main().findByText('Unassigned terminal');
  await settled();
  const calls = fetch.mock.calls.filter(([p]) => String(p).endsWith('/devices/search'))
    .map(([, init]) => JSON.parse(String(init?.body))).filter((r) => r.pageSize === 1000);
  expect(calls.map((r) => r.unassignedOnly)).toEqual([true, true, true]);
  fireEvent.click(main().getByRole('button', { name: 'Remove Configuration · Unassigned' }));
  await main().findByText('A', { selector: '.v2-devid__num' });
  await settled();
  expect(main().queryByText('Unassigned terminal')).toBeNull();
});

it.each([
  { reason: 'no access to the app rules', user: role(66, ['edit_devices']), explanation: /access to Configurations to check for app removals/ },
  { reason: 'no accessible destination', user: ROLES.admin, explanation: /No destination configurations/ },
])('explains why an unassigned device cannot be moved with $reason', async ({ user, explanation }) => {
  const fetch = stubApi((p) => {
    if (p.endsWith('/devices/search')) return {
      unassignedOnly: true, devices: { items: [{ id: 77, number: 'T-1', description: 'Orphan terminal' }], totalItemsCount: 1 },
    };
    if (p.endsWith('/configurations/list')) return [{ id: 7, name: 'Target' }];
    if (p.endsWith('/configurations/search')) return [];
    return null;
  });
  renderInConsole(<AppRoutes />, { path: '/devices?config=none', user });
  await main().findByText('Orphan terminal', {}, { timeout: 10_000 });
  await settled();
  fireEvent.click(main().getByRole('checkbox', { name: 'Select T-1' }));
  fireEvent.click(await screen.findByRole('button', { name: 'Change configuration' }));
  const modal = within(await screen.findByRole('dialog', { name: 'Change configuration' }));
  expect(modal.getByRole('alert').textContent).toMatch(explanation);
  expect(modal.getByRole('combobox', { name: 'Configuration' })).toHaveProperty('disabled', true);
  const move = modal.getByRole('button', { name: 'Move' });
  expect(move).toHaveProperty('disabled', true);
  fireEvent.click(move);
  await settled();
  expect(fetch.mock.calls.some(([p, init]) => String(p).includes('/configurations/applications/') ||
    (String(p).endsWith('/devices') && init?.method === 'PUT'))).toBe(false);
});

it('does not use unfiltered data or claim an empty list when an older server ignores unassignedOnly', async () => {
  stubApi((p) => p.endsWith('/devices/search')
    ? { devices: { items: [{ id: 1, number: 'A', description: 'Legacy server row' }], totalItemsCount: 1001 } }
    : null);
  renderInConsole(<AppRoutes />, { path: '/devices?config=none' });
  await main().findByText(/could not confirm the Unassigned filter/);
  await settled();
  expect(main().queryByText('No devices match these filters')).toBeNull();
  expect(main().queryByText('Legacy server row')).toBeNull();
  expect(main().queryByRole('checkbox', { name: 'Select A' })).toBeNull();
  fireEvent.click(main().getByRole('button', { name: 'Remove Configuration · Unassigned' }));
  await main().findByText('Legacy server row');
  await settled();
  expect(main().getByRole('checkbox', { name: 'Select A' })).toBeTruthy();
});

it('keeps selection away from the previous sync filter while the next one is loading', async () => {
  const rows = [{ id: 1, number: 'D-1', description: 'Lobby' }, { id: 2, number: 'D-2', description: 'Desk' }];
  const fetch = stubApi((p, init) => {
    if (!p.endsWith('/devices/search')) return null;
    const items = JSON.parse(String(init?.body)).sync === 'OUT_OF_SYNC' ? [rows[1]] : rows;
    return { devices: { items, totalItemsCount: items.length } };
  });
  let release!: () => void;
  const held = new Promise<void>((done) => { release = done; });
  const answer = fetch.getMockImplementation()!;
  fetch.mockImplementation(async (p, init) => {
    if (String(p).endsWith('/devices/search') && JSON.parse(String(init?.body)).sync) await held;
    return answer(p, init);
  });
  renderInConsole(<AppRoutes />, { path: '/devices' });
  await main().findByText('Lobby');
  await settled();
  fireEvent.click(main().getByRole('checkbox', { name: 'Select D-1' }));
  fireEvent.click(main().getByRole('button', { name: /^Filter/ }));
  const sync = screen.getByRole('combobox', { name: 'Configuration sync' });
  chooseOption(sync, 'Out of sync');
  fireEvent.keyDown(sync, { key: 'Escape' });
  await main().findByRole('button', { name: 'Remove Out of sync' });
  expect(main().queryByText('Lobby')).toBeNull();
  expect(main().queryByRole('button', { name: 'Run action' })).toBeNull();
  release();
  await main().findByText('Desk');
  await settled();
  expect(main().queryByText('Lobby')).toBeNull();
  expect(main().getByRole('checkbox', { name: 'Select D-2' })).toHaveProperty('checked', false);
});

it('clears only search, and removes type and version filters individually with their own counts', async () => {
  const devices = [
    { id: 1, number: 'D-1', description: 'Lobby', configurationId: 3, androidVersion: '14', kioskMode: true, lastUpdate: Date.now() },
    { id: 2, number: 'D-2', description: 'Desk', configurationId: 3, androidVersion: '14' },
    { id: 3, number: 'D-3', description: 'Store', configurationId: 3, androidVersion: '15', kioskMode: true },
    { id: 4, number: 'D-4', description: 'Office', configurationId: 4 },
  ];
  stubApi((p, init) => {
    if (!p.endsWith('/devices/search')) return null;
    const items = JSON.parse(String(init?.body)).value ? [] : devices;
    return { devices: { items, totalItemsCount: items.length }, configurations: { 3: { id: 3, name: 'Retail' } } };
  });
  renderInConsole(<AppRoutes />, { path: '/devices?config=3' });
  await main().findByText('Lobby');
  await settled();
  fireEvent.change(main().getByRole('searchbox', { name: 'Search devices' }), { target: { value: 'absent' } });
  await main().findByText('No devices match this search');
  fireEvent.click(main().getByRole('button', { name: 'Clear search' }));
  await main().findByText('Lobby');
  await settled();
  expect(main().queryByText('Office')).toBeNull();
  expect(main().getByRole('button', { name: 'Remove Configuration · Retail' })).toBeTruthy();
  fireEvent.click(main().getByRole('button', { name: /^Filter/ }));
  chooseOption(screen.getByRole('combobox', { name: 'Android' }), '14');
  const type = screen.getByRole('combobox', { name: 'Type' });
  chooseOption(type, 'Kiosk');
  fireEvent.keyDown(type, { key: 'Escape' });
  expect(main().getByRole('radio', { name: 'All 1' })).toBeTruthy();
  expect(main().getByRole('radio', { name: 'Offline 0' })).toBeTruthy();
  fireEvent.click(main().getByRole('button', { name: 'Remove Kiosk' }));
  expect(main().getByRole('radio', { name: 'All 2' })).toBeTruthy();
  expect(main().getByRole('radio', { name: 'Offline 1' })).toBeTruthy();
  fireEvent.click(main().getByRole('button', { name: 'Remove Android 14' }));
  expect(main().getByRole('radio', { name: 'All 3' })).toBeTruthy();
  expect(main().getByRole('radio', { name: 'Offline 2' })).toBeTruthy();
  await settled();
});

describe.each(['manual', 'legacy', 'current'] as const)('device search by %s IMEI', (source) => {
  it('finds a server match outside the initially loaded page', async () => {
    const fetch = stubApi((path, init) => {
      if (path.endsWith('/devices/search')) {
        const value = (JSON.parse(String(init?.body)) as { value: string }).value;
        const items = value ? [{
          id: 3, number: 'REMOTE-3', description: 'Remote device', lastUpdate: Date.now(),
          ...imeiFields[source],
        }] : [{ id: 2, number: 'TEST-2', description: 'Office', lastUpdate: Date.now() }];
        return { devices: { items, totalItemsCount: value ? 1 : 1001 } };
      }
      if (path.endsWith('/configurations/search')) return [];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/devices' });
    await main().findByText('Office');
    expect(main().queryByText('Remote device')).toBeNull();
    fireEvent.change(main().getByRole('searchbox', { name: 'Search devices' }), { target: { value: IMEI } });
    await main().findByText('Remote device');
    await settled();
    expect(main().queryByText('Office')).toBeNull();
    expect(fetch.mock.calls.some(([path, init]) => String(path).endsWith('/devices/search') &&
      (JSON.parse(String(init?.body)) as { value: string }).value === IMEI)).toBe(true);
  });

  it.each([IMEI, '1234567'])('matches %s immediately and after the server answers', async (query) => {
    const target: DeviceView = {
      id: 1, number: 'TEST-1', description: 'Reception', lastUpdate: Date.now(),
      ...imeiFields[source],
    };
    const other: DeviceView = { id: 2, number: 'TEST-2', description: 'Office', lastUpdate: Date.now() };
    const fetch = stubApi((path, init) => {
      if (path.endsWith('/devices/search')) {
        const value = (JSON.parse(String(init?.body)) as { value: string }).value;
        const items = value ? [target] : [target, other];
        return { devices: { items, totalItemsCount: items.length } };
      }
      if (path.endsWith('/configurations/search')) return [];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/devices' });
    await main().findByText('Office');
    fireEvent.change(main().getByRole('searchbox', { name: 'Search devices' }), { target: { value: ` ${query} ` } });
    // Check the immediate local filter before the debounced server request.
    expect(main().getByText('Reception')).toBeTruthy();
    expect(main().queryByText('Office')).toBeNull();
    await waitFor(() => expect(fetch.mock.calls.some(([path, init]) =>
      String(path).endsWith('/devices/search') &&
      (JSON.parse(String(init?.body)) as { value: string }).value === query,
    )).toBe(true));
    await settled();
    expect(main().getByText('Reception')).toBeTruthy();
    expect(main().queryByText('Office')).toBeNull();
  });
});

it('searches by Android aliases and sends inclusive user counts to the server even beyond the loaded page', async () => {
  const first = { id: 1, number: 'A', description: 'Reception', androidUserCount: 2, androidForegroundUser: 'Driver' };
  const other = { id: 2, number: 'B', description: 'Warehouse', androidUserCount: 4, androidForegroundSerial: 12 };
  const remote = { id: 3, number: 'C', description: 'Remote', androidUserCount: 2, androidForegroundSerial: 0 };
  const fetch = stubApi((url, init) => {
    if (url.endsWith('/devices/search')) {
      const { value, minAndroidUsers } = JSON.parse(String(init?.body));
      const items = value ? [first, remote] : minAndroidUsers ? [first] : [first, other];
      return { devices: { items, totalItemsCount: items.length } };
    }
    return url.endsWith('/configurations/search') ? [] : null;
  });
  renderInConsole(<AppRoutes />, { path: '/devices' });
  await main().findByText('Driver');
  expect(main().getByText('User #12')).toBeTruthy();
  fireEvent.click(main().getByRole('button', { name: 'Filter' }));
  const filters = within(await screen.findByRole('dialog', { name: 'Filters' }));
  fireEvent.change(filters.getByLabelText('Minimum users'), { target: { value: '2' } });
  fireEvent.change(filters.getByLabelText('Maximum users'), { target: { value: '1' } });
  expect(filters.getByRole('alert')).toBeTruthy();
  fireEvent.change(filters.getByLabelText('Maximum users'), { target: { value: '2' } });
  expect(main().getByText('Reception')).toBeTruthy();
  expect(main().queryByText('Warehouse')).toBeNull();
  fireEvent.keyDown(filters.getByLabelText('Maximum users'), { key: 'Escape' });
  fireEvent.change(main().getByRole('searchbox', { name: 'Search devices' }), { target: { value: ' Driver ' } });
  expect(main().getByText('Reception')).toBeTruthy();
  await main().findByText('Remote');
  await settled();
  expect(main().getByText('Owner')).toBeTruthy();
  const searches = fetch.mock.calls.filter(([url]) => String(url).endsWith('/devices/search'))
    .map(([, init]) => JSON.parse(String(init?.body)));
  expect(searches[searches.length - 1]).toMatchObject({ value: 'Driver', minAndroidUsers: 2, maxAndroidUsers: 2 });
  expect(searches.some((q) => q.maxAndroidUsers === 1)).toBe(false);
});
