import { useEffect, useId, useState, type FormEvent } from 'react';
import { wireGuard, wireGuardError, type WireGuardProfile, type WireGuardProfileSettings } from '../api/wireGuard';
import { Button, Callout, Card, CardHeader, Checkbox, CopyField, ErrorState, Field, Input, Modal, Select, SkeletonRows, Textarea } from '../ui';
import { WireGuardDevicePicker } from './WireGuardDevicePicker';
import { useWireGuardText, type WireGuardText } from './wireGuardText';

const interfaceFields = ['Address', 'DNS', 'MTU', 'ListenPort'] as const;
const peerFields = ['PublicKey', 'PresharedKey', 'Endpoint', 'AllowedIPs', 'PersistentKeepalive'] as const;
const peerInputs = ['ServerAddress', 'ServerPort', 'PublicKey', 'AllowedIPs'] as const;
type Fields = Record<string, string>;
const secretFields = new Set(['PrivateKey', 'PresharedKey']);

function section(name: string, fields: readonly string[], values: Fields) {
  return [`[${name}]`, ...fields.filter((field) => values[field]?.trim()).map((field) => `${field} = ${values[field].trim()}`)].join('\n');
}

function peerConfig(fields: Fields): Fields {
  const host = fields.ServerAddress?.trim();
  const port = fields.ServerPort?.trim();
  const address = host?.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
  return { ...fields, Endpoint: address && port ? `${address}:${port}` : '' };
}

function wireGuardBase64(value: string) {
  return value.replace(/-/g, '+').replace(/_/g, '/') + '=';
}

async function generateDeviceKeys() {
  const subtle = globalThis.crypto?.subtle;
  if (!subtle) throw new Error('Web Crypto unavailable');
  const pair = await subtle.generateKey({ name: 'X25519' }, true, ['deriveBits']);
  if (!('privateKey' in pair)) throw new Error('Expected X25519 key pair');
  const { d, x } = await subtle.exportKey('jwk', pair.privateKey);
  if (d?.length !== 43 || x?.length !== 43) throw new Error('Expected 32-byte WireGuard keys');
  return { privateKey: wireGuardBase64(d), publicKey: wireGuardBase64(x) };
}

function writeTemplateKey(template: string, privateKey: string): string | undefined {
  const newline = template.includes('\r\n') ? '\r\n' : '\n';
  const lines = template.split(/\r?\n/);
  const start = lines.findIndex((line) => line.split('#', 1)[0].trim().toLowerCase() === '[interface]');
  if (start < 0) return undefined;
  const nextSection = lines.findIndex((line, index) => index > start && line.trimStart().startsWith('['));
  const end = nextSection < 0 ? lines.length : nextSection;
  const keyOffset = lines.slice(start + 1, end).findIndex((line) => /^\s*PrivateKey\s*=/i.test(line));
  const keyLine = `PrivateKey = ${privateKey}`;
  if (keyOffset < 0) lines.splice(start + 1, 0, keyLine);
  else lines[start + 1 + keyOffset] = keyLine;
  return lines.join(newline);
}

const portFields = new Set(['ListenPort', 'ServerPort']);

function FieldsEditor({ fields, values, onChange, t, showKeys, generating, keepPresharedKey }: {
  fields: readonly string[]; values: Fields; onChange: (values: Fields) => void; t: WireGuardText;
  showKeys: boolean; generating?: boolean; keepPresharedKey?: boolean;
}) {
  const labels: Record<string, string> = {
    Address: t('deviceAddresses'), PrivateKey: t('devicePrivateKey'), ListenPort: t('devicePort'),
    ServerAddress: t('serverAddress'), ServerPort: t('serverPort'), PublicKey: t('serverPublicKey'),
    AllowedIPs: t('allowedAddresses'), PresharedKey: t('presharedKey'), PersistentKeepalive: t('keepalive'),
  };
  const help: Record<string, string> = {
    Address: t('deviceAddressesHelp'), AllowedIPs: t('allowedAddressesHelp'),
    ...(keepPresharedKey ? { PresharedKey: t('keepPresharedKey') } : {}),
  };
  return <div className="wg-fields">{fields.map((field) => {
    const secret = secretFields.has(field);
    const value = values[field] ?? '';
    const change = (next: string) => onChange({ ...values, [field]: next });
    return <Field key={field} label={labels[field] ?? field} help={help[field]}
      className={secret || field === 'PublicKey' || field === 'AllowedIPs' ? 'wg-field-wide' : undefined}>
      {secret ? <Textarea className="wg-secret" mono rows={1} autoComplete="off" spellCheck={false}
        readOnly={!showKeys} disabled={generating && field === 'PrivateKey'}
        value={showKeys ? value : value && '••••••••'}
        onChange={(event) => change(event.target.value)} />
      : <Input mono type={portFields.has(field) ? 'number' : 'text'} autoComplete="off" spellCheck={false}
        min={field === 'ServerPort' ? 1 : field === 'ListenPort' ? 0 : undefined}
        max={portFields.has(field) ? 65535 : undefined}
        required={['Address', 'PublicKey'].includes(field)
          || field === 'ServerAddress' && Boolean(values.ServerPort?.trim())
          || field === 'ServerPort' && Boolean(values.ServerAddress?.trim())}
        value={value} onChange={(event) => change(event.target.value)} />}
    </Field>;
  })}</div>;
}

type EditorProps = {
  profile?: WireGuardProfile; onSaved: () => void; onApplied?: (device: string) => void; onCancel: () => void;
};

export function WireGuardProfileEditor(props: EditorProps) {
  if (!props.profile) return <Editor {...props} />;
  return <ExistingProfileEditor {...props} profile={props.profile} />;
}

function ExistingProfileEditor(props: EditorProps & { profile: WireGuardProfile }) {
  const { profile, onCancel } = props;
  const t = useWireGuardText();
  const [settings, setSettings] = useState<WireGuardProfileSettings>();
  const [failure, setFailure] = useState('');
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const request = new AbortController();
    void wireGuard.profileSettings(profile.id, request.signal).then((result) => {
      if (!request.signal.aborted) setSettings(result);
    }, (reason) => {
      if (!request.signal.aborted) setFailure(wireGuardError(reason, t));
    });
    return () => request.abort();
  }, [attempt, profile.id, t]);

  if (settings) return <Editor {...props} settings={settings} />;
  return <Modal open size="lg" title={t('editProfile')} onClose={onCancel}
    footer={<Button variant="ghost" onClick={onCancel}>{t('cancel')}</Button>}>
    {failure ? <ErrorState thing={t('profileSettingsSubject')} detail={failure} onRetry={() => {
      setFailure('');
      setAttempt((previous) => previous + 1);
    }} /> : <SkeletonRows />}
  </Modal>;
}

function Editor({ profile, settings, onSaved, onApplied, onCancel }: EditorProps & { settings?: WireGuardProfileSettings }) {
  const t = useWireGuardText();
  const formId = useId();
  const [name, setName] = useState(profile?.name ?? '');
  const [locked, setLocked] = useState(profile?.defaultLocked ?? false);
  const [rawMode, setRawMode] = useState(false);
  const [showRaw, setShowRaw] = useState(false);
  const [showKeys, setShowKeys] = useState(false);
  const [visiblePeerKeys, setVisiblePeerKeys] = useState<Set<number>>(new Set());
  const [dirty, setDirty] = useState(false);
  const [raw, setRaw] = useState('');
  const [iface, setIface] = useState<Fields>(settings?.interfaceFields ?? {});
  const [peers, setPeers] = useState(settings?.peers.map((peer, index) => ({ id: index + 1, fields: peer.fields }))
    ?? [{ id: 1, fields: {} as Fields }]);
  const [nextPeer, setNextPeer] = useState(peers.length + 1);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [devicePublicKey, setDevicePublicKey] = useState(settings?.devicePublicKey ?? '');
  const [useGeneratedTemplateKey, setUseGeneratedTemplateKey] = useState(true);
  const [templateKey, setTemplateKey] = useState('');
  const [savedProfileId, setSavedProfileId] = useState(profile?.id);
  const [deviceNumber, setDeviceNumber] = useState('');
  const [sendFromEditor, setSendFromEditor] = useState(false);
  const [autoStart, setAutoStart] = useState(true);

  async function newKeys() {
    try {
      return await generateDeviceKeys();
    } catch {
      throw new Error(t('keyGenerationFailed'));
    }
  }

  async function generate() {
    setGenerating(true);
    setError('');
    try {
      const { publicKey, privateKey } = await newKeys();
      setIface((previous) => ({ ...previous, PrivateKey: privateKey }));
      setDevicePublicKey(publicKey);
      setDirty(true);
    } catch {
      setError(t('keyGenerationFailed'));
    } finally {
      setGenerating(false);
    }
  }

  async function submit(event: FormEvent) {
    event.preventDefault();
    const apply = (event.nativeEvent as SubmitEvent).submitter?.getAttribute('value') === 'apply';
    const device = deviceNumber.trim();
    if (apply && !device) return;
    setBusy(true);
    setError('');
    let profileSaved = false;
    try {
      let configContent = raw;
      if (rawMode && !settings && useGeneratedTemplateKey) {
        const privateKey = templateKey || (await newKeys()).privateKey;
        const template = writeTemplateKey(raw, privateKey);
        if (template === undefined) throw new Error(t('error_invalidSections'));
        configContent = template;
        setTemplateKey(privateKey);
      }
      if (!rawMode) {
        const fields = settings ? interfaceFields : ['PrivateKey', ...interfaceFields];
        const values = { ...iface };
        if (!settings && !values.PrivateKey?.trim()) {
          values.PrivateKey = (await newKeys()).privateKey;
          setIface(values);
        }
        configContent = [
          section('Interface', fields, values),
          ...peers.map((peer) => section('Peer', peerFields, peerConfig(peer.fields))),
        ].join('\n\n');
      }
      const saved = await wireGuard.save(savedProfileId, { name, locked, configContent, preserveKeys: settings ? true : undefined });
      setSavedProfileId(saved.id);
      profileSaved = true;
      setDirty(false);
      if (apply) {
        await wireGuard.apply(device, saved.id, autoStart, 30);
        onApplied?.(device);
      }
      onSaved();
    } catch (reason) {
      const errorText = wireGuardError(reason, t);
      setError(profileSaved ? t('savedApplyFailed', { error: errorText }) : errorText);
    } finally {
      setBusy(false);
    }
  }

  return <Modal open size="lg" title={profile ? t('editProfile') : t('newWgProfile')}
    dirty={dirty && !busy} dismissOnBackdrop={false} onClose={() => { if (!busy) onCancel(); }}
    footer={<>
      <Button size="lg" variant="ghost" disabled={busy} onClick={onCancel}>{t('cancel')}</Button>
      <Button size="lg" form={formId} type="submit" variant="primary" pending={busy}
        disabled={generating || rawMode && !raw.trim()}>{t('saveProfile')}</Button>
      {sendFromEditor && <Button size="lg" form={formId} type="submit" value="apply" pending={busy}
        disabled={generating || rawMode && !raw.trim() || !deviceNumber.trim()}>
        {t('saveAndApply')}
      </Button>}
    </>}>
    <form id={formId} autoComplete="off" className="wg-stack" onChange={() => setDirty(true)}
      onSubmit={(event) => { void submit(event); }}>
      <Field label={t('profileName')}><Input required maxLength={80} value={name} onChange={(event) => setName(event.target.value)} /></Field>
      {settings && <Callout>{t('keepPrivateKey')}</Callout>}
      <Field label={t('configFormat')}><Select value={rawMode ? 'raw' : 'fields'} onChange={(event) => setRawMode(event.target.value === 'raw')}>
        <option value="fields">{t('structured')}</option><option value="raw">{t('raw')}</option>
      </Select></Field>
      {rawMode ? <>
        {settings ? <small>{t('keepPrivateKeyOnImport')}</small> : <>
          <Checkbox label={t('generateTemplatePrivateKey')} checked={useGeneratedTemplateKey}
            onChange={(event) => setUseGeneratedTemplateKey(event.target.checked)} />
          <small>{t('generateTemplatePrivateKeyHelp')}</small>
        </>}
        <Field label={t('importConfig')}><Input type="file" accept=".conf,text/plain" onChange={(event) => {
          const file = event.target.files?.[0];
          if (!file) return;
          if (file.size > 16384) { setError(t('fileTooLarge')); return; }
          void file.text().then((text) => { setRaw(text); setShowRaw(false); setError(''); })
            .catch(() => setError(t('fileRead')));
        }} /></Field>
        <Checkbox label={t('showKeys')} checked={showRaw} onChange={(event) => setShowRaw(event.target.checked)} />
        <Field label={t('configText')}><Textarea mono rows={10} maxLength={16384} spellCheck={false} autoComplete="off"
          aria-invalid={Boolean(error)} aria-describedby={error ? `${formId}-error` : undefined}
          readOnly={!showRaw} value={showRaw ? raw : raw.replace(/^(\s*(?:PrivateKey|PresharedKey)\s*=).*$/gim, '$1 ••••••••')}
          onChange={(event) => setRaw(event.target.value)} /></Field>
      </> : <>
        <Card className="wg-stack">
          <CardHeader title={t('deviceInterface')} />
          <FieldsEditor fields={['Address']} values={iface} t={t} showKeys={false} onChange={setIface} />
          {!settings && <div><Button type="button" pending={generating} onClick={() => { void generate(); }}>
            {t('generateDeviceKeys')}
          </Button></div>}
          {devicePublicKey ? <Field label={t('devicePublicKey')} help={t('devicePublicKeyHelp')}>
            <CopyField value={devicePublicKey} />
          </Field> : <small className="wg-help">{t('generatePrivateKeyIfEmpty')}</small>}
          <details className="wg-disclosure" onInvalidCapture={(event) => { event.currentTarget.open = true; }}>
            <summary>{t('deviceOptions')}</summary>
            <div className="wg-stack">
              {!settings && <Checkbox label={t('showStructuredKeys')} checked={showKeys} onChange={(event) => setShowKeys(event.target.checked)} />}
              <FieldsEditor fields={settings ? ['DNS', 'MTU', 'ListenPort'] : ['PrivateKey', 'DNS', 'MTU', 'ListenPort']} values={iface} t={t}
                showKeys={showKeys} generating={generating} onChange={(fields) => {
                  if (fields.PrivateKey !== iface.PrivateKey) setDevicePublicKey('');
                  setIface(fields);
                }} />
            </div>
          </details>
        </Card>
        {peers.map((peer, index) => {
          const changePeer = (fields: Fields) => setPeers((previous) =>
            previous.map((entry) => entry.id === peer.id ? { ...entry, fields } : entry));
          return <Card className="wg-stack" key={peer.id}>
          <CardHeader title={peers.length > 1 ? t('numberedPeer', { number: index + 1 }) : t('serverPeer')}
            actions={peers.length > 1 && <Button size="sm"
            onClick={() => {
              setDirty(true);
              setPeers((previous) => previous.filter((entry) => entry.id !== peer.id));
            }}>{t('removePeer')}</Button>} />
          <FieldsEditor fields={peerInputs} values={peer.fields} t={t} showKeys={false} onChange={changePeer} />
          <details className="wg-disclosure" onInvalidCapture={(event) => { event.currentTarget.open = true; }}>
            <summary>{t('peerOptions')}</summary>
            <div className="wg-stack">
              <Checkbox label={t(settings ? 'enterPresharedKey' : 'showPresharedKey')}
                checked={visiblePeerKeys.has(peer.id)} onChange={(event) => {
                const checked = event.target.checked;
                setVisiblePeerKeys((previous) => {
                  const next = new Set(previous);
                  if (checked) next.add(peer.id);
                  else next.delete(peer.id);
                  return next;
                });
              }} />
              <FieldsEditor fields={['PersistentKeepalive', 'PresharedKey']} values={peer.fields} t={t}
                showKeys={visiblePeerKeys.has(peer.id)} onChange={changePeer}
                keepPresharedKey={settings?.peers.some((saved) =>
                  saved.hasPresharedKey && saved.fields.PublicKey === peer.fields.PublicKey?.trim())} />
            </div>
          </details>
        </Card>;
        })}
        <div><Button type="button" disabled={peers.length >= 16} onClick={() => {
          setDirty(true);
          setPeers([...peers, { id: nextPeer, fields: {} }]);
          setNextPeer(nextPeer + 1);
        }}>{t('addPeer')}</Button></div>
      </>}
      <Checkbox label={t('lockFirst')} checked={locked} onChange={(event) => setLocked(event.target.checked)} />
      <Checkbox label={t('sendFromEditor')} checked={sendFromEditor} onChange={(event) => setSendFromEditor(event.target.checked)} />
      {sendFromEditor && <>
        <Callout>{t('peerBeforeApply')}</Callout>
        <WireGuardDevicePicker disabled={busy} value={deviceNumber} onChange={setDeviceNumber} />
        <Checkbox label={t('autoStart')} checked={autoStart} onChange={(event) => setAutoStart(event.target.checked)} />
      </>}
      {error && <Callout role="alert" tone="alert"><span id={`${formId}-error`}>{error}</span></Callout>}
    </form>
  </Modal>;
}
