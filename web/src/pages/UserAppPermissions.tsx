import { useEffect, useState } from 'react';
import { defineMessages, FormattedMessage, useIntl, type MessageDescriptor } from 'react-intl';
import {
  androidUserAccessDenied, getUserAppPermissions, queueUserAppPermissions, type InstalledUserApp,
  type UserPermissionChange, type UserPermissionReport,
} from '../api/androidUsers';
import type { CommandHistoryItem } from '../api/commands';
import { getDeviceAppPermissions, type DevicePermissionApp } from '../api/deviceAppPermissions';
import { validUserPermissionReport } from '../data/androidUserApps';
import { commandName } from '../data/deviceActivity';
import { Button, Callout, IconSync, Modal, RelativeTime, SkeletonRows, StatusPill } from '../ui';
import { commandStatus } from './deviceDetailFormat';
import { UserPermissionRows } from './UserPermissionRows';
import { useUserChange } from './useUserChange';

type Props = {
  number: string; serial: number; name: string; app: InstalledUserApp; now: number;
  deviceName?: string;
  sameInstall: boolean; canManage: boolean; pending: boolean;
  command?: CommandHistoryItem; saved?: (command?: CommandHistoryItem) => void; close: () => void;
};
type Draft = { commandId: number; revision: string; changes: Map<string, UserPermissionChange> };
const maxAge = 15 * 60_000;
const readOnly: Record<string, MessageDescriptor> = defineMessages({
  sharedUid: { id: 'device.users.permissions.sharedUid', defaultMessage: 'This app shares its Android identity with other apps. Changes could affect them too.' },
  kiosk: { id: 'device.users.permissions.kiosk', defaultMessage: 'Kiosk mode protects this app from permission changes.' },
  protected: { id: 'device.users.permissions.protected', defaultMessage: 'Permission changes are blocked for this protected app.' },
});

export function UserAppPermissions({ number, deviceName, serial, name, app, now, command, sameInstall, pending, canManage, saved, close }: Props) {
  const intl = useIntl();
  const [snapshot, setSnapshot] = useState<UserPermissionReport | null | 'invalid' | 'failed' | 'denied'>();
  const [attempt, setAttempt] = useState(0);
  const [draft, setDraft] = useState<Draft>();
  const [invalidated, setInvalidated] = useState(false);
  const { busy, error, submit, clearError } = useUserChange(number, () => setDraft(undefined), (c) => {
    // An ambiguous POST can have applied the changes. Never reuse that report for another write.
    setInvalidated(!c);
    saved?.(c);
  });
  const inFlight = command && ['pending', 'accepted', 'delivered'].includes(command.status);
  const failed = command && ['unsupported', 'failed', 'expired'].includes(command.status);
  const status = command && commandStatus(command.status, intl);
  const completed = command && !inFlight ? command.id : undefined;

  // Scans and permission updates do not advance the installed-app inventory timestamp.
  useEffect(() => {
    if (!sameInstall) return;
    const request = new AbortController();
    const { signal } = request;
    void getUserAppPermissions(number, serial, app.pkg, signal).then((result) => {
      if (signal.aborted) return;
      setSnapshot(result == null ? null : validUserPermissionReport(result, serial, app) ? result : 'invalid');
    }).catch((e) => {
      if (!signal.aborted) setSnapshot(androidUserAccessDenied(e) ? 'denied' : 'failed');
    });
    return () => request.abort();
  }, [number, serial, app, sameInstall, completed, attempt]);

  const report = typeof snapshot === 'object' && sameInstall ? snapshot : null;
  const [ownerPolicy, setOwnerPolicy] = useState<{ report: UserPermissionReport; apps: DevicePermissionApp[] }>();
  useEffect(() => {
    if (serial !== 0 || !report?.permissions.some(p => p.configured || p.origin === 'configuration')) return;
    const request = new AbortController();
    void getDeviceAppPermissions(number, request.signal).then(result => {
      if (!request.signal.aborted && Array.isArray(result?.apps)) {
        setOwnerPolicy({ report, apps: result.apps.filter(a => a.packageName === report.packageName && !a.inactive) });
      }
    }).catch(() => undefined);
    return () => request.abort();
  }, [number, report, serial]);
  const behind = completed != null && Number(completed) > (report?.commandId ?? 0);
  const failures = report?.results.filter((r) => r.status === 'failed').length ?? 0;
  const stale = invalidated || behind || failures > 0 || !!(report && (now - report.reportedAt >= maxAge ||
    (failed && String(command.id) === String(report.commandId))));
  const available = !!saved && canManage && sameInstall && snapshot !== 'denied';
  const waiting = pending || busy || !!inFlight;
  const editable = available && !!report && !report.readOnlyReason && !stale;
  const count = draft?.changes.size ?? 0;
  const dirty = count > 0;
  const changed = dirty && (report?.commandId !== draft?.commandId || report?.revision !== draft?.revision);
  const canSave = editable && !changed && dirty && !waiting;
  const edit = (key: string, value?: UserPermissionChange) => {
    if (!editable || !report || changed || waiting) return;
    const next = new Map(draft?.changes);
    if (value) next.set(key, value);
    else next.delete(key);
    if (next.size <= 32) setDraft({ commandId: report.commandId, revision: report.revision, changes: next });
  };
  const send = (update?: Draft) => {
    if (!available || waiting || (update ? !canSave : dirty)) return;
    if (update && report && Date.now() - report.reportedAt >= maxAge) {
      setInvalidated(true);
      return;
    }
    return submit(() => queueUserAppPermissions(number, serial, app, update && {
      scanCommandId: update.commandId, revision: update.revision, changes: [...update.changes.values()],
    }).catch((e) => {
      if (e instanceof Error && e.message === 'error.agent.androidUsers.permissionsStale') setInvalidated(true);
      throw e;
    }));
  };
  const title = intl.formatMessage({ id: 'device.permissions.title', defaultMessage: 'App permissions' });
  return <Modal open onClose={() => { if (!busy) close(); }} title={title} size="lg" className="v2-user-app-list"
    dirty={dirty && !busy} description={intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
      { device: deviceName || number, user: name, serial: String(serial) })}
    footer={dirty ? <>
      <Button size="lg" disabled={busy} onClick={() => { setDraft(undefined); clearError(); }}>
        <FormattedMessage id="device.users.permissions.discard" defaultMessage="Discard changes" />
      </Button>
      <Button size="lg" variant="primary" pending={busy} disabled={!canSave} onClick={() => void send(draft)}>
        <FormattedMessage id="device.users.permissions.save" defaultMessage="Apply {count, plural, one {# change} other {# changes}}"
          values={{ count }} />
      </Button>
    </> : undefined}>
    <div className="v2-device-users__stack">
      <div className="v2-device-apps__tools">
        <div className="v2-device-apps__search v2-device-apps__name">
          <strong><bdi>{app.label}</bdi></strong>
          <div className="v2-device-meta"><bdi>{app.pkg}</bdi> · {app.versionName} ({app.versionCode})</div>
        </div>
        {report && <span className="v2-device-meta">
          <FormattedMessage id="device.permissions.lastScan" defaultMessage="Last scan" /> · <RelativeTime value={report.reportedAt} />
        </span>}
        {available && <Button size="sm" variant="primary" disabled={waiting || dirty || snapshot === undefined}
          icon={<IconSync />} onClick={() => void send()}>
          <FormattedMessage id="device.permissions.scan" defaultMessage="Scan now" />
        </Button>}
      </div>
      {command && status && <div className="v2-device-apps__tools" role="status">
        <StatusPill status={status.kind} label={status.label} dot={false} />
        {commandName(command.type, intl)}
        {failed && <FormattedMessage id="device.users.permissions.retry" defaultMessage="Check the app and user session, then scan again." />}
      </div>}
      {error && <Callout tone="alert" role="alert">{error}</Callout>}
      {!sameInstall ? <Callout tone="warn" role="alert">
        <FormattedMessage id="device.users.apps.changed" defaultMessage="The app or its installation has changed. Check the latest app reports and try again." />
      </Callout> : snapshot === undefined ? <SkeletonRows count={3} label={title} />
        : snapshot === 'denied' ? <Callout tone="alert" role="alert">
          <FormattedMessage id="device.users.apps.denied" defaultMessage="You don’t have access to this user’s apps." />
        </Callout> : <>
          {!available && <Callout>
            <FormattedMessage id="device.users.permissions.unavailable"
              defaultMessage="Read only. Scans and changes require device editing rights, an updated agent and a running, unlocked user." />
          </Callout>}
          {waiting ? <Callout role="status">
            <FormattedMessage id="device.users.wait" defaultMessage="Wait for the current user command to finish." />
          </Callout> : (snapshot === 'failed' || snapshot === 'invalid' || (behind && !failed)) ?
            <Callout tone="warn" role="alert">
              <FormattedMessage id="device.users.permissions.missing" defaultMessage="Couldn’t load the latest permission report for this installation." />{' '}
              <Button size="sm" onClick={() => { setAttempt((n) => n + 1); setSnapshot(undefined); }}>
                <FormattedMessage id="device.users.apps.reload" defaultMessage="Reload report" />
              </Button>
            </Callout> : !report ? <Callout>
              <FormattedMessage id="device.permissions.empty" defaultMessage="No permission scan yet." />
            </Callout> : changed ? <Callout tone="warn" role="alert">
              <FormattedMessage id="device.users.permissions.changed" defaultMessage="A new report has arrived. Discard these pending changes to edit the new report." />
            </Callout> : failures > 0 ? <Callout tone="warn" role="alert">
              <FormattedMessage id="device.users.permissions.failures"
                defaultMessage="{count, plural, one {# change failed} other {# changes failed}}. Review the results and scan again before editing."
                values={{ count: failures }} />
            </Callout> : stale && !error && <Callout tone="warn">
              <FormattedMessage id="device.users.permissions.stale" defaultMessage="The permission report has changed or expired. Scan again before making changes." />
            </Callout>}
          {report?.readOnlyReason && <Callout tone="warn">{intl.formatMessage(readOnly[report.readOnlyReason] ?? readOnly.protected)}</Callout>}
          {report && <UserPermissionRows report={report} ownerPolicy={ownerPolicy?.report === report ? ownerPolicy.apps : undefined}
            editable={editable && !changed} disabled={waiting}
            changes={changed ? undefined : draft?.changes} edit={edit} />}
        </>}
    </div>
  </Modal>;
}
