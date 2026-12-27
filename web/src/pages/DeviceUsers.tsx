import { useEffect, useId, useState, type ReactNode } from 'react';
import { Link, useSearchParams } from 'react-router';
import { defineMessages, FormattedMessage, useIntl, type IntlShape } from 'react-intl';
import {
  androidUserAccessDenied, createAndroidUser, getAndroidUsers, removeAndroidUser, renameAndroidUser,
  type AndroidUser, type AndroidUsers,
} from '../api/androidUsers';
import { isAndroidUserCommand, type CommandHistoryItem } from '../api/commands';
import {
  Button, Callout, Card, CardHeader, Field, IconPencil, IconPlus, IconTrash, Input, Modal,
  RelativeTime, Segmented, Select, SkeletonRows, StatusPill, Table, type Column,
} from '../ui';
import { CompactActions, useCompactTable } from '../ui/CompactActions';
import { hasAppReport } from '../data/androidUserApps';
import { paths } from '../routes';
import { UserApps, UserOperation, waitingForApps } from './DeviceUserApps';
import { useUserChange } from './useUserChange';
import { UserPermissionInventoryView } from './UserPermissionInventoryView';

const session = defineMessages({
  foreground: { id: 'device.users.foreground', defaultMessage: 'Foreground' },
  background: { id: 'device.users.background', defaultMessage: 'Background' },
  stopped: { id: 'device.users.stopped', defaultMessage: 'Stopped' },
  unknown: { id: 'device.users.unknown', defaultMessage: 'Unknown' },
});
const actions = defineMessages({
  create: { id: 'device.users.add', defaultMessage: 'Add user' },
  rename: { id: 'device.users.rename', defaultMessage: 'Edit alias' },
  remove: { id: 'device.users.remove', defaultMessage: 'Delete user', description: 'DESTRUCTIVE: Removes this Android user and its data.' },
});
type Change = { kind: 'create' } | { kind: 'remove' | 'rename'; user: AndroidUser };
const maxAge = 15 * 60_000;

function displayName(intl: IntlShape, user: AndroidUser): string {
  return user.alias || user.createdName || (user.type === 'owner'
    ? intl.formatMessage({ id: 'device.users.owner', defaultMessage: 'Owner' })
    : intl.formatMessage({ id: 'device.users.fallback', defaultMessage: 'User #{serial}' }, { serial: String(user.serialNumber) }));
}

// A fast acknowledgement may precede the check-in with the new roster or app list.
export function inventoryDelay(data: AndroidUsers, change: CommandHistoryItem | undefined, elapsed: number) {
  if (!change || change.status !== 'done' || change.type.startsWith('users.apps.permissions.')) return 5000;
  const { deliveredAt, completedAt, serialNumber } = change;
  const apps = change.type.startsWith('users.apps.');
  const collected = data.users.find((u) => u.serialNumber === serialNumber)?.appsCollectedAt;
  const waiting = apps
    ? (collected ?? 0) < (deliveredAt ?? change.createdAt ?? 0)
    : rosterBehind(data.reportedAt ?? 0, deliveredAt, completedAt);
  return waiting ? userPollDelay(elapsed) : 5000;
}

function rosterBehind(reported: number, delivered?: number, completed?: number) {
  return delivered != null ? reported <= delivered : reported < (completed ?? 0);
}

// Only the active tab is mounted. A write triggers a fresh read and aborts any pre-write response.
function useInventory(number: string, finished?: CommandHistoryItem) {
  const [data, setData] = useState<AndroidUsers>();
  const [failed, setFailed] = useState<'denied' | 'failed'>();
  const [attempt, setAttempt] = useState(0);
  const { id, type, status, createdAt, deliveredAt, completedAt, serialNumber } = finished ?? {};
  useEffect(() => {
    const change = id != null && type && status ? { id, type, status, createdAt, deliveredAt, completedAt, serialNumber } : undefined;
    const started = performance.now();
    const controller = new AbortController();
    const { signal } = controller;
    let timer: ReturnType<typeof setTimeout>;
    let busy = false;
    const load = async () => {
      if (busy || document.hidden) return;
      clearTimeout(timer);
      busy = true;
      let delay = 5000;
      try {
        const answer = await getAndroidUsers(number, signal);
        if (signal.aborted) return;
        if (!Array.isArray(answer?.users)) throw new Error();
        delay = inventoryDelay(answer, change, performance.now() - started);
        setData(answer);
        setFailed(undefined);
      } catch (error) {
        if (signal.aborted) return;
        const denied = androidUserAccessDenied(error);
        if (denied) setData(undefined);
        setFailed(denied ? 'denied' : 'failed');
      } finally {
        busy = false;
        if (!signal.aborted) timer = setTimeout(load, delay);
      }
    };
    document.addEventListener('visibilitychange', load);
    void load();
    return () => {
      controller.abort();
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', load);
    };
  }, [number, attempt, id, type, status, createdAt, deliveredAt, completedAt, serialNumber]);
  return { data, failed, reload: () => setAttempt((n) => n + 1) };
}

function canDelete(user: AndroidUser) {
  return user.type === 'secondary' && Number.isSafeInteger(user.serialNumber) && user.serialNumber > 0 &&
    user.sessionState !== 'foreground' && user.canRemove === true;
}

const inProgress = (c: CommandHistoryItem) => ['pending', 'delivered', 'accepted'].includes(c.status);

// Keep the full device polling interval unchanged. Only the small command list needs a faster refresh.
export function userPollDelay(elapsedMs: number) {
  return elapsedMs < 30_000 ? 1000 : elapsedMs < 60_000 ? 2000 : 5000;
}

export function activeUserCommand(history: CommandHistoryItem[]) {
  return history.find((c) => isAndroidUserCommand(c.type) && inProgress(c));
}

function UserTiming({ command: { createdAt, deliveredAt, completedAt } }: { command: CommandHistoryItem }) {
  if (!deliveredAt || !createdAt || deliveredAt < createdAt) return null;
  const seconds = (ms: number) => Math.round(ms / 10) / 100;
  return <div className="v2-device-meta">
    <FormattedMessage id="device.users.deliveryTime" defaultMessage="Delivery {seconds, number} s"
      values={{ seconds: seconds(deliveredAt - createdAt) }} />
    {completedAt && completedAt >= deliveredAt ? <> · <FormattedMessage id="device.users.resultTime"
      defaultMessage="Delivery to result {seconds, number} s" values={{ seconds: seconds(completedAt - deliveredAt) }} /></> : null}
  </div>;
}

export function DeviceUsers({ number, deviceName, configurationId, canEdit, history, loaded, refresh, now, apps }: {
  apps?: { installedFallback: ReactNode; ownerPermissions: ReactNode };
  number: string; deviceName?: string; configurationId?: number; canEdit: boolean; history: CommandHistoryItem[]; loaded: boolean; refresh: () => void; now: number;
}) {
  const intl = useIntl();
  const narrow = useCompactTable();
  const titleId = useId();
  const [params, setParams] = useSearchParams();
  const [change, setChange] = useState<Change>();
  const [queued, setQueued] = useState<CommandHistoryItem>();
  const commands = history.filter((c) => isAndroidUserCommand(c.type));
  const { data, failed, reload } = useInventory(number, commands.find((c) => !inProgress(c) &&
    !c.type.startsWith('users.apps.permissions.')));
  const inHistory = queued && commands.some((c) => String(c.id) === String(queued.id));
  useEffect(() => { if (inHistory) setQueued(undefined); }, [inHistory]);
  if (queued && !inHistory) commands.unshift(queued);
  const pending = commands.some(inProgress);
  const users = data?.users ?? [];
  const collected = data?.collectedAt;
  const reported = data?.reportedAt ?? 0;
  const stale = !reported || now - reported >= maxAge;
  // The delivery check-in still has the old roster. The next one can carry both the new roster
  // and the result, with reportedAt just before completedAt. App dialogs track their own scans.
  const awaiting = !pending && commands.some((c) => !c.type.startsWith('users.apps.') &&
    c.status === 'done' && rosterBehind(reported, c.deliveredAt, c.completedAt));
  const fresh = !failed && !!collected && data?.complete === true && data.canManage === true && !stale && !awaiting;
  const manage = canEdit && fresh;
  const reason = awaiting
    ? intl.formatMessage({ id: 'device.users.awaiting', defaultMessage: 'Command completed. Waiting for the next user list from the device.' })
    : !manage
    ? intl.formatMessage({ id: 'device.users.sync', defaultMessage: 'Use Sync now to refresh the user list before making changes.' })
    : pending ? intl.formatMessage({ id: 'device.users.wait', defaultMessage: 'Wait for the current user command to finish.' }) : undefined;
  const confirmTarget = change && change.kind !== 'create'
    ? users.find((u) => u.serialNumber === change.user.serialNumber && u.type === change.user.type &&
        u.alias === change.user.alias && u.createdName === change.user.createdName) : undefined;
  const allowed = manage && (change?.kind === 'create' ? !pending : !!confirmTarget &&
    (change?.kind === 'rename' || (!pending && canDelete(confirmTarget))));
  const title = intl.formatMessage({ id: 'device.users.title', defaultMessage: 'Android users' });
  const current = fresh && users.find((u) => u.sessionState === 'foreground');
  const saved = (command?: CommandHistoryItem) => {
    if (command) setQueued(command);
    reload();
    refresh();
  };
  // Older secondary users may lack a recorded switch event. The agent proves access independently.
  const sources = users.filter(hasAppReport).map((u) => ({
    ...u, name: displayName(intl, u),
    available: fresh && u.canManageApps === true && u.sessionState !== 'stopped' &&
      now - u.appsCollectedAt < maxAge,
  }));
  const namedUsers = users.map((user) => ({ serialNumber: user.serialNumber, name: displayName(intl, user) }));
  const lastFor = (user: AndroidUser, apps: boolean) => commands.find((c) => c.serialNumber === user.serialNumber &&
    c.type.startsWith('users.apps.') === apps && !c.type.startsWith('users.apps.permissions.'));
  if (apps) {
    const serial = params.get('user') ?? '0';
    const view = params.get('view') === 'permissions' || params.get('tab') === 'permissions' ? 'permissions' : 'installed';
    const user = users.find((entry) => String(entry.serialNumber) === serial);
    const owner = serial === '0';
    const choose = (key: 'user' | 'view', value: string) => {
      const next = new URLSearchParams(params);
      next.set('tab', 'apps');
      next.set(key, value);
      next.delete('pkg');
      setParams(next, { preventScrollReset: true });
    };
    return <>
      <Card>
        <div className="v2-device-apps__tools">
          <Select aria-label={intl.formatMessage({ id: 'device.apps.androidUser', defaultMessage: 'Android user' })}
            value={serial} onChange={(event) => choose('user', event.target.value)}>
            <option value="0">{users.find(entry => entry.type === 'owner')?.alias ||
              intl.formatMessage({ id: 'device.users.owner', defaultMessage: 'Owner' })}</option>
            {users.filter((entry) => entry.type === 'secondary').map((entry) =>
              <option key={entry.serialNumber} value={entry.serialNumber}>
                {displayName(intl, entry)}{(entry.alias || entry.createdName) && <> · #{entry.serialNumber}</>}
              </option>)}
            {!owner && !user && <option value={serial}>
              {intl.formatMessage({ id: 'device.apps.unavailableUser', defaultMessage: 'Selected user unavailable' })}
            </option>}
          </Select>
          <Segmented<'installed' | 'permissions'>
            aria-label={intl.formatMessage({ id: 'device.apps.view', defaultMessage: 'App view' })}
            value={view} onChange={(value) => choose('view', value)}
            options={[
              { value: 'installed', label: intl.formatMessage({ id: 'device.apps.installedView', defaultMessage: 'Installed apps' }) },
              { value: 'permissions', label: intl.formatMessage({ id: 'device.apps.permissionsView', defaultMessage: 'Permissions overview' }) },
            ]} />
        </div>
      </Card>
      {failed === 'denied' ? <Callout tone="alert" role="alert">
        <FormattedMessage id="device.users.denied" defaultMessage="You don’t have access to this device’s users." />
      </Callout> : owner && view === 'permissions' ? apps.ownerPermissions : user && hasAppReport(user) ? (
        <UserApps key={`${number}:${serial}:${view}`} number={number} deviceName={deviceName} configurationId={configurationId}
          otherUsers={namedUsers.filter((entry) => entry.serialNumber !== user.serialNumber)}
          user={user} last={lastFor(user, true)} name={displayName(intl, user)} now={now}
          permissionCommands={commands.filter((command) => command.serialNumber === user.serialNumber &&
            command.type.startsWith('users.apps.permissions.'))}
          overview={view === 'permissions' ? { supported: data?.supportsPermissionInventory === true,
            selectedPackage: params.get('pkg') ?? undefined, refresh } : undefined}
          management={canEdit ? { sources, pending: pending || !loaded, saved } : undefined}
          saved={!fresh || user.sessionState === 'stopped' ||
            (user.sessionState === 'unknown' && !user.canManageApps && !user.canManageAppPermissions) ||
            now - user.appsCollectedAt >= maxAge} />
      ) : user && view === 'permissions' && data?.supportsPermissionInventory ? (
        <UserPermissionInventoryView key={`${number}:${serial}`} number={number} user={user} supported
          canScan={canEdit && fresh && !pending && loaded && user.canScanPermissionInventory === true}
          history={commands.filter(command => command.serialNumber === user.serialNumber)}
          refresh={refresh} inventoryKnown={false} apps={[]} onEdit={() => undefined} />
      ) : owner ? apps.installedFallback : !data && !failed ? <SkeletonRows count={3} label={title} /> :
        <Callout tone="warn">
          <FormattedMessage id="device.users.apps.missingHelp"
            defaultMessage="A missing app report can mean the agent needs an update, the user hasn’t unlocked yet or Android hasn’t granted access." />
        </Callout>}
    </>;
  }
  const historyEntry = (command: CommandHistoryItem) => {
    const user = namedUsers.find((u) => u.serialNumber === command.serialNumber)?.name ??
      (command.serialNumber == null ? undefined : intl.formatMessage(
        { id: 'device.users.fallback', defaultMessage: 'User #{serial}' }, { serial: String(command.serialNumber) }));
    return <li key={command.id}>
      {(user || command.createdAt) && <div className="v2-device-meta">
        {user && <bdi>{user}</bdi>}{user && command.createdAt ? ' · ' : null}
        {command.createdAt ? <RelativeTime value={command.createdAt} /> : null}
      </div>}
      <UserOperation command={command} />
      {command.deliveredAt != null && command.createdAt != null && command.deliveredAt >= command.createdAt &&
        <details><summary><FormattedMessage id="device.users.timing" defaultMessage="Timing details" /></summary>
          <UserTiming command={command} /></details>}
    </li>;
  };
  const nameCell = (user: AndroidUser) => {
    const last = lastFor(user, false);
    return <>
      <bdi>{displayName(intl, user)}</bdi>
      {user.type === 'owner' && user.alias ? <div className="v2-device-meta">
        <FormattedMessage id="device.users.owner" defaultMessage="Owner" />
      </div> : null}
      {user.createdName && user.alias && user.alias !== user.createdName ? <div className="v2-device-meta">
        <FormattedMessage id="device.users.original" defaultMessage="Created as {name}" values={{ name: <bdi>{user.createdName}</bdi> }} />
      </div> : null}
      {last && <UserOperation command={last} live />}
    </>;
  };
  const stateCell = ({ sessionState: state }: AndroidUser) =>
    <StatusPill status={fresh && state === 'foreground' ? 'online' : 'offline'}
      label={intl.formatMessage(fresh ? session[state] ?? session.unknown : session.unknown)} />;
  const appsCell = (user: AndroidUser) => {
    const last = lastFor(user, true);
    return <div>
      {hasAppReport(user) ? <>
        <Link to={`${paths.device(number)}?tab=apps&user=${user.serialNumber}`}
          aria-label={intl.formatMessage({ id: 'device.users.apps.buttonForUser',
            defaultMessage: 'Apps ({count, number}) for {user}, serial {serial}' },
            { count: user.appCount, user: displayName(intl, user), serial: String(user.serialNumber) })}>
          <FormattedMessage id="device.users.apps.button" defaultMessage="Apps ({count, number})" values={{ count: user.appCount }} />
        </Link>
        <div className="v2-device-meta">
          {!fresh || user.sessionState === 'stopped' || now - user.appsCollectedAt >= maxAge
            ? <FormattedMessage id="device.users.apps.saved" defaultMessage="Saved {when}"
              values={{ when: <RelativeTime value={user.appsCollectedAt} /> }} />
            : <RelativeTime value={user.appsCollectedAt} />}
        </div>
      </> : <FormattedMessage id="device.users.apps.missing" defaultMessage="No report" />}
      {last && <UserOperation command={last} waiting={waitingForApps(last, user.appsCollectedAt)} live />}
    </div>;
  };
  const userActions = (user: AndroidUser) => {
    const deleteBlocked = !manage || pending || !canDelete(user);
    const deleteReason = reason ?? (!canDelete(user) ? intl.formatMessage({
      id: 'device.users.safety', defaultMessage: 'Open this user on the device, return to Owner and sync the device.',
    }) : undefined);
    const rename = () => setChange({ kind: 'rename', user });
    const remove = () => setChange({ kind: 'remove', user });
    if (narrow) return <CompactActions target={`${displayName(intl, user)} · #${user.serialNumber}`} items={[
      { key: 'rename', label: intl.formatMessage(actions.rename), icon: <IconPencil />, reason: !manage ? reason : undefined, onSelect: rename },
      ...(user.type === 'secondary' ? [{
        key: 'remove', label: intl.formatMessage(actions.remove), icon: <IconTrash />, disabled: deleteBlocked,
        reason: deleteReason, danger: true, onSelect: remove,
      }] : []),
    ]} />;
    return <div className="v2-device-users__actions">
      <Button variant="ghost" size="sm" icon={<IconPencil />} disabled={!manage} disabledReason={!manage ? reason : undefined}
        onClick={rename}>{intl.formatMessage(actions.rename)}</Button>
      {user.type === 'secondary' && <Button variant="danger" size="sm" icon={<IconTrash />}
        disabled={deleteBlocked} disabledReason={deleteReason} onClick={remove}>{intl.formatMessage(actions.remove)}</Button>}
    </div>;
  };
  const nameHeader = intl.formatMessage({ id: 'device.users.name', defaultMessage: 'User' });
  const lastActivity = intl.formatMessage({ id: 'device.users.lastActivity', defaultMessage: 'Last activity' });
  const columns: Column<AndroidUser>[] = narrow ? [{
    key: 'user', header: nameHeader, cell: (user) => <div className="v2-device-compact">
      <div className="v2-device-compact__name">{nameCell(user)}</div>
      <div className="v2-device-compact__line">
        {stateCell(user)}
        <span className="v2-device-meta">#{user.serialNumber} · {lastActivity} <RelativeTime value={user.lastActivityAt} /></span>
      </div>
      <div className="v2-device-compact__line">{appsCell(user)}{canEdit && userActions(user)}</div>
    </div>,
  }] : [
    { key: 'name', header: nameHeader, className: 'v2-device-users__name', cell: nameCell },
    { key: 'serial', header: intl.formatMessage({ id: 'device.users.serial', defaultMessage: 'Serial' }),
      mono: true, cell: (user) => user.serialNumber },
    { key: 'session', header: intl.formatMessage({ id: 'device.users.session', defaultMessage: 'Session' }),
      cell: stateCell },
    { key: 'last', header: lastActivity,
      cell: (user) => <RelativeTime value={user.lastActivityAt} /> },
    { key: 'apps', header: intl.formatMessage({ id: 'device.users.apps', defaultMessage: 'Non-system apps' }),
      cell: appsCell },
  ];
  if (canEdit && !narrow) columns.push({
    key: 'actions', header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
    headerHidden: true, shrink: true, align: 'right',
    cell: userActions,
  });
  return <>
    <Card padding="list" clip aria-labelledby={titleId}>
      <CardHeader inset title={title} titleId={titleId} subtitle={collected ? <>
        <FormattedMessage id="device.users.collected" defaultMessage="Collected {when}" values={{ when: <RelativeTime value={collected} /> }} />
        {reported ? <> · <FormattedMessage id="device.users.received" defaultMessage="Received {when}"
          values={{ when: <RelativeTime value={reported} /> }} /></> : null}
      </> : undefined} actions={canEdit && <Button variant="primary" icon={<IconPlus />} disabled={!manage || pending}
        disabledReason={reason} onClick={() => setChange({ kind: 'create' })}>{intl.formatMessage(actions.create)}</Button>} />
      {failed ? <Callout tone="alert" role="alert">
        {failed === 'denied'
          ? <FormattedMessage id="device.users.denied" defaultMessage="You don’t have access to this device’s users." />
          : <FormattedMessage id="device.users.loadFailed" defaultMessage="Couldn’t load the latest user list." />}{' '}
        <Button size="sm" onClick={reload}><FormattedMessage id="device.users.retry" defaultMessage="Retry" /></Button>
      </Callout> : !data ? <SkeletonRows count={3} label={title} /> : !collected ? <Callout>
        <FormattedMessage id="device.users.noReport" defaultMessage="No user list has been reported. This feature requires a supported Device Owner agent." />
      </Callout> : !data.complete ? <Callout tone="warn">
        <FormattedMessage id="device.users.incomplete" defaultMessage="The latest report was incomplete. This is the last known list." />
        {canEdit && !awaiting ? <> {reason}</> : null}
      </Callout> : stale ? <Callout tone="warn">
        <FormattedMessage id="device.users.stale" defaultMessage="The last user list is over 15 minutes old." />
        {canEdit && !awaiting ? <> {reason}</> : null}
      </Callout> : canEdit && !data.canManage && !awaiting ? <Callout tone="warn">{reason}</Callout> : null}
      {data?.complete && collected ? <div className="v2-device-users__summary">
        <FormattedMessage id="device.users.count" defaultMessage="{total, plural, one {# user} other {# users}} · {additional} additional"
          values={{ total: users.length, additional: users.filter((u) => u.type === 'secondary').length }} />
        <span><FormattedMessage id="device.users.current" defaultMessage="Current user {user}"
          values={{ user: <bdi>{current ? displayName(intl, current) : intl.formatMessage(session.unknown)}</bdi> }} /></span>
        {!failed && typeof data.wakeConnected === 'boolean' && <span>{data.wakeConnected
          ? <FormattedMessage id="device.users.deliveryReady" defaultMessage="Device connected for immediate delivery" />
          : <FormattedMessage id="device.users.deliveryOnCheckIn" defaultMessage="Commands will be sent the next time the device checks in." />
        }</span>}
      </div> : null}
      {!!users.length && <Table aria-label={title} rows={users} rowKey={(user) => String(user.serialNumber)} headless={narrow} columns={columns} />}
      {users.some((user) => !hasAppReport(user)) && <div className="v2-device-users__summary v2-device-meta">
        <FormattedMessage id="device.users.apps.missingHelp"
          defaultMessage="A missing app report can mean the agent needs an update, the user hasn’t unlocked yet or Android hasn’t granted access." />
      </div>}
    </Card>
    {awaiting && <Callout role="status">{reason}</Callout>}
    {!!commands.length && <Card>
      <CardHeader title={intl.formatMessage({ id: 'device.users.history', defaultMessage: 'User commands' })} />
      <ul className="v2-device-users__stack">{commands.slice(0, 3).map(historyEntry)}</ul>
      {commands.length > 3 && <details>
        <summary><FormattedMessage id="device.users.history.more" defaultMessage="Show earlier commands" /></summary>
        <ul className="v2-device-users__stack">{commands.slice(3).map(historyEntry)}</ul>
      </details>}
    </Card>}
    {change && <UserDialog number={number} deviceName={deviceName} change={change} allowed={allowed} close={() => setChange(undefined)} saved={saved} />}
  </>;
}

function UserDialog({ change, number, deviceName, allowed, close, saved }: {
  change: Change; number: string; deviceName?: string; allowed: boolean; close: () => void; saved: (command?: CommandHistoryItem) => void;
}) {
  const intl = useIntl();
  const { busy, error, submit } = useUserChange(number, close, saved);
  const formId = useId();
  const deleting = change.kind === 'remove';
  const editing = change.kind === 'rename';
  const [input, setInput] = useState(editing ? change.user.alias ?? '' : '');
  const text = input.trim();
  const invalid = !deleting && (text.length > 64 || /[\p{Cc}\p{Cs}]/u.test(input));
  const valid = deleting ? input === String(change.user.serialNumber)
    : !invalid && (editing ? text !== (change.user.alias ?? '') : !!text);
  const save = () => {
    if (!allowed || !valid) return;
    return submit(() => {
      if (change.kind === 'rename') return renameAndroidUser(number, change.user.serialNumber, text);
      if (change.kind === 'create') return createAndroidUser(number, text);
      return removeAndroidUser(number, change.user.serialNumber, Number(input));
    }, editing);
  };
  return <Modal open onClose={() => { if (!busy) close(); }} title={intl.formatMessage(actions[change.kind])}
    role={deleting ? 'alertdialog' : 'dialog'} description={change.kind === 'create' ? deviceName || number :
      intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
        { device: deviceName || number, user: displayName(intl, change.user), serial: String(change.user.serialNumber) })}
    footer={<>
      <Button size="lg" variant="ghost" disabled={busy} onClick={close}><FormattedMessage id="device.users.cancel" defaultMessage="Cancel" /></Button>
      <Button size="lg" variant={deleting ? 'danger-primary' : 'primary'} type="submit" form={formId}
        pending={busy} disabled={!allowed || !valid}>{editing
          ? <FormattedMessage id="device.users.save" defaultMessage="Save alias" /> : intl.formatMessage(actions[change.kind])}</Button>
    </>}>
    <form className="v2-device-users__stack" id={formId} onSubmit={(e) => { e.preventDefault(); void save(); }}>
      {deleting ? <>
        <Callout tone="alert"><FormattedMessage id="device.users.warning" description="DESTRUCTIVE: All data for this Android user and nested profiles is lost."
          defaultMessage="This permanently deletes all apps and data for this Android user and any profiles inside it. This cannot be undone." /></Callout>
        <Field label={intl.formatMessage({ id: 'device.users.confirm', defaultMessage: 'Enter the user serial number {serial} to confirm' },
          { serial: String(change.user.serialNumber) })}>
          <Input mono inputMode="numeric" autoComplete="off" disabled={busy} value={input} onChange={(e) => setInput(e.target.value)} />
        </Field>
      </> : <Field label={editing ? intl.formatMessage({ id: 'device.users.alias', defaultMessage: 'Console alias' })
        : intl.formatMessage({ id: 'device.users.createName', defaultMessage: 'Android user name' })}
        help={editing ? intl.formatMessage({ id: 'device.users.aliasHelp', defaultMessage: 'Only the console displays this alias. Leave it empty to reset it.' })
          : intl.formatMessage({ id: 'device.users.nameHelp', defaultMessage: 'Choose a name of up to 64 characters for the new user on this device.' })}
        error={invalid ? intl.formatMessage({ id: 'device.users.invalidName', defaultMessage: 'Use up to 64 characters without control characters.' }) : undefined}>
        <Input disabled={busy} autoComplete="off" value={input} onChange={(e) => setInput(e.target.value)} />
      </Field>}
      {!editing && <span className="v2-device-meta"><FormattedMessage id="device.users.expiry"
        defaultMessage="The device has 15 minutes to carry out this command." /></span>}
      {!allowed ? <Callout tone="warn" role="alert"><FormattedMessage id="device.users.changed"
        defaultMessage="This action is no longer available. Close the dialog and check the latest user list." /></Callout>
        : error ? <Callout tone="alert" role="alert">{error}</Callout> : null}
    </form>
  </Modal>;
}
