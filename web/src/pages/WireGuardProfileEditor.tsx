import { useState, type FormEvent } from 'react';
import { wireGuard, wireGuardError, type WireGuardProfile } from '../api/wireGuard';
import { Button, Card, CopyField } from '../ui';
import { useWireGuardText, type WireGuardText } from './wireGuardText';

const interfaceFields = ['PrivateKey', 'Address', 'DNS', 'MTU', 'ListenPort'] as const;
const peerFields = ['PublicKey', 'PresharedKey', 'Endpoint', 'AllowedIPs', 'PersistentKeepalive'] as const;
const peerInputs = ['ServerAddress', 'ServerPort', 'PublicKey', 'AllowedIPs', 'PresharedKey', 'PersistentKeepalive'] as const;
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

function FieldsEditor({ fields, values, onChange, t, generating }: {
  fields: readonly string[]; values: Fields; onChange: (values: Fields) => void; t: WireGuardText; generating?: boolean;
}) {
  const labels: Record<string, string> = {
    Address: t('deviceAddresses'), PrivateKey: t('devicePrivateKey'), ListenPort: t('devicePort'),
    ServerAddress: t('serverAddress'), ServerPort: t('serverPort'), PublicKey: t('serverPublicKey'),
    AllowedIPs: t('allowedAddresses'),
  };
  return <div className="wg-fields">{fields.map((field) => (
    <label key={field}>{labels[field] ?? field}
      <input type={portFields.has(field) ? 'number' : secretFields.has(field) ? 'password' : 'text'}
        autoComplete="off" spellCheck={false} disabled={generating && field === 'PrivateKey'}
        min={field === 'ServerPort' ? 1 : field === 'ListenPort' ? 0 : undefined}
        max={portFields.has(field) ? 65535 : undefined}
        required={['Address', 'PublicKey'].includes(field)
          || field === 'ServerAddress' && Boolean(values.ServerPort?.trim())
          || field === 'ServerPort' && Boolean(values.ServerAddress?.trim())}
        value={values[field] ?? ''} onChange={(event) => onChange({ ...values, [field]: event.target.value })} />
    </label>
  ))}</div>;
}

export function WireGuardProfileEditor({ profile, onSaved, onApplied, onCancel }: {
  profile?: WireGuardProfile; onSaved: () => void; onApplied?: (device: string) => void; onCancel: () => void;
}) {
  const t = useWireGuardText();
  const [name, setName] = useState(profile?.name ?? '');
  const [locked, setLocked] = useState(profile?.defaultLocked ?? false);
  const [replace, setReplace] = useState(!profile);
  const [rawMode, setRawMode] = useState(false);
  const [showRaw, setShowRaw] = useState(false);
  const [raw, setRaw] = useState('');
  const [iface, setIface] = useState<Fields>({});
  const [peers, setPeers] = useState([{ id: 1, fields: {} as Fields }]);
  const [nextPeer, setNextPeer] = useState(2);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [devicePublicKey, setDevicePublicKey] = useState('');
  const [useGeneratedTemplateKey, setUseGeneratedTemplateKey] = useState(true);
  const [templateKey, setTemplateKey] = useState('');
  const [savedProfileId, setSavedProfileId] = useState(profile?.id);
  const [deviceNumber, setDeviceNumber] = useState('');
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
      let configContent: string | undefined;
      if (replace && rawMode) {
        configContent = raw;
        if (useGeneratedTemplateKey) {
          const privateKey = templateKey || (await newKeys()).privateKey;
          configContent = writeTemplateKey(raw, privateKey);
          if (configContent === undefined) throw new Error(t('error_invalidSections'));
          setTemplateKey(privateKey);
        }
      } else if (replace) {
        const privateKey = iface.PrivateKey?.trim() || (await newKeys()).privateKey;
        setIface((previous) => ({ ...previous, PrivateKey: privateKey }));
        configContent = [
          section('Interface', interfaceFields, { ...iface, PrivateKey: privateKey }),
          ...peers.map((peer) => section('Peer', peerFields, peerConfig(peer.fields))),
        ].join('\n\n');
      }
      const saved = await wireGuard.save(savedProfileId, { name, locked, configContent });
      setSavedProfileId(saved.id);
      profileSaved = true;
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

  return <Card>
    <form className="wg-stack" onSubmit={(event) => { void submit(event); }}>
      <h2>{profile ? t('editProfile') : t('newWgProfile')}</h2>
      <label>{t('profileName')}<input required maxLength={80} value={name} onChange={(event) => setName(event.target.value)} /></label>
      <label className="wg-check"><input type="checkbox" checked={locked} onChange={(event) => setLocked(event.target.checked)} />
        {t('lockFirst')}</label>
      {profile && <label className="wg-check"><input type="checkbox" checked={replace} onChange={(event) => setReplace(event.target.checked)} />
        {t('replaceConfig')}</label>}
      {replace && <>
        <label>{t('configFormat')}<select value={rawMode ? 'raw' : 'fields'} onChange={(event) => setRawMode(event.target.value === 'raw')}>
          <option value="fields">{t('structured')}</option><option value="raw">{t('raw')}</option>
        </select></label>
        {rawMode ? <>
          <label className="wg-check">
            <input type="checkbox" checked={useGeneratedTemplateKey}
              onChange={(event) => setUseGeneratedTemplateKey(event.target.checked)} />
            {t('generateTemplatePrivateKey')}
          </label>
          <small>{t('generateTemplatePrivateKeyHelp')}</small>
          <label>{t('importConfig')}<input type="file" accept=".conf,text/plain" onChange={(event) => {
            const file = event.target.files?.[0];
            if (!file) return;
            if (file.size > 16384) { setError(t('fileTooLarge')); return; }
            void file.text().then((text) => { setRaw(text); setShowRaw(false); setError(''); })
              .catch(() => setError(t('fileRead')));
          }} /></label>
          <label className="wg-check"><input type="checkbox" checked={showRaw} onChange={(event) => setShowRaw(event.target.checked)} />
            {t('showKeys')}</label>
          <label>{t('configText')}<textarea rows={10} maxLength={16384} spellCheck={false} autoComplete="off"
            aria-invalid={Boolean(error)} aria-describedby={error ? 'wg-profile-error' : undefined}
            readOnly={!showRaw} value={showRaw ? raw : raw.replace(/^(\s*(?:PrivateKey|PresharedKey)\s*=).*$/gim, '$1 ••••••••')}
            onChange={(event) => setRaw(event.target.value)} /></label>
        </> : <>
          <fieldset className="wg-stack">
            <legend>{t('interfaceSection')}</legend>
            <FieldsEditor fields={interfaceFields} values={iface} t={t} generating={generating} onChange={(fields) => {
              if (fields.PrivateKey !== iface.PrivateKey) setDevicePublicKey('');
              setIface(fields);
            }} />
            <div><Button type="button" pending={generating} onClick={() => { void generate(); }}>
              {t('generateDeviceKeys')}
            </Button></div>
            <small>{t('generatePrivateKeyIfEmpty')}</small>
            {devicePublicKey && <div>
              <span>{t('devicePublicKey')}</span>
              <CopyField value={devicePublicKey} aria-label={t('devicePublicKey')} />
              <small>{t('devicePublicKeyHelp')}</small>
            </div>}
          </fieldset>
          {peers.map((peer) => <fieldset key={peer.id}>
            <legend>{t('peerSection')}</legend>
            <FieldsEditor fields={peerInputs} values={peer.fields} t={t} onChange={(fields) => setPeers((previous) =>
              previous.map((entry) => entry.id === peer.id ? { ...entry, fields } : entry))} />
            <Button type="button" size="sm" disabled={peers.length === 1}
              onClick={() => setPeers((previous) => previous.filter((entry) => entry.id !== peer.id))}>{t('removePeer')}</Button>
          </fieldset>)}
          <Button type="button" disabled={peers.length >= 16} onClick={() => {
            setPeers([...peers, { id: nextPeer, fields: {} }]);
            setNextPeer(nextPeer + 1);
          }}>{t('addPeer')}</Button>
        </>}
      </>}
      <label>{t('applyDeviceNumber')}
        <input value={deviceNumber} onChange={(event) => setDeviceNumber(event.target.value)} />
      </label>
      {deviceNumber.trim() && <label className="wg-check">
        <input type="checkbox" checked={autoStart} onChange={(event) => setAutoStart(event.target.checked)} />
        {t('autoStart')}
      </label>}
      {error && <p id="wg-profile-error" role="alert">{error}</p>}
      <div className="wg-actions">
        <Button type="submit" variant="primary" pending={busy} disabled={generating}>{t('saveProfile')}</Button>
        <Button type="submit" value="apply" pending={busy} disabled={generating || !deviceNumber.trim()}>
          {t('saveAndApply')}
        </Button>
        <Button type="button" disabled={busy} onClick={onCancel}>{t('cancel')}</Button>
      </div>
    </form>
  </Card>;
}
