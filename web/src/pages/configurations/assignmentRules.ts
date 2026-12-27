import type { ConfigApp, Configuration } from '../../api/configurations';

/** Older rows can have only the remove flag. Once an action is present it wins, as on save. */
export const actionOf = (app: ConfigApp) => app.action ?? (app.remove ? 2 : 1);
export const installs = (app: ConfigApp) => actionOf(app) === 1;
export const canBeMain = (app: ConfigApp) => installs(app) && app.showIcon !== false;
type AppIdentity = Pick<ConfigApp, 'id' | 'name' | 'version' | 'pkg'>;
export const appLabel = (app: AppIdentity) =>
  [app.name, app.version, app.pkg].filter(Boolean).join(' · ') || `#${app.id}`;

/** Match against the whole list so filtering never changes the name of an action. */
export function repeatedApps(apps: AppIdentity[]) {
  const counts = new Map<string, number>();
  const keys = (a: AppIdentity) => [a.name && `name:${a.name}`, a.pkg && `pkg:${a.pkg}`, appLabel(a)];
  for (const app of apps) for (const key of keys(app)) if (key) counts.set(key, (counts.get(key) ?? 0) + 1);
  const repeated = new Map<number, string>();
  for (const app of apps) {
    if (!keys(app).some((key) => key && counts.get(key)! > 1)) continue;
    const label = appLabel(app);
    repeated.set(app.id, counts.get(label)! > 1 ? `${label} · #${app.id}` : label);
  }
  return repeated;
}

type Rule = { applicationId: number; permission: string; state: string };
export const permissionRules = (config: Configuration): Rule[] =>
  Array.isArray(config.managedAppPermissions) ? config.managedAppPermissions : [];

/**
 * Keep the operator's last choices in the editable draft. Only the preview and the save omit
 * inactive rules and an unavailable main app. An unrelated edit must preserve an unknown main id.
 */
export function activeAppSettings(before: Configuration, draft: Configuration): Configuration {
  const apps = draft.applications ?? [];
  const installed = new Set(apps.filter(installs).map((app) => app.id));
  const main = draft.mainAppId;
  const clearMain = main != null && !apps.some((a) => a.usedVersionId === main && canBeMain(a)) &&
    (main !== before.mainAppId || before.applications?.some((a) => a.usedVersionId === main && canBeMain(a)));
  return {
    ...draft,
    mainAppId: clearMain ? null : main,
    managedAppPermissions: Array.isArray(draft.managedAppPermissions)
      ? permissionRules(draft).filter((r) => installed.has(r.applicationId))
      : draft.managedAppPermissions,
  };
}

export type PackagePermission = {
  pkg: string;
  permission: string;
  rows: { app: ConfigApp; before?: string; after?: string }[];
  conflict: boolean;
  effective?: string;
};

/** The agent receives one decision per package and permission, even across library versions. */
export function packagePermissions(before: Configuration, after: Configuration) {
  const groups = new Map<string, PackagePermission>();
  const inactive: Rule[] = [];
  const collect = (config: Configuration, side: 'before' | 'after') => {
    const installed = new Map(config.applications?.filter(installs).map((app) => [app.id, app]));
    for (const rule of permissionRules(config)) {
      const { applicationId, permission, state } = rule;
      const app = installed.get(applicationId);
      if (!app) {
        // A library edit can deactivate an assignment without deleting its stored permissions.
        if (side === 'before') inactive.push(rule);
        continue;
      }
      const pkg = app.pkg?.trim() || `#${app.id}`;
      const key = `${pkg}/${permission}`;
      let group = groups.get(key);
      if (!group) {
        group = { pkg, permission, rows: [], conflict: false };
        groups.set(key, group);
      }
      let row = group.rows.find((entry) => entry.app.id === applicationId);
      if (!row) {
        row = { app };
        group.rows.push(row);
      }
      row[side] = state;
      if (side === 'after') {
        row.app = app;
        if (group.effective && group.effective !== state) group.conflict = true;
        group.effective = state;
      }
    }
  };
  collect(before, 'before');
  collect(after, 'after');
  const active = [...groups.values()];
  const ruleKey = (r: Rule) => `${r.applicationId}/${r.permission}`;
  const kept = new Set(permissionRules(after).map(ruleKey));
  return {
    changes: active.filter((p) => p.rows.some((r) => r.before !== r.after)),
    conflicts: active.filter((p) => p.conflict),
    cleanup: inactive.filter((r) => !kept.has(ruleKey(r))),
  };
}
