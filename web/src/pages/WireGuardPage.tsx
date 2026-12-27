import { useCallback, useEffect, useId, useRef, useState, type FormEvent, type Key } from 'react';
import { Link } from 'react-router';
import { listGroups } from '../api/users';
import { wireGuard, wireGuardError, type TunnelAction, type WireGuardAssignment, type WireGuardProfile } from '../api/wireGuard';
import { CORE_ACTION_ACCESS } from '../ext/core/access';
import { usePermission } from '../ext/permissions';
import { paths } from '../routes';
import { Badge, BulkSelectionBar, Button, Callout, Card, CardHeader, Checkbox, CopyField, EmptyState, ErrorState,
  Field, IconLockSmall, IconNetwork, IconPlus, Input, LabelledSelect, Menu, Modal, PageHeader, RelativeTime, SearchInput,
  Select, SkeletonRows, StatusPill, Table, Textarea, type Column, type MenuEntry, type StatusKind } from '../ui';
import { CommandTargets } from '../ui/CommandTargets';
import { CompactActions, useCompactTable } from '../ui/CompactActions';
import { WireGuardDevicePicker } from './WireGuardDevicePicker';
import { WireGuardProfileEditor } from './WireGuardProfileEditor';
import { useWireGuardText, type WireGuardText, type WireGuardTextKey } from './wireGuardText';
import './WireGuardPage.css';

const tunnelActions: TunnelAction[] = ['apply', 'lock', 'unlock', 'up', 'down', 'remove', 'status'];
type TunnelReview = { action: Exclude<TunnelAction, 'status'>; targets: WireGuardAssignment[]; fromSelection: boolean };
const consequences: Record<TunnelReview['action'], WireGuardTextKey> = {
  apply: 'confirmApply', lock: 'confirmLock', unlock: 'confirmUnlock', up: 'confirmStart', down: 'confirmStop', remove: 'confirmRemove',
};
const MIKROTIK_INTERFACE_PLACEHOLDER = 'YOUR_WIREGUARD_INTERFACE';

const pending = (row: WireGuardAssignment) => row.commandStatus === 'pending' || row.commandStatus === 'delivered';

function observedStatus(row: WireGuardAssignment): 'unconfirmedState' | 'unappliedState' | 'up' | 'down' | 'reconnecting' {
  if (!row.reportedAt) return row.commandStatus ? 'unconfirmedState' : 'unappliedState';
  if (row.active) return 'up';
  return row.wantedUp ? 'reconnecting' : 'down';
}

const observedTone: Record<ReturnType<typeof observedStatus>, StatusKind> = {
  up: 'online', down: 'offline', reconnecting: 'pending', unconfirmedState: 'notReported', unappliedState: 'notReported',
};

function commandState(row: WireGuardAssignment, t: WireGuardText): { status: StatusKind; label: string } | undefined {
  switch (row.commandStatus) {
    case 'pending': return { status: 'pending', label: t('waitingForAgent') };
    case 'delivered': return { status: 'applying', label: t('agentProcessing') };
    case 'failed': return { status: 'failed', label: t('commandFailed') };
    case 'expired': return { status: 'expired', label: t('commandExpired') };
    case 'unsupported': return { status: 'notSupported', label: t('commandUnsupported') };
  }
}

function actionLabel(action: TunnelAction): WireGuardTextKey {
  if (action === 'up') return 'startTunnel';
  if (action === 'down') return 'stopTunnel';
  if (action === 'status') return 'refreshDevice';
  return action;
}

function primaryAction(row: WireGuardAssignment, canProfiles: boolean): TunnelAction {
  if (row.locked) return 'status';
  if (row.active || row.wantedUp) return 'down';
  if (row.reportedAt) return 'up';
  return canProfiles ? 'apply' : 'status';
}

function actionDisabled(row: WireGuardAssignment, action: TunnelAction, rows: WireGuardAssignment[]): WireGuardTextKey | undefined {
  if (rows.some((other) => other.deviceNumber === row.deviceNumber && pending(other))) return 'commandPending';
  if ((action === 'down' || action === 'remove') && row.locked) return 'unlockFirst';
  if (action === 'lock' && (row.locked || !row.active)) return 'upAndUnlocked';
  if (action === 'unlock' && !row.locked) return 'alreadyUnlocked';
  if ((action === 'up' || action === 'apply' || action === 'lock')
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

function ProfilePublicKey({ profile, onClose, onAssign }: {
  profile: WireGuardProfile; onClose: () => void; onAssign: () => void;
}) {
  const t = useWireGuardText();
  const command = mikroTikPeerCommand(profile.devicePublicKey ?? '', profile.addresses);
  return <Modal open size="lg" title={t('mikroTikSetup')} description={profile.name} onClose={onClose}
    footer={<>
      <Button variant="ghost" onClick={onClose}>{t('close')}</Button>
      <Button variant="primary" onClick={onAssign}>{t('assignTitle')}</Button>
    </>}>
    <div className="wg-stack">
      <Callout>{t('peerBeforeApply')}</Callout>
      <Field label={t('devicePublicKey')}><CopyField value={profile.devicePublicKey ?? ''} /></Field>
      <Field label={t('deviceAddresses')}><Input mono readOnly value={profile.addresses} /></Field>
      {command && <Field label={t('mikroTikCommand')} help={t('mikroTikInterfaceHelp', { interfaceName: MIKROTIK_INTERFACE_PLACEHOLDER })}>
        <CopyField value={command} copyLabel={t('copyMikroTikCommand')} />
      </Field>}
    </div>
  </Modal>;
}

function Assign({ profiles, fixedDevice, initialProfile, rows, onQueued, onClose }: {
  profiles: WireGuardProfile[]; fixedDevice?: string; initialProfile?: string; rows: WireGuardAssignment[];
  onQueued: (message: string) => void; onClose: () => void;
}) {
  const t = useWireGuardText();
  const formId = useId();
  const [mode, setMode] = useState('device');
  const [groups, setGroups] = useState<{ id: number; name: string }[]>([]);
  const [number, setNumber] = useState(() => rows.find((row) => row.profileId === initialProfile)?.deviceNumber ?? '');
  const [group, setGroup] = useState(0);
  const [groupDevices, setGroupDevices] = useState<string[]>([]);
  const [groupProfiles, setGroupProfiles] = useState<Record<string, string>>({});
  const [profile, setProfile] = useState(initialProfile ?? '');
  const [autoStart, setAutoStart] = useState(true);
  const [timeout, setTimeout] = useState(30);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [groupResult, setGroupResult] = useState(false);
  const [loadingGroup, setLoadingGroup] = useState(false);
  const [lookingUp, setLookingUp] = useState(Boolean(fixedDevice));
  const [fleetRows, setFleetRows] = useState<WireGuardAssignment[]>([]);

  useEffect(() => {
    const controller = new AbortController();
    if (fixedDevice) {
      void wireGuard.tunnels(undefined, controller.signal).then((items) => {
        if (!controller.signal.aborted) { setFleetRows(items); setLookingUp(false); }
      }, (reason) => { if (!controller.signal.aborted) setError(wireGuardError(reason, t)); });
    } else if (mode === 'group') {
      void listGroups(controller.signal).then((items) => {
        if (!controller.signal.aborted) setGroups(items);
      }, (reason) => { if (!controller.signal.aborted) setError(wireGuardError(reason, t)); });
    }
    return () => controller.abort();
  }, [fixedDevice, mode, t]);

  useEffect(() => {
    if (!group || mode !== 'group') return;
    const controller = new AbortController();
    void wireGuard.group(group, controller.signal).then((items) => {
      if (!controller.signal.aborted) { setGroupDevices(items); setLoadingGroup(false); }
    }, (reason) => {
      if (!controller.signal.aborted) { setError(wireGuardError(reason, t)); setLoadingGroup(false); }
    });
    return () => controller.abort();
  }, [group, mode, t]);

  const device = fixedDevice ?? number.trim();
  const assignments = fixedDevice ? [...rows, ...fleetRows.filter((row) => row.deviceNumber !== fixedDevice)] : rows;
  const available = (id: string, target: string) => !assignments.some((row) => row.profileId === id && row.deviceNumber !== target);
  const chooseProfile = (value: string, target: string, change: (value: string) => void) => (
    <Select required disabled={lookingUp || busy || groupResult} value={value} onChange={(event) => change(event.target.value)}>
      <option value="">{t('selectProfile')}</option>
      {profiles.map((item) => <option key={item.id} value={item.id} disabled={!available(item.id, target)}>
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
  const chosenProfiles = groupDevices.map((target) => groupProfiles[target]);
  const duplicate = mode === 'group' && new Set(chosenProfiles.filter(Boolean)).size < chosenProfiles.filter(Boolean).length;
  const deviceBusy = mode === 'device' && rows.some((row) => row.deviceNumber === device && pending(row));
  const canSubmit = !hasConflict && !lookingUp && !busy && !groupResult && !deviceBusy
    && (mode === 'group'
      ? groupDevices.length > 0 && !duplicate && groupDevices.every((target) => groupProfiles[target] && available(groupProfiles[target], target))
      : Boolean(device && profile && available(profile, device)));

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!canSubmit) return;
    setError('');
    setBusy(true);
    try {
      if (mode === 'group') {
        const chosen = Object.fromEntries(groupDevices.map((target) => [target, groupProfiles[target]]));
        const result = await wireGuard.applyGroup(group, chosen, autoStart, timeout);
        const failures = result.filter((row) => row.error);
        const count = result.filter((row) => row.commandId).length;
        if (count) onQueued(t('groupQueued', { count }));
        if (failures.length) {
          setError(failures.map((row) => `${row.deviceNumber}: ${wireGuardError(row.error, t)}`).join('\n'));
          setGroupResult(count > 0);
          return;
        }
      } else {
        await wireGuard.apply(device, profile, autoStart, timeout);
        onQueued(t('applyQueued'));
      }
      onClose();
    } catch (reason) {
      setError(wireGuardError(reason, t));
    } finally {
      setBusy(false);
    }
  }

  return <Modal open size="lg" title={t('assignTitle')} description={t('assignDescription')}
    dismissOnBackdrop={false} onClose={() => { if (!busy) onClose(); }}
    footer={<>
      <Button size="lg" variant="ghost" disabled={busy} onClick={onClose}>{t(groupResult ? 'close' : 'cancel')}</Button>
      {!groupResult && <Button size="lg" variant="primary" form={formId} type="submit"
        pending={busy} disabled={!canSubmit}>{t('apply')}</Button>}
    </>}>
    <form id={formId} autoComplete="off" className="wg-stack" onSubmit={(event) => { void submit(event); }}>
      {!fixedDevice && !initialProfile && <Field label={t('target')}>
        <Select value={mode} disabled={busy || groupResult} onChange={(event) => {
          setMode(event.target.value); setError(''); setLoadingGroup(event.target.value === 'group' && group > 0);
        }}>
          <option value="device">{t('device')}</option><option value="group">{t('groupTarget')}</option>
        </Select>
      </Field>}
      {mode === 'device' ? <>
        {!fixedDevice && <WireGuardDevicePicker required disabled={busy} value={number} onChange={setNumber} />}
        <Field label={t('tunnelProfile')} help={lookingUp && !error ? t('loadingProfiles') : undefined}>
          {chooseProfile(profile, device, setProfile)}
        </Field>
      </> : <>
        <Field label={t('group')} help={loadingGroup ? t('loadingGroup') : undefined}><Select required value={group || ''}
          disabled={busy || groupResult} onChange={(event) => {
          setGroup(Number(event.target.value)); setGroupDevices([]); setGroupProfiles({}); setError('');
          setLoadingGroup(Boolean(event.target.value));
        }}>
          <option value="">{t('chooseGroup')}</option>
          {groups.map((item) => <option value={item.id} key={item.id}>{item.name}</option>)}
        </Select></Field>
        {groupDevices.map((target) => <Field label={target} key={target}>
          {chooseProfile(groupProfiles[target] ?? '', target, (value) => setGroupProfiles((previous) => ({ ...previous, [target]: value })))}
        </Field>)}
      </>}
      <Checkbox label={t('autoStart')} disabled={busy || groupResult} checked={autoStart} onChange={(event) => setAutoStart(event.target.checked)} />
      <Field label={t('rollbackTimeout')} help={t('rollbackHelp')}>
        <Input required type="number" min={5} max={120} value={timeout} onChange={(event) => setTimeout(Number(event.target.value))} />
      </Field>
      {error && <Callout tone="alert" role="alert"><div className="wg-lines">{error}</div>
        {groupResult && <p>{t('partialGroupHelp')}</p>}
      </Callout>}
      {hasConflict && <Callout tone="warn" role="status">{t('conflict')}</Callout>}
      {duplicate && <Callout tone="warn" role="status">{t('error_groupProfilesRequired')}</Callout>}
      {deviceBusy && <Callout tone="info" role="status">{t('commandPending')}</Callout>}
    </form>
  </Modal>;
}

export function WireGuardPage() {
  return <WireGuardTunnels showHeader />;
}

export function WireGuardTunnels({ device, showHeader }: { device?: string; showHeader?: boolean }) {
  const t = useWireGuardText();
  const narrow = useCompactTable(!!device);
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
  const [assign, setAssign] = useState<{ profile?: string } | null>(null);
  const [peerSetup, setPeerSetup] = useState<WireGuardProfile | null>(null);
  const [revealed, setRevealed] = useState<{ name: string; config: string } | null>(null);
  const [confirm, setConfirm] = useState<{ title: string; body: string; danger?: boolean; run: () => void } | null>(null);
  const [review, setReview] = useState<TunnelReview | null>(null);
  const [q, setQ] = useState('');
  const [filterDevice, setFilterDevice] = useState('');
  const [filterState, setFilterState] = useState('');
  const [filterLock, setFilterLock] = useState('');
  const [selected, setSelected] = useState<Set<Key>>(new Set());
  const [error, setError] = useState('');
  const [feedback, setFeedback] = useState('');
  const [busy, setBusy] = useState(false);

  const activeLoad = useRef<AbortController | null>(null);
  const reload = useCallback(async () => {
    activeLoad.current?.abort();
    const request = new AbortController();
    activeLoad.current = request;
    try {
      const current = await wireGuard.tunnels(device, request.signal);
      if (!request.signal.aborted) {
        setTunnels(current);
        setTunnelError('');
      }
    } catch (reason) {
      if (!request.signal.aborted) setTunnelError(wireGuardError(reason, t));
    } finally {
      if (activeLoad.current === request) activeLoad.current = null;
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
    void reload();
    void loadProfiles(controller.signal);
    // Explicit refreshes replace older requests. A timer tick must let a slow response through.
    const interval = window.setInterval(() => {
      if (!activeLoad.current) void reload();
    }, 10000);
    return () => {
      controller.abort();
      activeLoad.current?.abort();
      window.clearInterval(interval);
    };
  }, [reload, loadProfiles]);

  function queued(message: string) {
    setFeedback(message);
    void reload();
  }

  async function perform(action: TunnelAction, targets: WireGuardAssignment[]) {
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
      processed.add(row.deviceNumber);
      try {
        await wireGuard.command(row, action);
        count++;
      } catch (reason) {
        failed.push(`${row.name}: ${wireGuardError(reason, t)}`);
      }
    }
    setBusy(false);
    setError(failed.join(' '));
    if (count) queued(t('queued', { action: t(actionLabel(action)), count }));
  }

  function requestAction(action: TunnelAction, targets: WireGuardAssignment[], fromSelection = false) {
    if (action !== 'status' && (targets.length > 1 || action === 'remove' || action === 'unlock')) {
      setReview({ action, targets, fromSelection });
    } else {
      void perform(action, targets);
    }
  }

  async function profileAction(profile: WireGuardProfile, action: 'delete' | 'export' | 'reveal') {
    setError('');
    setBusy(true);
    try {
      if (action === 'delete') { await wireGuard.delete(profile.id); await loadProfiles(); }
      else {
        const { configContent } = await wireGuard.export(profile.id);
        if (action === 'export') downloadProfile(profile, configContent);
        else setRevealed({ name: profile.name, config: configContent });
      }
    } catch (reason) { setError(wireGuardError(reason, t)); }
    finally { setBusy(false); }
  }

  function requestProfileAction(profile: WireGuardProfile, action: 'delete' | 'export' | 'reveal') {
    setConfirm({
      title: t(action),
      body: action === 'delete' ? t('confirmDelete', { name: profile.name })
        : t(action === 'export' ? 'confirmExport' : 'confirmReveal'),
      danger: action === 'delete',
      run: () => { void profileAction(profile, action); },
    });
  }

  const query = q.trim().toLowerCase();
  const filtered = rows.filter((row) => (!filterDevice || row.deviceNumber === filterDevice)
    && (!filterState || (filterState === 'pendingState' ? pending(row) : observedStatus(row) === filterState))
    && (!filterLock || row.locked === (filterLock === 'locked'))
    && [row.name, row.deviceNumber, row.endpoints, row.addresses].some((value) => value.toLowerCase().includes(query)));
  const selectedRows = filtered.filter((row) => selected.has(row.id));
  const actions = tunnelActions.filter((action) => action !== 'apply' || canProfiles);
  const duplicateDevices = new Set(selectedRows.map((row) => row.deviceNumber)).size !== selectedRows.length;
  const incompleteSelection = !!tunnelError || selected.size !== selectedRows.length;
  const bulkItems: MenuEntry[] = actions.map((action) => {
    const reason = incompleteSelection && action !== 'status'
      ? 'reviewChanged' : selectedRows.map((row) => actionDisabled(row, action, rows)).find(Boolean);
    return {
      key: action, label: t(actionLabel(action)), danger: action === 'remove', disabled: busy,
      reason: reason ? t(reason) : duplicateDevices && action !== 'status' ? t('bulkOnePerDevice') : undefined,
      onSelect: () => requestAction(action, selectedRows, true),
    };
  });

  // A poll can change the selection, lock state or profile while the operator checks the original list.
  function reviewBlocker({ action, targets, fromSelection }: TunnelReview): WireGuardTextKey | undefined {
    if (tunnelError || !canEdit || (action === 'apply' && !canProfiles)) return 'reviewChanged';
    if (fromSelection && (incompleteSelection || selectedRows.length !== targets.length || duplicateDevices)) return 'reviewChanged';
    const current = new Map((fromSelection ? selectedRows : filtered).map((row) => [row.id, row]));
    for (const target of targets) {
      const row = current.get(target.id);
      if (!row || (device && device !== row.deviceNumber) || row.deviceNumber !== target.deviceNumber
        || row.deviceDescription !== target.deviceDescription || row.profileId !== target.profileId || row.name !== target.name) {
        return 'reviewChanged';
      }
      const reason = actionDisabled(row, action, rows);
      if (reason) return reason;
      if (row.locked !== target.locked || row.active !== target.active || row.wantedUp !== target.wantedUp) return 'reviewChanged';
    }
  }
  const blocked = review && reviewBlocker(review);

  const deviceLink = (row: WireGuardAssignment) =>
    <Link className="wg-device-link wg-technical" to={`${paths.device(row.deviceNumber)}?tab=wireguard`}>{row.deviceNumber}</Link>;
  const connection = (row: WireGuardAssignment) => <>
    <small className="wg-technical">{row.addresses}</small>
    <small className="wg-technical">{row.endpoints}</small>
  </>;
  const stateCell = (row: WireGuardAssignment) => {
    const observed = observedStatus(row);
    const command = commandState(row, t);
    return <div className="wg-cell">
      <div className="wg-badges">
        {narrow && <strong><bdi>{row.name}</bdi></strong>}
        <StatusPill status={observedTone[observed]} label={t(observed)} />
        {row.locked && <Badge tone="neutral" icon={<IconLockSmall />}>{t('locked')}</Badge>}
      </div>
      {command && <div><StatusPill status={command.status} label={command.label} /></div>}
      {row.lastError && <small className="wg-error-text">{wireGuardError(row.lastError, t)}</small>}
      <small>{row.reportedAt ? <RelativeTime value={row.reportedAt} prefix={t('reportedPrefix')} /> : t('neverReported')}</small>
    </div>;
  };
  const handshake = (row: WireGuardAssignment) => <div className="wg-cell">
    {row.lastHandshakeSec ? <RelativeTime value={row.lastHandshakeSec * 1000} seconds prefix={narrow ? `${t('handshake')} ` : undefined} />
      : <span>{t('noHandshake')}</span>}
    {(row.rxBytes != null || row.txBytes != null) && <small className="wg-technical">
      {t('traffic', { rx: row.rxBytes?.toLocaleString() ?? '—', tx: row.txBytes?.toLocaleString() ?? '—' })}
    </small>}
  </div>;
  const rowActions = (row: WireGuardAssignment) => {
    const primary = primaryAction(row, canProfiles);
    const primaryReason = actionDisabled(row, primary, rows);
    const items: MenuEntry[] = actions.filter((action) => action !== primary).map((action) => {
      const reason = actionDisabled(row, action, rows);
      return { key: action, label: t(actionLabel(action)), danger: action === 'remove',
        reason: reason ? t(reason) : undefined, onSelect: () => requestAction(action, [row]) };
    });
    return <div className="wg-row-actions">
      <Button size="sm" disabled={busy || !!primaryReason}
        disabledReason={primaryReason ? t(primaryReason) : undefined}
        onClick={() => requestAction(primary, [row])}>{t(actionLabel(primary))}</Button>
      {narrow ? <CompactActions items={items} target={`${row.name} · ${row.deviceNumber}`} disabled={busy} />
        : <Menu items={items} label={t('moreFor', { name: row.name })} disabled={busy} />}
    </div>;
  };
  const columns: Column<WireGuardAssignment>[] = narrow ? [{
    key: 'tunnel', header: t('tunnel'), cell: (row) => <div className="wg-compact">
      {stateCell(row)}
      {!device && <div>{row.deviceDescription && <><bdi>{row.deviceDescription}</bdi> · </>}{deviceLink(row)}</div>}
      {canEdit && rowActions(row)}
      <details className="wg-disclosure">
        <summary>{t('connectionDetails')}</summary>
        <div className="wg-cell">{connection(row)}{handshake(row)}</div>
      </details>
    </div>,
  }] : [
    { key: 'name', header: t('tunnel'), cell: (row) => <div className="wg-cell"><strong>{row.name}</strong>{connection(row)}</div> },
    ...(!device ? [{ key: 'device', header: t('device'), cell: deviceLink }] : []),
    { key: 'state', header: t('state'), cell: stateCell },
    { key: 'handshake', header: t('handshake'), cell: handshake },
  ];
  if (canEdit && !narrow) columns.push({ key: 'actions', header: t('actions'), headerHidden: true, shrink: true, cell: rowActions });

  const createProfile = canProfiles && <Button variant="primary" size="lg" icon={<IconPlus />} onClick={() => setEditor('new')}>{t('newProfile')}</Button>;
  const assignProfile = canProfiles && profiles.length > 0
    ? <Button variant={device ? 'primary' : 'secondary'} onClick={() => setAssign({})}>{t('assignTitle')}</Button> : undefined;
  const hasFilters = Boolean(query || filterDevice || filterState || filterLock);
  function clearFilters() {
    setQ(''); setFilterDevice(''); setFilterState(''); setFilterLock(''); setSelected(new Set());
  }
  async function refreshDevice(number: string) {
    setBusy(true);
    setError('');
    try {
      await wireGuard.status(number);
      queued(t('refreshQueued'));
    } catch (reason) {
      setError(wireGuardError(reason, t));
    } finally {
      setBusy(false);
    }
  }

  return <>{showHeader && <PageHeader title={t('title')} actions={<>{assignProfile}{createProfile}</>} />}
  <div className="wg-stack">
    {error && <Callout tone="alert" role="alert">{error}</Callout>}
    {feedback && <Callout tone="info" role="status">{feedback}</Callout>}
    <Card className="wg-stack">
      {!showHeader && <CardHeader title={t('title')} actions={<>
        {device && canEdit && tunnels && !rows.length && <Button disabled={busy}
          onClick={() => { void refreshDevice(device); }}>{t('refreshDevice')}</Button>}
        {assignProfile}
      </>} />}
      <div className="wg-actions">
        <SearchInput aria-label={t('search')} placeholder={t('search')} value={q}
          onChange={(value) => { setQ(value); setSelected(new Set()); }} />
        {!device && <LabelledSelect label={t('device')} value={filterDevice}
          onChange={(event) => { setFilterDevice(event.target.value); setSelected(new Set()); }}>
          <option value="">{t('allDevices')}</option>
          {[...new Set(rows.map((row) => row.deviceNumber))].map((number) => <option key={number}>{number}</option>)}
        </LabelledSelect>}
        <LabelledSelect label={t('statusLabel')} value={filterState}
          onChange={(event) => { setFilterState(event.target.value); setSelected(new Set()); }}>
          <option value="">{t('anyStatus')}</option>{(['up', 'down', 'reconnecting', 'pendingState', 'unconfirmedState', 'unappliedState'] as const).map((state) => <option key={state} value={state}>{t(state)}</option>)}
        </LabelledSelect>
        <LabelledSelect label={t('lock')} value={filterLock}
          onChange={(event) => { setFilterLock(event.target.value); setSelected(new Set()); }}>
          <option value="">{t('anyLock')}</option><option value="locked">{t('locked')}</option><option value="unlocked">{t('unlocked')}</option>
        </LabelledSelect>
        {!tunnelError && <Button variant="ghost" onClick={() => { void reload(); }}>{t('reload')}</Button>}
      </div>
      {tunnelError && <ErrorState thing={t('tunnelsSubject')} detail={tunnelError} onRetry={() => { void reload(); }} />}
      {filtered.length ? <Table columns={columns} rows={filtered} rowKey={(row) => row.id}
        aria-label={t('title')} edge={0} minWidth={narrow ? undefined : device ? 520 : 680}
        selection={canEdit ? {
          selected, rowLabel: (row) => t('selectRow', { name: row.name, device: row.deviceNumber }),
          onToggle: (key) => setSelected((previous) => {
            const next = new Set(previous);
            if (next.has(key)) next.delete(key);
            else next.add(key);
            return next;
          }),
          onToggleAll: (select) => setSelected(select ? new Set(filtered.map((row) => row.id)) : new Set()),
        } : undefined} /> : !tunnelError && (tunnels ? <EmptyState bare icon={<IconNetwork />}
          title={t(hasFilters ? 'empty' : 'noTunnels')}
          action={hasFilters ? <Button onClick={clearFilters}>{t('clearFilters')}</Button> : undefined} /> : <SkeletonRows />)}
    </Card>
    {canEdit && selectedRows.length > 0 && <BulkSelectionBar count={selectedRows.length} onClear={() => setSelected(new Set())}>
      <Menu items={bulkItems} label={t('actions')} trigger="button" buttonText={t('actions')} disabled={busy} />
    </BulkSelectionBar>}
    {device && canProfiles && profileError && <ErrorState thing={t('profilesSubject')} detail={profileError}
      onRetry={() => { void loadProfiles(); }} />}
    {!device && canProfiles && <section className="wg-stack">
      <CardHeader title={t('profiles')} actions={!showHeader && createProfile} />
      {profileError && <ErrorState thing={t('profilesSubject')} detail={profileError} onRetry={() => { void loadProfiles(); }} />}
      {!profileError && !profiles.length && <Card>
        {loadedProfiles ? <EmptyState bare title={t('noProfiles')}>{t('noProfilesHelp')}</EmptyState> : <SkeletonRows />}
      </Card>}
      {!!profiles.length && <div className="wg-profile-grid">
        {profiles.map((profile) => {
          const assigned = rows.find((row) => row.profileId === profile.id);
          const items: MenuEntry[] = [{ key: 'edit', label: t('edit'), onSelect: () => setEditor(profile) }];
          if (canExport) items.push(...(['export', 'reveal'] as const).map((action) => ({
            key: action, label: t(action), onSelect: () => requestProfileAction(profile, action),
          })));
          items.push('separator', {
            key: 'delete', label: t('delete'), danger: true, reason: assigned ? t('error_profileAssigned') : undefined,
            onSelect: () => requestProfileAction(profile, 'delete'),
          });
          return <Card gap={12} key={profile.id}>
            <CardHeader level={3} title={profile.name}
              actions={<Menu label={t('moreFor', { name: profile.name })} items={items} disabled={busy} />} />
            <dl className="wg-profile-facts">
              <div><dt>{t('deviceAddresses')}</dt><dd className="wg-technical">{profile.addresses || '—'}</dd></div>
              <div><dt>{t('endpoint')}</dt><dd className="wg-technical">{profile.endpoints || '—'}</dd></div>
              <div><dt>{t('device')}</dt><dd>{assigned
                ? <Link className="wg-device-link wg-technical" to={`${paths.device(assigned.deviceNumber)}?tab=wireguard`}>{assigned.deviceNumber}</Link>
                : tunnels && !tunnelError ? t('unassigned') : '—'}</dd></div>
            </dl>
            {profile.defaultLocked && <div><Badge tone="neutral" icon={<IconLockSmall />}>{t('lockOnApply')}</Badge></div>}
            <div className="wg-actions wg-profile-actions">
              <Button size="sm" onClick={() => setAssign({ profile: profile.id })}>{t(assigned ? 'reapply' : 'assign')}</Button>
              {profile.devicePublicKey && <Button size="sm" variant="ghost" onClick={() => setPeerSetup(profile)}>{t('mikroTikSetup')}</Button>}
            </div>
          </Card>;
        })}
      </div>}
    </section>}
    {assign && canProfiles && <Assign profiles={profiles} fixedDevice={device} initialProfile={assign.profile} rows={rows}
      onQueued={queued} onClose={() => setAssign(null)} />}
    {peerSetup && canProfiles && <ProfilePublicKey profile={peerSetup} onClose={() => setPeerSetup(null)}
      onAssign={() => { setPeerSetup(null); setAssign({ profile: peerSetup.id }); }} />}
    {review && <Modal open role="alertdialog"
      title={t('reviewAction', { action: t(actionLabel(review.action)), count: review.targets.length })}
      description={t(consequences[review.action])} onClose={() => setReview(null)} footer={<>
        <Button size="lg" variant="ghost" onClick={() => setReview(null)}>{t('cancel')}</Button>
        <Button size="lg" variant={review.action === 'remove' ? 'danger-primary' : 'primary'}
          disabled={busy || !!blocked} disabledReason={blocked ? t(blocked) : undefined} onClick={() => {
            setReview(null);
            void perform(review.action, review.targets);
          }}>{t(actionLabel(review.action))}</Button>
      </>}>
      {blocked && <Callout tone="warn" role="alert">{t(blocked)}</Callout>}
      <CommandTargets targets={review.targets.map((row) => ({
        number: row.deviceNumber, description: row.deviceDescription, profile: row.name,
      }))} />
    </Modal>}
    {confirm && <Modal open role="alertdialog" size="sm" title={confirm.title} description={confirm.body}
      onClose={() => setConfirm(null)} footer={<>
        <Button size="lg" variant="ghost" onClick={() => setConfirm(null)}>{t('cancel')}</Button>
        <Button size="lg" variant={confirm.danger ? 'danger-primary' : 'primary'} onClick={() => {
          setConfirm(null);
          confirm.run();
        }}>{confirm.title}</Button>
      </>} />}
    {revealed && canExport && <Modal open title={t('reveal')} description={revealed.name} size="lg"
      onClose={() => setRevealed(null)} footer={<Button variant="primary" onClick={() => setRevealed(null)}>{t('close')}</Button>}>
      <Field label={t('configText')}><Textarea mono readOnly rows={12} value={revealed.config} spellCheck={false} /></Field>
    </Modal>}
    {editor && <WireGuardProfileEditor key={editor === 'new' ? 'new' : editor.id} profile={editor === 'new' ? undefined : editor}
      onApplied={(number) => queued(t('applyQueuedDevice', { device: number }))}
      onCancel={() => { setEditor(null); void loadProfiles(); }} onSaved={() => { setEditor(null); void loadProfiles(); }} />}
  </div></>;
}
