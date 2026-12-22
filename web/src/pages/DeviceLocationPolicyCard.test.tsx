import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { DeviceLocationPolicyCard } from './DeviceLocationPolicyCard';
import { renderInConsole, settled, stubApi, ROLES } from '../test/console';

const policy = {
  services: 'inherit', reporting: 'inherit', profileServices: 'on', profileReporting: 'off',
  effectiveServices: 'on', effectiveReporting: 'off', actualServices: true, actualReporting: 'off',
};

describe('DeviceLocationPolicyCard', () => {
  it('confirms an explicit reporting exception, applies independent choices, and can reset saved overrides', async () => {
    let current = policy;
    const fetch = stubApi((_path, init) => {
      if (init?.method !== 'PUT') return current;
      current = { ...policy, services: 'off', reporting: 'active', effectiveServices: 'off', effectiveReporting: 'active', actualServices: false, actualReporting: 'active' };
      return current;
    });
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true);
    renderInConsole(<DeviceLocationPolicyCard number="WH-1" canEdit />, { user: ROLES.superAdmin });
    const services = await screen.findByRole('combobox', { name: 'Location services' });
    const reporting = screen.getByRole('combobox', { name: 'Location reporting' });
    fireEvent.click(services);
    fireEvent.click(await screen.findByRole('option', { name: 'Off' }));
    fireEvent.click(reporting);
    fireEvent.click(await screen.findByRole('option', { name: 'GPS (fresh fix)' }));
    fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
    await waitFor(() => expect(fetch.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(true));
    const put = fetch.mock.calls.find(([, init]) => init?.method === 'PUT');
    expect(JSON.parse(String(put?.[1]?.body))).toEqual({ services: 'off', reporting: 'active', confirmTracking: true });
    expect(confirm).toHaveBeenCalledOnce();
    await waitFor(() => expect(Array.from(document.querySelectorAll('p')).some((p) => p.textContent?.includes('Effective: services Off; reporting GPS'))).toBe(true));
    expect(Array.from(document.querySelectorAll('p')).some((p) => p.textContent?.includes('On device: services Off; reporting GPS'))).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'Reset' }));
    await waitFor(() => expect(fetch.mock.calls.filter(([, init]) => init?.method === 'PUT')).toHaveLength(2));
    const reset = fetch.mock.calls.filter(([, init]) => init?.method === 'PUT')[1];
    expect(JSON.parse(String(reset?.[1]?.body))).toEqual({ services: 'inherit', reporting: 'inherit' });
    await settled();
  });
});
