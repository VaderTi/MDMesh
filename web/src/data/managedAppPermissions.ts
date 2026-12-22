import { defineMessage, defineMessages, type IntlShape, type MessageDescriptor } from 'react-intl';

const appOps = ['allowed', 'foreground', 'ignored', 'errored', 'default'] as const;
export const permissionOrigins = ['configuration', 'manual', 'user', 'legacy', 'unknown', 'unmanaged'] as const;
export type PermissionOrigin = typeof permissionOrigins[number];
export type Permission = {
  name: string;
  granted?: boolean;
  policy: string;
  configured?: boolean;
  appOp?: typeof appOps[number];
  implicit?: boolean;
  origin?: PermissionOrigin;
  fixed?: boolean;
  ambiguous?: boolean;
  restriction?: 'location_off' | 'android';
  canGrant?: boolean;
};

/** Both the device-wide scan and a user-scoped report describe the same Android state. */
export function validPermission(p: Permission) {
  return typeof p?.name === 'string' && ['grant', 'deny', 'default', 'unknown'].includes(p.policy) &&
    (p.appOp === undefined || appOps.includes(p.appOp)) &&
    (p.configured === undefined || typeof p.configured === 'boolean') &&
    (p.implicit === undefined || typeof p.implicit === 'boolean') &&
    (p.origin === undefined || permissionOrigins.includes(p.origin)) &&
    (p.fixed === undefined || typeof p.fixed === 'boolean') &&
    (p.ambiguous === undefined || typeof p.ambiguous === 'boolean') &&
    (p.restriction === undefined || p.restriction === 'location_off' || p.restriction === 'android') &&
    (p.canGrant === undefined || typeof p.canGrant === 'boolean') &&
    (p.granted === undefined || typeof p.granted === 'boolean');
}

/**
 * Curated Android runtime permissions that the Device Owner agent can attempt
 * to apply. An APK manifest is only a candidate list: the installed version
 * and Android release decide whether a specific device can actually apply it.
 */
export const MANAGED_APP_PERMISSION_LABELS: Record<string, string> = {
  'android.permission.ACCESS_COARSE_LOCATION': 'Approximate location',
  'android.permission.ACCESS_FINE_LOCATION': 'Precise location',
  'android.permission.ACCESS_BACKGROUND_LOCATION': defineMessage({ id: 'device.permissions.background', defaultMessage: 'Background location' }).defaultMessage,
  'android.permission.CAMERA': 'Camera',
  'android.permission.RECORD_AUDIO': 'Microphone',
  'android.permission.READ_CONTACTS': 'Read contacts',
  'android.permission.WRITE_CONTACTS': 'Edit contacts',
  'android.permission.READ_CALENDAR': 'Read calendar',
  'android.permission.WRITE_CALENDAR': 'Edit calendar',
  'android.permission.READ_PHONE_STATE': 'Phone state',
  'android.permission.READ_PHONE_NUMBERS': 'Read phone numbers',
  'android.permission.CALL_PHONE': 'Make calls',
  'android.permission.READ_CALL_LOG': 'Read call log',
  'android.permission.WRITE_CALL_LOG': 'Edit call log',
  'android.permission.ADD_VOICEMAIL': 'Add voicemail',
  'android.permission.ANSWER_PHONE_CALLS': 'Answer calls',
  'android.permission.READ_SMS': 'Read SMS',
  'android.permission.RECEIVE_SMS': 'Receive SMS',
  'android.permission.SEND_SMS': 'Send SMS',
  'android.permission.RECEIVE_WAP_PUSH': 'Receive WAP push',
  'android.permission.RECEIVE_MMS': 'Receive MMS',
  'android.permission.READ_EXTERNAL_STORAGE': 'Read files and media',
  'android.permission.WRITE_EXTERNAL_STORAGE': 'Edit files and media',
  'android.permission.READ_MEDIA_IMAGES': 'Photos and images',
  'android.permission.READ_MEDIA_VIDEO': 'Videos',
  'android.permission.READ_MEDIA_AUDIO': 'Music and audio',
  'android.permission.READ_MEDIA_VISUAL_USER_SELECTED': 'Selected photos and videos',
  'android.permission.ACCESS_MEDIA_LOCATION': 'Photo location',
  'android.permission.ACTIVITY_RECOGNITION': 'Physical activity',
  'android.permission.BODY_SENSORS': 'Body sensors',
  'android.permission.BODY_SENSORS_BACKGROUND': 'Background body sensors',
  'android.permission.POST_NOTIFICATIONS': 'Notifications',
  'android.permission.BLUETOOTH_SCAN': 'Find nearby devices',
  'android.permission.BLUETOOTH_CONNECT': 'Connect nearby devices',
  'android.permission.BLUETOOTH_ADVERTISE': 'Advertise nearby devices',
  'android.permission.NEARBY_WIFI_DEVICES': 'Nearby Wi-Fi devices',
};

const declared = (requestedPermissions: string | null | undefined): string[] =>
  typeof requestedPermissions === 'string'
    ? requestedPermissions.split(',').map((permission) => permission.trim()).filter((permission) => permission in MANAGED_APP_PERMISSION_LABELS)
    : [];

/**
 * Permission controls inferred from a locally stored APK, plus an existing
 * rule so an administrator can always remove a previously saved override.
 */
export function manageableAppPermissions(
  requestedPermissions: string | null | undefined,
  configuredPermissions: readonly string[],
): string[] {
  return [...new Set([...declared(requestedPermissions), ...configuredPermissions])];
}

// Some permissions appear in runtime reports without belonging to the APK configuration editor's list.
const reportedPermissionLabels: Record<string, MessageDescriptor> = defineMessages({
  'android.permission.ACCESS_LOCAL_NETWORK': {
    id: 'device.permissions.localNetwork', defaultMessage: 'Local network access',
  },
  'android.permission.INTERNET': {
    id: 'device.users.permissions.network', defaultMessage: 'Network',
  },
  'android.permission.OTHER_SENSORS': {
    id: 'device.users.permissions.otherSensors', defaultMessage: 'Sensors',
  },
});

export function managedAppPermissionLabel(permission: string): string {
  if (Object.prototype.hasOwnProperty.call(reportedPermissionLabels, permission)) {
    return String(reportedPermissionLabels[permission].defaultMessage ?? permission);
  }
  return Object.prototype.hasOwnProperty.call(MANAGED_APP_PERMISSION_LABELS, permission)
    ? MANAGED_APP_PERMISSION_LABELS[permission] : permission;
}

export function reportedAppPermissionLabel(intl: IntlShape, permission: string): string {
  return Object.prototype.hasOwnProperty.call(reportedPermissionLabels, permission)
    ? intl.formatMessage(reportedPermissionLabels[permission])
    : managedAppPermissionLabel(permission);
}
