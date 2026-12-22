import { getAndroidUserApps, type AndroidUser, type AndroidUserApp, type InstalledUserApp, type UserPermissionReport } from '../api/androidUsers';
import { SHA256_HEX } from './apps';
import { byLabel, isAgentPackage, normaliseApps } from './deviceApps';
import { validPermission } from './managedAppPermissions';

export type Report = AndroidUser & { appCount: number; appsCollectedAt: number };
export type Source = Report & { name: string; available: boolean };
export type VerifiedApp = AndroidUserApp & { signerSha256: string; versionCode: number };

const validTime = (time?: number): time is number =>
  time != null && Number.isSafeInteger(time) && time > 0 && time < 253402300800000;

export function hasAppReport(user: AndroidUser): user is Report {
  return Number.isSafeInteger(user.serialNumber) && user.serialNumber >= 0 &&
    user.appCount != null && Number.isSafeInteger(user.appCount) && user.appCount >= 0 && validTime(user.appsCollectedAt);
}

export function verifiedApp(app: AndroidUserApp): app is VerifiedApp {
  return !isAgentPackage(app.pkg) && app.versionCode != null && Number.isSafeInteger(app.versionCode) && app.versionCode >= 0 &&
    typeof app.signerSha256 === 'string' && SHA256_HEX.test(app.signerSha256);
}

export function hasInstallIdentity(app: AndroidUserApp): app is InstalledUserApp {
  return verifiedApp(app) && validTime(app.firstInstallTime);
}

export function validUserPermissionReport(r: UserPermissionReport, serial: number, app: InstalledUserApp) {
  return r.serialNumber === serial && r.packageName === app.pkg && r.versionCode === app.versionCode &&
    r.signerSha256 === app.signerSha256 && r.firstInstallTime === app.firstInstallTime &&
    validTime(r.reportedAt) && Number.isSafeInteger(r.commandId) && r.commandId > 0 &&
    typeof r.revision === 'string' && SHA256_HEX.test(r.revision) &&
    (r.readOnlyReason === undefined || typeof r.readOnlyReason === 'string' && !!r.readOnlyReason) &&
    Array.isArray(r.permissions) && r.permissions.every((p) => validPermission(p) && !!p.name &&
      typeof p.canGrant === 'boolean' && (p.rule === undefined || p.rule === 'grant' || p.rule === 'deny')) &&
    new Set(r.permissions.map((p) => p.name)).size === r.permissions.length &&
    Array.isArray(r.results) && r.results.every((entry) => typeof entry?.permission === 'string' &&
      ['applied', 'failed'].includes(entry.status) && (entry.reason === undefined || typeof entry.reason === 'string'));
}

/** Reuse the app inventory checks. Missing identity fields keep older agents' scans readable. */
export async function readUserApps(number: string, serial: number, signal: AbortSignal) {
  const answer = await getAndroidUserApps(number, serial, signal);
  if (answer?.serialNumber !== serial || !validTime(answer.collectedAt) || !Array.isArray(answer.apps)) throw new Error();
  const apps = normaliseApps(answer.apps);
  if (apps.length !== answer.apps.length || apps.some((a) => a.system)) throw new Error();
  return {
    serialNumber: serial, collectedAt: answer.collectedAt,
    apps: apps.map((app, index) => {
      const { firstInstallTime, signerSha256 } = answer.apps[index];
      return { ...app, firstInstallTime, signerSha256 };
    }).sort(byLabel),
  };
}

export function matchesApp(app: AndroidUserApp, needle: string) {
  return !needle || [app.label, app.pkg, app.versionName, app.versionCode]
    .some((value) => value != null && String(value).toLowerCase().includes(needle));
}
