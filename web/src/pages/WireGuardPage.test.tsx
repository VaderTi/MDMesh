import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { webcrypto } from 'node:crypto';
import { expect, it, vi } from 'vitest';
import { renderInConsole, ROLES, settled, stubApi } from '../test/console';
import { chooseOption } from '../test/select';
import { WireGuardPage, WireGuardTunnels } from './WireGuardPage';
import { WireGuardProfileEditor } from './WireGuardProfileEditor';

it('opens a clean profile dialog from the page header without sign-in fields', async () => {
  stubApi(() => []);
  renderInConsole(<WireGuardPage />, { user: ROLES.admin });
  const header = screen.getByRole('heading', { name: 'WireGuard tunnels' }).closest('header')!;
  fireEvent.click(within(header).getByRole('button', { name: 'New profile' }));
  const dialog = within(screen.getByRole('dialog', { name: 'New WireGuard profile' }));
  const address = dialog.getByLabelText<HTMLInputElement>('Device tunnel addresses (CIDR)');
  const privateKey = dialog.getByLabelText<HTMLTextAreaElement>('Device private key');
  expect(address.value).toBe('');
  expect(address.autocomplete).toBe('off');
  expect(privateKey.value).toBe('');
  expect(privateKey.readOnly).toBe(true);
  expect(dialog.getByRole('button', { name: 'Save profile' }).closest('[role="dialog"]')?.querySelector('input[type="password"]')).toBeNull();
  fireEvent.click(dialog.getByRole('button', { name: 'Cancel' }));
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
  expect(screen.queryByText('No matching tunnels.')).toBeNull();
  expect(await screen.findByText('No WireGuard profiles yet.')).toBeTruthy();
  fail = false;
  fireEvent.click(within(error).getByRole('button', { name: 'Retry' }));
  expect(await screen.findByText('No matching tunnels.')).toBeTruthy();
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
  expect((table.getByRole('button', { name: 'Down' }) as HTMLButtonElement).disabled).toBe(true);
  expect((table.getByRole('button', { name: 'Remove' }) as HTMLButtonElement).disabled).toBe(true);
  expect((table.getByRole('button', { name: 'Unlock' }) as HTMLButtonElement).disabled).toBe(false);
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
    const button = await screen.findByRole('button', { name: 'Copy MikroTik command' });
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
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show and edit private and preshared keys' }));
    const revealedKey = privateKey.value;
    expect(revealedKey).toMatch(/^[A-Za-z0-9+/]{43}=$/);
    enter('Profile name', 'Office');
    enter('Device tunnel addresses (CIDR)', '10.77.0.2/32');
    enter('Device UDP listen port (optional)', '50123');
    enter('Server hostname or IP address', '2001:db8::1');
    enter('Server UDP port', '51820');
    enter('Server public key', 'AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=');
    enter('Allowed IP addresses and CIDR ranges', '10.77.0.0/24');
    enter('Device number for apply (optional)', 'Phone-01');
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
