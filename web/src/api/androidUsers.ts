import { defineMessages, type IntlShape, type MessageDescriptor } from 'react-intl';
import { apiClient, ApiError } from './client';
import type { AppInfo } from './deviceApps';
import type { Permission } from '../data/managedAppPermissions';
import { commandErrorText, type CommandHistoryItem } from './commands';

export interface AndroidUser {
  serialNumber: number;
  type: 'owner' | 'secondary';
  createdName?: string;
  alias?: string;
  sessionState: 'foreground' | 'background' | 'stopped' | 'unknown';
  lastActivityAt?: number;
  canRemove: boolean;
  canManageApps?: boolean;
  canManageAppPermissions?: boolean;
  canScanPermissionInventory?: boolean;
  appCount?: number;
  appsCollectedAt?: number;
}

export interface AndroidUserApp extends AppInfo {
  signerSha256?: string;
  firstInstallTime?: number;
}

export interface AndroidUserApps {
  serialNumber: number;
  collectedAt: number;
  apps: AndroidUserApp[];
}

export type InstalledUserApp = AndroidUserApp & { signerSha256: string; versionCode: number; firstInstallTime: number };
export type UserPermission = Permission & { canGrant: boolean; rule?: 'grant' | 'deny' };
export type UserPermissionChange =
  | { permission: string; state: 'default' | 'grant' | 'deny' }
  | { locationMode: 'default' | 'deny' | 'foreground' | 'always'; precise: boolean; permissions: string[] };
export interface UserPermissionReport {
  commandId: number;
  reportedAt: number;
  serialNumber: number;
  packageName: string;
  versionCode: number;
  firstInstallTime: number;
  signerSha256: string;
  revision: string;
  readOnlyReason?: string;
  permissions: UserPermission[];
  results: { permission: string; status: 'applied' | 'failed'; reason?: string }[];
}

export interface AndroidUsers {
  supportsPermissionInventory?: boolean;
  wakeConnected?: boolean;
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

const permissionsPath = (number: string, serial: number, pkg: string) =>
  `${endpoint(number)}/${serial}/apps/${encodeURIComponent(pkg)}/permissions`;

export const getUserAppPermissions = (number: string, serial: number, pkg: string, signal: AbortSignal) =>
  apiClient.get<UserPermissionReport | null>(permissionsPath(number, serial, pkg), signal);

export function queueUserAppPermissions(number: string, serial: number, app: InstalledUserApp,
  update?: { scanCommandId: number; revision: string; changes: UserPermissionChange[] }) {
  const { pkg, versionCode, firstInstallTime, signerSha256 } = app;
  return apiClient.post<CommandHistoryItem>(`${permissionsPath(number, serial, pkg)}/${update ? 'set' : 'scan'}`, {
    confirmSerialNumber: serial, versionCode, firstInstallTime, signerSha256, ...update,
  });
}

type AppChange = { packageName: string; versionCode: number } & (
  | { action: 'installExisting'; sourceSerialNumber: number; signerSha256: string }
  | { action: 'install'; applicationId: number; versionId: number; confirmSharedUpdate: true }
  | { action: 'uninstall'; firstInstallTime: number; signerSha256: string }
);

export const changeAndroidUserApp = (number: string, serial: number, { action, ...params }: AppChange) =>
  apiClient.post<CommandHistoryItem>(`${endpoint(number)}/${serial}/apps/${action}`, {
    confirmSerialNumber: serial, ...params,
  });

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
  'error.agent.androidUsers.appChanged': {
    id: 'device.users.apps.changed', defaultMessage: 'The app or its installation has changed. Check the latest app reports and try again.',
  },
  'error.agent.androidUsers.appProtected': {
    id: 'device.users.apps.protected', defaultMessage: 'This app is protected or managed by policy. Check the device configuration.',
  },
  'error.agent.androidUsers.appVersion': {
    id: 'device.users.apps.invalidVersion', defaultMessage: 'This version cannot be installed. Check the version code, CPU architecture and APK checksums in the library.',
  },
  'error.agent.androidUsers.appSystem': {
    id: 'device.users.policy.system', defaultMessage: 'Android protects this system app.',
  },
  'error.agent.androidUsers.appProfileInstall': {
    id: 'device.users.policy.profileInstall', defaultMessage: 'The device configuration requires this app to be installed.',
  },
  'error.agent.androidUsers.appProfileUninstall': {
    id: 'device.users.policy.profileUninstall', defaultMessage: 'The device configuration requires this app to be uninstalled.',
  },
  'error.agent.androidUsers.appVersionPinned': {
    id: 'device.users.policy.versionPinned', defaultMessage: 'The device configuration pins this app to a different version.',
  },
  'error.agent.androidUsers.appNotAllowed': {
    id: 'device.users.policy.notAllowed', defaultMessage: 'The app is blocked by the application allowlist.',
  },
  'error.agent.androidUsers.appManagedPermission': {
    id: 'device.users.policy.managedPermission', defaultMessage: 'The device configuration manages permissions for this app.',
  },
  'error.agent.androidUsers.appKiosk': {
    id: 'device.users.policy.kiosk', defaultMessage: 'Kiosk policy requires this app.',
  },
  'error.agent.androidUsers.appOverrideInstall': {
    id: 'device.users.policy.overrideInstall', defaultMessage: 'This user has an exception requiring the app to be installed.',
  },
  'error.agent.androidUsers.appOverrideUninstall': {
    id: 'device.users.policy.overrideUninstall', defaultMessage: 'This user has an exception requiring the app to be uninstalled.',
  },
  'error.agent.androidUsers.appConfirmRemoval': {
    id: 'device.users.policy.confirmRemoval', defaultMessage: 'Confirm that this user’s local app data may be deleted.',
  },
  'error.agent.androidUsers.appSharedVersion': {
    id: 'device.users.policy.sharedVersion', defaultMessage: 'This app version conflicts with the version required for another Android user.',
  },
  'error.agent.androidUsers.permissionsStale': {
    id: 'device.users.permissions.stale', defaultMessage: 'The permission report has changed or expired. Scan again before making changes.',
  },
});

export function androidUserError(intl: IntlShape, error: unknown) {
  const message = error instanceof Error ? errors[error.message] : undefined;
  return message ? intl.formatMessage(message) : commandErrorText(error);
}

export type UserAppPolicyMode = 'inherit' | 'install' | 'uninstall' | 'unmanaged';

export interface UserAppPolicyRule {
  packageName: string;
  mode: UserAppPolicyMode;
  profileMode: Exclude<UserAppPolicyMode, 'inherit'>;
  versionCode?: number;
  profileVersionCode?: number;
  applicationId?: number;
  versionId?: number;
  system?: boolean;
}

export interface UserAppPolicy {
  profileName: string;
  rules: UserAppPolicyRule[];
}

const appPolicyPath = (number: string, serial: number) => `${endpoint(number)}/${serial}/app-policy`;

export const getUserAppPolicy = (number: string, serial: number, signal: AbortSignal) =>
  apiClient.get<UserAppPolicy>(appPolicyPath(number, serial), signal);

export const saveUserAppPolicy = (number: string, serial: number, change: {
  packageName: string; mode: UserAppPolicyMode; confirmRemoval?: true;
  applicationId?: number; versionId?: number; versionCode?: number; confirmSharedUpdate?: true;
}) => apiClient.put<UserAppPolicy>(appPolicyPath(number, serial), { confirmSerialNumber: serial, ...change });

export interface UserPermissionInventory {
  serialNumber: number;
  collectedAt: number;
  totalApps: number;
  complete: boolean;
  apps: { pkg: string; label: string; permissions: Permission[] }[];
}
export const getUserPermissionInventory = (number: string, serial: number, signal: AbortSignal) =>
  apiClient.get<UserPermissionInventory | null>(`${endpoint(number)}/${serial}/apps/permissions/inventory`, signal);
export const queueUserPermissionInventory = (number: string, serial: number) =>
  apiClient.post<CommandHistoryItem>(`${endpoint(number)}/${serial}/apps/permissions/inventory/scan`, { confirmSerialNumber: serial });
