import { apiClient } from './client';

// Device location breadcrumb trail — GET /private/agent/v1/devices/{n}/locations?since=
// Each fix is stored server-side from the agent's telemetry (see device_location table).

/** The most fixes one request returns, newest first (the server's cap, AgentAdminResource.listLocations). */
export const LOCATION_HISTORY_LIMIT = 500;

export interface LocationFix {
  id?: number;
  deviceNumber?: string;
  lat: number;
  lon: number;
  accuracy?: number;
  provider?: string;
  capturedAt: number;
  recordedAt?: number;
}

export type LocationServicesPolicy = 'inherit' | 'on' | 'off' | 'user';
export type LocationReportingPolicy = 'inherit' | 'off' | 'passive' | 'active';
export type EffectiveLocationServicesPolicy = Exclude<LocationServicesPolicy, 'inherit'>;
export type EffectiveLocationReportingPolicy = Exclude<LocationReportingPolicy, 'inherit'>;

export interface DeviceLocationPolicy {
  services: LocationServicesPolicy;
  reporting: LocationReportingPolicy;
  profileServices: 'on' | 'off' | 'user';
  profileReporting: 'off' | 'passive' | 'active';
  effectiveServices: EffectiveLocationServicesPolicy;
  effectiveReporting: EffectiveLocationReportingPolicy;
  intervalMinutes?: number | null;
  profileIntervalMinutes?: number;
  effectiveIntervalMinutes?: number;
  intervalSupported?: boolean;
  telemetryIntervalMinutes?: number | null;
  profileTelemetryIntervalMinutes?: number | null;
  effectiveTelemetryIntervalMinutes?: number | null;
  telemetryIntervalSupported?: boolean;
  actualServices?: boolean;
  actualReporting?: string;
}

export type DeviceLocationPolicyUpdate = Pick<DeviceLocationPolicy, 'services' | 'reporting' | 'intervalMinutes' | 'telemetryIntervalMinutes'> & { confirmTracking?: true };

const locationPolicyPath = (number: number | string) => `/private/agent/v1/devices/${number}/location-policy`;

export async function getDeviceLocationPolicy(number: number | string): Promise<DeviceLocationPolicy> {
  return apiClient.get<DeviceLocationPolicy>(locationPolicyPath(number));
}

export async function updateDeviceLocationPolicy(
  number: number | string,
  update: DeviceLocationPolicyUpdate,
): Promise<DeviceLocationPolicy> {
  return apiClient.put<DeviceLocationPolicy>(locationPolicyPath(number), update);
}

export async function listLocations(
  deviceId: number | string,
  since = 0,
): Promise<LocationFix[]> {
  return apiClient.get<LocationFix[]>(
    `/private/agent/v1/devices/${deviceId}/locations?since=${since}`,
  );
}
