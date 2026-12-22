import { useIntl, type IntlShape } from 'react-intl';
import type { DeviceAppPermissions, DevicePermissionApp, DevicePermissionChange } from '../api/deviceAppPermissions';
import { managedAppPermissionLabel } from '../data/managedAppPermissions';
import { Button, Select } from '../ui';
import { isLocation, LocationAccess, locationMessages, locationPolicy, locationSummary } from './LocationAccess';

type Rules = DevicePermissionApp['overrides'];

export function policyLabel(intl: IntlShape, names: string[], rules: Rules) {
  if (!names.length) return '—';
  if (!isLocation(names[0])) return ruleLabel(intl, rules[names[0]]);
  const location = locationPolicy(names, name => rules[name] ?? 'default');
  if (location.mode !== 'mixed') return locationSummary(intl, location);
  return names.map(name => <div key={name}>{managedAppPermissionLabel(name)} · {ruleLabel(intl, rules[name])}</div>);
}

export function ruleLabel(intl: IntlShape, rule?: string) {
  switch (rule) {
    case 'grant': return intl.formatMessage({ id: 'device.permissions.grant', defaultMessage: 'Grant' });
    case 'deny': return intl.formatMessage({ id: 'device.permissions.deny', defaultMessage: 'Deny' });
    case 'unknown': return intl.formatMessage({ id: 'device.permissions.unknown', defaultMessage: 'Unknown' });
    default: return intl.formatMessage({ id: 'device.permissions.standard', defaultMessage: 'Default' });
  }
}

type Props = {
  app: DevicePermissionApp;
  policy: DeviceAppPermissions;
  names: string[];
  canEdit: boolean;
  disabled: boolean;
  draft?: DevicePermissionChange;
  select: (draft?: DevicePermissionChange) => void;
};

export function PermissionOverride({ app, policy, names, canEdit, disabled, draft, select }: Props) {
  const intl = useIntl();
  const { applicationId, packageName, overrides } = app;
  const target = { applicationId, packageName };
  const location = isLocation(names[0]);
  const hasOverride = location ? Object.keys(overrides).some(isLocation) : !!overrides[names[0]];
  const inherit = intl.formatMessage(locationMessages.inherit);
  const saved = hasOverride ? policyLabel(intl, names, overrides) : inherit;
  if (!canEdit || !policy.canEdit) return saved;
  const resetOnly = !policy.supported || app.conflict || app.inactive || !names.some(n => app.requestedPermissions.includes(n));
  if (resetOnly && !hasOverride) return saved;
  const reset: DevicePermissionChange = location ? { ...target, locationMode: 'inherit', precise: false }
    : { ...target, permission: names[0], state: 'inherit' };
  const mode = locationPolicy(names, name => overrides[name] ?? 'default');
  const current = draft && 'locationMode' in draft
    ? { mode: draft.locationMode === 'inherit' ? 'default' as const : draft.locationMode, precise: draft.precise } : mode;

  return <div className="v2-device-permission-edit">
    {resetOnly ? <>
      {draft ? inherit : saved}
      {!draft && <Button size="sm" disabled={disabled} onClick={() => select(reset)}>{inherit}</Button>}
    </> : location ? (
      <LocationAccess inherit names={names} label={packageName} value={current} disabled={disabled} grantDisabled={app.locationGrantNeedsScan}
        onChange={choice => select(choice.mode === mode.mode && choice.precise === mode.precise
          ? undefined : choice.mode === 'default' ? reset : { ...target, locationMode: choice.mode, precise: choice.precise })} />
    ) : (
      <Select size="sm" aria-label={packageName + ' ' + names[0]} disabled={disabled}
        value={draft && 'state' in draft ? draft.state : overrides[names[0]] ?? 'inherit'}
        onChange={e => {
          const state = e.target.value;
          if (state === 'grant' || state === 'deny' || state === 'inherit') {
            select(state === (overrides[names[0]] ?? 'inherit') ? undefined : { ...target, permission: names[0], state });
          }
        }}>
        <option value="inherit">{inherit}</option>
        <option value="grant">{intl.formatMessage({ id: 'device.permissions.grant', defaultMessage: 'Grant' })}</option>
        <option value="deny">{intl.formatMessage({ id: 'device.permissions.deny', defaultMessage: 'Deny' })}</option>
      </Select>
    )}
    {location && !resetOnly && app.locationGrantNeedsScan && <span className="v2-device-meta">
      {intl.formatMessage({ id: 'device.permissions.verifyLocation', defaultMessage: 'Before granting location access, check the installed app version, update the agent and scan again.' })}
    </span>}
    {draft && (resetOnly || (location && (app.locationGrantNeedsScan || mode.mode === 'mixed'))) &&
      <Button size="sm" disabled={disabled} onClick={() => select(undefined)}>
        {intl.formatMessage({ id: 'device.permissions.undo', defaultMessage: 'Undo' })}
      </Button>}
    {draft && <span className="v2-device-meta">{intl.formatMessage({ id: 'device.permissions.unsaved', defaultMessage: 'Unsaved' })}</span>}
  </div>;
}
