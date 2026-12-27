// Selecting on Devices: with nothing selected a click opens the device; once one is selected, a click on a row or card
// toggles it, and Shift selects (or clears, to match the last one toggled) the range between, in the list's order.
// Rendered through the real routes, against a stubbed API. Each test waits for the load to finish (settled()) before it
// acts: the list shows once the sync summary answers, before its per-device configStatus checks have.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useLocation } from 'react-router';
import { describe, expect, it } from 'vitest';
import { AppRoutes } from '../App';
import { renderInConsole, settled, stubApi } from '../test/console';

const LOAD = { timeout: 10_000 };
const NOW = Date.now();
// Sorted by name by default: Alpha, Bravo, Charlie, Delta, Echo.
const DEVICES = ['Alpha', 'Bravo', 'Charlie', 'Delta', 'Echo'].map((name, i) => ({
  id: i + 1,
  number: `D-${i + 1}`,
  description: name,
  configurationId: 3,
  lastUpdate: NOW,
}));

function api(path: string): unknown {
  const p = new URL(path, 'http://console').pathname.replace('/rest/private', '');
  if (p === '/devices/search') {
    return { devices: { items: DEVICES, totalItemsCount: DEVICES.length }, configurations: { 3: { id: 3, name: 'Warehouse' } } };
  }
  if (p === '/configurations/search') return [{ id: 3, name: 'Warehouse' }];
  return null;
}

let here = '';
function Probe() {
  const location = useLocation();
  here = location.pathname;
  return null;
}

function open(path = '/devices') {
  stubApi(api);
  renderInConsole(
    <>
      <AppRoutes />
      <Probe />
    </>,
    { path },
  );
}

const main = () => within(screen.getByRole('main'));
const box = (n: number) => main().getByRole('checkbox', { name: `Select D-${n}` }) as HTMLInputElement;
const checked = () => [1, 2, 3, 4, 5].filter((n) => box(n).checked);
/** A click on the device's row or card itself, away from its links and buttons. */
const clickDevice = (name: string, init: { shiftKey?: boolean } = {}) =>
  fireEvent.click(main().getByText(name).closest('tr, li') as HTMLElement, init);

it('reviews the exact selection across pages before exiting kiosk', async () => {
  const items = Array.from({ length: 11 }, (_, i) => ({
    id: i + 1, number: `D-${i + 1}`, description: `Store ${String(i + 1).padStart(2, '0')}`, lastUpdate: NOW,
  }));
  const sent: unknown[] = [];
  stubApi((path, init) => {
    if (path.endsWith('/devices/search')) return { devices: { items, totalItemsCount: items.length } };
    if (path.endsWith('/bulk/commands')) {
      sent.push(JSON.parse(String(init?.body)));
      return { queued: 2 };
    }
    return api(path);
  });
  renderInConsole(<AppRoutes />, { path: '/devices' });
  await main().findByText('Store 01', {}, LOAD);
  await settled();
  fireEvent.click(box(1));
  fireEvent.click(main().getByRole('button', { name: 'Next' }));
  fireEvent.click(box(11));
  fireEvent.click(main().getByRole('button', { name: 'Run action' }));
  fireEvent.click(await screen.findByRole('button', { name: 'Exit kiosk' }));
  const list = within(screen.getByRole('list', { name: 'Target devices' }));
  expect(list.getByText('Other page').closest('li')?.textContent).toContain('Store 01');
  expect(list.getByText('Store 11').closest('li')?.textContent).toContain('D-11');
  expect(sent).toEqual([]);
  fireEvent.click(screen.getByRole('button', { name: 'Exit kiosk on 2 devices' }));
  await settled();
  expect(sent).toMatchObject([{ deviceIds: [1, 11], command: { type: 'kiosk.exit' } }]);
});

describe('device queue summary', () => {
  async function send(queued: number) {
    let rows = DEVICES;
    const sent: number[][] = [];
    const fetch = stubApi((path, init) => {
      if (path.endsWith('/devices/search')) return { devices: { items: rows, totalItemsCount: rows.length } };
      if (path.endsWith('/bulk/commands')) {
        const ids = JSON.parse(String(init?.body)).deviceIds as number[];
        sent.push(ids);
        return sent.length === 1 ? { queued, skipped: ids.slice(queued), withoutCapability: queued ? [1] : [] }
          : { queued: ids.length, skipped: [] };
      }
      return api(path);
    });
    renderInConsole(<AppRoutes />, { path: '/devices' });
    await main().findByText('Alpha', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    fireEvent.click(box(2));
    fireEvent.click(main().getByRole('button', { name: 'Run action' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Lock' }));
    fireEvent.click(screen.getByRole('button', { name: 'Lock 2 devices' }));
    const summary = within(await main().findByRole('region', { name: 'Command queue summary' }));
    await settled();
    return { sent, summary, fetch, replace: (items: typeof DEVICES) => { rows = items; } };
  }

  it.each([0, 1, 2])('keeps individual queue results for %i accepted out of two', async (queued) => {
    const { sent, summary, fetch } = await send(queued);
    expect(checked()).toEqual([]);
    const heading = summary.getByText(`Lock · ${queued} queued · ${2 - queued} skipped`);
    await waitFor(() => expect(document.activeElement).toBe(heading));
    expect(summary.getByText(/still need an agent report/)).toBeTruthy();
    if (queued === 2) {
      expect(summary.queryByRole('button', { name: 'Select skipped' })).toBeNull();
      fireEvent.click(summary.getByText(/Lock · 2 queued/));
      expect(summary.getAllByRole('listitem')).toHaveLength(2);
      return;
    }
    if (queued) {
      expect(summary.getByText('Alpha').closest('li')?.textContent).toContain('Queued');
      expect(summary.getByText('Alpha').closest('li')?.textContent).toContain('waits up to an hour');
    }
    expect(summary.getByText('Bravo').closest('li')?.textContent).toBe('BravoD-2Skipped');
    const searches = () => fetch.mock.calls.filter(([url]) => String(url).endsWith('/devices/search')).length;
    const previous = searches();
    fireEvent.click(summary.getByRole('button', { name: 'Select skipped' }));
    await settled();
    const retry = queued ? [2] : [1, 2];
    expect(searches()).toBe(previous + 1);
    expect(checked()).toEqual(retry);
    expect(sent).toEqual([[1, 2]]);
    fireEvent.click(main().getByRole('button', { name: 'Run action' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Lock' }));
    if (!queued) fireEvent.click(screen.getByRole('button', { name: 'Lock 2 devices' }));
    await settled();
    expect(sent).toEqual([[1, 2], retry]);
  });

  it('does not reselect a vanished or reassigned device', async () => {
    const { summary, sent, replace } = await send(0);
    replace([{ ...DEVICES[0], number: 'Replacement' }, ...DEVICES.slice(2)]);
    fireEvent.click(summary.getByRole('button', { name: 'Select skipped' }));
    await settled();
    expect(summary.getByRole('status').textContent).toContain('2 unavailable or outside this list');
    expect(main().queryAllByRole('checkbox', { checked: true })).toHaveLength(0);
    expect(sent).toEqual([[1, 2]]);
  });

  it('keeps the summary and never uses stale rows if availability could not be checked', async () => {
    const { summary, sent, fetch } = await send(1);
    const ok = fetch.getMockImplementation()!;
    fetch.mockImplementation((url, init) => String(url).endsWith('/devices/search')
      ? Promise.resolve(new Response('Server error', { status: 500 })) : ok(url, init));
    fireEvent.click(summary.getByRole('button', { name: 'Select skipped' }));
    await settled();
    expect(summary.getByRole('status').textContent).toContain('Couldn’t verify');
    expect(checked()).toEqual([]);
    expect(sent).toEqual([[1, 2]]);
  });
});

describe.each([
  ['the list', '/devices'],
  ['the cards', '/devices?view=cards'],
])('selecting devices in %s', (_view, path) => {
  it('with nothing selected, a click opens the device', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    clickDevice('Charlie');
    await waitFor(() => expect(here).toBe('/devices/D-3'));
    await settled();
  });

  it('once one is selected, a click toggles a device instead of opening it, and the count is announced', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    clickDevice('Charlie');
    expect(checked()).toEqual([1, 3]);
    clickDevice('Charlie');
    expect(checked()).toEqual([1]);
    expect(here).toBe('/devices');
    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('1 selected'));
  });

  it('Shift+click selects the range forward from the last device toggled', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(2));
    clickDevice('Delta', { shiftKey: true });
    expect(checked()).toEqual([2, 3, 4]);
    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('3 selected'));
  });

  it('Shift+click selects the range backward, and on a checkbox too', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(5));
    fireEvent.click(box(2), { shiftKey: true });
    expect(checked()).toEqual([2, 3, 4, 5]);
  });

  it('Shift+Space on a checkbox selects the range, without toggling the box on its own', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    fireEvent.keyDown(box(3), { key: ' ', shiftKey: true });
    // Shift let go before Space: the keyup is still the range's, not a toggle of its own.
    expect(fireEvent.keyUp(box(3), { key: ' ' })).toBe(false);
    expect(checked()).toEqual([1, 2, 3]);
  });

  it('a Shift+Space whose keyup was lost does not swallow the next plain Space', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    fireEvent.keyDown(box(3), { key: ' ', shiftKey: true });
    // Focus went elsewhere before the keyup; later, a plain Space on the same box.
    fireEvent.keyDown(box(3), { key: ' ' });
    expect(fireEvent.keyUp(box(3), { key: ' ' })).toBe(true);
  });

  it('after Clear, Shift+click on a checkbox starts afresh and ticks just that one', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(2));
    fireEvent.click(await screen.findByRole('button', { name: 'Clear' }));
    await waitFor(() => expect(checked()).toEqual([]));
    fireEvent.click(box(4), { shiftKey: true });
    expect(checked()).toEqual([4]);
  });

  it('a click on a disabled control in its tooltip wrapper is not a click on the device', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    const wrap = main().getByText('Charlie').closest('tr, li')!.querySelector('.v2-tooltip-wrap');
    expect(wrap).not.toBeNull();
    fireEvent.click(wrap!);
    expect(checked()).toEqual([1]);
  });

  it('Shift+click clears the range when the last device toggled was cleared', async () => {
    open(path);
    await main().findByText('Charlie', {}, LOAD);
    await settled();
    fireEvent.click(box(1));
    clickDevice('Echo', { shiftKey: true });
    expect(checked()).toEqual([1, 2, 3, 4, 5]);
    clickDevice('Bravo');
    expect(checked()).toEqual([1, 3, 4, 5]);
    clickDevice('Delta', { shiftKey: true });
    expect(checked()).toEqual([1, 5]);
  });
});
