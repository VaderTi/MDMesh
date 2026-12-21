import { defineMessages, type IntlShape, type MessageDescriptor } from 'react-intl';
import { apiClient, ApiError } from './client';
import type { AppInfo } from './deviceApps';
import { commandErrorText, type CommandHistoryItem } from './commands';

export interface AndroidUser {
  serialNumber: number;
  type: 'owner' | 'secondary';
  createdName?: string;
  alias?: string;
  sessionState: 'foreground' | 'background' | 'stopped' | 'unknown';
  lastActivityAt?: number;
  canRemove: boolean;
  appCount?: number;
  appsCollectedAt?: number;
}

export interface AndroidUserApps {
  serialNumber: number;
  collectedAt: number;
  apps: AppInfo[];
}

export interface AndroidUsers {
  complete: boolean;
  collectedAt?: number;
  reportedAt?: number;
  canManage: boolean;
  users: AndroidUser[];
}

const endpoint = (number: string) => `/private/agent/v1/devices/${encodeURIComponent(number)}/android-users`;

export const getAndroidUsers = (number: string, signal: AbortSignal) =>
  apiClient.get<AndroidUsers>(endpoint(number), signal);

export const getAndroidUserApps = (number: string, serial: number, signal: AbortSignal) =>
  apiClient.get<AndroidUserApps>(`${endpoint(number)}/${serial}/apps`, signal);

export const androidUserAccessDenied = (error: unknown) =>
  error instanceof ApiError && (error.message === 'error.permission.denied' || [401, 403].includes(error.httpStatus));

export const createAndroidUser = (number: string, name: string) =>
  apiClient.post<CommandHistoryItem>(`${endpoint(number)}/create`, { name });

export const renameAndroidUser = (number: string, serialNumber: number, alias: string) =>
  apiClient.post<void>(`${endpoint(number)}/rename`, { serialNumber, alias });

export const removeAndroidUser = (number: string, serialNumber: number, confirmSerialNumber: number) =>
  apiClient.post<CommandHistoryItem>(`${endpoint(number)}/remove`, { serialNumber, confirmSerialNumber });

const errors: Record<string, MessageDescriptor> = defineMessages({
  'error.agent.androidUsers.invalid': {
    id: 'device.users.invalid', defaultMessage: 'Check the name and user serial number, then try again.',
  },
  'error.agent.androidUsers.unavailable': {
    id: 'device.users.unavailable', defaultMessage: 'Sync the device to get a current user list from a supported Device Owner agent.',
  },
  'error.agent.androidUsers.busy': {
    id: 'device.users.busy', defaultMessage: 'Another user change is in progress. Wait for it to finish.',
  },
  'error.agent.androidUsers.unsafe': {
    id: 'device.users.unsafe', defaultMessage: 'Android cannot safely remove this user. Return to Owner, sync and check the serial number.',
  },
});

export function androidUserError(intl: IntlShape, error: unknown) {
  const message = error instanceof Error ? errors[error.message] : undefined;
  return message ? intl.formatMessage(message) : commandErrorText(error);
}
