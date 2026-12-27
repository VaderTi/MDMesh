import { apiClient } from './client';
import { apiErrorText } from './errorText';
import type { WireGuardText, WireGuardTextKey } from '../pages/wireGuardText';

const base = '/private/wireguard';
const segment = encodeURIComponent;

export interface WireGuardProfile {
  id: string;
  name: string;
  endpoints: string;
  addresses: string;
  devicePublicKey?: string | null;
  defaultLocked: boolean;
}

export interface WireGuardProfileSettings {
  interfaceFields: Record<string, string>;
  peers: { fields: Record<string, string>; hasPresharedKey: boolean }[];
  devicePublicKey: string;
}

export interface WireGuardAssignment {
  id: string;
  profileId: string;
  deviceNumber: string;
  deviceDescription?: string | null;
  name: string;
  endpoints: string;
  addresses: string;
  locked: boolean;
  active: boolean;
  wantedUp: boolean;
  lastHandshakeSec?: number | null;
  rxBytes?: number | null;
  txBytes?: number | null;
  lastError?: string | null;
  reportedAt?: number | null;
  commandStatus?: string | null;
}

export type TunnelAction = 'apply' | 'lock' | 'unlock' | 'up' | 'down' | 'remove' | 'status';
export interface WireGuardSave { name: string; locked: boolean; configContent?: string; preserveKeys?: boolean }
interface GroupResult { deviceNumber: string; commandId?: number; error?: string }

export const wireGuard = {
  profiles: (signal?: AbortSignal) => apiClient.get<WireGuardProfile[]>(`${base}/profiles`, signal),
  profileSettings: (id: string, signal?: AbortSignal) =>
    apiClient.get<WireGuardProfileSettings>(`${base}/profiles/${segment(id)}/settings`, signal),
  save: (id: string | undefined, body: WireGuardSave) => id
    ? apiClient.put<WireGuardProfile>(`${base}/profiles/${segment(id)}`, body)
    : apiClient.post<WireGuardProfile>(`${base}/profiles`, body),
  delete: (id: string) => apiClient.del(`${base}/profiles/${segment(id)}`),
  export: (id: string) => apiClient.post<{ configContent: string }>(`${base}/profiles/${segment(id)}/export`, {}),
  tunnels: (device?: string, signal?: AbortSignal) =>
    apiClient.get<WireGuardAssignment[]>(`${base}/tunnels${device ? `?device=${segment(device)}` : ''}`, signal),
  apply: (device: string, profileId: string, autoStart: boolean, rollbackTimeoutSec: number) =>
    apiClient.post(`${base}/devices/${segment(device)}/apply`, { profileId, autoStart, rollbackTimeoutSec }),
  command: (row: WireGuardAssignment, action: TunnelAction) => {
    const device = `${base}/devices/${segment(row.deviceNumber)}`;
    return action === 'status'
      ? apiClient.post(`${device}/status`, {})
      : apiClient.post(`${device}/tunnels/${segment(row.id)}/${action}`, action === 'apply' ? { profileId: row.profileId } : {});
  },
  status: (device: string) => apiClient.post(`${base}/devices/${segment(device)}/status`, {}),
  group: (id: number, signal?: AbortSignal) => apiClient.get<string[]>(`${base}/groups/${id}/devices`, signal),
  applyGroup: (id: number, profiles: Record<string, string>, autoStart: boolean, rollbackTimeoutSec: number) =>
    apiClient.post<GroupResult[]>(`${base}/groups/${id}/apply`, { profiles, autoStart, rollbackTimeoutSec }),
};

const errors = new Set(["httpsRequired", "keyUnavailable", "secretUnavailable", "invalidConfig", "invalidSections", "invalidField", "invalidKey", "invalidAddress", "invalidEndpoint", "invalidDns", "invalidNumber", "duplicatePeer", "invalidName", "invalidTimeout", "profileAssigned", "profileUnavailable", "deviceUnavailable", "tunnelUnavailable", "invalidGroup", "duplicateGroupIdentity", "groupProfilesRequired", "commandPending", "unsupported", "tunnelLocked", "tunnelConflict", "tunnelMustBeUp", "explicitLockRequired", "tunnelLimit", "tunnel_locked", "tunnel_conflict", "tunnel_missing", "tunnel_must_be_up", "invalid_config", "management_route_overlap", "management_dns_unavailable", "endpoint_dns_unavailable", "lock_state_mismatch", "rollback_checkin_timeout", "rollback_backend_error", "rollback_failed", "vpn_permission_required", "vpn_unavailable", "storage_unavailable"]);

export function wireGuardError(error: unknown, t: WireGuardText): string {
  const key = typeof error === 'string' ? error : error instanceof Error ? error.message : '';
  const code = key.replace(/^error\.wireguard\./, '');
  if (errors.has(code)) return t(`error_${code}` as WireGuardTextKey);
  if (code === 'enrollment_changed') return t('error_enrollment_changed');
  if (code === 'publicKeyUnavailable') return t('error_publicKeyUnavailable');
  return typeof error === 'string' ? t('unknownError') : apiErrorText(error);
}
