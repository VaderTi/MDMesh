import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ActivityTab } from './DeviceDetailTabs';
import { renderInConsole, ROLES, settled, stubApi } from '../test/console';

describe('device diagnostics approval in Activity', () => {
  it('lets only the diagnostics role approve the phone code and posts the device-scoped JSON', async () => {
    const fetch = stubApi(() => null);
    const user = { ...ROLES.user, userRole: { ...ROLES.user.userRole!, permissions: [...(ROLES.user.userRole?.permissions ?? []), { name: 'agent_diagnostics' }] } };
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics={true} events={[]} eventsLoaded commands={[]} commandsLoaded now={0} />, { user });
    await settled();
    const code = screen.getByLabelText('Code shown on phone');
    fireEvent.change(code, { target: { value: 'A7K9' } });
    expect((screen.getByRole('button', { name: 'Approve briefly' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(code, { target: { value: '01234567' } });
    fireEvent.click(screen.getByRole('button', { name: 'Approve briefly' }));
    await waitFor(() => expect(fetch.mock.calls.some(([url]) => String(url).endsWith('/private/agent/v1/devices/D-7/diagnostics/approve'))).toBe(true));
    const [, init] = fetch.mock.calls.find(([u]) => String(u).endsWith('/diagnostics/approve'))!;
    expect(init?.method).toBe('POST');
    expect(JSON.parse(String(init?.body))).toEqual({ code: '01234567' });
    expect(await screen.findByText(/Approved\. You can now view diagnostics/)).toBeTruthy();
  });

  it('shows command IDs in Activity and filters the current history by a pasted ID', async () => {
    stubApi();
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics={false} events={[]} eventsLoaded commands={[
      { id: 87123, type: 'device.lock', status: 'done' }, { id: 87124, type: 'device.reboot', status: 'pending' },
    ]} commandsLoaded now={0} />);
    await settled();
    expect(screen.getByText('87123')).toBeTruthy();
    fireEvent.change(screen.getByRole('searchbox', { name: 'Search command ID' }), { target: { value: '87124' } });
    expect(screen.getByText('87124')).toBeTruthy();
    expect(screen.queryByText('87123')).toBeNull();
  });

  it('hides the action without its dedicated permission', async () => {
    stubApi();
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics={false} events={[]} eventsLoaded commands={[]} commandsLoaded now={0} />, { user: ROLES.user });
    await settled();
    expect(screen.queryByText('Approve device diagnostics')).toBeNull();
  });
});
