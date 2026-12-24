import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { Link } from 'react-router';
import { searchDevices, type DeviceView } from '../api/devices';
import { listGroups } from '../api/users';
import { wireGuard, wireGuardError, type TunnelAction, type WireGuardAssignment, type WireGuardProfile } from '../api/wireGuard';
import { CORE_ACTION_ACCESS } from '../ext/core/access';
import { usePermission } from '../ext/permissions';
import { paths } from '../routes';
import { Button, Card, CardHeader, Checkbox, CopyField, EmptyState, ErrorState, Field, IconPlus, Input,
  LabelledSelect, PageHeader, SearchInput, Select, SkeletonRows, Textarea } from '../ui';
import { WireGuardProfileEditor } from './WireGuardProfileEditor';
import { useWireGuardText, type WireGuardTextKey } from './wireGuardText';
import './WireGuardPage.css';

const tunnelActions: TunnelAction[] = ['apply', 'lock', 'unlock', 'up', 'down', 'remove', 'status'];
const MIKROTIK_INTERFACE_PLACEHOLDER = 'YOUR_WIREGUARD_INTERFACE';

const pending = (row: WireGuardAssignment) => row.commandStatus === 'pending' || row.commandStatus === 'delivered';

function status(row: WireGuardAssignment): WireGuardTextKey {
  if (pending(row)) return 'pendingState';
  if (!row.reportedAt) return row.commandStatus ? 'unconfirmedState' : 'unappliedState';
  return row.active ? 'up' : 'down';
}

function actionDisabled(row: WireGuardAssignment, action: TunnelAction, rows: WireGuardAssignment[]): WireGuardTextKey | undefined {
  if (rows.some((other) => other.deviceNumber === row.deviceNumber && pending(other))) return 'commandPending';
  if ((action === 'down' || action === 'remove') && row.locked) return 'unlockFirst';
  if (action === 'lock' && (row.locked || !row.active)) return 'upAndUnlocked';
  if (action === 'unlock' && !row.locked) return 'alreadyUnlocked';
  if ((action === 'up' || action === 'apply')
    && rows.some((other) => other.id !== row.id && other.deviceNumber === row.deviceNumber && (other.active || other.wantedUp || other.locked))) {
    return 'activateConflict';
  }
  return undefined;
}

function downloadProfile(profile: WireGuardProfile, config: string) {
  const url = URL.createObjectURL(new Blob([config], { type: 'text/plain' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = `${profile.name.replace(/[^\p{L}\p{N}_.-]+/gu, '-')}.conf`;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function mikroTikPeerCommand(publicKey: string, interfaceAddresses: string): string | undefined {
  const hosts = interfaceAddresses.split(',').map((address) => address.trim().split('/', 1)[0]);
  // Only accept the characters used by the server-validated public key and address literals.
  if (!/^[A-Za-z0-9+/]{43}=$/.test(publicKey) || hosts.some((host) => !/^[0-9a-f:.]+$/i.test(host))) return;
  const allowed = [...new Set(hosts.map((host) => `${host}/${host.includes(':') ? 128 : 32}`))].join(',');
  return `/interface/wireguard/peers add interface="${MIKROTIK_INTERFACE_PLACEHOLDER}" public-key="${publicKey}" allowed-address=${allowed}`;
}

function ProfilePublicKey({ publicKey, addresses }: { publicKey: string; addresses: string }) {
  const t = useWireGuardText();
  const command = mikroTikPeerCommand(publicKey, addresses);
  return <>
    <div>
      <span>{t('devicePublicKey')}</span>
      <CopyField value={publicKey} aria-label={t('devicePublicKey')} />
    </div>
    {command && <div>
      <CopyField value={command} aria-label={t('mikroTikCommand')} copyLabel={t('copyMikroTikCommand')} />
      <small>{t('mikroTikInterfaceHelp', { interfaceName: MIKROTIK_INTERFACE_PLACEHOLDER })}</small>
    </div>}
  </>;
}

function Assign({ profiles, fixedDevice, rows, onQueued }: {
  profiles: WireGuardProfile[]; fixedDevice?: string; rows: WireGuardAssignment[]; onQueued: (message: string) => void;
}) {
  const t = useWireGuardText();
  const [mode, setMode] = useState('device');
  const [devices, setDevices] = useState<DeviceView[]>([]);
  const [groups, setGroups] = useState<{ id: number; name: string }[]>([]);
  const [number, setNumber] = useState('');
  const [group, setGroup] = useState(0);
  const [groupDevices, setGroupDevices] = useState<string[]>([]);
  const [groupProfiles, setGroupProfiles] = useState<Record<string, string>>({});
  const [profile, setProfile] = useState('');
  const [autoStart, setAutoStart] = useState(true);
  const [timeout, setTimeout] = useState(30);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (fixedDevice) return;
    const controller = new AbortController();
    void Promise.all([searchDevices({ pageSize: 100 }, controller.signal), listGroups(controller.signal)])
      .then(([found, items]) => { setDevices(found.devices.items); setGroups(items); })
      .catch(() => undefined);
    return () => controller.abort();
  }, [fixedDevice]);

  useEffect(() => {
    if (!group || mode !== 'group') return;
    const controller = new AbortController();
    void wireGuard.group(group, controller.signal).then(setGroupDevices)
      .catch((reason) => { if (!controller.signal.aborted) setError(wireGuardError(reason, t)); });
    return () => controller.abort();
  }, [group, mode, t]);

  const device = fixedDevice ?? number.trim();
  const options = (target: string) => profiles.filter((item) =>
    !rows.some((row) => row.profileId === item.id && row.deviceNumber !== target));
  const chooseProfile = (value: string, target: string, change: (value: string) => void) => (
    <Select required value={value} onChange={(event) => change(event.target.value)}>
      <option value="">{t('selectProfile')}</option>
      {options(target).map((item) => <option key={item.id} value={item.id}>
        {item.defaultLocked ? t('lockedProfile', { name: item.name }) : item.name}
      </option>)}
    </Select>
  );

  const conflict = (target: string, chosen: string) =>
    (autoStart || profiles.find((row) => row.id === chosen)?.defaultLocked) &&
    rows.some((row) => row.deviceNumber === target && (row.active || row.wantedUp || row.locked) && row.profileId !== chosen);
  const hasConflict = mode === 'group'
    ? groupDevices.some((target) => groupProfiles[target] && conflict(target, groupProfiles[target]))
    : Boolean(device && profile && conflict(device, profile));

  async function submit(event: FormEvent) {
    event.preventDefault();
    setError('');
    setBusy(true);
    try {
      if (mode === 'group') {
        const chosen = Object.fromEntries(groupDevices.map((target) => [target, groupProfiles[target]]));
        const result = await wireGuard.applyGroup(group, chosen, autoStart, timeout);
        setError(result.filter((row) => row.error).map((row) => `${row.deviceNumber}: ${wireGuardError(row.error, t)}`).join(' '));
        onQueued(t('groupQueued', { count: result.filter((row) => row.commandId).length }));
      } else {
        await wireGuard.apply(device, profile, autoStart, timeout);
        onQueued(t('applyQueued'));
      }
    } catch (reason) {
      setError(wireGuardError(reason, t));
    } finally {
      setBusy(false);
    }
  }

  return <Card>
    <form autoComplete="off" className="wg-stack" onSubmit={(event) => { void submit(event); }}>
      <CardHeader title={t('assignTitle')} />
      {!fixedDevice && <Field label={t('target')}>
        <Select value={mode} onChange={(event) => { setMode(event.target.value); setError(''); }}>
          <option value="device">{t('device')}</option><option value="group">{t('groupTarget')}</option>
        </Select>
      </Field>}
      {mode === 'device' ? <>
        {!fixedDevice && <Field label={t('deviceNumber')}>
          <Input required list="wg-fleet-devices" value={number} onChange={(event) => { setNumber(event.target.value); setProfile(''); }} />
          <datalist id="wg-fleet-devices">{devices.map((item) => <option value={item.number} key={item.id}>{item.description}</option>)}</datalist>
        </Field>}
        <Field label={t('tunnelProfile')}>{chooseProfile(profile, device, setProfile)}</Field>
      </> : <>
        <Field label={t('group')}><Select required value={group || ''} onChange={(event) => {
          setGroup(Number(event.target.value)); setGroupDevices([]); setGroupProfiles({}); setError('');
        }}>
          <option value="">{t('chooseGroup')}</option>
          {groups.map((item) => <option value={item.id} key={item.id}>{item.name}</option>)}
        </Select></Field>
        {groupDevices.map((target) => <Field label={target} key={target}>
          {chooseProfile(groupProfiles[target] ?? '', target, (value) => setGroupProfiles((previous) => ({ ...previous, [target]: value })))}
        </Field>)}
      </>}
      <Checkbox label={t('autoStart')} checked={autoStart} onChange={(event) => setAutoStart(event.target.checked)} />
      <Field label={t('rollbackTimeout')}>
        <Input required type="number" min={5} max={120} value={timeout} onChange={(event) => setTimeout(Number(event.target.value))} />
      </Field>
      {error && <p role="alert">{error}</p>}
      {hasConflict && <p role="alert">{t('conflict')}</p>}
      <div><Button variant="primary" type="submit" pending={busy} disabled={hasConflict || mode === 'group' && !groupDevices.length}>{t('apply')}</Button></div>
    </form>
  </Card>;
}

export function WireGuardPage() {
  return <WireGuardTunnels showHeader />;
}

export function WireGuardTunnels({ device, showHeader }: { device?: string; showHeader?: boolean }) {
  const t = useWireGuardText();
  const canEdit = usePermission(CORE_ACTION_ACCESS.editDevices);
  const canProfiles = usePermission({ ...CORE_ACTION_ACCESS.editDevices, when: ({ user }) => user.allDevices });
  const canExport = usePermission({ permission: 'settings' });
  const [tunnels, setTunnels] = useState<WireGuardAssignment[]>();
  const [loadedProfiles, setLoadedProfiles] = useState<WireGuardProfile[]>();
  const [tunnelError, setTunnelError] = useState('');
  const [profileError, setProfileError] = useState('');
  const rows = tunnels ?? [];
  const profiles = loadedProfiles ?? [];
  const [editor, setEditor] = useState<WireGuardProfile | 'new' | null>(null);
  const [revealed, setRevealed] = useState<string | null>(null);
  const [q, setQ] = useState('');
  const [filterDevice, setFilterDevice] = useState('');
  const [filterState, setFilterState] = useState('');
  const [filterLock, setFilterLock] = useState('');
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [error, setError] = useState('');
  const [feedback, setFeedback] = useState('');
  const [busy, setBusy] = useState(false);

  const reload = useCallback(async (signal?: AbortSignal) => {
    try {
      const current = await wireGuard.tunnels(device, signal);
      if (!signal?.aborted) {
        setTunnels(current);
        setTunnelError('');
      }
    } catch (reason) {
      if (!signal?.aborted) setTunnelError(wireGuardError(reason, t));
    }
  }, [device, t]);

  const loadProfiles = useCallback(async (signal?: AbortSignal) => {
    if (!canProfiles) return;
    try {
      const current = await wireGuard.profiles(signal);
      if (!signal?.aborted) {
        setLoadedProfiles(current);
        setProfileError('');
      }
    } catch (reason) {
      if (!signal?.aborted) setProfileError(wireGuardError(reason, t));
    }
  }, [canProfiles, t]);

  useEffect(() => {
    const controller = new AbortController();
    void reload(controller.signal);
    void loadProfiles(controller.signal);
    const interval = window.setInterval(() => { void reload(controller.signal); }, 10000);
    return () => { controller.abort(); window.clearInterval(interval); };
  }, [reload, loadProfiles]);

  function queued(message: string) {
    setFeedback(message);
    void reload();
  }

  async function perform(action: TunnelAction, targets: WireGuardAssignment[]) {
    if ((action === 'remove' || action === 'unlock') && !window.confirm(
      action === 'remove' ? t('confirmRemove') : t('confirmUnlock')
    )) return;
    setError('');
    setFeedback('');
    setBusy(true);
    const failed: string[] = [];
    let count = 0;
    const processed = new Set<string>();
    for (const row of targets) {
      if (processed.has(row.deviceNumber)) {
        if (action !== 'status') failed.push(t('onePerDevice', { name: row.name }));
        continue;
      }
      const reason = actionDisabled(row, action, rows);
      if (reason) { failed.push(`${row.name}: ${t(reason)}`); continue; }
      try {
        await wireGuard.command(row, action);
        count++;
        processed.add(row.deviceNumber);
      } catch (reason) {
        failed.push(`${row.name}: ${wireGuardError(reason, t)}`);
      }
    }
    setBusy(false);
    setError(failed.join(' '));
    if (count) queued(t('queued', { action: t(action), count }));
  }

  async function profileAction(profile: WireGuardProfile, action: 'delete' | 'export' | 'reveal') {
    if (!window.confirm(action === 'delete' ? t('confirmDelete', { name: profile.name })
      : t(action === 'export' ? 'confirmExport' : 'confirmReveal'))) return;
    setError('');
    try {
      if (action === 'delete') { await wireGuard.delete(profile.id); await loadProfiles(); }
      else {
        const { configContent } = await wireGuard.export(profile.id);
        if (action === 'export') downloadProfile(profile, configContent);
        else setRevealed(configContent);
      }
    } catch (reason) { setError(wireGuardError(reason, t)); }
  }

  const query = q.trim().toLowerCase();
  const filtered = rows.filter((row) => (!filterDevice || row.deviceNumber === filterDevice)
    && (!filterState || status(row) === filterState) && (!filterLock || row.locked === (filterLock === 'locked'))
    && [row.name, row.deviceNumber, row.endpoints, row.addresses].some((value) => value.toLowerCase().includes(query)));
  const selectedRows = filtered.filter((row) => selected.has(row.id));
  const actions = tunnelActions.filter((action) => action !== 'apply' || canProfiles);

  const createProfile = canProfiles && <Button variant="primary" icon={<IconPlus />} onClick={() => setEditor('new')}>{t('newProfile')}</Button>;

  return <>{showHeader && <PageHeader title={t('title')} actions={createProfile || undefined} />}
  <div className="wg-stack">
    <Card className="wg-stack">
      <div className="wg-actions">
        <SearchInput aria-label={t('search')} placeholder={t('search')} value={q} onChange={setQ} />
        {!device && <LabelledSelect label={t('device')} value={filterDevice} onChange={(event) => setFilterDevice(event.target.value)}>
          <option value="">{t('allDevices')}</option>
          {[...new Set(rows.map((row) => row.deviceNumber))].map((number) => <option key={number}>{number}</option>)}
        </LabelledSelect>}
        <LabelledSelect label={t('statusLabel')} value={filterState} onChange={(event) => setFilterState(event.target.value)}>
          <option value="">{t('anyStatus')}</option>{(['up', 'down', 'pendingState', 'unconfirmedState', 'unappliedState'] as const).map((state) => <option key={state} value={state}>{t(state)}</option>)}
        </LabelledSelect>
        <LabelledSelect label={t('lock')} value={filterLock} onChange={(event) => setFilterLock(event.target.value)}>
          <option value="">{t('anyLock')}</option><option value="locked">{t('locked')}</option><option value="unlocked">{t('unlocked')}</option>
        </LabelledSelect>
        {!tunnelError && <Button onClick={() => { void reload(); }}>{t('reload')}</Button>}
        {device && canEdit && <Button disabled={busy || rows.some(pending)} onClick={() => {
          void wireGuard.status(device).then(() => queued(t('refreshQueued')), (reason) => setError(wireGuardError(reason, t)));
        }}>{t('refreshDevice')}</Button>}
      </div>
      {error && <p role="alert">{error}</p>}
      {feedback && <p role="status">{feedback}</p>}
      {tunnelError && <ErrorState thing={t('tunnelsSubject')} detail={tunnelError} onRetry={() => { void reload(); }} />}
      {canEdit && selectedRows.length > 0 && <div className="wg-actions">
        {actions.map((action) => <Button key={action} size="sm" disabled={busy || selectedRows.every((row) => actionDisabled(row, action, rows))}
          onClick={() => { void perform(action, selectedRows); }}>{t('bulkAction', { action: t(action) })}</Button>)}
      </div>}
      {filtered.length ? <div className="wg-scroll">
        <table className="wg-table" aria-label={t('title')}>
          <thead><tr>{canEdit && <th scope="col">{t('selectColumn')}</th>}<th scope="col">{t('tunnel')}</th>{!device && <th scope="col">{t('device')}</th>}
            <th scope="col">{t('state')}</th><th scope="col">{t('handshake')}</th>{canEdit && <th scope="col">{t('actions')}</th>}</tr></thead>
          <tbody>{filtered.map((row) => <tr key={row.id}>
            {canEdit && <td><Checkbox aria-label={t('selectRow', { name: row.name, device: row.deviceNumber })} checked={selected.has(row.id)}
              onChange={(event) => {
                const next = new Set(selected);
                if (event.target.checked) next.add(row.id); else next.delete(row.id);
                setSelected(next);
              }} /></td>}
            <th scope="row">{row.name}<small>{row.endpoints}</small><small>{row.addresses}</small></th>
            {!device && <td><Link to={`${paths.device(row.deviceNumber)}?tab=wireguard`}>{row.deviceNumber}</Link></td>}
            <td>{t(status(row))}{row.locked && <small>{t('locked')}</small>}{row.lastError && <small>{wireGuardError(row.lastError, t)}</small>}
              {row.reportedAt && <small>{t('lastReport', { time: new Date(row.reportedAt).toLocaleString() })}</small>}</td>
            <td>{row.lastHandshakeSec ? new Date(row.lastHandshakeSec * 1000).toLocaleString() : '—'}
              <small>{t('traffic', { rx: row.rxBytes?.toLocaleString() ?? '—', tx: row.txBytes?.toLocaleString() ?? '—' })}</small></td>
            {canEdit && <td><div className="wg-actions">{actions.map((action) => {
              const reason = actionDisabled(row, action, rows);
              return <Button key={action} size="sm" disabled={busy || !!reason} disabledReason={reason ? t(reason) : undefined}
                onClick={() => { void perform(action, [row]); }}>{t(action)}</Button>;
            })}</div></td>}
          </tr>)}</tbody>
        </table>
      </div> : !tunnelError && (tunnels ? <EmptyState bare title={t('empty')} /> : <SkeletonRows />)}
    </Card>
    {canProfiles && profiles.length > 0 && <Assign key={device ?? 'fleet'} profiles={profiles} fixedDevice={device} rows={rows} onQueued={queued} />}
    {device && canProfiles && profileError && <ErrorState thing={t('profilesSubject')} detail={profileError}
      onRetry={() => { void loadProfiles(); }} />}
    {!device && canProfiles && <Card className="wg-stack">
      <CardHeader title={t('profiles')} actions={!showHeader && createProfile} />
      {profileError && <ErrorState thing={t('profilesSubject')} detail={profileError} onRetry={() => { void loadProfiles(); }} />}
      {!profileError && (loadedProfiles ? !profiles.length && <EmptyState bare title={t('noProfiles')} /> : <SkeletonRows />)}
      {profiles.map((profile) => <div className="wg-stack" key={profile.id}>
        <div className="wg-actions">
          <strong>{profile.name}</strong>{profile.defaultLocked && <span>{t('lockOnApply')}</span>}
          <Button size="sm" onClick={() => setEditor(profile)}>{t('edit')}</Button>
          {canExport && <Button size="sm" onClick={() => { void profileAction(profile, 'export'); }}>{t('export')}</Button>}
          {canExport && <Button size="sm" onClick={() => { void profileAction(profile, 'reveal'); }}>{t('reveal')}</Button>}
          <Button size="sm" variant="danger" disabled={rows.some((row) => row.profileId === profile.id)}
            onClick={() => { void profileAction(profile, 'delete'); }}>{t('delete')}</Button>
        </div>
        {profile.devicePublicKey && <ProfilePublicKey publicKey={profile.devicePublicKey} addresses={profile.addresses} />}
      </div>)}
    </Card>}
    {revealed && canExport && <Card className="wg-stack">
      <Field label={t('configText')}><Textarea mono readOnly rows={12} value={revealed} spellCheck={false} /></Field>
      <div><Button onClick={() => setRevealed(null)}>{t('close')}</Button></div>
    </Card>}
    {editor && <WireGuardProfileEditor key={editor === 'new' ? 'new' : editor.id} profile={editor === 'new' ? undefined : editor}
      onApplied={(number) => queued(t('applyQueuedDevice', { device: number }))}
      onCancel={() => { setEditor(null); void loadProfiles(); }} onSaved={() => { setEditor(null); void loadProfiles(); }} />}
  </div></>;
}
