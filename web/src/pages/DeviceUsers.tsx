import { useEffect, useId, useState } from 'react';
import { defineMessages, FormattedMessage, useIntl, type IntlShape } from 'react-intl';
import {
  androidUserAccessDenied, androidUserError, createAndroidUser, getAndroidUsers, removeAndroidUser, renameAndroidUser,
  type AndroidUser, type AndroidUsers,
} from '../api/androidUsers';
import { isAndroidUserCommand, mayHaveBeenQueued, type CommandHistoryItem } from '../api/commands';
import {
  Button, Callout, Card, CardHeader, Field, IconPencil, IconPlus, IconTrash, Input, Modal,
  RelativeTime, SkeletonRows, StatusPill, Table, useToast, type Column,
} from '../ui';
import { CommandsCard } from './DeviceDetailControl';
import { hasAppReport, UserApps } from './DeviceUserApps';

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

// Only the active tab is mounted. A write triggers a fresh read and aborts any pre-write response.
function useInventory(number: string) {
  const [data, setData] = useState<AndroidUsers>();
  const [failed, setFailed] = useState<'denied' | 'failed'>();
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let timer: ReturnType<typeof setTimeout>;
    let busy = false;
    const load = async () => {
      if (busy || document.hidden) return;
      clearTimeout(timer);
      busy = true;
      try {
        const answer = await getAndroidUsers(number, signal);
        if (signal.aborted) return;
        if (!Array.isArray(answer?.users)) throw new Error();
        setData(answer);
        setFailed(undefined);
      } catch (error) {
        if (signal.aborted) return;
        const denied = androidUserAccessDenied(error);
        if (denied) setData(undefined);
        setFailed(denied ? 'denied' : 'failed');
      } finally {
        busy = false;
        if (!signal.aborted) timer = setTimeout(load, 5000);
      }
    };
    document.addEventListener('visibilitychange', load);
    void load();
    return () => {
      controller.abort();
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', load);
    };
  }, [number, attempt]);
  return { data, failed, reload: () => setAttempt((n) => n + 1) };
}

function canDelete(user: AndroidUser) {
  return user.type === 'secondary' && Number.isSafeInteger(user.serialNumber) && user.serialNumber > 0 &&
    user.sessionState !== 'foreground' && user.canRemove === true;
}

export function DeviceUsers({ number, canEdit, history, loaded, refresh, now }: {
  number: string; canEdit: boolean; history: CommandHistoryItem[]; loaded: boolean; refresh: () => void; now: number;
}) {
  const intl = useIntl();
  const titleId = useId();
  const { data, failed, reload } = useInventory(number);
  const [change, setChange] = useState<Change>();
  const [queued, setQueued] = useState<CommandHistoryItem>();
  const commands = history.filter((c) => isAndroidUserCommand(c.type));
  const inHistory = queued && commands.some((c) => String(c.id) === String(queued.id));
  useEffect(() => { if (inHistory) setQueued(undefined); }, [inHistory]);
  if (queued && !inHistory) commands.unshift(queued);
  const pending = commands.some((c) => ['pending', 'delivered', 'accepted'].includes(c.status));
  const users = data?.users ?? [];
  const collected = data?.collectedAt;
  const reported = data?.reportedAt;
  const stale = !reported || now - reported >= maxAge;
  const awaiting = !pending && commands.some((c) => c.status === 'done' && (c.completedAt ?? 0) > (reported ?? 0));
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
  const columns: Column<AndroidUser>[] = [
    { key: 'name', header: intl.formatMessage({ id: 'device.users.name', defaultMessage: 'User' }),
      className: 'v2-device-users__name', cell: (user) => <>
        <bdi>{displayName(intl, user)}</bdi>
        {user.type === 'owner' && user.alias ? <div className="v2-device-meta">
          <FormattedMessage id="device.users.owner" defaultMessage="Owner" />
        </div> : null}
        {user.createdName && user.alias && user.alias !== user.createdName ? <div className="v2-device-meta">
          <FormattedMessage id="device.users.original" defaultMessage="Created as {name}" values={{ name: <bdi>{user.createdName}</bdi> }} />
        </div> : null}
      </> },
    { key: 'serial', header: intl.formatMessage({ id: 'device.users.serial', defaultMessage: 'Serial' }),
      mono: true, cell: (user) => user.serialNumber },
    { key: 'session', header: intl.formatMessage({ id: 'device.users.session', defaultMessage: 'Session' }),
      cell: ({ sessionState: state }) => <StatusPill status={fresh && state === 'foreground' ? 'online' : 'offline'}
        label={intl.formatMessage(fresh ? session[state] ?? session.unknown : session.unknown)} /> },
    { key: 'last', header: intl.formatMessage({ id: 'device.users.lastActivity', defaultMessage: 'Last activity' }),
      cell: (user) => <RelativeTime value={user.lastActivityAt} /> },
    { key: 'apps', header: intl.formatMessage({ id: 'device.users.apps', defaultMessage: 'Non-system apps' }),
      cell: (user) => hasAppReport(user) ? <UserApps number={number} user={user} name={displayName(intl, user)}
        saved={!fresh || user.sessionState === 'stopped' || user.sessionState === 'unknown' ||
          now - user.appsCollectedAt >= maxAge} /> : <span className="v2-device-meta">
          <FormattedMessage id="device.users.apps.missing" defaultMessage="No report" />
        </span> },
  ];
  if (canEdit) columns.push({
    key: 'actions', header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
    headerHidden: true, shrink: true, align: 'right',
    cell: (user) => <div className="v2-device-users__actions">
      <Button variant="ghost" size="sm" icon={<IconPencil />} disabled={!manage} disabledReason={!manage ? reason : undefined}
        onClick={() => setChange({ kind: 'rename', user })}>{intl.formatMessage(actions.rename)}</Button>
      {user.type === 'secondary' && <Button variant="danger" size="sm" icon={<IconTrash />}
        disabled={!manage || pending || !canDelete(user)}
        disabledReason={reason ?? (!canDelete(user) ? intl.formatMessage({
          id: 'device.users.safety', defaultMessage: 'Open this user on the device, return to Owner and sync the device.',
        }) : undefined)}
        onClick={() => setChange({ kind: 'remove', user })}>{intl.formatMessage(actions.remove)}</Button>}
    </div>,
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
      </div> : null}
      {!!users.length && <Table aria-label={title} rows={users} rowKey={(user) => String(user.serialNumber)} columns={columns} />}
      {users.some((user) => !hasAppReport(user)) && <div className="v2-device-users__summary v2-device-meta">
        <FormattedMessage id="device.users.apps.missingHelp"
          defaultMessage="A missing app report can mean the agent needs an update, the user hasn’t unlocked yet or Android hasn’t granted access." />
      </div>}
    </Card>
    {awaiting && <Callout role="status">{reason}</Callout>}
    {!!commands.length && <CommandsCard title={intl.formatMessage({ id: 'device.users.history', defaultMessage: 'User commands' })}
      items={commands} now={now} loaded={loaded} />}
    {change && <UserDialog number={number} change={change} allowed={allowed} close={() => setChange(undefined)}
      saved={(command) => {
        if (command) setQueued(command);
        reload();
        refresh();
      }} />}
  </>;
}

function UserDialog({ change, number, allowed, close, saved }: {
  change: Change; number: string; allowed: boolean; close: () => void; saved: (command?: CommandHistoryItem) => void;
}) {
  const intl = useIntl();
  const toast = useToast();
  const formId = useId();
  const deleting = change.kind === 'remove';
  const editing = change.kind === 'rename';
  const [input, setInput] = useState(editing ? change.user.alias ?? '' : '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const text = input.trim();
  const invalid = !deleting && (text.length > 64 || /[\p{Cc}\p{Cs}]/u.test(input));
  const valid = deleting ? input === String(change.user.serialNumber)
    : !invalid && (editing ? text !== (change.user.alias ?? '') : !!text);
  const save = async () => {
    if (!allowed || !valid || busy) return;
    setBusy(true);
    setError('');
    try {
      if (change.kind === 'rename') {
        await renameAndroidUser(number, change.user.serialNumber, text);
        toast.push('ok', intl.formatMessage({ id: 'device.users.renamed', defaultMessage: 'User alias saved' }), number);
        saved();
      } else {
        const command = change.kind === 'create' ? await createAndroidUser(number, text)
          : await removeAndroidUser(number, change.user.serialNumber, Number(input));
        toast.push('ok', intl.formatMessage({ id: 'device.users.queued', defaultMessage: 'User command queued' }), number);
        saved(command);
      }
      close();
    } catch (e) {
      if (!editing && mayHaveBeenQueued(e)) {
        toast.push('warn', intl.formatMessage({ id: 'device.users.uncertain', defaultMessage: 'Check Activity before retrying. The command may have been queued.' }), number);
        saved();
        close();
      } else {
        setError(androidUserError(intl, e));
        setBusy(false);
      }
    }
  };
  return <Modal open onClose={() => { if (!busy) close(); }} title={intl.formatMessage(actions[change.kind])}
    role={deleting ? 'alertdialog' : 'dialog'} description={change.kind === 'create' ? number :
      intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
        { device: number, user: displayName(intl, change.user), serial: String(change.user.serialNumber) })}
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
