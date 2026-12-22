import { useState } from 'react';
import { defineMessages, FormattedMessage, useIntl, type MessageDescriptor } from 'react-intl';
import type { UserPermission, UserPermissionChange, UserPermissionReport } from '../api/androidUsers';
import type { DevicePermissionApp } from '../api/deviceAppPermissions';
import { managedAppPermissionLabel } from '../data/managedAppPermissions';
import { Badge, Button, ButtonLink, Callout, LabelledSelect, SearchInput, Select, Table, type Column } from '../ui';
import { isLocation, LocationAccess, locationMessages, locationPolicy } from './LocationAccess';
import { ambiguousPolicy, permissionAccess, permissionEvidence, reportedPolicy } from './PermissionAccess';
import { ruleLabel } from './PermissionOverride';

const groups = defineMessages({
  sensors: { id: 'device.users.permissions.sensors', defaultMessage: 'Camera, microphone and sensors' },
  nearby: { id: 'device.users.permissions.nearby', defaultMessage: 'Nearby devices' },
  personal: { id: 'device.users.permissions.personal', defaultMessage: 'Contacts and calendar' },
  phone: { id: 'device.users.permissions.phone', defaultMessage: 'Phone and messages' },
  files: { id: 'device.users.permissions.files', defaultMessage: 'Files and media' },
  other: { id: 'device.users.permissions.other', defaultMessage: 'Other' },
});
const reasons: Record<string, MessageDescriptor> = defineMessages({
  blocked: { id: 'device.users.permissions.blocked', defaultMessage: 'Android or a policy blocked this change.' },
  changed: { id: 'device.users.permissions.drift', defaultMessage: 'The app or its requested permissions changed.' },
  unconfirmed: { id: 'device.users.permissions.unconfirmed', defaultMessage: 'Android did not confirm the requested state.' },
  failed: { id: 'device.users.permissions.failed', defaultMessage: 'The permission change failed.' },
});

function category(name: string) {
  if (/CAMERA|RECORD_AUDIO|SENSOR|ACTIVITY_RECOGNITION/.test(name)) return 'sensors';
  if (/NEARBY|BLUETOOTH/.test(name)) return 'nearby';
  if (/CONTACTS|CALENDAR/.test(name)) return 'personal';
  if (/PHONE|CALL|VOICEMAIL|SMS|MMS|WAP_PUSH/.test(name)) return 'phone';
  if (/STORAGE|MEDIA/.test(name)) return 'files';
  return 'other';
}

type Row = { key: string; group: string; members: UserPermission[]; title: string; location: boolean };
type Props = {
  report: UserPermissionReport; changes?: Map<string, UserPermissionChange>; editable: boolean; disabled: boolean;
  ownerPolicy?: DevicePermissionApp[];
  edit: (key: string, value?: UserPermissionChange) => void;
};

/** Search and filtering never split the location group or discard edits on other rows. */
export function UserPermissionRows({ report, ownerPolicy, changes, editable, disabled, edit }: Props) {
  const intl = useIntl();
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState('');
  const owner = report.serialNumber === 0;
  // These labels apply only to runtime permissions actually reported by this OS. The APK catalog
  // is shared with stock Android, where INTERNET is not a runtime permission.
  const reportedLabels = new Map([
    ['android.permission.INTERNET', intl.formatMessage({ id: 'device.users.permissions.network', defaultMessage: 'Network' })],
    ['android.permission.OTHER_SENSORS', intl.formatMessage({ id: 'device.users.permissions.otherSensors', defaultMessage: 'Sensors' })],
  ]);
  const locationTitle = intl.formatMessage(locationMessages.title);
  const location = report.permissions.filter((p) => isLocation(p.name));
  const rows: Row[] = report.permissions.filter((p) => !isLocation(p.name)).map((p) => ({
    key: p.name, members: [p], title: reportedLabels.get(p.name) ?? managedAppPermissionLabel(p.name), location: false,
    group: intl.formatMessage(groups[category(p.name)]),
  })).sort((a, b) => a.group.localeCompare(b.group) || a.title.localeCompare(b.title));
  if (location.length) rows.unshift({ key: 'location', group: locationTitle, members: location, title: locationTitle, location: true });
  const categories = [...new Set(rows.map((row) => row.group))];
  const needle = query.trim().toLowerCase();
  const visible = rows.filter((row) => (!filter || row.group === filter) &&
    [row.title, row.group, ...row.members.flatMap((p) => [p.name, managedAppPermissionLabel(p.name)])]
      .some((value) => value.toLowerCase().includes(needle)));
  const atLimit = changes?.size === 32;
  const hidden = (changes?.size ?? 0) - visible.filter((row) => changes?.has(row.key)).length;
  const configured = owner && report.permissions.some((p) => p.configured);
  const result = (row: Row) => report.results.find((r) => r.permission === row.key);
  const columns: Column<Row>[] = [
    { key: 'name', header: intl.formatMessage({ id: 'device.permissions.permission', defaultMessage: 'Runtime permission' }),
      className: 'v2-device-permission-name', cell: (row) => {
        const outcome = result(row);
        return <>
          {row.title}
          {row.members.map((p) => <div key={p.name} className="v2-device-meta">
            {row.title !== p.name && <bdi>{p.name}</bdi>}
            {p.implicit && <> · <FormattedMessage id="device.users.permissions.implicit" defaultMessage="Added by Android" /></>}
          </div>)}
          {outcome?.status === 'applied' ? <Badge tone="ok"><FormattedMessage id="device.users.permissions.applied" defaultMessage="Applied" /></Badge>
            : outcome ? <Callout tone="alert">{intl.formatMessage(reasons[outcome.reason ?? ''] ?? reasons.failed)}</Callout> : null}
        </>;
      } },
    { key: 'access', header: intl.formatMessage({ id: 'device.permissions.access', defaultMessage: 'Current access' }),
      className: 'v2-device-apps__name', cell: ({ members, location }) => <>
        {permissionAccess(intl, members[0], location ? members : undefined)}
        {members.map((p) => <div key={p.name} className="v2-device-meta">
          {location && <>{managedAppPermissionLabel(p.name)} · </>}
          <FormattedMessage id="device.users.permissions.flag" defaultMessage="Grant flag · {flag, select, true {yes} false {no} other {unknown}}"
            values={{ flag: String(p.granted) }} />
          {p.appOp && <> · <FormattedMessage id="device.users.permissions.appOp" defaultMessage="AppOps · {mode}" values={{ mode: p.appOp }} /></>}
        </div>)}
      </> },
    { key: 'admin', header: intl.formatMessage({ id: 'device.users.permissions.policy', defaultMessage: 'Admin policy (DPM)' }),
      className: 'v2-device-apps__name', cell: ({ members, location }) => <>
        {members.map((p) => <div key={p.name}>
          {location && <>{managedAppPermissionLabel(p.name)} · </>}{ruleLabel(intl, reportedPolicy(p))}
          {permissionEvidence(intl, p, undefined, (p.configured || p.origin === 'configuration') && ownerPolicy?.some(a => a.overrides[p.name])
            ? intl.formatMessage({ id: 'device.permissions.device', defaultMessage: 'This device' }) : undefined)}
          {p.rule && <div className="v2-device-meta">
            <FormattedMessage id="device.users.permissions.rule" defaultMessage="User rule · {state}" values={{ state: ruleLabel(intl, p.rule) }} />
          </div>}
          {!p.canGrant && <div className="v2-device-meta"><FormattedMessage id="device.users.permissions.noGrant"
            defaultMessage="Android does not allow this admin to grant access." /></div>}
        </div>)}
      </> },
  ];
  if (editable) columns.push({
    key: 'edit', header: owner
      ? intl.formatMessage({ id: 'device.users.permissions.once', defaultMessage: 'One-time change' })
      : intl.formatMessage({ id: 'device.users.permissions.saved', defaultMessage: 'User rule' }),
    cell: ({ key, members, location }) => {
      if (members.some((p) => p.configured || p.origin === 'configuration')) return <FormattedMessage id="device.users.permissions.managed" defaultMessage="Managed in Permissions" />;
      if (members.some((p) => p.policy === 'unknown')) return <FormattedMessage id="device.users.permissions.unknown" defaultMessage="Scan again to check the policy." />;
      const change = changes?.get(key);
      const locked = disabled || (atLimit && !change);
      const state = (p: UserPermission) => owner ? p.policy : (p.rule ?? 'default');
      // When DPM and the saved rule disagree, choosing even the saved value is an intentional repair.
      const ambiguous = members.some(ambiguousPolicy);
      const drift = members.some((p) => state(p) !== p.policy);
      const explicit = ambiguous || drift;
      const first = members[0];
      const names = members.map((p) => p.name);
      const policy = locationPolicy(names, (name) => state(members.find((p) => p.name === name)!));
      return <div className="v2-device-permission-edit">
        {location ? <LocationAccess names={names} label={report.packageName} disabled={locked} unchanged={explicit && !change}
          canGrant={(name) => members.some((p) => p.name === name && p.canGrant)}
          value={change && 'locationMode' in change ? { mode: change.locationMode, precise: change.precise } : policy}
          onChange={(choice) => edit(key, !explicit && choice.mode === policy.mode && choice.precise === policy.precise
            ? undefined : { locationMode: choice.mode, precise: choice.precise, permissions: names })} />
          : <Select size="sm" aria-label={first.name} disabled={locked}
            value={change && 'state' in change ? change.state : explicit ? 'unchanged' : state(first)}
            onChange={(e) => {
              const next = e.target.value;
              if (next === 'default' || next === 'deny' || next === 'grant' && first.canGrant) {
                edit(key, !explicit && next === state(first) ? undefined : { permission: key, state: next });
              }
            }}>
            {explicit && !change && <option value="unchanged" disabled>{intl.formatMessage(locationMessages.unchanged)}</option>}
            <option value="default">{ruleLabel(intl)}</option>
            <option value="grant" disabled={!first.canGrant}>{ruleLabel(intl, 'grant')}</option>
            <option value="deny">{ruleLabel(intl, 'deny')}</option>
          </Select>}
        {drift && !ambiguous && !change && <div className="v2-device-meta"><FormattedMessage id="device.users.permissions.mismatch"
          defaultMessage="The admin policy differs from the saved rule. Select a value to reapply or release it." /></div>}
        {change && <Button variant="ghost" size="sm" disabled={disabled} onClick={() => edit(key)}>
          <FormattedMessage id="device.permissions.undo" defaultMessage="Undo" />
        </Button>}
      </div>;
    },
  });

  if (!rows.length) return <Callout><FormattedMessage id="device.permissions.none" defaultMessage="None requested" /></Callout>;
  return <>
    {editable && <Callout>
      {owner ? <FormattedMessage id="device.users.permissions.owner"
        defaultMessage="Owner changes apply once. Configured permissions can only be edited on the Permissions tab." />
        : <FormattedMessage id="device.users.permissions.secondary"
          defaultMessage="Grant and Deny save rules for this user. The agent reapplies them. Default removes the rule." />}
      {' '}<FormattedMessage id="device.users.permissions.default" defaultMessage="Default releases admin control and may leave access unchanged. Use Deny to block access." />
    </Callout>}
    {atLimit && <Callout tone="warn"><FormattedMessage id="device.users.permissions.limit"
      defaultMessage="Apply or discard these 32 changes before adding more." /></Callout>}
    {!!changes?.size && <Callout tone="warn"><FormattedMessage id="device.users.permissions.effects"
      defaultMessage="Android can lock the entire permission group. Revoking access can restart the app." /></Callout>}
    {hidden > 0 && <Callout tone="warn"><FormattedMessage id="device.users.permissions.hidden"
      defaultMessage="Applying will include {count, plural, one {# change hidden by the filter} other {# changes hidden by the filter}}."
      values={{ count: hidden }} /></Callout>}
    <div className="v2-device-apps__tools">
      <SearchInput className="v2-device-apps__search" value={query} onChange={setQuery}
        aria-label={intl.formatMessage({ id: 'device.permissions.search', defaultMessage: 'Search permissions' })}
        placeholder={intl.formatMessage({ id: 'device.users.permissions.search', defaultMessage: 'Permission name or group' })} />
      <LabelledSelect label={intl.formatMessage({ id: 'device.users.permissions.group', defaultMessage: 'Group' })}
        value={filter} onChange={(e) => setFilter(e.target.value)}>
        <option value="">{intl.formatMessage({ id: 'device.users.permissions.all', defaultMessage: 'All groups' })}</option>
        {categories.map((group) => <option key={group} value={group}>{group}</option>)}
      </LabelledSelect>
      {configured && <ButtonLink size="sm" to="?tab=apps&view=permissions&user=0" onClick={(e) => { if (changes?.size) e.preventDefault(); }}
        aria-disabled={!!changes?.size}><FormattedMessage id="device.users.permissions.openOwner" defaultMessage="Open Permissions" /></ButtonLink>}
    </div>
    <Table columns={columns} rows={visible} rowKey={(row) => row.key} minWidth={editable ? 710 : 520}
      aria-label={intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' })}
      empty={<FormattedMessage id="device.permissions.noMatch" defaultMessage="No matching apps or permissions" />} />
  </>;
}
