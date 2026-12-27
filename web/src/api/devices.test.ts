import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, apiClient } from './client';
import { BULK_DELETE_PARTIAL, bulkDeletePartial, bulkErrorText, countUnassignedDevices } from './devices';

describe('countUnassignedDevices', () => {
  afterEach(() => vi.restoreAllMocks());

  it('uses the server total from one row and forwards cancellation', async () => {
    const signal = new AbortController().signal;
    const post = vi.spyOn(apiClient, 'post').mockResolvedValue({
      unassignedOnly: true, devices: { items: [{ id: 8, number: 'Lobby' }], totalItemsCount: 1234 },
    });
    expect(await countUnassignedDevices(signal)).toBe(1234);
    expect(post).toHaveBeenCalledTimes(1);
    expect(post).toHaveBeenCalledWith('/private/devices/search',
      { value: '', pageSize: 1, pageNum: 1, unassignedOnly: true }, signal);
  });

  it('distinguishes confirmed zero from an older server, bad responses and a network failure', async () => {
    const devices = { items: [], totalItemsCount: 0 };
    vi.spyOn(apiClient, 'post')
      .mockResolvedValueOnce({ unassignedOnly: true, devices })
      .mockResolvedValueOnce({ devices: { items: [{ id: 1, number: 'A' }], totalItemsCount: 1001 } })
      .mockResolvedValueOnce({ unassignedOnly: true, devices: { items: [], totalItemsCount: -1 } })
      .mockResolvedValueOnce({ unassignedOnly: true, devices: { items: [{ id: 1, wipedAt: 1 }], totalItemsCount: 1 } })
      .mockRejectedValueOnce(new Error('offline'));
    expect(await countUnassignedDevices()).toBe(0);
    expect(await countUnassignedDevices()).toBeNull();
    expect(await countUnassignedDevices()).toBeNull();
    expect(await countUnassignedDevices()).toBeNull();
    await expect(countUnassignedDevices()).rejects.toThrow('offline');
  });
});

describe('bulkDeletePartial', () => {
  it('lists what a partial bulk delete deleted and left', () => {
    const e = new ApiError(BULK_DELETE_PARTIAL, 'ERROR', 200, { deleted: [1, 2, 3], notDeleted: [4] });
    expect(bulkDeletePartial(e)).toEqual({ deleted: [1, 2, 3], notDeleted: [4] });
  });

  it('is null for any other failure', () => {
    expect(bulkDeletePartial(new ApiError('error.permission.denied', 'ERROR', 200))).toBeNull();
    expect(bulkDeletePartial(new Error(BULK_DELETE_PARTIAL))).toBeNull();
    expect(bulkDeletePartial(undefined)).toBeNull();
  });

  it('copes with a missing list', () => {
    expect(bulkDeletePartial(new ApiError(BULK_DELETE_PARTIAL, 'ERROR', 200))).toEqual({ deleted: [], notDeleted: [] });
  });
});

describe('bulkErrorText', () => {
  it('words the server keys a bulk change can answer', () => {
    expect(bulkErrorText(new ApiError('error.permission.denied', 'ERROR', 200))).toBe(
      'You can’t change one or more of these devices, so nothing was changed.',
    );
  });

  it('names the configuration as a cause when the change is to a configuration', () => {
    expect(bulkErrorText(new ApiError('error.permission.denied', 'ERROR', 200), 'configuration')).toBe(
      'You can’t change one or more of these devices, or use this configuration, so nothing was changed.',
    );
    expect(bulkErrorText(new ApiError('error.device.configuration.required', 'ERROR', 200), 'configuration')).toBe(
      'Choose a configuration to move the devices to.',
    );
  });

  it('passes other messages through', () => {
    expect(bulkErrorText(new Error('Network down'))).toBe('Network down');
    expect(bulkErrorText(undefined)).toBe('');
  });
});
