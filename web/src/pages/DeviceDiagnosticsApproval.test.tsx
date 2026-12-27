import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ActivityTab } from './DeviceDetailTabs';
import { renderInConsole, ROLES, settled, stubApi } from '../test/console';
import { chooseOption } from '../test/select';

describe('device diagnostics approval in Activity', () => {
  it('lets only the diagnostics role approve the phone code and posts the device-scoped JSON', async () => {
    const fetch = stubApi(() => null);
    const user = { ...ROLES.user, userRole: { ...ROLES.user.userRole!, permissions: [...(ROLES.user.userRole?.permissions ?? []), { name: 'agent_diagnostics' }] } };
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics={true} events={[]} eventsLoaded commands={[]} commandsLoaded now={0} />, { user });
    await settled();
    expect(screen.queryByLabelText('Code shown on phone')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /Phone code required/ }));
    expect(fetch.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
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
    fireEvent.click(screen.getByRole('tab', { name: /Commands/ }));
    expect(await screen.findByText('87123')).toBeTruthy();
    fireEvent.change(screen.getByRole('searchbox', { name: 'Search command ID' }), { target: { value: '87124' } });
    expect(screen.getByText('87124')).toBeTruthy();
    expect(screen.queryByText('87123')).toBeNull();
  });

  it('pages the two histories independently and filters all 200 commands before paging', async () => {
    const fetch = stubApi();
    const events = Array.from({ length: 200 }, (_, id) => ({ id, type: 'boot', ts: id + 1 }));
    const commands = events.map(({ id }) => ({ id: 7000 + id, type: 'device.lock', status: id === 199 ? 'failed' : 'done' }));
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics events={events} eventsLoaded
      commands={commands} commandsLoaded now={0} />);
    await settled();
    expect(screen.getAllByRole('listitem')).toHaveLength(25);
    fireEvent.click(screen.getByRole('button', { name: 'Next' }));
    expect(screen.getByText('26–50')).toBeTruthy();
    fireEvent.keyDown(screen.getByRole('tab', { name: /Events\s*200/ }), { key: 'ArrowRight' });
    const input = await screen.findByRole('searchbox', { name: 'Search command ID' });
    expect(screen.getByText('1–25')).toBeTruthy();
    expect(screen.queryByText('7199')).toBeNull();
    fireEvent.change(input, { target: { value: '7199' } });
    expect(screen.getByText('7199')).toBeTruthy();
    const status = screen.getByRole('combobox', { name: 'Command result' });
    chooseOption(status, { value: 'done' });
    expect(screen.getByText(/No matching command/)).toBeTruthy();
    chooseOption(status, { value: 'failed' });
    fireEvent.change(input, { target: { value: '' } });
    expect(screen.getByText('7199')).toBeTruthy();
    expect(screen.queryByText('7000')).toBeNull();
    fireEvent.click(screen.getByRole('tab', { name: /Events/ }));
    expect(await screen.findByText('26–50')).toBeTruthy();
    fireEvent.click(screen.getByRole('tab', { name: /Commands/ }));
    expect(await screen.findByText('7199')).toBeTruthy();
    expect(fetch.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
  });

  it('hides the action without its dedicated permission', async () => {
    stubApi();
    renderInConsole(<ActivityTab deviceId="D-7" canApproveDiagnostics={false} events={[]} eventsLoaded commands={[]} commandsLoaded now={0} />, { user: ROLES.user });
    await settled();
    expect(screen.queryByText('Approve device diagnostics')).toBeNull();
    expect(screen.queryByRole('button', { name: /Phone code required/ })).toBeNull();
  });
});
