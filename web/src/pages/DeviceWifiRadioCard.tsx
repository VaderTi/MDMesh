import { useEffect, useId, useState } from 'react';
import { defineMessages, useIntl, type NoMessageValues } from 'react-intl';
import { apiClient } from '../api/client';
import { apiErrorText } from '../api/errorText';
import { WIFI_RADIO_MESSAGES } from '../data/configFields';
import { Button, Card, CardHeader, ErrorState, Field, Select, useToast } from '../ui';

const messages = defineMessages<{
  effective: { mode: string };
  profile: { mode: string };
  [key: string]: NoMessageValues | { mode: string };
}>({
  title: { id: 'device.wifiRadio.title', defaultMessage: 'Wi-Fi radio' },
  inherit: { id: 'device.wifiRadio.inherit', defaultMessage: 'Use configuration' },
  effective: { id: 'device.wifiRadio.effective', defaultMessage: 'Effective mode: {mode}' },
  profile: { id: 'device.wifiRadio.profile', defaultMessage: 'Configuration: {mode}' },
  apply: { id: 'device.wifiRadio.apply', defaultMessage: 'Apply' },
  saved: { id: 'device.wifiRadio.saved', defaultMessage: 'Wi-Fi radio policy saved' },
  loading: { id: 'device.wifiRadio.loading', defaultMessage: 'Loading Wi-Fi radio policy…' },
});
const choices = ['inherit', 'notManaged', 'on', 'keepOn', 'off'] as const;
type Choice = typeof choices[number];
type Mode = Exclude<Choice, 'inherit'>;
interface WifiRadioPolicy {
  mode: Choice;
  profileMode: Mode;
  effectiveMode: Mode;
}

export function DeviceWifiRadioCard({ number, canEdit }: { number: string; canEdit: boolean }) {
  const intl = useIntl();
  const toast = useToast();
  const titleId = useId();
  const path = `/private/agent/v1/devices/${encodeURIComponent(number)}/wifi-radio-policy`;
  const [policy, setPolicy] = useState<WifiRadioPolicy | null>(null);
  const [mode, setMode] = useState<Choice>('inherit');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let active = true;
    setError(null);
    apiClient.get<WifiRadioPolicy>(path).then((result) => {
      if (!active) return;
      setPolicy(result);
      setMode(result.mode);
    }).catch((e) => {
      if (active) setError(apiErrorText(e));
    });
    return () => { active = false; };
  }, [path, attempt]);

  async function apply() {
    setBusy(true);
    setError(null);
    try {
      const saved = await apiClient.put<WifiRadioPolicy>(path, { mode });
      setPolicy(saved);
      setMode(saved.mode);
      toast.push('ok', intl.formatMessage(messages.saved), '');
    } catch (e) {
      setError(apiErrorText(e));
    } finally {
      setBusy(false);
    }
  }

  const title = intl.formatMessage(messages.title);
  const label = (v: Choice) => intl.formatMessage(v === 'inherit' ? messages.inherit : WIFI_RADIO_MESSAGES[v]);
  return (
    <Card aria-labelledby={titleId} gap={12}>
      <CardHeader title={title} titleId={titleId} />
      {error ? <ErrorState thing={title} detail={error} onRetry={() => setAttempt((n) => n + 1)} /> : null}
      {policy ? <>
        <Field label={title}>
          <Select aria-label={title} value={mode} disabled={!canEdit || busy} onChange={(e) => setMode(e.target.value as Choice)}>
            {choices.map((choice) => <option key={choice} value={choice}>{label(choice)}</option>)}
          </Select>
        </Field>
        <p>{intl.formatMessage(messages.profile, { mode: label(policy.profileMode) })}</p>
        <p>{intl.formatMessage(messages.effective, { mode: label(policy.effectiveMode) })}</p>
        {canEdit ? (
          <Button size="sm" variant="primary" disabled={busy || mode === policy.mode} pending={busy} onClick={() => void apply()}>
            {intl.formatMessage(messages.apply)}
          </Button>
        ) : null}
      </> : !error ? <p role="status">{intl.formatMessage(messages.loading)}</p> : null}
    </Card>
  );
}
