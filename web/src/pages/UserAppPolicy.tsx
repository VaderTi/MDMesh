import { useEffect, useState } from 'react';
import { defineMessages, FormattedMessage, useIntl } from 'react-intl';
import { androidUserError, getUserAppPolicy, saveUserAppPolicy, type AndroidUserApp, type UserAppPolicy,
  type UserAppPolicyMode, type UserAppPolicyRule } from '../api/androidUsers';
import { getVersions, type ApplicationVersion } from '../api/applications';
import { CORE_PAGE_ACCESS } from '../ext/core/access';
import { usePermission } from '../ext/permissions';
import { Button, Callout, Checkbox, Field, Modal, SearchInput, Select, SkeletonRows, Table } from '../ui';
import { installableUserAppVersions, useLibrary } from './UserAppDialog';

const modes = defineMessages({
  inherit: { id: 'device.users.policy.inherit', defaultMessage: 'Inherit from configuration' },
  install: { id: 'device.users.policy.install', defaultMessage: 'Install' },
  uninstall: { id: 'device.users.policy.uninstall', defaultMessage: 'Uninstall' },
  unmanaged: { id: 'device.users.policy.unmanaged', defaultMessage: 'Unmanaged' },
});
const policyModes = ['inherit', 'install', 'uninstall', 'unmanaged'] as const;

type Candidate = {
  packageName: string; label?: string; applicationId?: number; rule?: UserAppPolicyRule;
};

type Props = {
  number: string; serial: number; name: string; owner: boolean; installed: AndroidUserApp[]; allowed: boolean; close: () => void;
};

export function UserAppPolicyDialog({ number, serial, name, owner, installed, allowed, close }: Props) {
  const intl = useIntl();
  const canReadLibrary = usePermission(CORE_PAGE_ACCESS.apps);
  const library = useLibrary(canReadLibrary);
  const [policy, setPolicy] = useState<UserAppPolicy>();
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState<string>();
  const title = intl.formatMessage({ id: 'device.users.policy.title', defaultMessage: 'App policy exceptions' });
  useEffect(() => {
    const controller = new AbortController();
    void getUserAppPolicy(number, serial, controller.signal).then((answer) => {
      if (!controller.signal.aborted) setPolicy(answer);
    }).catch((failure) => {
      if (!controller.signal.aborted) setError(androidUserError(intl, failure));
    });
    return () => controller.abort();
  }, [number, serial, intl, attempt]);

  const candidates = new Map<string, Candidate>();
  for (const app of library ?? []) {
    if ('applicationId' in app) candidates.set(app.pkg, { packageName: app.pkg, label: app.label, applicationId: app.applicationId });
  }
  for (const app of installed) {
    candidates.set(app.pkg, { ...candidates.get(app.pkg), packageName: app.pkg, label: app.label });
  }
  for (const rule of policy?.rules ?? []) {
    candidates.set(rule.packageName, { ...candidates.get(rule.packageName), packageName: rule.packageName, rule });
  }
  const needle = query.trim().toLowerCase();
  const rows = [...candidates.values()].filter((row) =>
    [row.packageName, row.label].some((value) => value?.toLowerCase().includes(needle)),
  ).sort((a, b) => Number(b.rule?.mode !== undefined && b.rule.mode !== 'inherit') -
    Number(a.rule?.mode !== undefined && a.rule.mode !== 'inherit') ||
    (a.label ?? a.packageName).localeCompare(b.label ?? b.packageName));
  const candidate = selected ? candidates.get(selected) : undefined;

  return <Modal open onClose={close} size="lg" title={title}
    description={intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
      { device: number, user: name, serial: String(serial) })}>
    <div className="v2-device-users__stack">
      {error && <Callout role="alert" tone="alert">{error}{' '}
        <Button size="sm" onClick={() => { setError(''); setAttempt((value) => value + 1); }}>
          <FormattedMessage id="device.users.retry" defaultMessage="Retry" />
        </Button>
      </Callout>}
      {!policy && !error && <SkeletonRows count={4} label={title} />}
      {policy && <>
        {!owner && <Callout><FormattedMessage id="device.users.policy.secondary" defaultMessage="Configuration install and uninstall rules apply to Owner. Shared app version restrictions apply to all users." /></Callout>}
        <p><FormattedMessage id="device.users.policy.profile" defaultMessage="Device configuration: {profile}"
          values={{ profile: policy.profileName }} /></p>
        {library === null && <Callout tone="warn"><FormattedMessage id="device.users.apps.libraryFailed"
          defaultMessage="Couldn’t load the app library." /></Callout>}
        <SearchInput value={query} onChange={setQuery}
          aria-label={intl.formatMessage({ id: 'device.users.apps.search', defaultMessage: 'Search apps' })} />
        <Table aria-label={title} rows={rows} rowKey={(row) => row.packageName}
          empty={<FormattedMessage id="device.users.apps.noMatch" defaultMessage="No apps match this search." />}
          columns={[
            { key: 'app', header: intl.formatMessage({ id: 'device.users.policy.app', defaultMessage: 'App' }),
              cell: (row) => <>{row.label && <strong>{row.label}</strong>}<div><bdi>{row.packageName}</bdi></div></> },
            { key: 'profile', header: intl.formatMessage({ id: 'device.users.policy.profileMode', defaultMessage: 'Configuration rule' }),
              cell: (row) => <>{intl.formatMessage(modes[row.rule?.profileMode ?? 'unmanaged'])}
                {row.rule?.profileVersionCode != null && <> ({row.rule.profileVersionCode})</>}</> },
            { key: 'exception', header: intl.formatMessage({ id: 'device.users.policy.exception', defaultMessage: 'User rule' }),
              cell: (row) => <>{intl.formatMessage(modes[row.rule?.mode ?? 'inherit'])}
                {row.rule?.versionCode != null && <> ({row.rule.versionCode})</>}</> },
            { key: 'edit', header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
              cell: (row) => <Button size="sm" onClick={() => setSelected(row.packageName)} aria-haspopup="dialog">
                <FormattedMessage id="device.users.policy.edit" defaultMessage="Edit rule" />
              </Button> },
          ]} />
        {candidate && <PolicyEditor key={candidate.packageName} candidate={candidate} number={number} serial={serial}
          owner={owner} allowed={allowed} close={() => setSelected(undefined)} saved={(answer) => { setPolicy(answer); setSelected(undefined); }} />}
      </>}
    </div>
  </Modal>;
}

function PolicyEditor({ candidate, number, serial, owner, allowed, close, saved }: {
  candidate: Candidate; number: string; serial: number; allowed: boolean;
  owner: boolean; close: () => void; saved: (policy: UserAppPolicy) => void;
}) {
  const intl = useIntl();
  const { packageName, rule } = candidate;
  const [mode, setMode] = useState<UserAppPolicyMode>(rule?.mode ?? 'inherit');
  const [versions, setVersions] = useState<ApplicationVersion[]>();
  const [versionId, setVersionId] = useState(rule?.versionId);
  const [confirmed, setConfirmed] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const appId = candidate.applicationId ?? rule?.applicationId;
  const canReadLibrary = usePermission(CORE_PAGE_ACCESS.apps);
  useEffect(() => {
    if (mode !== 'install' || !appId || !canReadLibrary) return;
    let disposed = false;
    void getVersions(appId).then((rows) => {
      if (disposed) return;
      const options = installableUserAppVersions(rows, appId);
      setVersions(options);
      setVersionId((id) => options.some((version) => version.id === id) ? id : options[0]?.id);
    }).catch(() => { if (!disposed) setVersions([]); });
    return () => { disposed = true; };
  }, [mode, appId, canReadLibrary]);
  const version = versions?.find((item) => item.id === versionId);
  const removal = mode === 'uninstall' || (owner && mode === 'inherit' && rule?.profileMode === 'uninstall');
  const sharedUpdate = mode === 'install' || (owner && mode === 'inherit' && rule?.profileMode === 'install');
  const blocked = !allowed || rule?.system || pending || ((removal || sharedUpdate) && !confirmed) ||
    (mode === 'install' && (!canReadLibrary || !confirmed || !version));
  async function save() {
    if (blocked) return;
    setPending(true);
    setError('');
    try {
      saved(await saveUserAppPolicy(number, serial, {
        packageName, mode,
        ...(removal ? { confirmRemoval: true } : {}),
        ...(sharedUpdate ? { confirmSharedUpdate: true } : {}),
        ...(mode === 'install' && version ? {
          applicationId: appId, versionId: version.id, versionCode: version.versionCode,
        } : {}),
      }));
    } catch (failure) {
      setError(androidUserError(intl, failure));
      setPending(false);
    }
  }

  return <Modal open size="md" title={candidate.label ?? packageName} description={packageName}
    onClose={() => { if (!pending) close(); }}
    footer={<>
      <Button disabled={pending} onClick={close}><FormattedMessage id="device.users.cancel" defaultMessage="Cancel" /></Button>
      <Button variant={removal ? 'danger-primary' : 'primary'} disabled={blocked} pending={pending} onClick={() => void save()}>
        <FormattedMessage id="device.users.policy.save" defaultMessage="Save rule" />
      </Button>
    </>}>
    <div className="v2-device-users__stack">
      {error && <Callout tone="alert" role="alert">{error}</Callout>}
      {rule?.system && <Callout tone="warn">{androidUserError(intl, new Error('error.agent.androidUsers.appSystem'))}</Callout>}
      {!allowed && <Callout tone="warn"><FormattedMessage id="device.users.changed"
        defaultMessage="This action is no longer available. Close the dialog and check the latest user list." /></Callout>}
      <Field label={intl.formatMessage({ id: 'device.users.policy.exception', defaultMessage: 'User rule' })}>
        <Select value={mode} disabled={pending || rule?.system} onChange={(event) => {
          setMode(event.target.value as UserAppPolicyMode); setConfirmed(false); setError('');
        }}>
          {policyModes.map((item) => <option key={item} value={item}>{intl.formatMessage(modes[item])}</option>)}
        </Select>
      </Field>
      {mode === 'install' && <>
        {versions?.length ? <Field label={intl.formatMessage({ id: 'device.apps.version', defaultMessage: 'Version' })}>
          <Select value={versionId} disabled={pending} onChange={(event) => {
            setVersionId(Number(event.target.value)); setConfirmed(false); setError('');
          }}>
            {versions.map((item) => <option key={item.id} value={item.id}>{item.version} ({item.versionCode})</option>)}
          </Select>
        </Field> : (!appId || !canReadLibrary || versions) && <Callout tone="warn">
          <FormattedMessage id="device.users.apps.versionsFailed" defaultMessage="No installable versions could be loaded for this app." />
        </Callout>}
      </>}
      {sharedUpdate && <Callout tone="warn"><FormattedMessage id="device.users.apps.sharedWarning"
          defaultMessage="Android shares one version across the phone. Installing this APK may update the app for every user who has it, including users without a report." /></Callout>}
      {(removal || sharedUpdate) && <Checkbox checked={confirmed} disabled={pending}
        onChange={(event) => setConfirmed(event.target.checked)}
        label={removal ? intl.formatMessage({ id: 'device.users.policy.removal',
          defaultMessage: 'Allow deletion of this app’s local data for the selected user.' })
          : intl.formatMessage({ id: 'device.users.apps.sharedConfirm', defaultMessage: 'Allow this APK to update the app for other users.' })} />}
    </div>
  </Modal>;
}
