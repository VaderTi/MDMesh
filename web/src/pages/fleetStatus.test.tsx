import { fireEvent, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import { ROLES, renderInConsole, settled, stubApi } from '../test/console';

const NOW = Date.now();
const CONFIRMED_AT = NOW - 2 * 60 * 60_000;
const OFFLINE = { id: 8, number: 'D-8', description: 'Offline tablet', configurationId: 3, lastUpdate: NOW - 60 * 60_000 };
const ONLINE_PENDING = { id: 9, number: 'D-9', description: 'Online tablet', configurationId: 3, lastUpdate: NOW };
const ATTENTION = Array.from({ length: 7 }, (_, i) => ({
  id: i + 1, number: `D-${i + 1}`, description: `Problem tablet ${i + 1}`, configurationId: 3, lastUpdate: NOW,
}));

function open(path: string, devices = [...ATTENTION, OFFLINE, ONLINE_PENDING], confirmedAt: number | null = CONFIRMED_AT) {
  stubApi((path) => {
    const p = new URL(path, 'http://console').pathname.replace('/rest/private', '');
    if (p === '/devices/search') {
      return { devices: { items: devices, totalItemsCount: devices.length }, configurations: { 3: { id: 3, name: 'Warehouse' } } };
    }
    if (p === '/agent/v1/configurations/syncSummary') {
      return [{ configurationId: 3, total: devices.length, inSync: 0, outOfSync: devices.length, unsupported: 0, neverSeen: 0 }];
    }
    if (p.endsWith('/configStatus')) {
      const applying = /\/D-[89]\/configStatus$/.test(p);
      return {
        configurationId: 3, currentRevision: 'b', appliedRevision: 'a', appliedAt: confirmedAt,
        inSync: false, supported: true, lastCommand: { id: 5, status: applying ? 'delivered' : 'failed' },
      };
    }
    return null;
  });
  renderInConsole(<AppRoutes />, { path, user: ROLES.admin });
}

afterEach(() => vi.restoreAllMocks());

describe('fleet status', () => {
  it('counts only configuration issues in the Overview card and its See all destination', async () => {
    open('/');
    const attention = within(await screen.findByRole('region', { name: 'Needs attention' }));
    expect(await attention.findByText('Showing 6 of 7')).toBeTruthy();
    expect(attention.getAllByRole('link', { name: /Problem tablet/ })).toHaveLength(6);
    expect(attention.queryByText('Offline tablet')).toBeNull();
    fireEvent.click(attention.getByRole('link', { name: 'See all' }));
    expect(await screen.findByRole('link', { name: /Problem tablet 7/ })).toBeTruthy();
    expect(screen.queryByText('Offline tablet')).toBeNull();
    await settled();
  });

  it('links to the offline filter when no online device needs attention', async () => {
    open('/', [OFFLINE]);
    const attention = within(await screen.findByRole('region', { name: 'Needs attention' }));
    expect(await attention.findByRole('link', { name: '1 device is offline' })).toHaveProperty('pathname', '/devices');
    expect(attention.getByRole('link', { name: '1 device is offline' })).toHaveProperty('search', '?status=offline');
    expect(attention.queryByRole('link', { name: 'See all' })).toBeNull();
    await settled();
  });

  it.each([
    ['/devices', CONFIRMED_AT],
    ['/devices?view=cards', null],
  ])('shows when an offline apply is waiting in %s', async (path, confirmedAt) => {
    open(path, [OFFLINE, ONLINE_PENDING], confirmedAt);
    expect(await screen.findByText('Waiting for next check-in')).toBeTruthy();
    expect(screen.getByText('Applying…')).toBeTruthy();
    if (confirmedAt == null) {
      expect(screen.getByText('No configuration confirmation yet')).toBeTruthy();
    } else {
      const confirmation = screen.getByText(/Last configuration confirmation/);
      expect(confirmation.querySelector('time')?.dateTime).toBe(new Date(confirmedAt).toISOString());
    }
    await settled();
  });
});
