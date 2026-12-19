import { useIntl, type IntlShape } from 'react-intl';
import type { DeviceAppPermissions, DevicePermissionApp, DevicePermissionChange } from '../api/deviceAppPermissions';
import { Button, Select } from '../ui';
import { isLocation, LocationAccess, locationMessages, locationPolicy, locationSummary } from './LocationAccess';

type Rules = DevicePermissionApp['overrides'];

export function policyLabel(intl: IntlShape, names: string[], rules: Rules) {
  if (!names.length) return '—';
  if (isLocation(names[0])) return locationSummary(intl, locationPolicy(names, name => rules[name] ?? 'default'));
  switch (rules[names[0]]) {
    case 'grant': return intl.formatMessage({ id: 'device.permissions.grant', defaultMessage: 'Grant' });
    case 'deny': return intl.formatMessage({ id: 'device.permissions.deny', defaultMessage: 'Deny' });
    default: return intl.formatMessage({ id: 'device.permissions.standard', defaultMessage: 'Default' });
  }
}

type Props = {
  app: DevicePermissionApp;
  policy: DeviceAppPermissions;
  names: string[];
  canEdit: boolean;
  saving: boolean;
  draft?: DevicePermissionChange;
  select: (draft?: DevicePermissionChange) => void;
  save: (draft: DevicePermissionChange) => void;
};

export function PermissionOverride({ app, policy, names, canEdit, saving, draft, select, save }: Props) {
  const intl = useIntl();
  const { applicationId, packageName, overrides } = app;
  const { version } = policy;
  const target = { version, applicationId, packageName };
  const location = isLocation(names[0]);
  const hasOverride = location ? Object.keys(overrides).some(isLocation) : !!overrides[names[0]];
  const inherit = intl.formatMessage(locationMessages.inherit);
  const saved = hasOverride ? policyLabel(intl, names, overrides) : inherit;
  if (!canEdit || !policy.canEdit) return saved;
  const resetOnly = !policy.supported || app.conflict || app.inactive || !names.some(n => app.requestedPermissions.includes(n));
  if (resetOnly && !hasOverride) return saved;
  const selected = draft?.version === version && draft.applicationId === applicationId && draft.packageName === packageName &&
    ('locationMode' in draft ? location : draft.permission === names[0]) ? draft : undefined;
  const reset: DevicePermissionChange = location ? { ...target, locationMode: 'inherit', precise: false }
    : { ...target, permission: names[0], state: 'inherit' };
  const mode = locationPolicy(names, name => overrides[name] ?? 'default');
  const current = selected && 'locationMode' in selected
    ? { mode: selected.locationMode === 'inherit' ? 'default' as const : selected.locationMode, precise: selected.precise } : mode;

  return <div className="v2-device-permission-edit">
    {resetOnly ? <>
      {saved}
      <Button size="sm" disabled={saving} onClick={() => save(reset)}>{inherit}</Button>
    </> : location ? (
      <LocationAccess inherit names={names} label={packageName} value={current} disabled={saving}
        onChange={choice => select(choice.mode === mode.mode && choice.precise === mode.precise
          ? undefined : choice.mode === 'default' ? reset : { ...target, locationMode: choice.mode, precise: choice.precise })} />
    ) : (
      <Select size="sm" aria-label={packageName + ' ' + names[0]} disabled={saving}
        value={selected && 'state' in selected ? selected.state : overrides[names[0]] ?? 'inherit'}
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
    {selected && !resetOnly && <Button variant="primary" size="sm" pending={saving} onClick={() => save(selected)}>
      {intl.formatMessage({ id: 'device.permissions.save', defaultMessage: 'Save' })}
    </Button>}
  </div>;
}
