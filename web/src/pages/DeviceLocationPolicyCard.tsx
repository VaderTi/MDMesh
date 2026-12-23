import { useEffect, useId, useRef, useState } from 'react';
import { defineMessages, useIntl, type NoMessageValues } from 'react-intl';
import {
  getDeviceLocationPolicy,
  updateDeviceLocationPolicy,
  type DeviceLocationPolicy,
  type LocationReportingPolicy,
  type LocationServicesPolicy,
} from '../api/deviceLocations';
import { apiErrorText } from '../api/errorText';
import { LOCATION_INTERVAL_MESSAGES } from '../data/configFields';
import { validLocationInterval } from '../data/configurationRules';
import { Button, Callout, Card, CardHeader, ErrorState, Field, Input, Select, useToast } from '../ui';
import './DeviceLocationPolicyCard.css';

const messages = defineMessages<{
  profile: { services: string; reporting: string };
  effective: { services: string; reporting: string };
  actual: { services: string; reporting: string };
  intervalSummary: { profile: string; effective: string };
  minutes: { count: number };
  [key: string]: NoMessageValues | { services: string; reporting: string } | { profile: string; effective: string } | { count: number };
}>({
  title: { id: 'device.locationPolicy.title', defaultMessage: 'Location' },
  services: { id: 'device.locationPolicy.services', defaultMessage: 'Location services' },
  reporting: { id: 'device.locationPolicy.reporting', defaultMessage: 'Location reporting' },
  inherit: { id: 'device.locationPolicy.inherit', defaultMessage: 'Use profile' },
  on: { id: 'device.locationPolicy.on', defaultMessage: 'On' },
  off: { id: 'device.locationPolicy.off', defaultMessage: 'Off' },
  user: { id: 'device.locationPolicy.user', defaultMessage: 'User controlled' },
  passive: { id: 'device.locationPolicy.passive', defaultMessage: 'Last known (passive)' },
  active: { id: 'device.locationPolicy.active', defaultMessage: 'GPS (fresh fix)' },
  effective: { id: 'device.locationPolicy.effective', defaultMessage: 'Effective: services {services}; reporting {reporting}.' },
  actual: { id: 'device.locationPolicy.actual', defaultMessage: 'On device: services {services}; reporting {reporting}.' },
  profile: { id: 'device.locationPolicy.profile', defaultMessage: 'Profile: services {services}; reporting {reporting}.' },
  confirm: { id: 'device.locationPolicy.confirmTracking', defaultMessage: 'This will allow MDMesh to collect location. Apply this reporting policy?' },
  saved: { id: 'device.locationPolicy.saved', defaultMessage: 'Location policy saved' },
  refresh: { id: 'device.locationPolicy.refresh', defaultMessage: 'Refresh actual state' },
  doNotTrackEffective: { id: 'device.locationPolicy.doNotTrackEffective', defaultMessage: 'Do not track is effective. The server discards location reports from older agents.' },
  loading: { id: 'device.locationPolicy.loading', defaultMessage: 'Loading location policy…' },
  reset: { id: 'device.locationPolicy.reset', defaultMessage: 'Reset' },
  apply: { id: 'device.locationPolicy.apply', defaultMessage: 'Apply' },
  intervalSummary: { id: 'device.locationPolicy.intervalSummary', defaultMessage: 'Location interval · Configuration: {profile} · Effective: {effective}' },
  eachCheckIn: { id: 'device.locationPolicy.eachCheckIn', defaultMessage: 'Every check-in' },
  minutes: { id: 'device.locationPolicy.intervalMinutes', defaultMessage: '{count, plural, one {# minute} other {# minutes}}' },
  intervalUnsupported: { id: 'device.locationPolicy.intervalUnsupported', defaultMessage: 'The current agent must be updated to apply this interval.' },
});

type Draft = { services: LocationServicesPolicy; reporting: LocationReportingPolicy; intervalMinutes: number | null };
const inherited: Draft = { services: 'inherit', reporting: 'inherit', intervalMinutes: null };
const draftOf = (policy: DeviceLocationPolicy): Draft =>
  ({ services: policy.services, reporting: policy.reporting, intervalMinutes: policy.intervalMinutes ?? null });
const hasChanges = (draft: Draft, policy: DeviceLocationPolicy) =>
  draft.services !== policy.services || draft.reporting !== policy.reporting || draft.intervalMinutes !== (policy.intervalMinutes ?? null);

export function DeviceLocationPolicyCard({ number, canEdit, onPolicy, reportAt }: {
  number: number | string;
  canEdit: boolean;
  onPolicy?: (policy: DeviceLocationPolicy | null) => void;
  reportAt?: number | string | null;
}) {
  const intl = useIntl();
  const toast = useToast();
  const titleId = useId();
  const [policy, setPolicy] = useState<DeviceLocationPolicy | null>(null);
  const [draft, setDraft] = useState<Draft>(inherited);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const requestId = useRef(0);

  async function load(preserveDraft = false) {
    const request = ++requestId.current;
    setError(null);
    try {
      const next = await getDeviceLocationPolicy(number);
      if (request !== requestId.current) return;
      if (!next) return;
      setPolicy(next);
      onPolicy?.(next);
      setDraft((current) => {
        if (preserveDraft && policy && hasChanges(current, policy)) return current;
        return draftOf(next);
      });
    } catch (e) {
      if (request !== requestId.current) return;
      setError(apiErrorText(e));
    }
  }
  useEffect(() => {
    setPolicy(null);
    setDraft(inherited);
    requestId.current++;
    onPolicy?.(null);
    void load();
    return () => { requestId.current++; };
  }, [number]);

  const lastReport = useRef(reportAt);
  useEffect(() => {
    if (busy || lastReport.current === reportAt) return;
    lastReport.current = reportAt;
    if (reportAt != null) void load(true);
  }, [reportAt, busy]);

  async function apply(next: Draft) {
    if (!validLocationInterval(next.intervalMinutes)) return;
    const request = ++requestId.current;
    const effectiveNext = next.reporting === 'inherit' ? policy?.profileReporting : next.reporting;
    const tracking = next.reporting !== policy?.reporting && next.reporting !== 'off' && (
      (effectiveNext !== 'off' && (policy?.effectiveReporting === 'off' || policy?.effectiveReporting === undefined)) ||
      (policy?.profileReporting === 'off' && (next.reporting === 'active' || next.reporting === 'passive'))
    );
    if (tracking && !window.confirm(intl.formatMessage(messages.confirm))) return;
    setBusy(true);
    try {
      const { intervalMinutes, services, reporting } = next;
      const result = await updateDeviceLocationPolicy(number, {
        services, reporting,
        ...(intervalMinutes !== (policy?.intervalMinutes ?? null) ? { intervalMinutes } : {}),
        ...(tracking ? { confirmTracking: true as const } : {}),
      });
      if (request !== requestId.current) return;
      setPolicy(result);
      onPolicy?.(result);
      setDraft(draftOf(result));
      setError(null);
      toast.push('ok', intl.formatMessage(messages.saved), '');
      void load(true);
    } catch (e) {
      if (request !== requestId.current) return;
      setError(apiErrorText(e));
    } finally {
      setBusy(false);
    }
  }

  const label = (v: string) => intl.formatMessage(v === 'inherit' ? messages.inherit : v === 'on' ? messages.on : v === 'off' ? messages.off : v === 'user' ? messages.user : v === 'passive' ? messages.passive : messages.active);
  const changed = !!policy && hasChanges(draft, policy);
  const intervalLabel = (minutes?: number) => minutes
    ? intl.formatMessage(messages.minutes, { count: minutes })
    : intl.formatMessage(messages.eachCheckIn);
  const invalidInterval = !validLocationInterval(draft.intervalMinutes);
  return (
    <Card aria-labelledby={titleId} gap={12}>
      <CardHeader title={intl.formatMessage(messages.title)} titleId={titleId} />
      {error ? <ErrorState thing={intl.formatMessage(messages.title)} detail={error} onRetry={() => void load(true)} retrying={busy} /> : null}
      {policy ? <>
        <div className="v2-device-location-policy__fields">
          <Field label={intl.formatMessage(messages.services)}>
            <Select aria-label={intl.formatMessage(messages.services)} value={draft.services} disabled={!canEdit || busy} onChange={(e) => setDraft((d) => ({ ...d, services: e.target.value as LocationServicesPolicy }))}>
              {(['inherit', 'on', 'off', 'user'] as const).map((v) => <option key={v} value={v}>{label(v)}</option>)}
            </Select>
          </Field>
          <Field label={intl.formatMessage(messages.reporting)}>
            <Select aria-label={intl.formatMessage(messages.reporting)} value={draft.reporting} disabled={!canEdit || busy} onChange={(e) => setDraft((d) => ({ ...d, reporting: e.target.value as LocationReportingPolicy }))}>
              {(['inherit', 'off', 'passive', 'active'] as const).map((v) => <option key={v} value={v}>{label(v)}</option>)}
            </Select>
          </Field>
          <Field label={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.label)} help={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.help)}
            error={invalidInterval ? intl.formatMessage(LOCATION_INTERVAL_MESSAGES.invalid) : undefined}>
            <Input type="number" min={0} max={1440} aria-label={intl.formatMessage(LOCATION_INTERVAL_MESSAGES.label)}
              placeholder={intl.formatMessage(messages.inherit)} value={draft.intervalMinutes ?? ''} disabled={!canEdit || busy}
              onChange={(e) => setDraft((d) => ({ ...d, intervalMinutes: e.target.value === '' ? null : Number(e.target.value) }))} />
          </Field>
        </div>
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
        <div className="v2-device-location-policy__actions">
          {canEdit ? <>
            <Button size="sm" disabled={busy || !hasChanges(inherited, policy)} onClick={() => void apply(inherited)}>{intl.formatMessage(messages.reset)}</Button>
            <Button size="sm" variant="primary" disabled={busy || !changed || invalidInterval} pending={busy} onClick={() => void apply(draft)}>{intl.formatMessage(messages.apply)}</Button>
          </> : null}
          <Button size="sm" disabled={busy} onClick={() => void load(true)}>{intl.formatMessage(messages.refresh)}</Button>
        </div>
      </> : !error ? <p role="status">{intl.formatMessage(messages.loading)}</p> : null}
    </Card>
  );
}
