import { apiClient } from './client';

/** Approve a phone-displayed diagnostic code for one short, foreground-only diagnostics session. */
export async function approveDeviceDiagnostics(deviceId: number | string, code: string): Promise<void> {
  await apiClient.post<void>(`/private/agent/v1/devices/${deviceId}/diagnostics/approve`, { code });
}
