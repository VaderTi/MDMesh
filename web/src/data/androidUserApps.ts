import { getAndroidUserApps, type AndroidUser, type AndroidUserApp } from '../api/androidUsers';
import { SHA256_HEX } from './apps';
import { byLabel, isAgentPackage, normaliseApps } from './deviceApps';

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

export function uninstallable(app: AndroidUserApp): app is VerifiedApp & { firstInstallTime: number } {
  return verifiedApp(app) && validTime(app.firstInstallTime);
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
