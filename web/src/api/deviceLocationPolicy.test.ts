import { describe, expect, it } from 'vitest';
import { stubApi } from '../test/console';
import { getDeviceLocationPolicy, updateDeviceLocationPolicy } from './deviceLocations';

describe('device location policy API', () => {
  it('gets the device policy with its actual and effective state', async () => {
    const data = {
      services: 'inherit', reporting: 'inherit', profileServices: 'on', profileReporting: 'passive',
      effectiveServices: 'on', effectiveReporting: 'passive', actualServices: true, actualReporting: 'passive',
    };
    const fetch = stubApi(() => data);
    await expect(getDeviceLocationPolicy(27)).resolves.toEqual(data);
    expect(String(fetch.mock.calls[0][0])).toMatch(/\/devices\/27\/location-policy$/);
  });

  it('puts both independent choices and includes tracking confirmation only when requested', async () => {
    const fetch = stubApi(() => ({ services: 'off', reporting: 'off', profileServices: 'on', profileReporting: 'passive', effectiveServices: 'off', effectiveReporting: 'off' }));
    await updateDeviceLocationPolicy('dev-1', { services: 'off', reporting: 'off', confirmTracking: true });
    expect(String(fetch.mock.calls[0][0])).toMatch(/\/devices\/dev-1\/location-policy$/);
    expect(fetch.mock.calls[0][1]?.method).toBe('PUT');
    expect(JSON.parse(String(fetch.mock.calls[0][1]?.body))).toEqual({ services: 'off', reporting: 'off', confirmTracking: true });
  });
});
