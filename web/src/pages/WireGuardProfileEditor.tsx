import { useState, type FormEvent } from 'react';
import { wireGuard, wireGuardError, type WireGuardProfile } from '../api/wireGuard';
import { Button, Card } from '../ui';
import { useWireGuardText } from './wireGuardText';

const interfaceFields = ['PrivateKey', 'Address', 'DNS', 'MTU', 'ListenPort'] as const;
const peerFields = ['PublicKey', 'PresharedKey', 'Endpoint', 'AllowedIPs', 'PersistentKeepalive'] as const;
type Fields = Record<string, string>;
const secretFields = new Set(['PrivateKey', 'PresharedKey']);

function section(name: string, fields: readonly string[], values: Fields) {
  return [`[${name}]`, ...fields.filter((field) => values[field]?.trim()).map((field) => `${field} = ${values[field].trim()}`)].join('\n');
}

function FieldsEditor({ fields, values, onChange }: { fields: readonly string[]; values: Fields; onChange: (values: Fields) => void }) {
  return <div className="wg-fields">{fields.map((field) => (
    <label key={field}>{field}
      <input type={secretFields.has(field) ? 'password' : 'text'} autoComplete="off" spellCheck={false}
        required={['PrivateKey', 'Address', 'PublicKey'].includes(field)}
        value={values[field] ?? ''} onChange={(event) => onChange({ ...values, [field]: event.target.value })} />
    </label>
  ))}</div>;
}

export function WireGuardProfileEditor({ profile, onSaved, onCancel }: {
  profile?: WireGuardProfile; onSaved: () => void; onCancel: () => void;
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

  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError('');
    try {
      const configContent = replace ? (rawMode ? raw : [
        section('Interface', interfaceFields, iface),
        ...peers.map((peer) => section('Peer', peerFields, peer.fields)),
      ].join('\n\n')) : undefined;
      await wireGuard.save(profile?.id, { name, locked, configContent });
      onSaved();
    } catch (reason) {
      setError(wireGuardError(reason, t));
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
          <fieldset><legend>{t('interfaceSection')}</legend><FieldsEditor fields={interfaceFields} values={iface} onChange={setIface} /></fieldset>
          {peers.map((peer) => <fieldset key={peer.id}>
            <legend>{t('peerSection')}</legend>
            <FieldsEditor fields={peerFields} values={peer.fields} onChange={(fields) => setPeers((previous) =>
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
      {error && <p id="wg-profile-error" role="alert">{error}</p>}
      <div className="wg-actions">
        <Button type="submit" variant="primary" pending={busy}>{t('saveProfile')}</Button>
        <Button type="button" disabled={busy} onClick={onCancel}>{t('cancel')}</Button>
      </div>
    </form>
  </Card>;
}
