import { useEffect, useState } from 'react';
import { Link } from 'react-router';
import { FormattedMessage, useIntl } from 'react-intl';
import { changeAndroidUserApp, getUserAppPolicy, type AndroidUserApp, type AndroidUserApps } from '../api/androidUsers';
import { appCategory, getVersions, listApplications, type ApplicationVersion } from '../api/applications';
import type { CommandHistoryItem } from '../api/commands';
import { hasInstallIdentity, matchesApp, readUserApps, verifiedApp, type Source } from '../data/androidUserApps';
import { byLabel, isAgentPackage } from '../data/deviceApps';
import { CORE_PAGE_ACCESS } from '../ext/core/access';
import { paths } from '../routes';
import { usePermission } from '../ext/permissions';
import { Button, Callout, Checkbox, Field, Modal, SearchInput, Segmented, Select, SkeletonRows, Table, type Column } from '../ui';
import { appColumns } from './DeviceDetailApps';
import { useUserChange } from './useUserChange';

type Props = {
  number: string; deviceName?: string; configurationId?: number;
  otherUsers: { serialNumber: number; name: string }[]; target: Source; sources: Source[]; inventory: AndroidUserApps; remove?: AndroidUserApp;
  allowed: boolean; close: () => void; saved: (command?: CommandHistoryItem) => void;
};
type Candidate = AndroidUserApp & ({ source: Source } | { applicationId: number });
type Reports = (AndroidUserApps | null)[];

/** Snapshot the other scans only when the picker opens. A changed source invalidates the choice. */
function useOtherReports(number: string, sources: Source[], skip: boolean) {
  const [initial] = useState(sources);
  const [reports, setReports] = useState<Reports>();
  useEffect(() => {
    if (skip) return;
    const controller = new AbortController();
    const { signal } = controller;
    void Promise.all(initial.map((u) => readUserApps(number, u.serialNumber, signal).catch(() => null)))
      .then((answers) => { if (!signal.aborted) setReports(answers); });
    return () => controller.abort();
  }, [number, initial, skip]);
  return reports;
}

function onDevice(sources: Source[], reports: Reports, inventory: AndroidUserApps): Candidate[] {
  const seen = new Set(inventory.apps.map((app) => app.pkg));
  const result: Candidate[] = [];
  for (const report of reports) {
    if (!report) continue;
    const source = sources.find((s) => s.available && s.serialNumber === report.serialNumber &&
      s.appsCollectedAt === report.collectedAt && s.appCount === report.apps.length);
    if (!source) continue;
    for (const app of report.apps) {
      if (seen.has(app.pkg) || !verifiedApp(app)) continue;
      seen.add(app.pkg);
      result.push({ ...app, source });
    }
  }
  return result.sort(byLabel);
}

export function useLibrary(active: boolean) {
  const [apps, setApps] = useState<Candidate[] | null>();
  useEffect(() => {
    if (!active) return;
    let disposed = false;
    void listApplications().then((rows) => {
      if (disposed) return;
      setApps(rows.filter((a) => appCategory(a) === 'uploaded' && a.pkg && !isAgentPackage(a.pkg))
        .map((a) => ({ applicationId: a.id, pkg: a.pkg, label: a.name || a.pkg, versionCode: a.versionCode, versionName: a.version }))
        .sort(byLabel));
    }).catch(() => { if (!disposed) setApps(null); });
    return () => { disposed = true; };
  }, [active]);
  return apps;
}

export function installableUserAppVersions(rows: ApplicationVersion[], libraryId: number) {
  return rows.filter((v) => v.applicationId === libraryId && Number.isSafeInteger(v.id) && v.id > 0 &&
    Number.isSafeInteger(v.versionCode) && (v.versionCode ?? 0) > 0 && (v.url || v.urlArm64 || v.urlArmeabi || v.parts))
    .sort((a, b) => b.versionCode! - a.versionCode!);
}

export function UserAppDialog({ number, deviceName, configurationId, otherUsers, target, sources, inventory, remove, allowed, close, saved }: Props) {
  const intl = useIntl();
  const { busy, error, errorKey, submit, clearError } = useUserChange(number, close, saved);
  const canReadLibrary = usePermission(CORE_PAGE_ACCESS.apps);
  const [mode, setMode] = useState<'device' | 'library'>('device');
  const [query, setQuery] = useState('');
  const [choice, setChoice] = useState<Candidate>();
  const [versions, setVersions] = useState<ApplicationVersion[] | null>();
  const [versionId, setVersionId] = useState<number>();
  const [confirmed, setConfirmed] = useState(false);
  const serial = target.serialNumber;
  const blockedByConfiguration = /^error\.agent\.androidUsers\.app(ProfileInstall|ProfileUninstall|VersionPinned)$/.test(errorKey ?? '');
  const canReadConfiguration = usePermission(CORE_PAGE_ACCESS.configurations);
  const [profileName, setProfileName] = useState('');
  useEffect(() => {
    setProfileName('');
    if (!blockedByConfiguration) return;
    const controller = new AbortController();
    void getUserAppPolicy(number, serial, controller.signal).then((policy) => {
      if (!controller.signal.aborted && policy?.profileName) setProfileName(policy.profileName);
    }).catch(() => undefined);
    return () => controller.abort();
  }, [number, serial, blockedByConfiguration]);
  const reports = useOtherReports(number, sources.filter((s) => s.serialNumber !== serial), !!remove);
  const fromLibrary = mode === 'library' && canReadLibrary;
  const library = useLibrary(fromLibrary);
  const libraryId = choice && 'applicationId' in choice ? choice.applicationId : undefined;
  const app = remove ?? choice;
  const source = choice && 'source' in choice ? choice.source : undefined;
  const current = allowed && (!source || sources.some((u) => u.available && u.serialNumber === source.serialNumber &&
    u.name === source.name && u.appsCollectedAt === source.appsCollectedAt)) && (!libraryId || canReadLibrary);

  useEffect(() => {
    if (!libraryId || !canReadLibrary) return;
    let disposed = false;
    void getVersions(libraryId).then((rows) => {
      if (disposed) return;
      const options = installableUserAppVersions(rows, libraryId);
      setVersions(options);
      setVersionId(options[0]?.id);
    }).catch(() => { if (!disposed) setVersions(null); });
    return () => { disposed = true; };
  }, [libraryId, canReadLibrary]);

  const selectedVersion = versions?.find((v) => v.id === versionId);
  const save = () => {
    if (!current) return;
    if (remove && hasInstallIdentity(remove)) {
      return submit(() => changeAndroidUserApp(number, serial, {
        action: 'uninstall', packageName: remove.pkg, versionCode: remove.versionCode,
        signerSha256: remove.signerSha256, firstInstallTime: remove.firstInstallTime,
      }));
    }
    if (choice && source && verifiedApp(choice)) {
      return submit(() => changeAndroidUserApp(number, serial, {
        action: 'installExisting', packageName: choice.pkg, versionCode: choice.versionCode,
        signerSha256: choice.signerSha256, sourceSerialNumber: source.serialNumber,
      }));
    }
    const versionCode = selectedVersion?.versionCode;
    if (choice && libraryId && confirmed && selectedVersion && versionCode && reports) {
      return submit(() => changeAndroidUserApp(number, serial, {
        action: 'install', applicationId: libraryId, versionId: selectedVersion.id, confirmSharedUpdate: true,
        packageName: choice.pkg, versionCode,
      }));
    }
  };

  const title = remove
    ? intl.formatMessage({ id: 'device.users.apps.removeTitle', defaultMessage: 'Uninstall app?', description: 'DESTRUCTIVE: Removes app data for one user.' })
    : intl.formatMessage({ id: 'device.users.apps.install', defaultMessage: 'Install app' });
  const rows = fromLibrary ? library : reports && onDevice(sources, reports, inventory);
  const needle = query.trim().toLowerCase();
  const columns: Column<Candidate>[] = appColumns(intl);
  if (!fromLibrary) columns.push({
    key: 'source', header: intl.formatMessage({ id: 'device.users.apps.from', defaultMessage: 'Available from' }),
    cell: (a) => 'source' in a && <bdi>{a.source.name} (#{a.source.serialNumber})</bdi>,
    className: 'v2-device-users__name',
  });
  columns.push({
    key: 'choose', shrink: true, headerHidden: true, align: 'right',
    header: intl.formatMessage({ id: 'device.users.actions', defaultMessage: 'Actions' }),
    cell: (a) => <Button size="sm" onClick={() => setChoice(a)} disabled={!current}>
      <FormattedMessage id="device.users.apps.select" defaultMessage="Select" />
    </Button>,
  });
  const matchingReports = reports?.filter((report): report is AndroidUserApps => !!report &&
    sources.some((user) => user.available && user.serialNumber === report.serialNumber &&
      user.appsCollectedAt === report.collectedAt && user.appCount === report.apps.length));
  const affected = otherUsers.filter((user) => matchingReports?.some((report) =>
    report.serialNumber === user.serialNumber && report.apps.some((installed) => installed.pkg === app?.pkg)));
  const unknown = otherUsers.filter((user) => !matchingReports?.some((report) => report.serialNumber === user.serialNumber));
  const formatUsers = (users: typeof otherUsers) => intl.formatList(users.map((user) => user.name + " (#" + user.serialNumber + ")"));
  return <Modal open onClose={() => { if (!busy) close(); }} size={app ? 'md' : 'lg'} role={remove ? 'alertdialog' : 'dialog'}
    title={title} description={intl.formatMessage({ id: 'device.users.target', defaultMessage: '{device} · {user} · Serial {serial}' },
      { device: deviceName || number, user: target.name, serial: String(serial) })}
    footer={<>
      <Button size="lg" variant="ghost" disabled={busy} onClick={close}><FormattedMessage id="device.users.cancel" defaultMessage="Cancel" /></Button>
      {choice && <Button size="lg" disabled={busy} onClick={() => {
        setChoice(undefined); setVersions(undefined); setVersionId(undefined); setConfirmed(false); clearError();
      }}><FormattedMessage id="device.users.apps.back" defaultMessage="Back" /></Button>}
      {app && <Button size="lg" variant={remove ? 'danger-primary' : 'primary'} pending={busy}
        disabled={!current || (!!libraryId && (!confirmed || !selectedVersion || !reports))} onClick={() => void save()}>
        {remove ? <FormattedMessage id="device.users.apps.uninstall" defaultMessage="Uninstall"
          description="DESTRUCTIVE: Removes this app and its local data for one user." /> : title}
      </Button>}
    </>}>
    <div className="v2-device-users__stack">
      {!current && <Callout tone="warn" role="alert"><FormattedMessage id="device.users.changed"
        defaultMessage="This action is no longer available. Close the dialog and check the latest user list." /></Callout>}
      {error && <Callout role="alert" tone="alert">{error}
        {blockedByConfiguration && profileName && <div><FormattedMessage id="device.users.policy.profile" defaultMessage="Device configuration: {profile}"
          values={{ profile: profileName }} /></div>}
        {blockedByConfiguration && canReadConfiguration && configurationId != null &&
          <Link to={`${paths.configuration(configurationId)}#apps`} target="_blank" rel="noopener">
            <FormattedMessage id="device.users.policy.openConfiguration"
              defaultMessage="Open configuration app rules (opens in a new tab)" />
          </Link>}
      </Callout>}
      {!app ? <>
        {canReadLibrary && <Segmented<'device' | 'library'> value={mode} onChange={(v) => { setMode(v); setQuery(''); }}
          aria-label={intl.formatMessage({ id: 'device.users.apps.source', defaultMessage: 'App source' })}
          options={[
            { value: 'device', label: intl.formatMessage({ id: 'device.users.apps.device', defaultMessage: 'On device' }) },
            { value: 'library', label: intl.formatMessage({ id: 'device.users.apps.library', defaultMessage: 'MDMesh library' }) },
          ]} />}
        {reports?.includes(null) && <Callout tone="warn"><FormattedMessage id="device.users.apps.partial"
          defaultMessage="Some app reports could not be loaded. Other users may also have these apps." /></Callout>}
        <SearchInput aria-label={intl.formatMessage({ id: 'device.users.apps.search', defaultMessage: 'Search apps' })}
          placeholder={intl.formatMessage({ id: 'device.users.apps.fields', defaultMessage: 'Name, package or version' })}
          value={query} onChange={setQuery} />
        {rows === null ? <Callout tone="alert" role="alert"><FormattedMessage id="device.users.apps.libraryFailed"
          defaultMessage="Couldn’t load the app library." /></Callout> : !rows ? <SkeletonRows count={4} label={title} />
          : <Table columns={columns} rows={rows.filter((a) => matchesApp(a, needle))}
              rowKey={(a) => 'applicationId' in a ? a.applicationId : a.pkg} aria-label={title}
              empty={!needle && !fromLibrary
                ? <FormattedMessage id="device.users.apps.noSource" defaultMessage="No additional apps with verified details are available from running users." />
                : <FormattedMessage id="device.users.apps.noMatch" defaultMessage="No apps match this search." />} />}
      </> : <>
        <div className="v2-device-apps__name">
          <strong><bdi>{app.label}</bdi></strong>
          <div className="v2-device-meta"><bdi>{app.pkg}</bdi>{!libraryId && <> · {app.versionName} ({app.versionCode})</>}</div>
        </div>
        {remove ? <Callout tone="alert"><FormattedMessage id="device.users.apps.removeWarning"
          description="DESTRUCTIVE: Warn about permanent local data loss on uninstall."
          defaultMessage="Uninstalling permanently deletes this app’s local data for the selected user. Linked clone profiles may also lose the app." /></Callout>
          : source ? <Callout><FormattedMessage id="device.users.apps.existingWarning"
            defaultMessage="Install the version already on this device from {user} without copying accounts, data or permissions."
            values={{ user: <bdi>{source.name} (#{source.serialNumber})</bdi> }} /></Callout>
          : !canReadLibrary ? null : versions === undefined || !reports ? <SkeletonRows count={2} label={title} />
          : !versions?.length ? <Callout tone="alert" role="alert"><FormattedMessage id="device.users.apps.versionsFailed"
              defaultMessage="No installable versions could be loaded for this app." /></Callout>
          : <>
            <Field label={intl.formatMessage({ id: 'device.apps.version', defaultMessage: 'Version' })}>
              <Select value={String(versionId)} disabled={busy}
                onChange={(e) => { setVersionId(Number(e.target.value)); setConfirmed(false); clearError(); }}>
                {versions.map((v) => <option key={v.id} value={v.id}>{v.version} ({v.versionCode})</option>)}
              </Select>
            </Field>
            <Callout tone="warn"><FormattedMessage id="device.users.apps.sharedWarning"
              defaultMessage="Android shares one version across the phone. Installing this APK may update the app for every user who has it, including users without a report." />
            </Callout>
            <Checkbox disabled={busy} checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}
              label={intl.formatMessage({ id: 'device.users.apps.sharedConfirm', defaultMessage: 'Allow this APK to update the app for other users.' })} />
          </>}
        {reports && !!affected.length && <div><FormattedMessage id="device.users.apps.affected"
          defaultMessage="Also reported by {users}" values={{ users: <bdi>{formatUsers(affected)}</bdi> }} /></div>}
        {reports && !!unknown.length && <div><FormattedMessage id="device.users.apps.unknownUsers"
          defaultMessage="No current app report for {users}." values={{ users: <bdi>{formatUsers(unknown)}</bdi> }} /></div>}
      </>}
    </div>
  </Modal>;
}
