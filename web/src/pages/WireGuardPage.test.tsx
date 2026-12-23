import { screen, within } from '@testing-library/react';
import { expect, it } from 'vitest';
import { renderInConsole, ROLES, stubApi } from '../test/console';
import { WireGuardTunnels } from './WireGuardPage';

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
