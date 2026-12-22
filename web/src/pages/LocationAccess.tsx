import { defineMessages, useIntl, type IntlShape } from 'react-intl';
import { Select, Toggle } from '../ui';
import './LocationAccess.css';

export const coarse = 'android.permission.ACCESS_COARSE_LOCATION';
export const fine = 'android.permission.ACCESS_FINE_LOCATION';
export const background = 'android.permission.ACCESS_BACKGROUND_LOCATION';
export const isLocation = (name: string) => [coarse, fine, background].includes(name);

export const locationMessages = defineMessages({
  title: { id: 'device.locationAccess.title', defaultMessage: 'Location' },
  default: { id: 'device.locationAccess.default', defaultMessage: 'Default' },
  inherit: { id: 'device.permissions.inherit', defaultMessage: 'Inherit' },
  deny: { id: 'device.locationAccess.deny', defaultMessage: 'Don’t allow' },
  foreground: { id: 'device.locationAccess.foreground', defaultMessage: 'While using the app' },
  always: { id: 'device.locationAccess.always', defaultMessage: 'Allow all the time' },
  precise: { id: 'device.locationAccess.precise', defaultMessage: 'Precise location' },
  approximate: { id: 'device.locationAccess.approximate', defaultMessage: 'Approximate location' },
  mixed: { id: 'device.locationAccess.mixed', defaultMessage: 'Custom settings' },
  unchanged: { id: 'device.locationAccess.unchanged', defaultMessage: 'No change' },
  update: { id: 'device.locationAccess.update', defaultMessage: 'Update the agent and scan again' },
  denied: { id: 'device.locationAccess.denied', defaultMessage: 'Access denied' },
  unknown: { id: 'device.locationAccess.unknown', defaultMessage: 'Unknown' },
});

type Mode = 'default' | 'deny' | 'foreground' | 'always';
export type Access = { mode: Mode | 'mixed' | 'unknown'; precise: boolean };
export type Choice = Access & { mode: Mode };
const allowed = (mode: Access['mode']) => mode === 'foreground' || mode === 'always';

export function locationState(name: string, choice: Choice) {
  if (!allowed(choice.mode)) return choice.mode;
  if (name === background && choice.mode !== 'always') return 'deny';
  if (name === fine && !choice.precise) return 'deny';
  return 'grant';
}

// Preserve legacy combinations until an operator explicitly chooses a replacement.
export function locationPolicy(names: string[], state: (name: string) => string): Access {
  const precise = names.includes(fine) && state(fine) === 'grant';
  if (names.some(name => state(name) === 'unknown')) return { mode: 'unknown', precise };
  for (const mode of ['default', 'deny', 'foreground', 'always'] as const) {
    if (allowed(mode) && !names.includes(coarse) && !precise) continue;
    if (names.every(name => state(name) === locationState(name, { mode, precise }))) return { mode, precise };
  }
  return { mode: 'mixed', precise };
}

export function locationSummary(intl: IntlShape, access: Access, actual = false) {
  const mode = intl.formatMessage(locationMessages[actual && access.mode === 'deny' ? 'denied' : access.mode]);
  return allowed(access.mode)
    ? [mode, intl.formatMessage(access.precise ? locationMessages.precise : locationMessages.approximate)].join(' · ')
    : mode;
}

export function LocationAccess({ names, value, disabled, onChange, label, inherit = false, grantDisabled = false,
  canGrant = () => true, unchanged = false }: {
  names: string[];
  value: Access;
  disabled: boolean;
  grantDisabled?: boolean;
  canGrant?: (name: string) => boolean;
  unchanged?: boolean;
  onChange: (choice: Choice) => void;
  label?: string;
  /** The device editor removes an override to follow the configuration. */
  inherit?: boolean;
}) {
  const intl = useIntl();
  const canAllow = names.includes(coarse) || names.includes(fine);
  const both = names.includes(coarse) && names.includes(fine);
  const noForeground = grantDisabled || !canGrant(names.includes(coarse) ? coarse : fine);
  const precision = intl.formatMessage(locationMessages.precise);
  const named = (text: string) => label ? label + ' · ' + text : text;
  const reset = inherit ? 'inherit' : 'default';
  return <div className="v2-location-access">
    <Select size="sm" aria-label={named(intl.formatMessage(locationMessages.title))}
      value={unchanged ? 'unchanged' : value.mode === 'default' ? reset : value.mode}
      disabled={disabled} onChange={e => {
        const mode = e.target.value === reset ? 'default' : e.target.value as Mode;
        onChange({ mode, precise: allowed(mode) && names.includes(fine) && canGrant(fine) && (!both || value.precise) });
      }}>
      {unchanged ? <option disabled value="unchanged">{intl.formatMessage(locationMessages.unchanged)}</option>
        : value.mode === 'mixed' && <option disabled value="mixed">{intl.formatMessage(locationMessages.mixed)}</option>}
      {canAllow && names.includes(background) && <option value="always" disabled={noForeground || !canGrant(background)}>{intl.formatMessage(locationMessages.always)}</option>}
      {canAllow && <option value="foreground" disabled={noForeground}>{intl.formatMessage(locationMessages.foreground)}</option>}
      <option value="deny" disabled={!names.length}>{intl.formatMessage(locationMessages.deny)}</option>
      <option value={reset}>{intl.formatMessage(locationMessages[reset])}</option>
    </Select>
    {both && <div className="v2-location-access__precision">
      <span>{precision}</span>
      <Toggle aria-label={named(precision)} showState={false} checked={allowed(value.mode) && value.precise}
        disabled={disabled || unchanged || noForeground || !allowed(value.mode) || (!canGrant(fine) && !value.precise) ||
          (value.mode === 'always' && !canGrant(background))}
        onChange={precise => onChange({ mode: value.mode as Mode, precise })} />
    </div>}
  </div>;
}
