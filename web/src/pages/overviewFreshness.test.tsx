// The Overview's freshness pill: "Live" beside the title, its dot dimming as the data ages and back to full on each
// refresh, or "Refresh failed". Its card says when the data loaded, when the next refresh comes and what the load
// holds. The next refresh comes 60 s after the last one started, so the card's countdown is the real one.
// Rendered through the real routes against a stubbed API.
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useNavigate } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AppRoutes } from '../App';
import { renderInConsole, ROLES, settled, stubApi } from '../test/console';
import { fadeTiming } from './overview/Freshness';
import { REFRESH_MS } from './overview/useOverviewData';

const HOUR = 3600_000;
const NOW = Date.now();
const DEVICES = [
  { id: 1, number: 'WH-1', description: 'Front desk', configurationId: 3, lastUpdate: NOW },
  { id: 2, number: 'WH-2', description: 'Back office', configurationId: 3, lastUpdate: NOW - 2 * HOUR },
  { id: 3, number: 'WH-3', description: 'Dock', configurationId: 3, lastUpdate: NOW },
];

/** The fleet in sync; while `down()` says so, the device list answers with the server's error. */
function open(down: () => boolean = () => false) {
  const fetch = stubApi((path) => {
    const p = new URL(path, 'http://console').pathname.replace('/rest/private', '');
    if (p === '/devices/search') {
      return { devices: { items: DEVICES, totalItemsCount: DEVICES.length }, configurations: {} };
    }
    if (p === '/agent/v1/configurations/syncSummary') {
      return [{ configurationId: 3, total: 3, inSync: 3, outOfSync: 0, unsupported: 0, neverSeen: 0, deferred: 0 }];
    }
    return null;
  });
  const base = fetch.getMockImplementation()!;
  fetch.mockImplementation(async (input, init) =>
    down() && String(input).includes('/devices/search')
      ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.internal.server', data: null }))
      : base(input, init),
  );
  renderInConsole(<AppRoutes />, { path: '/' });
  // The Overview's own loads: the sidebar's device count asks for one device, on a timer of its own.
  const overviewLoad = ([url, init]: Parameters<typeof globalThis.fetch>) =>
    String(url).includes('/devices/search') && JSON.parse(String(init?.body)).pageSize > 1;
  return { searches: () => fetch.mock.calls.filter(overviewLoad).length };
}

const pill = (name: string) => screen.findByRole('button', { name }, { timeout: 10_000 });
const dot = () => document.querySelector<HTMLElement>('.v2-ov-fresh__fade');
const ms = (el: HTMLElement, prop: string) => parseFloat(el.style.getPropertyValue(prop));

/** The card's rows, label and value, opened with a click on the pill. */
async function card(button: HTMLElement): Promise<[string, string][]> {
  fireEvent.click(button);
  const tip = await screen.findByRole('tooltip');
  return Array.from(tip.querySelectorAll('.v2-ov-fresh__row')).map((r) => [
    r.querySelector('dt')!.textContent ?? '',
    r.querySelector('dd')!.textContent ?? '',
  ]);
}

const later = (wait: number) =>
  act(async () => {
    await vi.advanceTimersByTimeAsync(wait);
  });

afterEach(() => {
  vi.useRealTimers();
});

function Back() {
  const navigate = useNavigate();
  return <button onClick={() => void navigate(-1)}>Browser back</button>;
}

describe('overview coverage', () => {
  const LOAD = { timeout: 10_000 };
  const main = () => within(screen.getByRole('main'));
  const searches = '/devices/search';

  it.each([
    { state: 'not reported', sync: 'NEVER_SEEN', chip: 'Not reported', pending: false },
    { state: 'out of sync', sync: 'OUT_OF_SYNC', chip: 'Out of sync', pending: true },
  ])('does not equate an online $state device with a confirmed configuration', async ({ state, sync, chip, pending }) => {
    const fetch = stubApi((p) => {
      if (p.endsWith(searches)) return { devices: { items: [DEVICES[0]], totalItemsCount: 1 }, configurations: { 3: { id: 3, name: 'HQ' } } };
      if (p.endsWith('/syncSummary')) return [{ configurationId: 3, total: 1, inSync: 0,
        outOfSync: pending ? 1 : 0, unsupported: 0, neverSeen: pending ? 0 : 1 }];
      if (p.endsWith('/configStatus')) return {
        configurationId: 3, supported: true, inSync: false, appliedRevision: pending ? 'old' : null,
        lastCommand: pending ? { status: 'pending', id: 3 } : null,
      };
      if (p.includes('/events?')) return [];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/' });
    await main().findByText('Every device is online.', {}, LOAD);
    await settled();
    expect(main().queryByText(/Every device is online and in sync|All clear/)).toBeNull();
    expect(main().getByText('No online device needs attention')).toBeTruthy();
    const stats = within(main().getByRole('region', { name: 'Fleet status' }));
    fireEvent.click(stats.getByRole('link', { name: `1 ${state}` }));
    await main().findByText('Front desk', {}, LOAD);
    await settled();
    expect(main().getByRole('button', { name: `Remove ${chip}` })).toBeTruthy();
    expect(fetch.mock.calls.some(([p, init]) => String(p).endsWith(searches)
      && JSON.parse(String(init?.body)).sync === sync)).toBe(true);
  }, 20_000);

  it.each([12, 2, 0])('distinguishes %i failed feed requests from confirmed empty timelines, retries only failures', async (failures) => {
    const items = Array.from({ length: 1000 }, (_, i) => ({ id: i + 1, number: `A-${i}`, lastUpdate: NOW - i }));
    let down = failures;
    let calls = 0;
    stubApi((p) => {
      if (p.endsWith(searches)) return { devices: { items, totalItemsCount: 1500 } };
      if (p.endsWith('/syncSummary')) return [];
      if (p.includes('/events?')) {
        calls++;
        if (down > 0) {
          down--;
          throw new Error('device timeline unavailable');
        }
        return [];
      }
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/' });
    await main().findByText(/Showing status for 1,000 of 1,500 devices/, {}, LOAD);
    await settled();
    expect(main().queryByText(/Every device|All clear|Most of the fleet/)).toBeNull();
    expect(main().getByText(/Partial fleet coverage/)).toBeTruthy();
    expect(main().getByText(new RegExp(`${12 - failures} of 12 recently seen devices checked`))).toBeTruthy();
    expect(calls).toBe(12);
    if (failures) {
      expect(main().getByText(failures === 12 ? 'Couldn’t load recent activity' : 'No matches in the available events')).toBeTruthy();
      expect(main().queryByText('No recent events')).toBeNull();
      fireEvent.click(main().getByRole('button', { name: 'Retry missing activity' }));
      await settled();
    }
    expect(await main().findByText('No recent events', {}, LOAD)).toBeTruthy();
    expect(calls).toBe(12 + failures);
    expect(main().queryByRole('button', { name: 'Retry missing activity' })).toBeNull();
  }, 20_000);

  it('keeps successful events on retry, disambiguates names and restores the original feed filter on Back', async () => {
    const items = ['aaaa1234567890111111', 'aaaa1234567890222222'].map((number, i) =>
      ({ id: i + 1, number, description: 'Lobby', lastUpdate: NOW - i }));
    let down = true;
    stubApi((p) => {
      if (p.endsWith(searches)) return { devices: { items, totalItemsCount: items.length } };
      if (p.endsWith('/syncSummary') || p.includes('/commands')) return [];
      if (p.includes('/events?')) {
        if (p.includes(items[1].number) && down) throw new Error('no response');
        return [{ id: 8, type: 'boot', ts: NOW }, { id: 9, type: 'commandResult', ts: NOW - 1, detail: '3-456:done' }];
      }
      return null;
    });
    renderInConsole(<><AppRoutes /><Back /></>, { path: '/' });
    const feed = async () => within(await main().findByRole('list', { name: 'Recent activity' }, LOAD));
    expect((await feed()).getAllByRole('listitem')).toHaveLength(2);
    down = false;
    fireEvent.click(main().getByRole('button', { name: 'Retry missing activity' }));
    await settled();
    expect((await feed()).getAllByRole('listitem')).toHaveLength(4);
    const commands = (await feed()).getAllByRole('link').filter((el) => el.getAttribute('href')?.includes('command=3'));
    expect(commands[0].getAttribute('href')).toContain('activity=commands&command=3&created=456');
    fireEvent.click(main().getByRole('radio', { name: 'Device events' }));
    const first = (await feed()).getByRole('link', { name: /Lobby.*aaaa…111111/ });
    expect(first.getAttribute('href')).toContain('?tab=activity&activity=events&event=8');
    expect((await feed()).getByRole('link', { name: /Lobby.*aaaa…222222/ })).toBeTruthy();
    fireEvent.click((await feed()).getByRole('button', { name: /Full device number for aaaa…111111/ }));
    const popover = await screen.findByRole('dialog');
    expect(popover.textContent).toContain(items[0].number);
    fireEvent.keyDown(popover, { key: 'Escape' });
    fireEvent.click(first);
    await main().findByRole('tab', { name: /Activity/, selected: true }, LOAD);
    await settled();
    fireEvent.click(screen.getByText('Browser back'));
    expect((await feed()).getAllByRole('listitem')).toHaveLength(2);
    expect(main().getByRole('radio', { name: 'Device events', checked: true })).toBeTruthy();
    await settled();
  }, 20_000);

  it.each([
    { role: 'Observer', user: ROLES.observer, outside: true },
    { role: 'restricted configuration user', user: { ...ROLES.user, allConfigAvailable: false }, outside: false },
  ])('links a $role to accessible devices, including a configuration beyond the first 1000', async ({ user, outside }) => {
    const assigned = { ...DEVICES[1], configurationId: 7 };
    const sample = outside ? Array.from({ length: 1000 }, (_, i) =>
      ({ id: i + 10, number: `A-${i}`, configurationId: 3 })) : [DEVICES[0], assigned];
    const total = outside ? 1001 : 2;
    const a = { id: 3, name: 'Allowed A' };
    const b = { id: 7, name: 'Restricted B' };
    const fetch = stubApi((p, init) => {
      if (p.endsWith(searches)) {
        const { configurationId } = JSON.parse(String(init?.body));
        if (configurationId === 7) return { devices: { items: [assigned], totalItemsCount: 1 }, configurations: { 7: b } };
        return { devices: { items: sample, totalItemsCount: total }, configurations: outside ? { 3: a } : { 3: a, 7: b } };
      }
      if (p.endsWith('/configurations/search') || p.endsWith('/configurations/list')) return [a];
      if (p.endsWith('/syncSummary')) return [3, 7].map((id) => ({
        configurationId: id, total: id === 7 ? 1 : total - 1, inSync: id === 7 ? 1 : total - 1,
        outOfSync: 0, unsupported: 0, neverSeen: 0,
      }));
      if (p.includes('/events?')) return [];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/', user });
    const group = within(await main().findByRole('region', { name: 'By configuration' }, LOAD));
    const link = await group.findByRole('link', { name: outside ? 'Configuration 7' : 'Restricted B' }, LOAD);
    expect(link.getAttribute('href')).toBe('/devices?config=7');
    expect(!!group.queryByText('Manage')).toBe(!outside);
    fireEvent.click(link);
    await main().findByText('Back office', {}, LOAD);
    await settled();
    expect(main().getByRole('button', { name: 'Remove Configuration · Restricted B' })).toBeTruthy();
    expect(main().getByRole('radio', { name: 'Offline 1' })).toBeTruthy();
    expect(main().getByRole('radio', { name: 'All 1' })).toBeTruthy();
    expect(main().getByText(outside ? 'Fleet total · 1,001' : 'Fleet total · 2')).toBeTruthy();
    expect(fetch.mock.calls.some(([p, init]) => String(p).endsWith(searches)
      && JSON.parse(String(init?.body)).configurationId === 7)).toBe(true);
    expect(fetch.mock.calls.some(([p]) => String(p).endsWith('/configurations/7'))).toBe(false);
  }, 20_000);

  it('links an observer to the assigned offline device behind a sync count, not to the configuration editor', async () => {
    const items = [DEVICES[1]];
    const fetch = stubApi((p) => {
      if (p.endsWith(searches)) return { devices: { items, totalItemsCount: 1 }, configurations: { 3: { id: 3, name: 'Retail' } } };
      if (p.endsWith('/syncSummary')) return [{ configurationId: 3, total: 1, inSync: 0, outOfSync: 1, neverSeen: 0, unsupported: 0 }];
      if (p.includes('/events?')) return [];
      return null;
    });
    renderInConsole(<AppRoutes />, { path: '/', user: ROLES.observer });
    const group = within(await main().findByRole('region', { name: 'By configuration' }, LOAD));
    await group.findByText('1 out of sync', {}, LOAD);
    expect(group.queryByText('Manage')).toBeNull();
    expect(group.getByRole('link', { name: 'Retail' }).getAttribute('href')).toBe('/devices?config=3');
    const stats = within(main().getByRole('region', { name: 'Fleet status' }));
    expect(stats.getByRole('link', { name: '1 out of sync' }).getAttribute('href')).toBe('/devices?sync=OUT_OF_SYNC');
    fireEvent.click(group.getByRole('link', { name: '1 out of sync' }));
    await main().findByText('Back office', {}, LOAD);
    await settled();
    expect(main().getByRole('radio', { name: 'Offline 1' })).toBeTruthy();
    expect(main().getByRole('button', { name: 'Remove Out of sync' })).toBeTruthy();
    expect(fetch.mock.calls.some(([p, init]) => String(p).endsWith(searches)
      && JSON.parse(String(init?.body)).sync === 'OUT_OF_SYNC'
      && JSON.parse(String(init?.body)).configurationId === 3)).toBe(true);
    fireEvent.click(main().getByRole('button', { name: 'Remove Out of sync' }));
    await settled();
    expect(main().getByRole('button', { name: 'Remove Configuration · Retail' })).toBeTruthy();
  }, 20_000);
});

describe('fadeTiming: the dot’s fade, timed to the next refresh', () => {
  it('runs over twice the wait, so the dot is at its dimmest only when a refresh is a whole wait overdue', () => {
    expect(fadeTiming(1_000, 61_000, 1_000)).toEqual({ duration: 120_000, delay: 0 });
  });

  it('starts as old as the data already is', () => {
    expect(fadeTiming(1_000, 61_000, 31_000)).toEqual({ duration: 120_000, delay: -30_000 });
  });

  it('stays at the end once the data is older than twice the wait, and never starts ahead of the load', () => {
    expect(fadeTiming(1_000, 61_000, 500_000)).toEqual({ duration: 120_000, delay: -120_000 });
    expect(fadeTiming(1_000, 61_000, 0)).toEqual({ duration: 120_000, delay: 0 });
  });

  it('follows the real wait, shorter when the load took part of it', () => {
    expect(fadeTiming(3_000, 61_000, 3_000)).toEqual({ duration: 116_000, delay: 0 });
  });
});

describe('the Overview’s freshness pill', () => {
  it('says Live beside the title, and its card the age, the next refresh, the devices and the check', async () => {
    open();
    const live = await pill('Live');
    await settled();
    const heading = screen.getByRole('heading', { level: 1, name: 'Overview' });
    expect(heading.parentElement!.contains(live)).toBe(true);
    // "Updated 1s ago" no longer sits beside Enroll device.
    expect(document.querySelector('.v2-pagehead__actions')!.textContent).toBe('Enroll device');
    const rows = await card(live);
    expect(rows.map(([k]) => k)).toEqual(['Updated', 'Next refresh', 'Devices', 'Configuration check']);
    expect(rows[0][1]).toMatch(/^\d+s ago · /);
    expect(rows[1][1]).toMatch(/^in (59|60)s$/);
    expect(rows[2][1]).toBe('3 loaded, 2 online');
    expect(rows[3][1]).toBe('Complete');
    // A screen reader hears the card with the pill, without opening it.
    const described = document.getElementById(live.getAttribute('aria-describedby')!)!;
    expect(described.textContent).toContain('3 loaded, 2 online');
  });

  it('opens its card when the mouse rests on the pill, and closes it when the mouse leaves', async () => {
    open();
    const live = await pill('Live');
    await settled();
    fireEvent.pointerEnter(live, { pointerType: 'mouse' });
    expect((await screen.findByRole('tooltip')).textContent).toContain('3 loaded, 2 online');
    fireEvent.pointerLeave(live, { pointerType: 'mouse' });
    await waitFor(() => expect(screen.queryByRole('tooltip')).toBeNull());
  });

  it('fades the dot over twice the wait from the load, and a refresh brings back a dot at full', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    open();
    await pill('Live');
    const first = dot()!;
    // The load lands a moment after the refresh started, so the wait it fades over is a little under 60 s.
    expect(ms(first, '--fade-dur')).toBeGreaterThan(2 * REFRESH_MS - 2_000);
    expect(ms(first, '--fade-dur')).toBeLessThanOrEqual(2 * REFRESH_MS);
    expect(ms(first, '--fade-delay')).toBeGreaterThan(-1_000);
    await later(REFRESH_MS);
    await waitFor(() => expect(dot()).not.toBe(first));
    expect(ms(dot()!, '--fade-delay')).toBeGreaterThan(-1_000);
    vi.useRealTimers();
    await settled();
  });

  it('counts down to the next refresh, 60 s after the last one started, a Retry included', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    let down = true;
    const { searches } = open(() => down);
    const failed = await pill('Refresh failed');
    expect(searches()).toBe(1);
    expect(await card(failed)).toEqual([
      ['Error', 'The server couldn’t do this. Try again. If it keeps failing, the server log has the cause.'],
      ['Next try', expect.stringMatching(/^in (59|60)s$/)],
    ]);
    fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
    // Half a minute later, Retry works: the next refresh is a whole wait after it, not after the page opened.
    await later(REFRESH_MS / 2);
    down = false;
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    const live = await pill('Live');
    const n = searches();
    expect(n).toBe(2);
    expect((await card(live))[1]).toEqual(['Next refresh', expect.stringMatching(/^in (59|60)s$/)]);
    await later(REFRESH_MS - 2_000);
    expect(searches()).toBe(n);
    await later(3_000);
    await waitFor(() => expect(searches()).toBe(n + 1));
    vi.useRealTimers();
    await settled();
  });

  it('says Refresh failed in the alert tone, with a still dot and what the screen still shows', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    let down = false;
    open(() => down);
    await pill('Live');
    down = true;
    await later(REFRESH_MS);
    const failed = await pill('Refresh failed');
    expect(failed.querySelector('.v2-spill--alert')).toBeTruthy();
    expect(dot()).toBeNull();
    expect(await card(failed)).toEqual([
      ['Error', 'The server couldn’t do this. Try again. If it keeps failing, the server log has the cause.'],
      ['Showing data from', '1m ago'],
      ['Next try', expect.stringMatching(/^in (59|60)s$/)],
      ['Devices', '3, from that load'],
    ]);
    // The callout leads with what failed; its detail (the reason, then what the screen still shows) is a part of its
    // own, which moves under it whole when narrow.
    const alert = within(screen.getByRole('main')).getByRole('alert');
    expect(alert.querySelector('.v2-errorstate__detail')!.textContent).toBe(
      'The server couldn’t do this. Try again. If it keeps failing, the server log has the cause. Showing the last data loaded.',
    );
    vi.useRealTimers();
    await settled();
  });
});
