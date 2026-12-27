import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { defineMessages, useIntl, type NoMessageValues } from 'react-intl';
import {
  getDeviceLocationPolicy,
  updateDeviceLocationPolicy,
  type DeviceLocationPolicy,
  type LocationReportingPolicy,
  type LocationServicesPolicy,
} from '../api/deviceLocations';
import { apiErrorText } from '../api/errorText';
import { LOCATION_INTERVAL_MESSAGES, TELEMETRY_INTERVAL_MESSAGES } from '../data/configFields';
import { validLocationInterval, validTelemetryInterval } from '../data/configurationRules';
import { Button, Callout, Card, CardHeader, ErrorState, Field, Input, KeyValueList, Select, useToast } from '../ui';
import { revealAndFocus } from '../ui/scrollToProblem';
import './DeviceLocationPolicyCard.css';

const messages = defineMessages<{
  profile: { services: string; reporting: string };
  effective: { services: string; reporting: string };
  actual: { services: string; reporting: string };
  preview: { services: string; reporting: string; interval: string };
  intervalSummary: { profile: string; effective: string };
  telemetrySummary: { profile: string; effective: string };
  telemetryPreview: { interval: string };
  minutes: { count: number };
  [key: string]: NoMessageValues | { services: string; reporting: string } | { profile: string; effective: string } | { count: number };
}>({
  reportingTitle: { id: 'device.reporting.title', defaultMessage: 'Location and telemetry' },
  reportingSaved: { id: 'device.reporting.saved', defaultMessage: 'Reporting settings saved' },
  telemetryPreview: { id: 'device.reporting.preview', defaultMessage: 'Full telemetry after applying · {interval}' },
  telemetrySummary: { id: 'device.reporting.telemetrySummary', defaultMessage: 'Full telemetry · Configuration: {profile} · Effective: {effective}' },
  telemetryUnsupported: { id: 'device.reporting.unsupported', defaultMessage: 'Update the agent to apply the full telemetry interval.' },
  title: { id: 'device.locationPolicy.title', defaultMessage: 'Location' },
  services: { id: 'device.locationPolicy.services', defaultMessage: 'Location services' },
  reporting: { id: 'device.locationPolicy.reporting', defaultMessage: 'Location reporting' },
  interval: { id: 'device.locationPolicy.interval', defaultMessage: 'Reporting interval' },
  override: { id: 'device.locationPolicy.override', defaultMessage: 'Device override' },
  config: { id: 'device.locationPolicy.config', defaultMessage: 'Configuration' },
  open: { id: 'device.locationPolicy.open', defaultMessage: 'View reporting settings' },
  unavailable: { id: 'device.locationPolicy.unavailable', defaultMessage: 'Location policy unavailable' },
  unsaved: { id: 'device.locationPolicy.unsaved', defaultMessage: 'Showing saved settings. You have unapplied changes in Control.' },
  stale: { id: 'device.locationPolicy.stale', defaultMessage: 'Could not refresh the location policy. Settings may be out of date.' },
  on: { id: 'device.locationPolicy.on', defaultMessage: 'On' },
  off: { id: 'device.locationPolicy.off', defaultMessage: 'Off' },
  user: { id: 'device.locationPolicy.user', defaultMessage: 'User controlled' },
  passive: { id: 'device.locationPolicy.passive', defaultMessage: 'Last known (passive)' },
  active: { id: 'device.locationPolicy.active', defaultMessage: 'GPS (fresh fix)' },
  effective: { id: 'device.locationPolicy.effective', defaultMessage: 'Effective: services {services}; reporting {reporting}.' },
  actual: { id: 'device.locationPolicy.actual', defaultMessage: 'On device: services {services}; reporting {reporting}.' },
  profile: { id: 'device.locationPolicy.profile', defaultMessage: 'Configuration · Services {services} · Reporting {reporting}' },
  confirm: { id: 'device.locationPolicy.confirmTracking', defaultMessage: 'This will allow MDMesh to collect location. Apply this reporting policy?' },
  saved: { id: 'device.locationPolicy.saved', defaultMessage: 'Location policy saved' },
  refresh: { id: 'device.locationPolicy.refresh', defaultMessage: 'Refresh actual state' },
  doNotTrackEffective: { id: 'device.locationPolicy.doNotTrackEffective', defaultMessage: 'Do not track is effective. The server discards location reports from older agents.' },
  loading: { id: 'device.locationPolicy.loading', defaultMessage: 'Loading location policy' },
  discard: { id: 'device.locationPolicy.discard', defaultMessage: 'Discard changes' },
  useConfiguration: { id: 'device.locationPolicy.useConfiguration', defaultMessage: 'Use configuration' },
  preview: { id: 'device.locationPolicy.preview', defaultMessage: 'After applying · Services {services} · Reporting {reporting} · Interval {interval}' },
  apply: { id: 'device.locationPolicy.apply', defaultMessage: 'Apply' },
  intervalSummary: { id: 'device.locationPolicy.intervalSummary', defaultMessage: 'Location interval · Configuration: {profile} · Effective: {effective}' },
  eachCheckIn: { id: 'device.locationPolicy.eachCheckIn', defaultMessage: 'Every check-in' },
  minutes: { id: 'device.locationPolicy.intervalMinutes', defaultMessage: '{count, plural, one {# minute} other {# minutes}}' },
  intervalUnsupported: { id: 'device.locationPolicy.intervalUnsupported', defaultMessage: 'The current agent must be updated to apply this interval.' },
});

type Draft = { services: LocationServicesPolicy; reporting: LocationReportingPolicy; intervalMinutes: number | null; telemetryIntervalMinutes: number | null };
const inherited: Draft = { services: 'inherit', reporting: 'inherit', intervalMinutes: null, telemetryIntervalMinutes: null };
const draftOf = (policy: DeviceLocationPolicy): Draft =>
  ({ services: policy.services, reporting: policy.reporting, intervalMinutes: policy.intervalMinutes ?? null,
    telemetryIntervalMinutes: policy.telemetryIntervalMinutes ?? null });
const locationChanged = (draft: Draft, policy: DeviceLocationPolicy) =>
  draft.services !== policy.services || draft.reporting !== policy.reporting || draft.intervalMinutes !== (policy.intervalMinutes ?? null);
const hasChanges = (draft: Draft, policy: DeviceLocationPolicy) =>
  locationChanged(draft, policy) || draft.telemetryIntervalMinutes !== (policy.telemetryIntervalMinutes ?? null);

function useLocationLabels() {
  const intl = useIntl();
  const label = (v: string) => {
    switch (v) {
      case 'inherit': return intl.formatMessage(messages.useConfiguration);
      case 'on': return intl.formatMessage(messages.on);
      case 'off': return intl.formatMessage(messages.off);
      case 'user': return intl.formatMessage(messages.user);
      case 'passive': return intl.formatMessage(messages.passive);
      case 'active': return intl.formatMessage(messages.active);
      default: return '—';
    }
  };
  const intervalLabel = (minutes?: number | null) => minutes
    ? intl.formatMessage(messages.minutes, { count: minutes })
    : intl.formatMessage(messages.eachCheckIn);
  return { label, intervalLabel };
}

export function LocationPolicySummary({ policy, onOpen, changed, error }: {
  policy: DeviceLocationPolicy | null; onOpen?: () => void; changed?: boolean; error?: string | null;
}) {
  const intl = useIntl();
  const { label, intervalLabel } = useLocationLabels();
  const source = (inherited: boolean) => intl.formatMessage(inherited ? messages.config : messages.override);
  return (
    <>
      {policy ? (
        <KeyValueList items={[
          { label: intl.formatMessage(messages.services), value: `${label(policy.effectiveServices)} · ${source(policy.services === 'inherit')}` },
          { label: intl.formatMessage(messages.reporting), value: `${label(policy.effectiveReporting)} · ${source(policy.reporting === 'inherit')}` },
          { label: intl.formatMessage(messages.interval), value: policy.effectiveIntervalMinutes == null ? '—'
            : `${intervalLabel(policy.effectiveIntervalMinutes)} · ${source(policy.intervalMinutes == null)}` },
        ]} />
      ) : <p className="v2-device-meta">{intl.formatMessage(error ? messages.unavailable : messages.loading)}</p>}
      {policy && error && <Callout tone="warn">{intl.formatMessage(messages.stale)}</Callout>}
      {changed && <Callout tone="info">{intl.formatMessage(messages.unsaved)}</Callout>}
      {policy?.intervalSupported === false && !!policy.effectiveIntervalMinutes && policy.effectiveReporting !== 'off'
        ? <Callout tone="info">{intl.formatMessage(messages.intervalUnsupported)}</Callout> : null}
      {onOpen && <div><Button size="sm" onClick={onOpen}>{intl.formatMessage(messages.open)}</Button></div>}
    </>
  );
}

/** Control and Location share one saved policy and one draft for the lifetime of this device page. */
export function useDeviceLocationPolicy(number: number | string | undefined, reportAt?: number | null) {
  const intl = useIntl();
  const toast = useToast();
  const [policy, setPolicy] = useState<DeviceLocationPolicy | null>(null);
  const [draft, setDraft] = useState<Draft>(inherited);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const requestId = useRef(0);

  async function load(preserveDraft = false) {
    if (number == null) return;
    const request = ++requestId.current;
    setError(null);
    try {
      const next = await getDeviceLocationPolicy(number);
      if (request !== requestId.current) return;
      if (!next) {
        setError(intl.formatMessage(messages.unavailable));
        return;
      }
      setPolicy(next);
      setDraft((current) => {
        if (preserveDraft && policy && hasChanges(current, policy)) return current;
        return draftOf(next);
      });
    } catch (e) {
      if (request !== requestId.current) return;
      setError(apiErrorText(e));
    }
  }
  const lastReport = useRef(reportAt);
  useLayoutEffect(() => {
    setPolicy(null);
    setDraft(inherited);
    setBusy(false);
    setError(null);
    lastReport.current = reportAt;
    requestId.current++;
    void load();
    return () => { requestId.current++; };
  }, [number]);

  useEffect(() => {
    if (busy || lastReport.current === reportAt) return;
    lastReport.current = reportAt;
    if (reportAt != null) void load(true);
  }, [reportAt, busy]);

  async function apply() {
    const next = draft;
    if (number == null || !policy || !validLocationInterval(next.intervalMinutes) || !validTelemetryInterval(next.telemetryIntervalMinutes)) return;
    const effectiveNext = next.reporting === 'inherit' ? policy?.profileReporting : next.reporting;
    const tracking = next.reporting !== policy?.reporting && next.reporting !== 'off' && (
      (effectiveNext !== 'off' && (policy?.effectiveReporting === 'off' || policy?.effectiveReporting === undefined)) ||
      (policy?.profileReporting === 'off' && (next.reporting === 'active' || next.reporting === 'passive'))
    );
    if (tracking && !window.confirm(intl.formatMessage(messages.confirm))) return;
    const request = ++requestId.current;
    setBusy(true);
    try {
      const { intervalMinutes, telemetryIntervalMinutes, services, reporting } = next;
      const telemetryChanged = telemetryIntervalMinutes !== (policy.telemetryIntervalMinutes ?? null);
      const result = await updateDeviceLocationPolicy(number, {
        services, reporting,
        ...(intervalMinutes !== (policy?.intervalMinutes ?? null) ? { intervalMinutes } : {}),
        ...(telemetryChanged ? { telemetryIntervalMinutes } : {}),
        ...(tracking ? { confirmTracking: true as const } : {}),
      });
      if (request !== requestId.current) return;
      setPolicy(result);
      setDraft(draftOf(result));
      setError(null);
      toast.push('ok', intl.formatMessage(telemetryChanged ? messages.reportingSaved : messages.saved), '');
      setBusy(false);
      void load(true);
    } catch (e) {
      if (request !== requestId.current) return;
      setError(apiErrorText(e));
      setBusy(false);
    }
  }

  const changed = !!policy && hasChanges(draft, policy);
  return { policy, draft, setDraft, error, busy, changed, load, apply };
}

export function DeviceLocationPolicyCard({ editor, canEdit, focusReporting }: {
  editor: ReturnType<typeof useDeviceLocationPolicy>; canEdit: boolean; focusReporting?: boolean;
}) {
  const intl = useIntl();
  const titleId = useId();
  const { policy, draft, setDraft, error, busy, changed, load, apply } = editor;
  const reportingTrigger = useRef<HTMLButtonElement>(null);
  const requested = useRef(focusReporting);
  useEffect(() => {
    if (!requested.current || !policy || !canEdit || !reportingTrigger.current) return;
    requested.current = false;
    revealAndFocus(reportingTrigger.current, 'center');
  }, [policy, canEdit]);
  const { label, intervalLabel } = useLocationLabels();
  const invalidInterval = !validLocationInterval(draft.intervalMinutes);
  const invalidTelemetry = !validTelemetryInterval(draft.telemetryIntervalMinutes);
  const showTelemetry = typeof policy?.telemetryIntervalSupported === 'boolean';
  return (
    <Card aria-labelledby={titleId} gap={12}>
      <CardHeader title={intl.formatMessage(showTelemetry ? messages.reportingTitle : messages.title)} titleId={titleId} />
      {error ? <ErrorState thing={intl.formatMessage(messages.title)} detail={error} onRetry={() => void load(true)} retrying={busy} /> : null}
      {policy ? <>
        <div className="v2-device-location-policy__fields">
          <Field label={intl.formatMessage(messages.services)}>
            <Select aria-label={intl.formatMessage(messages.services)} value={draft.services} disabled={!canEdit || busy} onChange={(e) => setDraft((d) => ({ ...d, services: e.target.value as LocationServicesPolicy }))}>
              {(['inherit', 'on', 'off', 'user'] as const).map((v) => <option key={v} value={v}>{label(v)}</option>)}
            </Select>
          </Field>
          <Field label={intl.formatMessage(messages.reporting)}>
            <Select triggerRef={reportingTrigger} aria-label={intl.formatMessage(messages.reporting)} value={draft.reporting} disabled={!canEdit || busy} onChange={(e) => setDraft((d) => ({ ...d, reporting: e.target.value as LocationReportingPolicy }))}>
              {(['inherit', 'off', 'passive', 'active'] as const).map((v) => <option key={v} value={v}>{label(v)}</option>)}
            </Select>
          </Field>
          <Field label={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.label)} help={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.help)}
            error={invalidInterval ? intl.formatMessage(LOCATION_INTERVAL_MESSAGES.invalid) : undefined}>
            <Input type="number" min={0} max={1440} aria-label={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.label)}
              placeholder={intl.formatMessage(messages.useConfiguration)} value={draft.intervalMinutes ?? ''} disabled={!canEdit || busy}
              onChange={(e) => setDraft((d) => ({ ...d, intervalMinutes: e.target.value === '' ? null : Number(e.target.value) }))} />
          </Field>
          {showTelemetry && <Field label={intl.formatMessage(TELEMETRY_INTERVAL_MESSAGES.label)} help={intl.formatMessage(TELEMETRY_INTERVAL_MESSAGES.help)}
            error={invalidTelemetry ? intl.formatMessage(TELEMETRY_INTERVAL_MESSAGES.invalid) : undefined}>
            <Input type="number" min={1} max={1440} aria-label={intl.formatMessage(TELEMETRY_INTERVAL_MESSAGES.label)}
              placeholder={intl.formatMessage(messages.useConfiguration)} value={draft.telemetryIntervalMinutes ?? ''} disabled={!canEdit || busy}
              onChange={(e) => setDraft((d) => ({ ...d, telemetryIntervalMinutes: e.target.value === '' ? null : Number(e.target.value) }))} />
          </Field>}
        </div>
        {showTelemetry && <p>{intl.formatMessage(messages.telemetrySummary, {
          profile: intervalLabel(policy.profileTelemetryIntervalMinutes),
          effective: intervalLabel(policy.effectiveTelemetryIntervalMinutes),
        })}</p>}
        {policy.telemetryIntervalSupported === false && !!(draft.telemetryIntervalMinutes ?? policy.profileTelemetryIntervalMinutes)
          && <Callout tone="info">{intl.formatMessage(messages.telemetryUnsupported)}</Callout>}
        <p>{intl.formatMessage(messages.profile, { services: label(policy.profileServices), reporting: label(policy.profileReporting) })}</p>
        <p>{intl.formatMessage(messages.effective, { services: label(policy.effectiveServices), reporting: label(policy.effectiveReporting) })}</p>
        <p>{intl.formatMessage(messages.intervalSummary, {
          profile: intervalLabel(policy.profileIntervalMinutes),
          effective: intervalLabel(policy.effectiveIntervalMinutes),
        })}</p>
        {policy.intervalSupported === false && !!policy.effectiveIntervalMinutes && policy.effectiveReporting !== 'off'
          ? <Callout tone="info">{intl.formatMessage(messages.intervalUnsupported)}</Callout> : null}
        {policy.actualServices !== undefined || policy.actualReporting !== undefined ? <p>{intl.formatMessage(messages.actual, { services: policy.actualServices === undefined ? '—' : label(policy.actualServices ? 'on' : 'off'), reporting: policy.actualReporting ? label(policy.actualReporting) : '—' })}</p> : null}
        {policy.effectiveReporting === 'off' ? <Callout tone="info">{intl.formatMessage(messages.doNotTrackEffective)}</Callout> : null}
        {showTelemetry && !invalidTelemetry && draft.telemetryIntervalMinutes !== (policy.telemetryIntervalMinutes ?? null) && (
          <Callout tone="info" role="status">{intl.formatMessage(messages.telemetryPreview, {
            interval: intervalLabel(draft.telemetryIntervalMinutes ?? policy.profileTelemetryIntervalMinutes),
          })}</Callout>
        )}
        {!invalidInterval && locationChanged(draft, policy) && (
          <Callout tone="info" role="status">{intl.formatMessage(messages.preview, {
            services: label(draft.services === 'inherit' ? policy.profileServices : draft.services),
            reporting: label(draft.reporting === 'inherit' ? policy.profileReporting : draft.reporting),
            interval: intervalLabel(draft.intervalMinutes ?? policy.profileIntervalMinutes),
          })}</Callout>
        )}
        <div className="v2-device-location-policy__actions">
          {canEdit ? <>
            <Button size="sm" disabled={busy || !changed} onClick={() => setDraft(draftOf(policy))}>{intl.formatMessage(messages.discard)}</Button>
            <Button size="sm" disabled={busy || (draft.services === 'inherit' && draft.reporting === 'inherit' && draft.intervalMinutes === null && draft.telemetryIntervalMinutes === null)}
              onClick={() => setDraft(inherited)}>{intl.formatMessage(messages.useConfiguration)}</Button>
            <Button size="sm" variant="primary" disabled={busy || !changed || invalidInterval || invalidTelemetry} pending={busy} onClick={() => void apply()}>{intl.formatMessage(messages.apply)}</Button>
          </> : null}
          <Button size="sm" disabled={busy} onClick={() => void load(true)}>{intl.formatMessage(messages.refresh)}</Button>
        </div>
      </> : !error ? <p role="status">{intl.formatMessage(messages.loading)}</p> : null}
    </Card>
  );
}
