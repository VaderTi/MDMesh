// Dialogs that act on a set of devices (the Devices list's bulk bar and row menus; any page with a device selection):
// run an action, move to a configuration, delete. Same operations, payloads and toasts as the v0.3 console's bulk
// dialogs, on <Modal> (Escape, focus trap, focus return). Each takes `open`: keep it mounted while closed (its content
// from useStickyValue, a fresh `key` per opening) so it animates out. Not in the barrel (API code): import from
// '../ui/BulkModals'.
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { defineMessages, FormattedMessage, useIntl } from 'react-intl';
import { listApplications, type Application } from '../api/applications';
import {
  ACTION_TEMPLATES,
  buildInstallCommand,
  bulkInstallToast,
  bulkQueueCommand,
  bulkToast,
  commandErrorText,
  isBulkForbidden,
  mayHaveBeenQueued,
  type AppInstallSpec,
  type CommandTemplateExt,
} from '../api/commands';
import {
  getConfigurationApps,
  getConfigurations,
  type Configuration,
  type ConfigurationSummary,
} from '../api/configurations';
import { bulkDeletePartial, bulkErrorText, bulkSetConfiguration, deleteDevicesBulk } from '../api/devices';
import { EXIT_PIN_RULE, exitPinValid } from '../data/configurationRules';
import { appLabel, repeatedApps } from '../pages/configurations/assignmentRules';
import {
  buildKioskPayload,
  configuredKiosk,
  CONFIGURED_KIOSK_COMMAND,
  configuredKioskSummary,
  EXIT_PIN_HELP,
  EXIT_PIN_PLACEHOLDER,
  kioskBlocker,
  kioskTheme,
  type ConfiguredKiosk,
  type KioskChoice,
} from '../data/kiosk';
import { useToast } from './toast';
import { Button } from './Button';
import { Callout } from './Card';
import { CommandTargets } from './CommandTargets';
import { queueOutcomes, queueReceipt, type BulkReceipt, type QueueOutcome } from './BulkQueueSummary';
import { EmptyState } from './EmptyState';
import { ErrorState } from './ErrorState';
import { Eyebrow, Field } from './Field';
import { Checkbox, Input, SearchInput, Select } from './Input';
import { Modal } from './Modal';
import { PasswordInput } from './Password';
import { Segmented } from './Segmented';
import { SkeletonRows } from './Skeleton';
import { Tooltip } from './Tooltip';
import './BulkModals.css';
import { apiErrorText, asSentence } from '../api/errorText';

const plural = (n: number, word = 'device') => `${n} ${word}${n === 1 ? '' : 's'}`;
const errText = apiErrorText;

// ---------------------------------------------------------------------------------------------------------------
// Run action
// ---------------------------------------------------------------------------------------------------------------

// Only safe + disruptive actions run in bulk: the server refuses the destructive ones (isBulkForbidden) there,
// and kiosk-enter has its own steps (Return to configured kiosk, and Custom kiosk's Library picker). Same rule as
// the classic BulkActionModal.
const BULK_GROUPS: Array<{ id: 'safe' | 'disruptive'; title: string }> = [
  { id: 'safe', title: 'Actions' },
  { id: 'disruptive', title: 'Disruptive' },
];

function bulkable(t: CommandTemplateExt): boolean {
  if (isBulkForbidden(t.request.type)) return false;
  return t.key !== 'kiosk-enter';
}

/** A Library app as an install spec (single url or split bundle parts); null when nothing is hosted. */
function specForApp(app: Application): AppInstallSpec | null {
  let parts: { url: string; sha256?: string }[] | undefined;
  if (app.parts) {
    try {
      const arr = JSON.parse(app.parts) as { url: string; sha256?: string }[];
      if (Array.isArray(arr) && arr.length) parts = arr;
    } catch {
      parts = undefined;
    }
  }
  if (!parts && !app.url) return null;
  return { url: app.url ?? '', packageName: app.pkg, versionCode: app.versionCode, parts };
}

type Step =
  | { kind: 'catalog' }
  | { kind: 'params'; t: CommandTemplateExt }
  | { kind: 'apps' }
  | { kind: 'install'; app: Application; label: string }
  | { kind: 'kiosk' }
  | { kind: 'configured' };

/** The selected devices of one configuration, and its kiosk (null: skipped, `skip` says why). */
interface KioskGroup {
  key: string;
  name: string;
  ids: number[];
  kiosk: ConfiguredKiosk | null;
  skip?: string;
}

/**
 * The selection by configuration, each with the kiosk its configuration defines (configuredKiosk), for "Return to
 * configured kiosk". Throws when the configurations or a kiosk configuration's apps can't be loaded.
 */
async function loadKioskGroups(
  deviceIds: number[],
  devices: ReadonlyArray<{ id: number; configurationId?: number }>,
): Promise<KioskGroup[]> {
  const byConfig = new Map<number | undefined, number[]>();
  for (const id of deviceIds) {
    const cid = devices.find((d) => d.id === id)?.configurationId;
    byConfig.set(cid, [...(byConfig.get(cid) ?? []), id]);
  }
  const configs = await getConfigurations();
  const groups: KioskGroup[] = [];
  for (const [cid, ids] of byConfig) {
    const cfg = cid == null ? undefined : configs.find((c) => c.id === cid);
    const key = String(cid ?? 'none');
    if (cid == null) {
      groups.push({ key, name: 'No configuration', ids, kiosk: null, skip: 'no configuration, so no configured kiosk' });
    } else if (!cfg) {
      groups.push({ key, name: `Configuration ${cid}`, ids, kiosk: null, skip: 'its configuration isn’t available to you' });
    } else if (cfg.kioskMode !== true) {
      groups.push({ key, name: cfg.name, ids, kiosk: null, skip: 'kiosk mode is off in this configuration' });
    } else {
      const kiosk = configuredKiosk(cfg, await getConfigurationApps(cid));
      groups.push(
        kiosk && kiosk.apps.length
          ? { key, name: cfg.name, ids, kiosk }
          : { key, name: cfg.name, ids, kiosk: null, skip: 'no app is set to Install and shown in kiosk' },
      );
    }
  }
  // Devices that return first, then the skipped ones; by name within each.
  return groups.sort((a, b) => Number(!a.kiosk) - Number(!b.kiosk) || a.name.localeCompare(b.name));
}

/** Library apps, loaded when a step needs them. */
function useLibrary(enabled: boolean) {
  const [apps, setApps] = useState<Application[] | null>(null);
  const [err, setErr] = useState<string | null>(null);
  useEffect(() => {
    if (!enabled || apps) return;
    let cancelled = false;
    listApplications()
      .then((r) => {
        if (!cancelled) setApps(r);
      })
      .catch((e) => {
        if (!cancelled) setErr(errText(e) || 'Failed to load apps');
      });
    return () => {
      cancelled = true;
    };
  }, [enabled, apps]);
  return { apps, err };
}

const bulkModalMessages = defineMessages<{
  partlySent: { queued: number; skipped: number; rest: number; reason: string };
  partlyUnconfirmed: { queued: number; skipped: number; unconfirmed: number; rest: number; reason: string };
}>({
  partlySent: {
    id: 'devices.bulk.partlySent',
    defaultMessage:
      'Queued for {queued, plural, one {# device} other {# devices}}{skipped, plural, =0 {} other { (# skipped)}}; not sent to {rest, plural, one {# device} other {# devices}}: {reason}',
    description:
      'A send to several devices that stopped part-way: queued, skipped by the server, and not sent; reason is why the rest were not sent',
  },
  partlyUnconfirmed: {
    id: 'devices.bulk.partlyUnconfirmed',
    defaultMessage:
      'Queued for {queued, plural, one {# device} other {# devices}}{skipped, plural, =0 {} other { (# skipped)}}; unconfirmed for {unconfirmed, plural, one {# device} other {# devices}}, which may have it already{rest, plural, =0 {} one {; not sent to # device} other {; not sent to # devices}}: {reason}',
    description:
      'A send to several devices whose answer was lost part-way: queued, skipped by the server, sent but not confirmed (the server may have queued it), and not sent; reason is the lost answer',
  },
});

export function RunActionModal({
  open = true,
  deviceIds: selectedIds,
  devices: selectedRows,
  pageRows,
  focusOnClose,
  onClose,
  onDone,
}: {
  open?: boolean;
  deviceIds: number[];
  devices: ReadonlyArray<{ id: number; configurationId?: number; description?: string; number?: string }>;
  pageRows?: ReadonlyArray<{ id: number }>;
  focusOnClose?: () => boolean;
  onClose: () => void;
  /** Queue results, including skips and requests whose answers were lost. */
  onDone: (receipt: BulkReceipt) => void;
}) {
  const toast = useToast();
  const intl = useIntl();
  // DevicesPage gives every opening a fresh key. Never silently shrink a reviewed batch to one quick command.
  const [{ deviceIds, devices }] = useState(() => ({ deviceIds: [...new Set(selectedIds)], devices: selectedRows }));
  const currentIds = new Set(selectedIds);
  const currentRows = new Map(selectedRows.map((row) => [row.id, row]));
  const changed = !deviceIds.length || currentIds.size !== deviceIds.length
    || deviceIds.some((id) => !currentIds.has(id) || !currentRows.has(id))
    || devices.some((row) => {
      const current = currentRows.get(row.id);
      return current?.number !== row.number || current?.description !== row.description || current?.configurationId !== row.configurationId;
    });
  function targets(ids: number[]) {
    const page = pageRows && new Set(pageRows.map((row) => row.id));
    return <CommandTargets targets={ids.map((id) => {
      const row = currentRows.get(id);
      return { number: row?.number || `#${id}`, description: row?.description, offPage: page && !page.has(id) };
    })} />;
  }
  const n = deviceIds.length;
  const [step, setStep] = useState<Step>({ kind: 'catalog' });
  const [values, setValues] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [appQuery, setAppQuery] = useState('');
  const library = useLibrary(step.kind === 'apps' || step.kind === 'kiosk');

  // kiosk step state
  const [mode, setMode] = useState<KioskChoice['mode']>('launcher');
  const [pkgs, setPkgs] = useState<Set<string>>(new Set());
  const [exitMode, setExitMode] = useState<KioskChoice['exitMode']>('gesture');
  const [password, setPassword] = useState('');
  // The PIN's error shows once the field is left, not while the first digits are typed.
  const [pinLeft, setPinLeft] = useState(false);

  // configured-kiosk step state
  const [groups, setGroups] = useState<KioskGroup[] | null>(null);
  const [groupsErr, setGroupsErr] = useState<string | null>(null);
  const [groupsAttempt, setGroupsAttempt] = useState(0);
  const [sendErr, setSendErr] = useState<string | null>(null);
  const customKiosk = intl.formatMessage({ id: 'devices.bulk.customKiosk', defaultMessage: 'Custom kiosk' });
  const returnKiosk = intl.formatMessage({ id: 'devices.bulk.returnKiosk', defaultMessage: 'Return to configured kiosk' });
  useEffect(() => {
    if (step.kind !== 'configured') return;
    let cancelled = false;
    setGroups(null);
    setGroupsErr(null);
    loadKioskGroups(deviceIds, devices)
      .then((g) => {
        if (!cancelled) setGroups(g);
      })
      .catch((e) => {
        if (!cancelled) setGroupsErr(errText(e) || 'request failed');
      });
    return () => {
      cancelled = true;
    };
  }, [step.kind, deviceIds, devices, groupsAttempt]);

  const finish = (action: string, outcomes: QueueOutcome[]) => {
    onDone(queueReceipt(action, outcomes, devices));
    onClose();
  };

  function failed(action: string, error: unknown, ids = deviceIds, skipped: QueueOutcome[] = []) {
    const reason = commandErrorText(error);
    if (mayHaveBeenQueued(error)) {
      finish(action, [...skipped, ...ids.map((id) => ({ id, state: 'unconfirmed' as const, reason }))]);
    } else {
      setSendErr(intl.formatMessage({ id: 'devices.bulk.refused', defaultMessage: 'Couldn’t queue the command: {reason}' },
        { reason: asSentence(reason) }));
    }
  }

  async function run(t: CommandTemplateExt, vals: Record<string, string>) {
    setBusy(true);
    setSendErr(null);
    try {
      const req = t.build ? t.build(vals) : t.request;
      const res = await bulkQueueCommand(deviceIds, req);
      const outcomes = queueOutcomes(deviceIds, res);
      if (!outcomes.some((row) => row.state === 'unconfirmed')) {
        const skipped = res.skipped?.length ?? 0;
        const text = `Queued for ${plural(res.queued)}` + (skipped ? ` (${skipped} skipped)` : '') + '.';
        toast.push(...bulkToast(intl, t.label, res.queued, skipped, text, res.withoutCapability?.length));
      }
      finish(t.label, outcomes);
    } catch (e) {
      failed(t.label, e);
    } finally {
      setBusy(false);
    }
  }

  async function runInstall(app: Application, label: string, action: string) {
    const spec = specForApp(app);
    if (!spec) {
      toast.push('err', 'Not installable', `${label} has no hosted APK.`);
      return;
    }
    setBusy(true);
    setSendErr(null);
    try {
      const res = await bulkQueueCommand(deviceIds, buildInstallCommand(spec));
      const outcomes = queueOutcomes(deviceIds, res);
      if (!outcomes.some((row) => row.state === 'unconfirmed')) toast.push(...bulkInstallToast(intl, label, res));
      finish(action, outcomes);
    } catch (e) {
      failed(action, e);
    } finally {
      setBusy(false);
    }
  }

  async function enterKiosk() {
    setBusy(true);
    setSendErr(null);
    try {
      const choice: KioskChoice = { mode, packages: Array.from(pkgs), exitMode, password };
      // One command per configuration, each carrying that configuration's launcher theme (classic BulkKioskModal).
      const groups = new Map<number | undefined, number[]>();
      for (const id of deviceIds) {
        const cid = devices.find((d) => d.id === id)?.configurationId;
        groups.set(cid, [...(groups.get(cid) ?? []), id]);
      }
      const configs: Configuration[] = await getConfigurations().catch(() => []);
      let queued = 0;
      let skipped = 0;
      let sent = 0;
      let sending: number[] = [];
      const outcomes: QueueOutcome[] = [];
      try {
        for (const [cid, ids] of groups) {
          const payload = buildKioskPayload(choice, kioskTheme(configs.find((c) => c.id === cid)));
          sending = ids;
          const res = await bulkQueueCommand(ids, { type: 'kiosk.enter', payload: JSON.stringify(payload) });
          const batch = queueOutcomes(ids, res);
          outcomes.push(...batch);
          if (batch.some((row) => row.state === 'unconfirmed')) {
            const attempted = new Set(outcomes.map((item) => item.id));
            for (const id of deviceIds) if (!attempted.has(id)) outcomes.push({ id, state: 'notSent' });
            finish(customKiosk, outcomes);
            return;
          }
          queued += res.queued ?? 0;
          skipped += res.skipped?.length ?? 0;
          sent += ids.length;
        }
      } catch (e) {
        if (sent === 0 && !mayHaveBeenQueued(e)) throw e;
        // Some configurations' devices already have it: say so, and why the rest don't. Every device is counted once.
        // When the answer was lost, the devices of that request may have it: they are unconfirmed, not "not sent", and
        // count as possibly queued for the toast's tone (red only when no device can have it).
        const reason = asSentence(commandErrorText(e));
        const unconfirmed = mayHaveBeenQueued(e) ? sending.length : 0;
        const completed = new Set(outcomes.map((item) => item.id));
        const interrupted = new Set(sending);
        for (const id of deviceIds) {
          if (!completed.has(id)) outcomes.push({
            id, state: unconfirmed && interrupted.has(id) ? 'unconfirmed' : 'notSent',
            reason: interrupted.has(id) ? reason : undefined,
          });
        }
        const rest = deviceIds.length - sent - unconfirmed;
        const text = unconfirmed
          ? intl.formatMessage(bulkModalMessages.partlyUnconfirmed, { queued, skipped, unconfirmed, rest, reason })
          : intl.formatMessage(bulkModalMessages.partlySent, { queued, skipped, rest, reason });
        toast.push(...bulkToast(intl, customKiosk, queued + unconfirmed, skipped + unconfirmed + rest, text));
        finish(customKiosk, outcomes);
        return;
      }
      toast.push(...bulkToast(intl, customKiosk, queued, skipped, `Queued for ${plural(queued)}` + (skipped ? ` (${skipped} skipped)` : '') + '.'));
      finish(customKiosk, outcomes);
    } catch (e) {
      failed(customKiosk, e);
    } finally {
      setBusy(false);
    }
  }

  /** One `kiosk.enter` for the devices whose configuration has a kiosk; the server fills in each one's own. */
  async function returnToConfiguredKiosk() {
    if (!groups) return;
    setBusy(true);
    setSendErr(null);
    const ready = groups.filter((g) => g.kiosk).flatMap((g) => g.ids);
    const unavailable = groups.filter((group) => !group.kiosk).flatMap((group) =>
      group.ids.map((id) => ({ id, state: 'skipped' as const, reason: group.skip })));
    try {
      const res = await bulkQueueCommand(ready, { type: 'kiosk.enter', payload: CONFIGURED_KIOSK_COMMAND });
      const outcomes = [...queueOutcomes(ready, res), ...unavailable];
      if (outcomes.some((row) => row.state === 'unconfirmed')) {
        finish(returnKiosk, outcomes);
        return;
      }
      const skipped = unavailable.length + (res.skipped?.length ?? 0);
      toast.push(
        ...bulkToast(
          intl,
          returnKiosk,
          res.queued ?? 0,
          skipped,
          `Queued for ${plural(res.queued ?? 0)}` + (skipped ? ` (${skipped} skipped)` : '') + '.',
        ),
      );
      finish(returnKiosk, outcomes);
    } catch (e) {
      failed(returnKiosk, e, ready, unavailable);
    } finally {
      setBusy(false);
    }
  }

  function pick(t: CommandTemplateExt) {
    setSendErr(null);
    if ((t.params && t.params.length > 0) || t.confirm || (n > 1 && t.group === 'disruptive')) {
      setValues({});
      setStep({ kind: 'params', t });
      return;
    }
    void run(t, {});
  }

  function togglePkg(pkg: string) {
    setPkgs((prev) => {
      if (mode === 'single') return new Set(prev.has(pkg) ? [] : [pkg]);
      const next = new Set(prev);
      if (next.has(pkg)) next.delete(pkg);
      else next.add(pkg);
      return next;
    });
  }
  function switchMode(m: KioskChoice['mode']) {
    setMode(m);
    if (m === 'single' && pkgs.size > 1) setPkgs(new Set([Array.from(pkgs)[0]]));
  }

  const appLabels = useMemo(() => {
    const apps = (library.apps ?? []).map((a) => ({
      ...a, version: a.version || (a.versionCode != null ? `#${a.versionCode}` : undefined),
    }));
    const repeated = repeatedApps(apps);
    return new Map(apps.map((a) => [a.id, repeated.get(a.id) ?? appLabel(a)]));
  }, [library.apps]);
  const filteredApps = useMemo(
    () => (library.apps ?? []).filter((a) => {
      const text = step.kind === 'apps' ? appLabels.get(a.id)! : `${a.name} ${a.pkg}`;
      return text.toLowerCase().includes(appQuery.toLowerCase());
    }),
    [library.apps, appLabels, appQuery, step.kind],
  );

  const back = (
    <Button size="lg" autoFocus={step.kind === 'install' || (step.kind === 'params' && step.t.group === 'disruptive')} disabled={busy}
      onClick={() => { setSendErr(null); setStep({ kind: step.kind === 'install' ? 'apps' : 'catalog' }); }}>
      Back
    </Button>
  );

  let title = `Run action on ${plural(n)}`;
  let description: string | undefined;
  let body: ReactNode;
  let footer: ReactNode;

  if (changed && open && !busy) {
    title = intl.formatMessage({ id: 'devices.bulk.changed', defaultMessage: 'Device selection changed' });
    body = <Callout tone="warn" role="alert">
      <FormattedMessage id="devices.bulk.reviewAgain" defaultMessage="Close this dialog and check the selected devices before running the action." />
    </Callout>;
    footer = <Button size="lg" onClick={onClose}><FormattedMessage id="devices.bulk.close" defaultMessage="Close" /></Button>;
  } else if (step.kind === 'catalog') {
    body = (
      <>
        {BULK_GROUPS.map((g) => (
          <ActionGroup key={g.id} title={g.title}>
            {ACTION_TEMPLATES.filter(bulkable)
              .filter((t) => (t.group ?? 'safe') === g.id)
              .map((t) => {
                return (
                  <Tooltip key={t.key} content={t.description}>
                    <Button variant={t.danger ? 'danger' : 'secondary'} disabled={busy} onClick={() => pick(t)}>
                      {t.label}
                    </Button>
                  </Tooltip>
                );
              })}
          </ActionGroup>
        ))}
        <ActionGroup title="Apps">
          <Button disabled={busy} onClick={() => { setSendErr(null); setStep({ kind: 'apps' }); }}>
            Install app
          </Button>
        </ActionGroup>
        <ActionGroup title="Kiosk">
          <Tooltip content="Puts each device back into the kiosk its configuration defines.">
            <Button
              disabled={busy}
              onClick={() => {
                setSendErr(null);
                setStep({ kind: 'configured' });
              }}
            >
              {returnKiosk}
            </Button>
          </Tooltip>
          <Tooltip content="Locks the devices to apps you pick now, as a one-time kiosk their configurations don’t define.">
            <Button disabled={busy} onClick={() => { setSendErr(null); setStep({ kind: 'kiosk' }); }}>
              {customKiosk}
            </Button>
          </Tooltip>
        </ActionGroup>
      </>
    );
    footer = (
      <Button size="lg" disabled={busy} onClick={onClose}>
        Close
      </Button>
    );
  } else if (step.kind === 'params') {
    const t = step.t;
    const missing = t.params?.find((p) => p.required && !values[p.key]);
    const review = n > 1 && t.group === 'disruptive';
    const action = t.key === 'kiosk-exit'
      ? intl.formatMessage({ id: 'devices.bulk.exitKiosk', defaultMessage: 'Exit kiosk on {count, plural, one {# device} other {# devices}}' }, { count: n })
      : intl.formatMessage({ id: 'devices.bulk.action', defaultMessage: '{action} {count, plural, one {# device} other {# devices}}' }, { action: t.label, count: n });
    title = review ? action : t.title ?? t.label;
    description = t.description;
    body = (
      <>
        {review ? targets(deviceIds) : <p className="v2-bulkmodal__text">
          This will run on <strong>{plural(n)}</strong>.
        </p>}
        {t.params?.map((p) =>
          p.kind === 'password' ? (
            <Field key={p.key} label={p.label}>
              <PasswordInput
                placeholder={p.placeholder}
                value={values[p.key] ?? ''}
                onChange={(e) => setValues((v) => ({ ...v, [p.key]: e.target.value }))}
              />
            </Field>
          ) : (
            <Field key={p.key} label={p.required ? p.label : `${p.label} (optional)`}>
              <Input
                type={p.kind === 'number' ? 'number' : 'text'}
                placeholder={p.placeholder}
                required={p.required}
                value={values[p.key] ?? ''}
                onChange={(e) => setValues((v) => ({ ...v, [p.key]: e.target.value }))}
              />
            </Field>
          ),
        )}
      </>
    );
    footer = (
      <>
        {back}
        <Button
          size="lg"
          variant={t.group === 'destructive' ? 'danger-primary' : 'primary'}
          disabled={!!missing}
          disabledReason={
            missing ? (
              <FormattedMessage id="devices.bulk.blocked.param" defaultMessage="Fill in {field}." values={{ field: missing.label }} />
            ) : undefined
          }
          pending={busy}
          pendingLabel="Queueing"
          onClick={() => {
            void run(t, values);
          }}
        >
          {review || t.danger ? action : `Send to ${plural(n)}`}
        </Button>
      </>
    );
  } else if (step.kind === 'apps') {
    title = `Install app on ${plural(n)}`;
    body = (
      <>
        <SearchInput aria-label="Filter apps" placeholder="Filter apps" value={appQuery} onChange={setAppQuery} />
        <LibraryState apps={library.apps} err={library.err} empty={filteredApps.length === 0} />
        {filteredApps.length > 0 ? (
          <div className="v2-bulkmodal__grid">
            {filteredApps.map((app) => {
              const label = appLabels.get(app.id)!;
              return <Button key={app.id} className="v2-btn--wrap" disabled={busy}
                onClick={() => setStep({ kind: 'install', app, label })}>{label}</Button>;
            })}
          </div>
        ) : null}
      </>
    );
    footer = back;
  } else if (step.kind === 'install') {
    const action = intl.formatMessage({ id: 'devices.bulk.installAction', defaultMessage: 'Install {app}' }, { app: step.label });
    title = action;
    body = targets(deviceIds);
    footer = <>
      {back}
      <Button size="lg" variant="primary" pending={busy}
        pendingLabel={<FormattedMessage id="apps.deploy.pending" defaultMessage="Deploying" />}
        onClick={() => void runInstall(step.app, step.label, action)}>
        <FormattedMessage id="devices.bulk.installOn" defaultMessage="Install on {count, plural, one {# device} other {# devices}}" values={{ count: n }} />
      </Button>
    </>;
  } else if (step.kind === 'configured') {
    const ready = groups?.filter((g) => g.kiosk) ?? [];
    const readyCount = ready.reduce((k, g) => k + g.ids.length, 0);
    // Until the configurations answer, the count is unknown: no "0 devices", and no "none has a kiosk"
    const known = groups !== null && !groupsErr;
    title = 'Return to configured kiosk?';
    description = 'Each device goes back into the kiosk its configuration defines. Devices without one are skipped.';
    body = (
      <>
        {groupsErr ? (
          <ErrorState thing="the configurations’ kiosks" detail={groupsErr} onRetry={() => setGroupsAttempt((k) => k + 1)} />
        ) : !groups ? (
          <SkeletonRows compact count={2} label="Loading the configurations’ kiosks" />
        ) : (
          <ul className="v2-bulkmodal__kiosks" aria-label="By configuration">
            {groups.map((g) => (
              <li key={g.key} className={g.kiosk ? undefined : 'is-skipped'}>
                <strong>{g.name}</strong> · {plural(g.ids.length)}:{' '}
                {g.kiosk ? (
                  <>
                    {configuredKioskSummary(g.kiosk)}
                    {g.kiosk.mainAppLeftOut ? '. Its main app isn’t set to Install and shown in kiosk, so the kiosk leaves it out' : ''}
                  </>
                ) : (
                  `skipped, ${g.skip}`
                )}
              </li>
            ))}
          </ul>
        )}
        {n > 1 && readyCount > 0 && targets(ready.flatMap((group) => group.ids))}
      </>
    );
    footer = (
      <>
        {back}
        <Button
          size="lg"
          variant="primary"
          disabled={readyCount === 0}
          disabledReason={
            groupsErr ? (
              <FormattedMessage
                id="devices.bulk.blocked.kiosksFailed"
                defaultMessage="The configurations’ kiosks couldn’t be loaded."
              />
            ) : !groups ? (
              <FormattedMessage id="devices.bulk.blocked.kiosksLoading" defaultMessage="Loading the configurations’ kiosks." />
            ) : (
              <FormattedMessage
                id="devices.bulk.blocked.noKiosk"
                defaultMessage="None of these devices has a kiosk in its configuration."
              />
            )
          }
          pending={busy}
          pendingLabel="Queueing"
          onClick={() => {
            void returnToConfiguredKiosk();
          }}
        >
          {known ? (
            `Return ${plural(readyCount)} to configured kiosk`
          ) : (
            returnKiosk
          )}
        </Button>
      </>
    );
  } else {
    // A custom kiosk's PIN is new: it follows the configurations' rule.
    const pinError = exitPinValid(password) ? undefined : EXIT_PIN_RULE;
    const blockedBy = kioskBlocker(pkgs.size, mode, pinError);
    const blocker = blockedBy ? <FormattedMessage {...blockedBy} /> : undefined;
    title = `Custom kiosk on ${plural(n)}`;
    description = 'A one-time kiosk with apps you pick now. The devices’ configurations don’t define it.';
    body = (
      <>
        <Segmented
          aria-label="Kiosk mode"
          value={mode}
          onChange={switchMode}
          options={[
            { value: 'launcher', label: 'Allowed apps (launcher grid)' },
            { value: 'single', label: 'Pin a single app' },
          ]}
        />
        <SearchInput aria-label="Filter Library apps" placeholder="Filter Library apps" value={appQuery} onChange={setAppQuery} />
        <LibraryState apps={library.apps} err={library.err} empty={filteredApps.length === 0} />
        {filteredApps.length > 0 ? (
          // I8: one row per app, its checkbox first (as the device page's custom kiosk).
          <div className="v2-bulkmodal__apps" role="group" aria-label={mode === 'single' ? 'App to pin' : 'Allowed apps'}>
            {filteredApps.map((a) => {
              const on = pkgs.has(a.pkg);
              return (
                <label key={a.id ?? a.pkg} className={`v2-bulkmodal__app${on ? ' is-on' : ''}`}>
                  <Checkbox checked={on} disabled={busy} onChange={() => togglePkg(a.pkg)} />
                  <span className="v2-bulkmodal__appmeta">
                    <span className="v2-bulkmodal__appname">{a.name}</span>
                    <span className="v2-bulkmodal__apppkg">{a.pkg}</span>
                  </span>
                </label>
              );
            })}
          </div>
        ) : null}
        <Field label="Exit mode">
          <Select value={exitMode} onChange={(e) => setExitMode(e.target.value as KioskChoice['exitMode'])}>
            <option value="gesture">Gesture</option>
            <option value="visible">Visible button</option>
            <option value="remote">Remote only</option>
          </Select>
        </Field>
        <Field
          label="Kiosk exit PIN"
          help={pinLeft && pinError ? undefined : '6 to 12 digits'}
          error={pinLeft ? pinError : undefined}
        >
          <Tooltip content={EXIT_PIN_HELP}>
            <PasswordInput
              value={password}
              autoComplete="new-password"
              inputMode="numeric"
              toggleLabel="Show PIN"
              placeholder={EXIT_PIN_PLACEHOLDER}
              onChange={(e) => setPassword(e.target.value)}
              onBlur={() => setPinLeft(true)}
            />
          </Tooltip>
        </Field>
        {n > 1 && targets(deviceIds)}
      </>
    );
    footer = (
      <>
        {back}
        <Button
          size="lg"
          variant="primary"
          disabled={!!blocker}
          disabledReason={blocker}
          pending={busy}
          pendingLabel="Queueing"
          onClick={() => {
            void enterKiosk();
          }}
        >
          {`Enter kiosk on ${plural(n)}`}
        </Button>
      </>
    );
  }

  return (
    <Modal
      open={open}
      onClose={busy ? () => undefined : onClose}
      focusOnClose={focusOnClose}
      className={step.kind === 'install' ? 'v2-install-dialog' : undefined}
      title={title}
      description={description}
      dismissOnBackdrop={step.kind === 'catalog'}
      // A kiosk's picks and PIN stay across Back (an action's inputs don't: picking it again clears them).
      dirty={!busy && ((step.kind === 'params' && Object.values(values).some(Boolean)) || pkgs.size > 0 || password !== '')}
      footer={footer}
    >
      {body}
      {sendErr && !changed && <Callout tone="alert" role="alert">{sendErr}</Callout>}
    </Modal>
  );
}

function ActionGroup({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="v2-bulkmodal__group" aria-label={title}>
      <Eyebrow as="h3">{title}</Eyebrow>
      <div className="v2-bulkmodal__grid">{children}</div>
    </section>
  );
}

function LibraryState({ apps, err, empty }: { apps: Application[] | null; err: string | null; empty: boolean }) {
  if (err) return <ErrorState thing="the library" detail={err} />;
  if (!apps) return <SkeletonRows compact count={4} label="Loading the library" />;
  if (empty)
    return (
      <EmptyState bare title={apps.length ? 'No apps match' : 'No apps in the library yet'}>
        {apps.length ? 'Try another name or package.' : 'Add apps under Apps first.'}
      </EmptyState>
    );
  return null;
}

// ---------------------------------------------------------------------------------------------------------------
// Change configuration
// ---------------------------------------------------------------------------------------------------------------

export function ChangeConfigurationModal({
  open = true,
  ids,
  configurations,
  configurationsError,
  label,
  onClose,
  onDone,
}: {
  open?: boolean;
  ids: number[];
  /** Every configuration, sorted by name. */
  configurations: ConfigurationSummary[];
  /** Shown instead of the choices when the configurations could not be loaded (the list is then empty). */
  configurationsError?: string | null;
  /** "KSK-0151" for a single device from its menu; otherwise "N devices". */
  label?: string;
  onClose: () => void;
  onDone: () => void | Promise<void>;
}) {
  const intl = useIntl();
  const toast = useToast();
  const [target, setTarget] = useState('');
  const [busy, setBusy] = useState(false);
  const n = ids.length;
  const selected = configurations.find((c) => String(c.id) === target);

  async function apply() {
    if (!selected || configurationsError) return;
    setBusy(true);
    try {
      const apps = await getConfigurationApps(selected.id);
      const removed = apps.filter((app) => app.action === 4);
      if (removed.length && !window.confirm(intl.formatMessage({ id: 'devices.configuration.uninstall.confirm', defaultMessage: 'This configuration uninstalls {apps} and removes their data from {devices}. Continue?' }, { apps: removed.map((app) => app.name ?? app.pkg ?? String(app.id)).join(', '), devices: plural(n) }))) return;
      await bulkSetConfiguration(ids, selected.id);
      toast.push('ok', 'Configuration changed', `${plural(n)} → ${selected.name}.`);
      onClose();
      await onDone();
    } catch (e) {
      toast.push('err', 'Change failed', bulkErrorText(e, 'configuration') || 'The server didn’t accept the change.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open={open}
      size="sm"
      onClose={busy ? () => undefined : onClose}
      title="Change configuration"
      description={`${label ?? plural(n)} ${n === 1 ? 'takes' : 'take'} the new configuration at the next check-in.`}
      footer={
        <>
          <Button size="lg" disabled={busy} onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="lg"
            variant="primary"
            disabled={!selected || !!configurationsError}
            disabledReason={configurationsError || (
              <FormattedMessage id="devices.bulk.blocked.configuration" defaultMessage="Pick a configuration." />
            )}
            pending={busy}
            pendingLabel="Moving"
            onClick={() => {
              void apply();
            }}
          >
            Move
          </Button>
        </>
      }
    >
      {configurationsError ? (
        <Callout tone="alert" role="alert">
          {configurationsError}
        </Callout>
      ) : null}
      <Field label="Configuration">
        <Select value={target} disabled={!!configurationsError} onChange={(e) => setTarget(e.target.value)}>
          <option value="">Select a configuration</option>
          {configurations.map((c) => (
            <option key={c.id} value={String(c.id)}>
              {c.name}
            </option>
          ))}
        </Select>
      </Field>
    </Modal>
  );
}

// ---------------------------------------------------------------------------------------------------------------
// Delete
// ---------------------------------------------------------------------------------------------------------------

export function DeleteDevicesModal({
  open = true,
  ids,
  label,
  onClose,
  onDone,
}: {
  open?: boolean;
  ids: number[];
  label?: string;
  onClose: () => void;
  /** After a delete: `remaining` are the ids that weren't deleted (kept selected), none when all went. */
  onDone: (remaining?: number[]) => void | Promise<void>;
}) {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const n = ids.length;

  async function apply() {
    setBusy(true);
    try {
      await deleteDevicesBulk(ids);
      toast.push('ok', n === 1 ? 'Device deleted' : 'Devices deleted', `${label && n === 1 ? label : plural(n)} removed.`);
      onClose();
      await onDone();
    } catch (e) {
      const partial = bulkDeletePartial(e);
      if (partial && partial.deleted.length > 0 && partial.notDeleted.length > 0) {
        // Some went: close, refresh the list, and keep the rest selected to try again.
        const left = partial.notDeleted.length;
        toast.push(
          'err',
          `${plural(left)} not deleted`,
          `${plural(partial.deleted.length)} deleted. ${left === 1 ? 'The other is' : `The other ${left} are`} still ` +
            'selected: delete again to retry.',
        );
        onClose();
        await onDone(partial.notDeleted);
      } else {
        // Nothing went: a plain failure. The dialog stays, and Delete retries (a device already gone counts).
        toast.push('err', n === 1 ? 'Device not deleted' : 'Devices not deleted',
          partial ? 'Try again.' : bulkErrorText(e) || 'The server didn’t accept the delete. Try again.');
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open={open}
      size="sm"
      role="alertdialog"
      onClose={busy ? () => undefined : onClose}
      title={n === 1 ? 'Delete device?' : `Delete ${plural(n)}?`}
      description={
        n === 1
          ? 'Removes it from MDMesh with its commands, events and locations. To manage it again, enroll it again.'
          : 'Removes them from MDMesh with their commands, events and locations. To manage them again, enroll them again.'
      }
      footer={
        <>
          <Button size="lg" disabled={busy} onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="lg"
            variant="danger-primary"
            className="v2-btn--wrap"
            pending={busy}
            pendingLabel="Deleting"
            onClick={() => {
              void apply();
            }}
          >
            {`Delete ${label && n === 1 ? label : plural(n)}`}
          </Button>
        </>
      }
    />
  );
}
