import type { IntlShape } from 'react-intl';
import type { ConfigApp, Configuration } from '../../api/configurations';
import { CONFIG_FIELDS, DEFAULT_SEGMENTS, WIFI_RADIO_MESSAGES, configFieldLabel, type FieldDef } from '../../data/configFields';
import { wifiRadioMode } from '../../data/configurationRules';
import { managedAppPermissionLabel } from '../../data/managedAppPermissions';
import { ruleLabel } from '../PermissionOverride';
import { appActionLabel, type AppTarget } from './AssignedApps';
import { actionOf, appLabel, installs, type PackagePermission } from './assignmentRules';
import { flagPresentation } from './controls';

export type EditTarget = { key: string; app?: AppTarget };
type Change = { label: string; change: string; target: EditTarget; outcome?: string };
export type ChangeGroup = { title: string; changes: Change[] };

/** Match the control labels, particularly for policies whose true value means Block. */
function valueLabel(field: FieldDef, config: Configuration, intl: IntlShape) {
  const value = config[field.key];
  if (field.key === 'wifiRadio') return intl.formatMessage(WIFI_RADIO_MESSAGES[wifiRadioMode(config)]);
  if (field.key === 'locationIntervalMinutes' && !value) return '0';
  switch (field.type) {
    case 'app': {
      const app = config.applications?.find((a) => a.usedVersionId === value);
      return value == null ? '—' : app ? appLabel(app) : `#${value}`;
    }
    case 'tri':
      return (field.segments ?? DEFAULT_SEGMENTS).find((s) => s.value === (value ?? null))?.label ?? '—';
    case 'flag':
    case 'switch': {
      const ui = flagPresentation(field);
      return ui === 'toggle' ? intl.formatMessage(value === true ? WIFI_RADIO_MESSAGES.on : WIFI_RADIO_MESSAGES.off) : ui.labels[value === true ? 0 : 1];
    }
    case 'enum':
      return field.options?.find((o) => o.value === (value ?? field.unsetAs))?.label ?? '—';
    default:
      return value == null || value === '' ? '—' : String(value);
  }
}

function background(config: Configuration) {
  if (!config.backgroundImageFileId) return '—';
  return `#${config.backgroundImageFileId} · ${config.backgroundImageFit ?? 'fill'} · ${config.backgroundImageFocalX ?? 0.5}, ${config.backgroundImageFocalY ?? 0.5}`;
}

/** Review contains only display text. Never retain credentials, arbitrary QR payloads or URLs here. */
export function reviewGroups(before: Configuration, after: Configuration, keys: Set<string>, permissions: PackagePermission[], intl: IntlShape): ChangeGroup[] {
  const groups = new Map<string, Change[]>();
  const add = (title: string, entry: Change) => {
    if (!groups.has(title)) groups.set(title, []);
    groups.get(title)!.push(entry);
  };
  const diff = (from: string, to: string) => `${from} → ${to}`;
  const appField = (app: string, field: string) => intl.formatMessage(
    { id: 'configuration.review.appField', defaultMessage: '{app} · {field}' }, { app, field },
  );
  for (const field of CONFIG_FIELDS) {
    const { key, group } = field;
    if (!keys.has(key)) continue;
    const privateValue = field.type === 'password' || ['qrParameters', 'adminExtras', 'newServerUrl', 'backgroundImageUrl'].includes(key);
    add(group, {
      label: configFieldLabel(field, intl), target: { key },
      change: privateValue ? intl.formatMessage({ id: 'configuration.review.private', defaultMessage: 'Value changed' })
        : diff(valueLabel(field, before, intl), valueLabel(field, after, intl)),
    });
  }
  if (keys.has('backgroundImageFileId')) add(intl.formatMessage({ id: 'configuration.review.appearance', defaultMessage: 'Kiosk appearance' }), {
    label: intl.formatMessage({ id: 'configuration.review.background', defaultMessage: 'Background image' }),
    target: { key: 'backgroundImage' }, change: diff(background(before), background(after)),
  });
  if (keys.has('applications')) {
    const previous = new Map(before.applications?.map((app) => [app.id, app]));
    const next = new Map(after.applications?.map((app) => [app.id, app]));
    const action = (app?: ConfigApp) => app ? appActionLabel(intl, actionOf(app)) :
      intl.formatMessage({ id: 'configuration.review.unlisted', defaultMessage: 'Not listed' });
    const visibility = (app: ConfigApp) => intl.formatMessage(app.showIcon === false ? WIFI_RADIO_MESSAGES.off : WIFI_RADIO_MESSAGES.on);
    for (const id of new Set([...previous.keys(), ...next.keys()])) {
      const from = previous.get(id);
      const to = next.get(id);
      const label = appLabel(to ?? from!);
      if (action(from) !== action(to)) add('Apps', {
        label, target: { key: 'applications', app: { id } }, change: diff(action(from), action(to)),
      });
      if (from && to && from.usedVersionId !== to.usedVersionId) add('Apps', {
        label, target: { key: 'applications', app: { id } }, change: diff(appLabel(from), appLabel(to)),
      });
      if (from && to && visibility(from) !== visibility(to)) add('Apps', {
        label: appField(label, intl.formatMessage({ id: 'configEditor.apps.kioskColumn', defaultMessage: 'Show in kiosk' })),
        target: { key: 'applications', app: { id, kiosk: installs(to) } }, change: diff(visibility(from), visibility(to)),
      });
    }
  }
  for (const { permission, rows, effective } of permissions) {
    for (const { app, before: from, after: to } of rows) {
      if (from === to) continue;
      add('Apps', {
        label: appField(appLabel(app), managedAppPermissionLabel(permission)),
        target: { key: 'managedAppPermissions', app: { id: app.id, permission } },
        change: diff(ruleLabel(intl, from), to ? ruleLabel(intl, to) : intl.formatMessage({ id: 'configuration.review.ruleRemoved', defaultMessage: 'Rule removed' })),
        outcome: intl.formatMessage({ id: 'configuration.review.packageRule', defaultMessage: 'Package rule after saving · {state}' }, { state: ruleLabel(intl, effective) }),
      });
    }
  }
  return Array.from(groups, ([title, changes]) => ({ title, changes }));
}
