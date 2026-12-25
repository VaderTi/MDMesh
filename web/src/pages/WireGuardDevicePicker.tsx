import { useEffect, useState } from 'react';
import { searchDevices, type DeviceView } from '../api/devices';
import { Button, Callout, Field, Input, SearchInput, Select } from '../ui';
import { useWireGuardText } from './wireGuardText';

export function WireGuardDevicePicker({ value, onChange, required, disabled }: {
  value: string;
  onChange: (number: string) => void;
  required?: boolean;
  disabled?: boolean;
}) {
  const t = useWireGuardText();
  const [query, setQuery] = useState('');
  const [manual, setManual] = useState(false);
  const [results, setResults] = useState<DeviceView[]>([]);
  const [picked, setPicked] = useState<DeviceView>();
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    if (manual) return;
    const request = new AbortController();
    const timer = window.setTimeout(() => {
      void searchDevices({ value: query.trim(), pageSize: 30 }, request.signal).then(({ devices }) => {
        if (!request.signal.aborted) {
          setResults(devices.items);
          setLoading(false);
        }
      }, () => {
        if (!request.signal.aborted) {
          setFailed(true);
          setLoading(false);
        }
      });
    }, 200);
    return () => { window.clearTimeout(timer); request.abort(); };
  }, [manual, query, attempt]);

  const choices = new Map(results.map((device) => [device.number, device]));
  if (picked) choices.set(picked.number, picked);
  function toggleMode() {
    setManual(!manual);
    if (manual) {
      setLoading(true);
      setFailed(false);
    }
  }

  return <div className="wg-stack">
    {manual ? <Field label={t('deviceNumber')}>
      <Input mono required={required} disabled={disabled} value={value}
        onChange={(event) => onChange(event.target.value)} />
    </Field> : <>
      <SearchInput aria-label={t('searchDevices')} placeholder={t('searchDevices')} disabled={disabled}
        value={query} onChange={(next) => {
          setQuery(next);
          setLoading(true);
          setFailed(false);
        }} />
      <Field label={t('device')} help={loading ? t('loadingDevices') : !failed && !results.length ? t('noDevices') : undefined}>
        <Select value={value} required={required} disabled={disabled || loading || failed} onChange={(event) => {
          const number = event.target.value;
          setPicked(choices.get(number));
          onChange(number);
        }}>
          <option value="">{t('chooseDevice')}</option>
          {value && !choices.has(value) && <option value={value}>{value}</option>}
          {[...choices.values()].map((item) => <option value={item.number} key={item.id}>
            {item.description ? t('deviceOption', { name: item.description, number: item.number }) : item.number}
          </option>)}
        </Select>
      </Field>
      {failed && <Callout tone="alert" role="alert">
        {t('deviceSearchFailed')}{' '}
        <Button size="sm" onClick={() => { setFailed(false); setLoading(true); setAttempt((n) => n + 1); }}>
          {t('retry')}
        </Button>
      </Callout>}
    </>}
    <div><Button size="sm" variant="ghost" disabled={disabled} onClick={toggleMode}>
      {t(manual ? 'findByName' : 'enterDeviceNumber')}
    </Button></div>
  </div>;
}
