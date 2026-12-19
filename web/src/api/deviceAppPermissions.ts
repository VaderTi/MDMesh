import { apiClient } from './client';

type Rule = 'grant' | 'deny';

export interface DevicePermissionApp {
  applicationId: number;
  packageName: string;
  name?: string;
  usedVersionId?: number;
  assignedVersionCode?: number;
  locationGrantNeedsScan?: boolean;
  requestedPermissions: string[];
  configuration: Record<string, Rule>;
  overrides: Record<string, Rule>;
  effective: Record<string, Rule>;
  inactive: boolean;
  conflict: boolean;
}

export interface DeviceAppPermissions {
  version: string;
  configurationId: number;
  canEdit: boolean;
  supported: boolean;
  kiosk: boolean;
  wifiRadioOff: boolean;
  changed?: boolean;
  apps: DevicePermissionApp[];
}

export type DevicePermissionChange = {
  applicationId: number;
  packageName: string;
} & (
  | { permission: string; state: Rule | 'inherit' }
  | { locationMode: 'inherit' | 'deny' | 'foreground' | 'always'; precise: boolean }
);

const path = (number: string) => `/private/agent/v1/devices/${encodeURIComponent(number)}/appPermissions`;

export const getDeviceAppPermissions = (number: string, signal: AbortSignal) =>
  apiClient.get<DeviceAppPermissions>(path(number), signal);

export const saveDeviceAppPermissions = (number: string, version: string, changes: DevicePermissionChange[]) =>
  apiClient.put<DeviceAppPermissions>(path(number), { version, changes });
