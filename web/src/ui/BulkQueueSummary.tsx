import { useEffect, useMemo, useState, type RefObject } from 'react';
import { defineMessages, FormattedMessage, useIntl } from 'react-intl';
import { capabilityWaitText, type BulkCommandResult } from '../api/commands';
import type { DeviceView } from '../api/devices';
import { Badge } from './Badge';
import { Button } from './Button';
import { Card } from './Card';
import { CommandTargets } from './CommandTargets';
import './BulkModals.css';

const states = defineMessages({
  queued: { id: 'devices.bulk.queued', defaultMessage: 'Queued' },
  skipped: { id: 'devices.bulk.skipped', defaultMessage: 'Skipped' },
  unconfirmed: { id: 'devices.bulk.unconfirmed', defaultMessage: 'Unconfirmed' },
  notSent: { id: 'devices.bulk.notSent', defaultMessage: 'Not sent' },
});

export interface QueueOutcome {
  id: number;
  state: keyof typeof states;
  reason?: string;
  waiting?: boolean;
}

export interface BulkReceipt {
  action: string;
  rows: (QueueOutcome & Pick<DeviceView, 'number' | 'description'>)[];
}

export function queueReceipt(action: string, outcomes: QueueOutcome[], devices: ReadonlyArray<{
  id: number; number?: string; description?: string;
}>): BulkReceipt {
  const rows = new Map(devices.map((row) => [row.id, row]));
  return { action, rows: outcomes.map((outcome) => {
    const device = rows.get(outcome.id);
    return { ...outcome, number: device?.number || `#${outcome.id}`, description: device?.description };
  }) };
}

/** Only infer individual acceptances when the response accounts for every id exactly once. */
export function queueOutcomes(ids: number[], result: BulkCommandResult): QueueOutcome[] {
  const unknown = (): QueueOutcome[] => ids.map((id) => ({ id, state: 'unconfirmed' }));
  if (!Number.isInteger(result?.queued) || (result.skipped != null && !Array.isArray(result.skipped))
    || (result.withoutCapability != null && !Array.isArray(result.withoutCapability))) return unknown();
  const skipped = new Set(result.skipped);
  const waiting = new Set(result.withoutCapability);
  const targets = new Set(ids);
  if (result.queued + skipped.size !== ids.length || skipped.size !== (result.skipped?.length ?? 0)
    || [...skipped].some((id) => !targets.has(id)) || [...waiting].some((id) => !targets.has(id) || skipped.has(id))) {
    return unknown();
  }
  return ids.map((id) => skipped.has(id) ? { id, state: 'skipped' } : { id, state: 'queued', waiting: waiting.has(id) });
}

export function BulkQueueSummary({ heading, receipt, devices, visible, canSelect, settling, failed, refresh, onSelect, onDismiss }: {
  heading: RefObject<HTMLElement | null>;
  receipt: BulkReceipt;
  devices: DeviceView[];
  visible: DeviceView[];
  canSelect: boolean;
  settling: boolean;
  failed: boolean;
  refresh: () => Promise<void>;
  onSelect: (ids: Set<number>) => void;
  onDismiss?: () => void;
}) {
  const intl = useIntl();
  const [checking, setChecking] = useState(false);
  const [before, setBefore] = useState<DeviceView[]>();
  const [message, setMessage] = useState('');
  const { action, rows } = receipt;
  const queued = rows.filter((row) => row.state === 'queued').length;
  const unconfirmed = rows.filter((row) => row.state === 'unconfirmed').length;
  const skipped = rows.filter((row) => row.state === 'skipped').length;
  const notSent = rows.length - queued - skipped - unconfirmed;
  const canRetry = (skipped + notSent) > 0 && canSelect;
  const targets = useMemo(() => <CommandTargets targets={rows.map((row) => ({
    ...row,
    outcome: <>
      <Badge tone={row.state === 'queued' ? 'neutral' : 'warn'}>{intl.formatMessage(states[row.state])}</Badge>
      {row.waiting && <span>{capabilityWaitText(intl)}</span>}
      {row.reason && <span>{row.reason}</span>}
    </>,
  }))} />, [intl, rows]);

  async function checkSkipped() {
    setChecking(true);
    setMessage('');
    await refresh();
    setBefore(devices);
  }

  // The list keeps its previous snapshot on a failed refresh. Never select from that snapshot.
  useEffect(() => {
    if (!before || settling) return;
    setChecking(false);
    setBefore(undefined);
    if (failed || !canSelect || before === devices) {
      setMessage(intl.formatMessage({ id: 'devices.bulk.checkFailed', defaultMessage: 'Couldn’t verify the selected devices. Try again.' }));
      return;
    }
    const available = new Map(visible.filter((d) => !d.wipedAt).map((d) => [d.id, d.number]));
    const eligible = rows.filter((row) => row.state === 'skipped' || row.state === 'notSent');
    const ids = new Set(eligible.filter((row) => available.get(row.id) === row.number).map((row) => row.id));
    onSelect(ids);
    if (eligible.length > ids.size) setMessage(intl.formatMessage({
      id: 'devices.bulk.checked',
      defaultMessage: 'Last check · {missing, number} unavailable or outside this list.',
    }, { missing: eligible.length - ids.size }));
  }, [before, settling, failed, canSelect, devices, visible, rows, onSelect, intl]);

  return <Card gap={8} className="v2-bulk-receipt" aria-label={intl.formatMessage({ id: 'devices.bulk.receipt', defaultMessage: 'Command queue summary' })}>
    <details open={queued !== rows.length && rows.length <= 10}>
      <summary ref={heading}>
        <FormattedMessage id="devices.bulk.summary"
          defaultMessage="{action} · {queued, number} queued · {skipped, number} skipped{notSent, plural, =0 {} other { · # not sent}}{unconfirmed, plural, =0 {} other { · # unconfirmed}}"
          values={{ action, queued, skipped, notSent, unconfirmed }} />
      </summary>
      {targets}
    </details>
    <div className="v2-secondary">
      <FormattedMessage id="devices.bulk.queueOnly" defaultMessage="Queued commands still need an agent report. Check Activity on each device for the outcome." />
      {unconfirmed > 0 && <> <FormattedMessage id="devices.bulk.verifyBeforeRetry"
        defaultMessage="Unconfirmed commands may already be queued. Check before sending again." /></>}
    </div>
    {(onDismiss || canRetry) && <div className="v2-bulkmodal__grid">
      {canRetry && <Button size="sm" pending={checking} disabled={settling && !checking}
        pendingLabel={<FormattedMessage id="devices.bulk.checking" defaultMessage="Checking devices" />} onClick={checkSkipped}>
        {notSent ? <FormattedMessage id="devices.bulk.selectRemaining" defaultMessage="Select skipped and unsent" />
          : <FormattedMessage id="devices.bulk.selectSkipped" defaultMessage="Select skipped" />}
      </Button>}
      {onDismiss && <Button size="sm" variant="ghost" onClick={onDismiss}>
        <FormattedMessage id="devices.bulk.dismiss" defaultMessage="Dismiss summary" />
      </Button>}
    </div>}
    {!!message && <div role="status">{message}</div>}
  </Card>;
}
