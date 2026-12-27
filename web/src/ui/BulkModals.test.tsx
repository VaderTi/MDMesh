// Bulk Return to configured kiosk sends one `kiosk.enter` that the server fills in per device, and only for the
// devices whose configuration has a kiosk: the groups the dialog lists as skipped are not sent.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { settled, stubApi } from '../test/console';
import { render } from '../test/render';
import { chooseOption } from '../test/select';
import { ChangeConfigurationModal, RunActionModal } from './BulkModals';
import { queueOutcomes, type BulkReceipt } from './BulkQueueSummary';
import { ToastProvider } from './toast';

afterEach(() => vi.restoreAllMocks());

const DEVICES = [
  { id: 1, configurationId: 3 },
  { id: 2, configurationId: 3 },
  { id: 3, configurationId: 4 },
  { id: 4 },
];

it('blocks a previously selected destination when configuration access changes', async () => {
  const fetch = stubApi();
  const dialog = (error?: string) => (
    <ToastProvider>
      <ChangeConfigurationModal ids={[1001]} configurations={[{ id: 3, name: 'HQ' }]}
        configurationsError={error} onClose={vi.fn()} onDone={vi.fn()} />
    </ToastProvider>
  );
  const { rerender } = render(dialog());
  chooseOption(await screen.findByRole('combobox', { name: 'Configuration' }), 'HQ');
  const move = () => screen.getByRole<HTMLButtonElement>('button', { name: 'Move' });
  expect(move().disabled).toBe(false);
  rerender(dialog('Configuration access unavailable'));
  expect(move().disabled).toBe(true);
  fireEvent.click(move());
  expect(fetch).not.toHaveBeenCalled();
});

describe('bulk Return to configured kiosk', () => {
  it('sends one configured kiosk.enter to the devices whose configuration has a kiosk', async () => {
    const sent: unknown[] = [];
    const done = vi.fn<(receipt: BulkReceipt) => void>();
    stubApi((path, init) => {
      const p = new URL(path, 'http://console').pathname.replace('/rest', '');
      if (p === '/private/configurations/search') {
        return [
          { id: 3, name: 'Lobby', kioskMode: true },
          { id: 4, name: 'Office', kioskMode: false },
        ];
      }
      if (p === '/private/configurations/applications/3') {
        return [{ id: 1, name: 'Player', pkg: 'com.acme.player', action: 1, selected: true }];
      }
      if (p === '/private/agent/v1/bulk/commands') {
        sent.push(JSON.parse(String(init?.body)));
        return { queued: 1, skipped: [2] }; // the server skips one it can't build a kiosk for
      }
      return null;
    });
    render(
      <ToastProvider>
        <RunActionModal deviceIds={[1, 2, 3, 4]} devices={DEVICES} onClose={() => undefined} onDone={done} />
      </ToastProvider>,
    );

    fireEvent.click(await screen.findByRole('button', { name: 'Return to configured kiosk' }));
    const list = await screen.findByRole('list', { name: 'By configuration' });
    expect(within(list).getByText(/kiosk mode is off/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Return 2 devices to configured kiosk' }));

    expect(await screen.findByText('Queued for 1 device (3 skipped).')).toBeTruthy();
    expect((await toast())?.className).toContain('warn');
    await settled();
    expect(sent).toEqual([{ deviceIds: [1, 2], command: { type: 'kiosk.enter', payload: '{"configured":true}' } }]);
    expect(done.mock.calls[0][0].rows).toMatchObject([
      { id: 1, state: 'queued' }, { id: 2, state: 'skipped' },
      { id: 4, state: 'skipped', reason: expect.stringContaining('no configuration') },
      { id: 3, state: 'skipped', reason: expect.stringContaining('kiosk mode is off') },
    ]);
  });

  it('says a refusal in words, as one sentence', async () => {
    const fetch = stubApi((path) => {
      const p = new URL(path, 'http://console').pathname.replace('/rest', '');
      if (p === '/private/configurations/search') return [{ id: 3, name: 'Lobby', kioskMode: true }];
      if (p === '/private/configurations/applications/3') {
        return [{ id: 1, name: 'Player', pkg: 'com.acme.player', action: 1, selected: true }];
      }
      return null;
    });
    const ok = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (input, init) =>
      String(input).endsWith('/bulk/commands')
        ? new Response(JSON.stringify({ status: 'ERROR', message: 'error.permission.denied', data: null }))
        : ok(input, init),
    );
    render(
      <ToastProvider>
        <RunActionModal deviceIds={[1]} devices={[{ id: 1, configurationId: 3 }]} onClose={() => undefined} onDone={() => undefined} />
      </ToastProvider>,
    );

    fireEvent.click(await screen.findByRole('button', { name: 'Return to configured kiosk' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Return 1 device to configured kiosk' }));
    const alert = await screen.findByText(/Couldn’t queue the command/);
    await settled();
    expect(alert.textContent).toBe('Couldn’t queue the command: You don’t have permission to do this.');
  });
});

/** The bulk dialog, with `api` answering its calls; the toast it leaves. */
function openBulk(api: (p: string, init?: RequestInit) => unknown, done: (receipt: BulkReceipt) => void = () => undefined) {
  const fetch = stubApi((path, init) => api(new URL(path, 'http://console').pathname.replace('/rest', ''), init));
  render(
    <ToastProvider>
      <RunActionModal deviceIds={[1, 2, 3, 4]} devices={DEVICES} onClose={() => undefined} onDone={done} />
    </ToastProvider>,
  );
  return fetch;
}

const toast = async () => (await screen.findByRole('region', { name: 'Notifications' })).querySelector('.toast');

describe('disruptive commands', () => {
  const rows = [
    { id: 1, number: '0045-0000-0000-000001', description: 'Lobby' },
    { id: 2, number: 'Phone-02', description: 'Office' },
  ];
  const dialog = (ids: number[], devices = rows) => (
    <ToastProvider>
      <RunActionModal deviceIds={ids} devices={devices.filter((row) => ids.includes(row.id))} pageRows={[devices[0]]}
        onClose={() => undefined} onDone={() => undefined} />
    </ToastProvider>
  );

  it.each([
    ['Lock', 'Lock 2 devices', 'device.lock'],
    ['Exit kiosk', 'Exit kiosk on 2 devices', 'kiosk.exit'],
    ['Reboot', 'Reboot 2 devices', 'device.reboot'],
  ])('reviews %s before sending once, including targets from other pages', async (action, label, type) => {
    const sent: unknown[] = [];
    stubApi((_path, init) => {
      sent.push(JSON.parse(String(init?.body)));
      return { queued: 2 };
    });
    render(dialog([1, 2, 1]));
    fireEvent.click(await screen.findByRole('button', { name: action }));
    const list = within(screen.getByRole('list', { name: 'Target devices' }));
    expect(list.getAllByRole('listitem')).toHaveLength(2);
    expect(list.getByText('Lobby').closest('li')?.textContent).toContain('0045…000001');
    expect(list.getByText('Other page').closest('li')?.textContent).toContain('Office');
    expect(screen.getByText('1 device is on another page.')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Back' }));
    expect(sent).toEqual([]);
    fireEvent.click(screen.getByRole('button', { name: action }));
    expect(sent).toEqual([]);
    const send = screen.getByRole('button', { name: label });
    fireEvent.click(send);
    fireEvent.click(send);
    await settled();
    expect(sent).toMatchObject([{ deviceIds: [1, 2], command: { type } }]);
  });

  it('keeps matching short IDs distinct for devices with identical names', async () => {
    const sameName = [rows[0], { ...rows[0], id: 2, number: '0045-9999-9999-000001' }];
    render(dialog([1, 2], sameName));
    fireEvent.click(await screen.findByRole('button', { name: 'Lock' }));
    for (const row of sameName) expect(screen.getByText(row.number)).toBeTruthy();
  });

  it('requires a new review if the selection shrinks while the dialog is open', async () => {
    const fetch = stubApi();
    const { rerender } = render(dialog([1, 2]));
    fireEvent.click(await screen.findByRole('button', { name: 'Lock' }));
    rerender(dialog([1]));
    expect(screen.getByRole('alert').textContent).toContain('check the selected devices');
    expect(screen.queryByRole('button', { name: /^Lock/ })).toBeNull();
    expect(fetch).not.toHaveBeenCalled();
  });

  it.each(['Lock', 'Exit kiosk'])('keeps %s immediate for one device', async (action) => {
    const fetch = stubApi(() => ({ queued: 1 }));
    render(dialog([1]));
    fireEvent.click(await screen.findByRole('button', { name: action }));
    expect(fetch).toHaveBeenCalledTimes(1);
    await settled();
  });
});

async function lockAll() {
  fireEvent.click(await screen.findByRole('button', { name: 'Lock' }));
  fireEvent.click(screen.getByRole('button', { name: 'Lock 4 devices' }));
}

describe('bulk results say what happened', () => {
  it('keeps form values for retry after a confirmed refusal', async () => {
    const done = vi.fn();
    const fetch = openBulk(() => ({ queued: 4, skipped: [] }), done);
    fetch.mockResolvedValueOnce(new Response(JSON.stringify({ status: 'ERROR', message: 'error.permission.denied' })));
    fireEvent.click(await screen.findByRole('button', { name: 'Set lock-screen message' }));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Keep this draft' } });
    const send = screen.getByRole('button', { name: 'Send to 4 devices' });
    fireEvent.click(send);
    expect((await screen.findByRole('alert')).textContent).toContain('permission');
    expect(done).not.toHaveBeenCalled();
    expect(screen.getByRole('textbox')).toHaveProperty('value', 'Keep this draft');
    fireEvent.click(send);
    await settled();
    expect(done).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][1]?.body).toEqual(fetch.mock.calls[1][1]?.body);
  });

  it.each([
    new Response('Bad Gateway', { status: 502 }),
    new Response('{', { status: 200 }),
    new Response('null', { status: 200 }),
  ])('does not offer an unconfirmed request for retry %#', async (response) => {
    const done = vi.fn<(receipt: BulkReceipt) => void>();
    const fetch = openBulk(() => null, done);
    fetch.mockResolvedValueOnce(response);
    await lockAll();
    await settled();
    expect(done.mock.calls[0][0].rows.map((row) => row.state)).toEqual(Array(4).fill('unconfirmed'));
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it('cannot infer a retry set from an inconsistent response', () => {
    for (const skipped of [[2, 2], [3], []]) {
      expect(queueOutcomes([1, 2], { queued: 1, skipped }).map((row) => row.state)).toEqual(['unconfirmed', 'unconfirmed']);
    }
  });

  it('is red, not green, when the server skipped every device', async () => {
    openBulk((p) => (p === '/private/agent/v1/bulk/commands' ? { queued: 0, skipped: [1, 2, 3, 4] } : null));
    await lockAll();
    expect(await screen.findByText('Queued for 0 devices (4 skipped).')).toBeTruthy();
    const t = await toast();
    expect(t?.className).toContain('err');
    expect(t?.textContent).toContain('Lock: nothing queued');
    await settled();
  });

  it('is amber when the server skipped some devices', async () => {
    openBulk((p) => (p === '/private/agent/v1/bulk/commands' ? { queued: 3, skipped: [4] } : null));
    await lockAll();
    expect(await screen.findByText('Queued for 3 devices (1 skipped).')).toBeTruthy();
    expect((await toast())?.className).toContain('warn');
    await settled();
  });

  it('is amber, and says why, when some devices don’t report they can run it yet', async () => {
    openBulk((p) => (p === '/private/agent/v1/bulk/commands' ? { queued: 4, skipped: [], withoutCapability: [3, 4] } : null));
    await lockAll();
    const t = (await screen.findByText(/^Queued for 4 devices\./)).closest('.toast');
    expect(t?.className).toContain('warn');
    expect(t?.textContent).toContain('2 devices’ agents don’t report that they can do this yet.');
    await settled();
  });

  it('is red when Install reaches no device', async () => {
    openBulk((p) => {
      if (p === '/private/applications/search') return [{ id: 1, name: 'Player', pkg: 'com.acme.player', url: 'https://cdn.example.com/p.apk' }];
      if (p === '/private/agent/v1/bulk/commands') return { queued: 0, skipped: [1, 2, 3, 4] };
      return null;
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Install app' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Player · com.acme.player' }));
    fireEvent.click(screen.getByRole('button', { name: 'Install on 4 devices' }));
    expect(await screen.findByText('Player · com.acme.player → 0 devices (4 skipped).')).toBeTruthy();
    const t = await toast();
    expect(t?.className).toContain('err');
    expect(t?.textContent).toContain('Install: nothing queued');
    await settled();
  });

  it('a Custom kiosk that stops part-way counts every device once: queued, skipped and not sent', async () => {
    let calls = 0;
    const fetch = openBulk((p) => {
      if (p === '/private/applications/search') return [{ id: 1, name: 'Player', pkg: 'com.acme.player' }];
      if (p === '/private/configurations/search') return [{ id: 3, name: 'Lobby' }, { id: 4, name: 'Office' }];
      if (p === '/private/agent/v1/bulk/commands') return { queued: 1, skipped: [2] }; // the first configuration's
      return null;
    });
    const base = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (input, init) => {
      // The first configuration's devices get it; the second request is refused.
      if (String(input).endsWith('/bulk/commands') && ++calls === 2) {
        return new Response(JSON.stringify({ status: 'ERROR', message: 'Session expired', data: null }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      return base(input, init);
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Custom kiosk' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: /Player/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Enter kiosk on 4 devices' }));

    const t = await waitFor(async () => {
      const el = await toast();
      expect(el).toBeTruthy();
      return el!;
    });
    expect(t.className).toContain('warn');
    expect(t.textContent).toContain('Custom kiosk queued');
    expect(t.textContent).toContain('Queued for 1 device (1 skipped); not sent to 2 devices: Session expired.');
    await settled();
  });

  it.each([
    ['no answer came', () => Promise.reject(new TypeError('Failed to fetch')), 'The server can’t be reached.'],
    ['a proxy answered 502', () => Promise.resolve(new Response('Bad Gateway', { status: 502 })), 'The server can’t be reached.'],
    ['unreadable JSON', () => Promise.resolve(new Response('{', { status: 200 })), 'The server’s answer couldn’t be read.'],
    ['null body', () => Promise.resolve(new Response('null', { status: 200 })), 'The server’s answer couldn’t be read.'],
  ])('a Custom kiosk whose answer is lost (%s) counts that request’s devices as unconfirmed, not as not sent', async (_, lost, reason) => {
    let calls = 0;
    const done = vi.fn<(receipt: BulkReceipt) => void>();
    const fetch = openBulk((p) => {
      if (p === '/private/applications/search') return [{ id: 1, name: 'Player', pkg: 'com.acme.player' }];
      if (p === '/private/configurations/search') return [{ id: 3, name: 'Lobby' }, { id: 4, name: 'Office' }];
      if (p === '/private/agent/v1/bulk/commands') return { queued: 1, skipped: [2] }; // the first configuration's
      return null;
    }, done);
    const base = fetch.getMockImplementation()!;
    fetch.mockImplementation(async (input, init) => {
      // The second request may have reached the server, but no answer came back.
      if (String(input).endsWith('/bulk/commands') && ++calls === 2) return lost();
      return base(input, init);
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Custom kiosk' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: /Player/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Enter kiosk on 4 devices' }));

    const t = await waitFor(async () => {
      const el = await toast();
      expect(el).toBeTruthy();
      return el!;
    });
    expect(t.className).toContain('warn');
    // Device 3's request may have queued; device 4's (the third request) was never made.
    expect(done.mock.calls[0][0].rows).toMatchObject([
      { id: 1, state: 'queued' }, { id: 2, state: 'skipped' },
      { id: 3, state: 'unconfirmed', reason }, { id: 4, state: 'notSent' },
    ]);
    expect(t.textContent).toContain(
      `Queued for 1 device (1 skipped); unconfirmed for 1 device, which may have it already; not sent to 1 device: ${reason}`,
    );
    await settled();
  });

  it('a Custom kiosk sent to every configuration is amber when the server skipped a device', async () => {
    openBulk((p, init) => {
      if (p === '/private/applications/search') return [{ id: 1, name: 'Player', pkg: 'com.acme.player' }];
      if (p === '/private/configurations/search') return [{ id: 3, name: 'Lobby' }, { id: 4, name: 'Office' }];
      if (p === '/private/agent/v1/bulk/commands') {
        const ids: number[] = JSON.parse(String(init?.body)).deviceIds;
        return { queued: ids.filter((id) => id !== 2).length, skipped: ids.filter((id) => id === 2) };
      }
      return null;
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Custom kiosk' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: /Player/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Enter kiosk on 4 devices' }));

    expect(await screen.findByText('Queued for 3 devices (1 skipped).')).toBeTruthy();
    expect((await toast())?.className).toContain('warn');
    await settled();
  });
});

describe('bulk Run action with unsaved input', () => {
  it('still asks on Escape after Back from a Custom kiosk with apps picked (the picks are kept)', async () => {
    openBulk((p) => (p === '/private/applications/search' ? [{ id: 1, name: 'Player', pkg: 'com.acme.player' }] : null));
    fireEvent.click(await screen.findByRole('button', { name: 'Custom kiosk' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: /Player/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Back' }));
    await screen.findByRole('button', { name: 'Custom kiosk' });

    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
    expect(await screen.findByRole('alertdialog', { name: 'Discard changes?' })).toBeTruthy();
    await settled();
  });
});

describe('a disabled send button says why', () => {
  const reason = (button: HTMLElement) => document.getElementById(button.getAttribute('aria-describedby') ?? '')?.textContent;

  it('a Custom kiosk asks for an app first, then sends', async () => {
    openBulk((p) => {
      if (p === '/private/applications/search') return [{ id: 1, name: 'Player', pkg: 'com.acme.player' }];
      if (p === '/private/configurations/search') return [{ id: 3, name: 'Lobby' }];
      return null;
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Custom kiosk' }));
    const send = await screen.findByRole('button', { name: 'Enter kiosk on 4 devices' });
    expect(send).toHaveProperty('disabled', true);
    expect(reason(send)).toBe('Pick at least one app.');
    fireEvent.click(await screen.findByRole('checkbox', { name: /Player/ }));
    expect(send).toHaveProperty('disabled', false);
    expect(send.hasAttribute('aria-describedby')).toBe(false);
    await settled();
  });

  it('Return to configured kiosk says none of the devices has one', async () => {
    openBulk((p) => (p === '/private/configurations/search' ? [{ id: 3, name: 'Lobby', kioskMode: false }] : null));
    fireEvent.click(await screen.findByRole('button', { name: 'Return to configured kiosk' }));
    await screen.findByRole('list', { name: 'By configuration' });
    const send = screen.getByRole('button', { name: 'Return 0 devices to configured kiosk' });
    expect(send).toHaveProperty('disabled', true);
    expect(reason(send)).toBe('None of these devices has a kiosk in its configuration.');
    await settled();
  });

  it('Return to configured kiosk claims no count while the configurations load or fail', async () => {
    const fetch = openBulk(() => null);
    // The configurations answer only when the test says so, and then with an error
    const original = fetch.getMockImplementation()!;
    let answer = () => undefined as void;
    fetch.mockImplementation((input, init) =>
      String(input).includes('/configurations/search')
        ? new Promise<Response>((resolve) => {
            answer = () =>
              resolve(new Response(JSON.stringify({ status: 'ERROR', message: 'Database unavailable', data: null })));
          })
        : original(input, init),
    );
    fireEvent.click(await screen.findByRole('button', { name: 'Return to configured kiosk' }));
    await screen.findByRole('heading', { name: 'Return to configured kiosk?' });
    const send = screen.getByRole('button', { name: 'Return to configured kiosk' });
    expect(send).toHaveProperty('disabled', true);
    expect(reason(send)).toBe('Loading the configurations’ kiosks.');
    answer();
    await screen.findByRole('button', { name: /Retry/ });
    expect(reason(screen.getByRole('button', { name: 'Return to configured kiosk' }))).toBe(
      'The configurations’ kiosks couldn’t be loaded.',
    );
    await settled();
  });
});

describe('bulk Install app', () => {
  it('distinguishes identical names and versions through selection, review and receipt', async () => {
    const done = vi.fn();
    const apps = ['a', 'b', 'b'].map((suffix, index) => ({
      id: index + 1, name: 'Player', version: '1.2', versionCode: 1200, pkg: `com.acme.${suffix}`,
      url: `https://cdn.example.com/${index}.apk`,
    }));
    const fetch = openBulk((path) => path === '/private/applications/search' ? apps : { queued: 4, skipped: [] }, done);
    fireEvent.click(await screen.findByRole('button', { name: 'Install app' }));
    const label = 'Player · 1.2 · com.acme.b · #2';
    expect(await screen.findByRole('button', { name: 'Player · 1.2 · com.acme.a' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Player · 1.2 · com.acme.b · #3' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: label }));
    expect(screen.getByRole('dialog', { name: `Install ${label}` })).toBeTruthy();
    expect(screen.getByRole('list', { name: 'Target devices' }).children.length).toBe(4);
    expect(fetch).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: 'Install on 4 devices' }));
    await waitFor(() => expect(done).toHaveBeenCalledWith(expect.objectContaining({ action: `Install ${label}` })));
    const payload = JSON.parse(String(fetch.mock.calls[1][1]?.body)).command.payload;
    expect(JSON.parse(payload)).toMatchObject({ packageName: 'com.acme.b', url: apps[1].url, versionCode: 1200 });
  });

  it('sends the latest version’s version code, not its row id', async () => {
    const sent: { command: { type: string; payload: string } }[] = [];
    openBulk((p, init) => {
      if (p === '/private/applications/search') {
        // latestVersion is the applicationVersions row; versionCode is that version's own number.
        return [{ id: 1, name: 'Player', pkg: 'com.acme.player', url: 'https://cdn.example.com/p.apk', latestVersion: 9, versionCode: 1200 }];
      }
      if (p === '/private/agent/v1/bulk/commands') {
        sent.push(JSON.parse(String(init?.body)));
        return { queued: 4, skipped: [] };
      }
      return null;
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Install app' }));
    const player = await screen.findByRole('button', { name: 'Player · #1200 · com.acme.player' });
    // An app's name is typed by someone: its button wraps rather than widening the dialog.
    expect(player.classList.contains('v2-btn--wrap')).toBe(true);
    fireEvent.click(player);
    fireEvent.click(screen.getByRole('button', { name: 'Install on 4 devices' }));
    expect(await screen.findByText('Player · #1200 · com.acme.player → 4 devices.')).toBeTruthy();
    await settled();
    expect(sent.map((b) => [b.command.type, JSON.parse(b.command.payload).versionCode])).toEqual([['app.install', 1200]]);
  });
});
