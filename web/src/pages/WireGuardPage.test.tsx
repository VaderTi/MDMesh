import { fireEvent, renderHook, screen, waitFor, within } from '@testing-library/react';
import { IntlProvider } from 'react-intl';
import { wireGuardError } from '../api/wireGuard';
import { useWireGuardText } from './wireGuardText';
import { webcrypto } from 'node:crypto';
import { expect, it, vi } from 'vitest';
import { renderInConsole, ROLES, settled, stubApi } from '../test/console';
import { chooseOption } from '../test/select';
import { WireGuardPage, WireGuardTunnels } from './WireGuardPage';
import { WireGuardProfileEditor } from './WireGuardProfileEditor';

it('keeps distinct translations for server refusals and agent failures with similar wire codes', () => {
  const messages = {
    'wireguard.error.server.tunnelLocked': 'Server lock',
    'wireguard.error.agent.tunnelLocked': 'Device lock',
    'wireguard.error.server.invalidConfig': 'Invalid input',
    'wireguard.error.agent.invalidConfig': 'Rejected on device',
    'wireguard.error.server.publicKeyUnavailable': 'No public key',
    'wireguard.error.agent.enrollmentChanged': 'Re-enrolled',
    'wireguard.unknownError': 'Unknown failure',
  };
  const { result } = renderHook(useWireGuardText, {
    wrapper: ({ children }) => <IntlProvider locale="en" messages={messages}>{children}</IntlProvider>,
  });
  const t = result.current;
  expect(wireGuardError(new Error('error.wireguard.tunnelLocked'), t)).toBe('Server lock');
  expect(wireGuardError('tunnel_locked', t)).toBe('Device lock');
  expect(wireGuardError('error.wireguard.invalidConfig', t)).toBe('Invalid input');
  expect(wireGuardError('invalid_config', t)).toBe('Rejected on device');
  expect(wireGuardError('publicKeyUnavailable', t)).toBe('No public key');
  expect(wireGuardError('enrollment_changed', t)).toBe('Re-enrolled');
  expect(wireGuardError('unrecognized_error', t)).toBe('Unknown failure');
});

it('opens a clean profile dialog from the page header without sign-in fields', async () => {
  stubApi(() => []);
  renderInConsole(<WireGuardPage />, { user: ROLES.admin });
  const header = screen.getByRole('heading', { name: 'WireGuard tunnels' }).closest('header')!;
  fireEvent.click(within(header).getByRole('button', { name: 'New profile' }));
  const dialog = within(screen.getByRole('dialog', { name: 'New WireGuard profile' }));
  const address = dialog.getByLabelText<HTMLInputElement>('Device tunnel addresses (CIDR)');
  fireEvent.click(dialog.getByText('Device options'));
  const privateKey = dialog.getByLabelText<HTMLTextAreaElement>('Device private key');
  expect(address.value).toBe('');
  expect(address.autocomplete).toBe('off');
  expect(privateKey.value).toBe('');
  expect(privateKey.readOnly).toBe(true);
  expect(dialog.getByRole('button', { name: 'Save profile' }).closest('[role="dialog"]')?.querySelector('input[type="password"]')).toBeNull();
  fireEvent.click(dialog.getByRole('button', { name: 'Cancel' }));
  await settled();
});

it('prefills an existing profile and saves edits without sending or regenerating the private key', async () => {
  const profile = {
    id: 'office', name: 'Office', addresses: '10.77.0.2/32',
    endpoints: '[2001:db8::1]:51820', defaultLocked: false,
  };
  let update: { preserveKeys?: boolean; configContent?: string } | undefined;
  stubApi((url, init) => {
    if (url.endsWith('/profiles/office/settings')) return {
      interfaceFields: { Address: profile.addresses, DNS: '9.9.9.9', MTU: '1420', ListenPort: '50123' },
      peers: [
        { fields: { ServerAddress: '2001:db8::1', ServerPort: '51820', PublicKey: 'peer-a', AllowedIPs: 'fd66::/64' }, hasPresharedKey: true },
        { fields: { PublicKey: 'peer-b', PersistentKeepalive: '25' }, hasPresharedKey: false },
      ],
      devicePublicKey: 'device-public-key',
    };
    if (url.endsWith('/profiles/office') && init?.method === 'PUT') {
      update = JSON.parse(String(init.body));
      return profile;
    }
    return null;
  });
  const onSaved = vi.fn();
  renderInConsole(<WireGuardProfileEditor profile={profile} onSaved={onSaved} onCancel={() => {}} />, { user: ROLES.admin });
  const address = await screen.findByLabelText<HTMLInputElement>('Device tunnel addresses (CIDR)');
  expect(address.value).toBe(profile.addresses);
  expect(screen.getByLabelText<HTMLInputElement>('Device public key').value).toBe('device-public-key');
  fireEvent.click(screen.getByText('Device options'));
  expect(screen.getByLabelText<HTMLInputElement>('DNS').value).toBe('9.9.9.9');
  expect(screen.queryByLabelText('Device private key')).toBeNull();
  expect(screen.queryByRole('button', { name: 'Generate device keys' })).toBeNull();
  const [server, otherServer] = screen.getAllByLabelText<HTMLInputElement>('Server hostname or IP address');
  expect(server.value).toBe('2001:db8::1');
  expect(otherServer.value).toBe('');
  fireEvent.change(server, { target: { value: '2001:db8::2' } });
  fireEvent.click(screen.getByRole('button', { name: 'Save profile' }));
  await waitFor(() => expect(onSaved).toHaveBeenCalledOnce());
  expect(update?.preserveKeys).toBe(true);
  expect(update?.configContent).toContain('Endpoint = [2001:db8::2]:51820');
  expect(update?.configContent).toContain('PersistentKeepalive = 25');
  expect(update?.configContent).not.toMatch(/PrivateKey|PresharedKey/);
});

it('keeps save unavailable if the current settings cannot be loaded', async () => {
  const api = stubApi();
  api.mockResolvedValue(new Response('Server error', { status: 500 }));
  renderInConsole(<WireGuardProfileEditor profile={{
    id: 'office', name: 'Office', addresses: '10.77.0.2/32', endpoints: '', defaultLocked: false,
  }} onSaved={() => {}} onCancel={() => {}} />, { user: ROLES.admin });
  expect((await screen.findByRole('alert')).textContent).toContain('Couldn’t load WireGuard profile settings.');
  expect(screen.queryByRole('button', { name: 'Save profile' })).toBeNull();
  expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy();
  await settled();
});

it('shows a tunnel load error separately from profiles and clears it on a successful retry', async () => {
  const fetch = stubApi(() => []);
  const next = fetch.getMockImplementation()!;
  let fail = true;
  fetch.mockImplementation((input, init) => fail && String(input).includes('/wireguard/tunnels')
    ? Promise.resolve(new Response('Server error', { status: 500 }))
    : next(input, init));
  renderInConsole(<WireGuardPage />, { user: ROLES.admin });
  const error = await screen.findByRole('alert');
  expect(error.textContent).toContain('Couldn’t load WireGuard tunnels.');
  expect(screen.queryByText('No tunnels assigned yet.')).toBeNull();
  expect(await screen.findByText('No WireGuard profiles yet.')).toBeTruthy();
  fail = false;
  fireEvent.click(within(error).getByRole('button', { name: 'Retry' }));
  expect(await screen.findByText('No tunnels assigned yet.')).toBeTruthy();
  expect(screen.queryByRole('alert')).toBeNull();
});

it('keeps Down and Remove disabled until a locked tunnel is unlocked', async () => {
  stubApi((url) => {
    if (url.includes('/wireguard/tunnels')) return [{
      id: 'one', profileId: 'profile', deviceNumber: 'Phone-01',
      name: 'Office', addresses: '10.77.0.2/32', endpoints: 'vpn.example.test:51820',
      locked: true, active: true, wantedUp: true, reportedAt: Date.now(),
    }];
    if (url.includes('/wireguard/profiles')) return [];
    return null;
  });
  renderInConsole(<WireGuardTunnels device="Phone-01" />, { user: ROLES.admin });
  const table = within(await screen.findByRole('table', { name: 'WireGuard tunnels' }));
  expect(table.getByText('Locked')).toBeTruthy();
  fireEvent.click(table.getByRole('button', { name: 'More actions for Office' }));
  const menu = within(screen.getByRole('menu'));
  expect(menu.getByRole('menuitem', { name: /^Stop tunnel/ }).getAttribute('aria-disabled')).toBe('true');
  expect(menu.getByRole('menuitem', { name: /^Remove/ }).getAttribute('aria-disabled')).toBe('true');
  expect(menu.getByRole('menuitem', { name: 'Unlock' }).getAttribute('aria-disabled')).toBeNull();
});

it('keeps the observed tunnel state visible while a separate command is in flight', async () => {
  const now = Date.now();
  stubApi((url) => url.includes('/wireguard/tunnels') ? [{
    id: 'one', profileId: 'profile', deviceNumber: 'Phone-01', name: 'Office',
    addresses: '10.77.0.2/32', endpoints: 'vpn.example.test:51820',
    locked: false, active: true, wantedUp: true, reportedAt: now,
    lastHandshakeSec: Math.floor(now / 1000), commandStatus: 'delivered',
  }] : []);
  renderInConsole(<WireGuardTunnels device="Phone-01" />, { user: ROLES.admin });
  const table = within(await screen.findByRole('table', { name: 'WireGuard tunnels' }));
  expect(table.getByText('Up', { exact: true })).toBeTruthy();
  expect(table.getByText('Agent is processing')).toBeTruthy();
  expect(table.getByText(/^Reported /)).toBeTruthy();
  expect(table.queryByText('No handshake reported')).toBeNull();
  expect(table.getByRole<HTMLButtonElement>('button', { name: 'Stop tunnel' }).disabled).toBe(true);
});

it('allows another tunnel to start after the agent reports a local disconnect', async () => {
  const device = 'Phone-01';
  const common = { deviceNumber: device, locked: false, reportedAt: Date.now() };
  let localStopReported = false;
  const commands: string[] = [];
  stubApi((url, init) => {
    if (url.includes('/wireguard/tunnels')) return [
      { ...common, id: 'office', profileId: 'p-office', name: 'Office', active: false, wantedUp: !localStopReported },
      { ...common, id: 'lab', profileId: 'p-lab', name: 'Lab', active: false, wantedUp: false },
    ];
    if (init?.method === 'POST' && url.includes('/wireguard/devices/')) {
      commands.push(url);
      return { commandId: 7 };
    }
    return [];
  });
  renderInConsole(<WireGuardTunnels device={device} />, { user: ROLES.admin });
  const table = within(await screen.findByRole('table', { name: 'WireGuard tunnels' }));
  const office = within(table.getByRole('row', { name: /Office/ }));
  const lab = within(table.getByRole('row', { name: /Lab/ }));
  const start = () => lab.getByRole<HTMLButtonElement>('button', { name: 'Start tunnel' });
  expect(start().disabled).toBe(true);
  expect(office.getByText('Reconnecting', { exact: true })).toBeTruthy();
  expect(office.getByRole('button', { name: 'Stop tunnel' })).toBeTruthy();

  localStopReported = true;
  fireEvent.click(screen.getByRole('button', { name: 'Reload list' }));
  await waitFor(() => expect(start().disabled).toBe(false));
  expect(office.getByText('Down', { exact: true })).toBeTruthy();
  expect(office.queryByRole('button', { name: 'Stop tunnel' })).toBeNull();
  fireEvent.click(start());
  await waitFor(() => expect(commands).toHaveLength(1));
  expect(commands[0]).toMatch(/\/wireguard\/devices\/Phone-01\/tunnels\/lab\/up$/);
  await settled();
});

it('looks up a device by name and sends the chosen profile to its exact number', async () => {
  let deviceQuery = '';
  let applied: unknown;
  stubApi((url, init) => {
    if (url.endsWith('/wireguard/devices/Phone-01/apply')) {
      applied = JSON.parse(String(init?.body));
      return { commandId: 7 };
    }
    if (url.includes('/wireguard/profiles')) return [{
      id: 'office', name: 'Office', addresses: '10.77.0.2/32',
      endpoints: 'vpn.example.test:51820', defaultLocked: false,
    }];
    if (url.endsWith('/devices/search')) {
      deviceQuery = JSON.parse(String(init?.body)).value;
      return { devices: { items: deviceQuery ? [{ id: 1, number: 'Phone-01', description: 'Test' }] : [] } };
    }
    return [];
  });
  renderInConsole(<WireGuardPage />, { user: ROLES.admin });
  await screen.findByRole('heading', { name: 'Office' });
  const header = screen.getByRole('heading', { name: 'WireGuard tunnels' }).closest('header')!;
  fireEvent.click(within(header).getByRole('button', { name: 'Assign a profile' }));
  const dialog = within(screen.getByRole('dialog', { name: 'Assign a profile' }));
  const apply = dialog.getByRole<HTMLButtonElement>('button', { name: 'Apply' });
  expect(apply.disabled).toBe(true);
  fireEvent.change(dialog.getByRole('searchbox'), { target: { value: 'Test' } });
  const device = dialog.getByRole<HTMLButtonElement>('combobox', { name: /^Device$/ });
  await waitFor(() => expect(device.disabled).toBe(false));
  expect(deviceQuery).toBe('Test');
  chooseOption(device, 'Test · Phone-01');
  chooseOption(dialog.getByRole('combobox', { name: 'Tunnel profile' }), 'Office');
  fireEvent.click(apply);
  await screen.findByText('Profile queued. Watch the tunnel for the agent’s report.');
  expect(applied).toEqual({ profileId: 'office', autoStart: true, rollbackTimeoutSec: 30 });
  await settled();
});

it('copies a MikroTik peer command with the device public key and host routes', async () => {
  const clipboard = vi.fn().mockResolvedValue(undefined);
  const original = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: clipboard } });
  try {
    const publicKey = 'AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=';
    stubApi((url) => {
      if (url.includes('/wireguard/tunnels')) return [];
      if (url.includes('/wireguard/profiles')) return [{
        id: 'one', name: 'Office', addresses: '10.77.0.2/24, fd66::2/64',
        endpoints: 'vpn.example.test:51820', defaultLocked: false, devicePublicKey: publicKey,
      }];
      if (url.includes('/devices/search')) return { devices: { items: [], totalItemsCount: 0 } };
      if (url.includes('/groups/search')) return [];
      return null;
    });
    renderInConsole(<WireGuardTunnels />, { user: ROLES.admin });
    const expected = '/interface/wireguard/peers add interface="YOUR_WIREGUARD_INTERFACE" '
      + `public-key="${publicKey}" allowed-address=10.77.0.2/32,fd66::2/128`;
    expect(screen.queryByRole('button', { name: 'Copy MikroTik command' })).toBeNull();
    fireEvent.click(await screen.findByRole('button', { name: 'MikroTik setup' }));
    const button = screen.getByRole('button', { name: 'Copy MikroTik command' });
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'MikroTik peer command' }).value).toBe(expected);
    fireEvent.click(button);
    expect(clipboard).toHaveBeenCalledWith(expected);
    await screen.findByRole('button', { name: 'Copied' });
    await settled();
  } finally {
    if (original) Object.defineProperty(navigator, 'clipboard', original);
    else Reflect.deleteProperty(navigator, 'clipboard');
  }
});

it('generates device keys, saves the server peer configuration and applies it to the selected device', async () => {
  vi.stubGlobal('crypto', webcrypto);
  try {
    let configuration: string | undefined;
    let applyRequest: unknown;
    stubApi((url, init) => {
      if (url.endsWith('/wireguard/profiles') && init?.method === 'POST') {
        configuration = JSON.parse(String(init.body)).configContent;
        return { id: 'profile' };
      }
      if (url.endsWith('/wireguard/devices/Phone-01/apply') && init?.method === 'POST') {
        applyRequest = JSON.parse(String(init.body));
        return { commandId: 7 };
      }
      return null;
    });
    const saved = vi.fn();
    renderInConsole(<WireGuardProfileEditor onSaved={saved} onCancel={() => {}} />, { user: ROLES.admin });
    const enter = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
    fireEvent.click(screen.getByRole('button', { name: 'Generate device keys' }));
    const publicKey = await screen.findByRole<HTMLInputElement>('textbox', { name: 'Device public key' });
    const privateKey = screen.getByLabelText<HTMLTextAreaElement>('Device private key');
    expect(publicKey.value).toMatch(/^[A-Za-z0-9+/]{43}=$/);
    expect(privateKey.value).toBe('••••••••');
    fireEvent.click(screen.getByText('Device options'));
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show and edit the device private key' }));
    const revealedKey = privateKey.value;
    expect(revealedKey).toMatch(/^[A-Za-z0-9+/]{43}=$/);
    enter('Profile name', 'Office');
    enter('Device tunnel addresses (CIDR)', '10.77.0.2/32');
    enter('Device UDP listen port (optional)', '50123');
    enter('Server hostname or IP address', '2001:db8::1');
    enter('Server UDP port', '51820');
    enter('Server public key', 'AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=');
    enter('Allowed IP addresses and CIDR ranges', '10.77.0.0/24');
    fireEvent.click(screen.getByRole('checkbox', { name: 'Send to a device after saving' }));
    fireEvent.click(screen.getByRole('button', { name: 'Enter device number manually' }));
    enter('Device number', 'Phone-01');
    fireEvent.click(screen.getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(saved).toHaveBeenCalledOnce());
    expect(applyRequest).toEqual({ profileId: 'profile', autoStart: true, rollbackTimeoutSec: 30 });
    expect(configuration).toContain('Endpoint = [2001:db8::1]:51820');
    expect(configuration).toContain('ListenPort = 50123');
    expect(configuration).toContain('AllowedIPs = 10.77.0.0/24');
    expect(configuration).toContain('PublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=');
    expect(configuration).toContain(`PrivateKey = ${revealedKey}`);
    expect(configuration).not.toContain(publicKey.value);
  } finally {
    vi.unstubAllGlobals();
  }
});

it.each(['', 'PrivateKey = placeholder\r\n'])('inserts a generated private key into an imported template (%j)', async (keyLine) => {
  vi.stubGlobal('crypto', webcrypto);
  try {
    let configuration: string | undefined;
    stubApi((url, init) => {
      if (url.endsWith('/wireguard/profiles') && init?.method === 'POST') {
        configuration = JSON.parse(String(init.body)).configContent;
        return { id: 'template-profile' };
      }
      return null;
    });
    const saved = vi.fn();
    renderInConsole(<WireGuardProfileEditor onSaved={saved} onCancel={() => {}} />, { user: ROLES.admin });
    fireEvent.change(screen.getByLabelText('Profile name'), { target: { value: 'Template' } });
    chooseOption(screen.getByRole('combobox', { name: 'Configuration format' }), 'WireGuard .conf');
    const template = [
      '[Interface]', 'ListenPort = 51820', 'Address = 10.77.0.2/32', 'DNS = 9.9.9.9', 'MTU = 1420', '',
      '[Peer]', 'PublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=',
      'AllowedIPs = 10.77.0.0/24', 'Endpoint = vpn.example.test:12500', 'PersistentKeepalive = 25',
    ].join('\r\n');
    const supplied = template.replace('Address =', `${keyLine}Address =`);
    const file = new File([supplied], 'template.conf', { type: 'text/plain' });
    fireEvent.change(screen.getByLabelText('Import .conf'), { target: { files: [file] } });
    const editor = screen.getByLabelText<HTMLTextAreaElement>('WireGuard configuration');
    await waitFor(() => expect(editor.value).toContain('PersistentKeepalive = 25'));
    expect(editor.value).not.toContain('placeholder');
    fireEvent.click(screen.getByRole('button', { name: 'Save profile' }));
    await waitFor(() => expect(saved).toHaveBeenCalledOnce());
    expect(configuration).toMatch(/^PrivateKey = [A-Za-z0-9+/]{43}=$/m);
    expect(configuration?.replace(/^PrivateKey = [^\r\n]+\r\n/m, '')).toBe(template);
  } finally {
    vi.unstubAllGlobals();
  }
});
