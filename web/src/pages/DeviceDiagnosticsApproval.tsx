import { useState, type FormEvent } from 'react';
import { defineMessages, useIntl, type NoMessageValues } from 'react-intl';
import { approveDeviceDiagnostics } from '../api/diagnostics';
import { ApiError } from '../api/client';
import { Button, Card, CardHeader, Field, Input, StatusText } from '../ui';

const messages = defineMessages<{
  title: NoMessageValues; instructions: NoMessageValues; code: NoMessageValues; approve: NoMessageValues;
  approved: NoMessageValues; unavailable: NoMessageValues; forbidden: NoMessageValues; failed: NoMessageValues;
  privacy: NoMessageValues;
}>({
  title: { id: 'device.diagnostics.title', defaultMessage: 'Approve device diagnostics' },
  instructions: { id: 'device.diagnostics.instructions', defaultMessage: 'Enter the short code shown in Diagnostics on the phone. Approval lasts only while that screen stays in the foreground.' },
  code: { id: 'device.diagnostics.code', defaultMessage: 'Code shown on phone' },
  approve: { id: 'device.diagnostics.approve', defaultMessage: 'Approve briefly' },
  approved: { id: 'device.diagnostics.approved', defaultMessage: 'Approved. You can now view diagnostics on the phone for up to three minutes.' },
  unavailable: { id: 'device.diagnostics.unavailable', defaultMessage: 'That code is invalid, expired, already used, or belongs to another device.' },
  forbidden: { id: 'device.diagnostics.forbidden', defaultMessage: 'Your role cannot approve diagnostics for this device.' },
  failed: { id: 'device.diagnostics.failed', defaultMessage: 'Could not approve diagnostics. Try again.' },
  privacy: { id: 'device.diagnostics.privacy', defaultMessage: 'This approval does not upload local logs.' },
});

export function DeviceDiagnosticsApproval({ deviceId }: { deviceId: number | string }) {
  const intl = useIntl();
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<'approved' | 'unavailable' | 'forbidden' | 'failed' | null>(null);
  const validCode = /^[0-9]{8}$/.test(code);
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (busy || !validCode) return;
    setBusy(true);
    setResult(null);
    try {
      await approveDeviceDiagnostics(deviceId, code);
      setResult('approved');
      setCode('');
    } catch (error) {
      const key = error instanceof ApiError ? error.message : '';
      setResult(key === 'error.agent.diagnostics.unavailable' ? 'unavailable' : key === 'error.agent.diagnostics.forbidden' ? 'forbidden' : 'failed');
    } finally {
      setBusy(false);
    }
  }
  const resultMessage = result ? messages[result] : null;
  return (
    <Card gap={12} className="v2-device-diagnostics">
      <CardHeader title={intl.formatMessage(messages.title)} />
      <p>{intl.formatMessage(messages.instructions)}</p>
      <form onSubmit={(event) => void submit(event)}>
        <Field label={intl.formatMessage(messages.code)}>
          <Input value={code} onChange={(event) => setCode(event.target.value.trim())} autoComplete="off" inputMode="numeric" spellCheck={false} required maxLength={8} />
        </Field>
        <Button type="submit" disabled={busy || !validCode}>{intl.formatMessage(messages.approve)}</Button>
      </form>
      <p className="v2-device-meta">{intl.formatMessage(messages.privacy)}</p>
      {resultMessage ? <StatusText tone={result === 'approved' ? 'ok' : 'warn'}>{intl.formatMessage(resultMessage)}</StatusText> : null}
    </Card>
  );
}
