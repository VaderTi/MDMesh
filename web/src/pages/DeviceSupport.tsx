import { useEffect, useRef, useState, type PointerEvent } from 'react';
import { defineMessages, FormattedMessage, useIntl, type NoMessageValues } from 'react-intl';
import { Button, Card, CardHeader, Input, Modal } from '../ui';
import { ApiError } from '../api/client';
import { apiErrorText } from '../api/errorText';
import { FILE_LIMIT, screenPoint, SupportSession, type Entry, type LiveStats, type Phase, type Point } from './supportSession';
import './DeviceSupport.css';

const status = defineMessages<Record<Phase | 'ready' | 'message' | 'screen', NoMessageValues>>({
  ready: { id: 'device.support.ready', defaultMessage: 'The person using the phone must approve screen sharing and can stop it at any time.' },
  connecting: { id: 'device.support.connecting', defaultMessage: 'Connecting' },
  waiting: { id: 'device.support.waiting', defaultMessage: 'Ask the user to open MDMesh → Diagnostics → Remote support on the phone and approve screen sharing within two minutes.' },
  view: { id: 'device.support.view', defaultMessage: 'View only. The user can approve gestures in third-party apps. System apps and MDMesh cannot be controlled.' },
  requested: { id: 'device.support.requested', defaultMessage: 'Waiting for control approval on the phone' },
  declined: { id: 'device.support.declined', defaultMessage: 'Control is unavailable, expired or declined. View only.' },
  control: { id: 'device.support.control', defaultMessage: 'Control granted. Click or drag in third-party apps only. System apps and MDMesh cannot be controlled.' },
  stalled: { id: 'device.support.stalled', defaultMessage: 'Waiting for video. Input paused.' },
  ended: { id: 'device.support.ended', defaultMessage: 'Session ended.' },
  failed: { id: 'device.support.failed', defaultMessage: 'Connection failed. Check device availability, browser support and network connectivity.' },
  message: { id: 'device.support.message', defaultMessage: 'Message to the phone' },
  screen: { id: 'device.support.screen', defaultMessage: 'Shared phone screen' },
});

export function DeviceSupport({ id, number }: { id: number; number: string }) {
  const [open, setOpen] = useState(false);
  return (
    <Card>
      <CardHeader title={<FormattedMessage id="device.support.title" defaultMessage="Remote support" />}
        subtitle={<FormattedMessage id="device.support.summary" defaultMessage="Share the phone screen, chat and exchange files with the user." />}
        actions={<Button onClick={() => setOpen(true)}>
          <FormattedMessage id="device.support.open" defaultMessage="Open support" />
        </Button>} />
      {open && <SupportDialog id={id} number={number} close={() => setOpen(false)} />}
    </Card>
  );
}

function download(entry: Entry) {
  if (!entry.file) return;
  const link = document.createElement('a');
  link.href = URL.createObjectURL(entry.file);
  link.download = entry.text;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}

function SupportDialog({ id, number, close }: { id: number; number: string; close: () => void }) {
  const intl = useIntl();
  const [phase, setPhase] = useState<Phase | 'ready'>('ready');
  const [stats, setStats] = useState<LiveStats>();
  const [log, setLog] = useState<Entry[]>([]);
  const [text, setText] = useState('');
  const [progress, setProgress] = useState<number>();
  const [fileError, setFileError] = useState(false);
  const [detail, setDetail] = useState('');
  const video = useRef<HTMLVideoElement>(null);
  const messages = useRef<HTMLDivElement>(null);
  const session = useRef<SupportSession | null>(null);
  const press = useRef<{ id: number; time: number; point: Point; width: number; height: number } | null>(null);
  const live = ['view', 'requested', 'control', 'declined'].includes(phase);
  const finished = phase === 'failed' || phase === 'ended';

  useEffect(() => () => session.current?.stop(), []);
  useEffect(() => {
    if (messages.current) messages.current.scrollTop = messages.current.scrollHeight;
  }, [log]);

  function start() {
    if (!video.current || session.current) return;
    try {
      session.current = new SupportSession(id, video.current, (next, error) => {
        if (next !== 'control') press.current = null;
        if (error instanceof ApiError) setDetail(apiErrorText(error));
        if (next === 'ended' || next === 'failed') {
          setLog([]);
          setText('');
        }
        setPhase(next);
      }, entry => setLog(old => {
        // Keep at most five received documents in memory, even if a peer repeatedly sends large files.
        const previous = old.slice(-99);
        if (entry.file && previous.filter(item => item.file).length >= 5)
          previous.splice(previous.findIndex(item => item.file), 1);
        return [...previous, entry];
      }), setStats);
      void session.current.start();
    } catch { setPhase('failed'); }
  }

  function begin(e: PointerEvent<HTMLVideoElement>) {
    if (phase !== 'control' || e.button !== 0 || !e.isPrimary) return;
    const target = e.currentTarget;
    const point = screenPoint(target, e.clientX, e.clientY);
    if (!point) return;
    target.setPointerCapture(e.pointerId);
    press.current = { id: e.pointerId, time: e.timeStamp, point, width: target.videoWidth, height: target.videoHeight };
  }

  function finish(e: PointerEvent<HTMLVideoElement>) {
    const start = press.current;
    press.current = null;
    const target = e.currentTarget;
    if (phase !== 'control' || start?.id !== e.pointerId || start.width !== target.videoWidth || start.height !== target.videoHeight) return;
    const end = screenPoint(target, e.clientX, e.clientY);
    if (end) session.current?.gesture(start.point, end, e.timeStamp - start.time);
  }

  async function sendFile(file: File) {
    if (!session.current || progress != null) return;
    setProgress(0);
    setFileError(false);
    const ok = await session.current.sendFile(file, sent => setProgress(sent / file.size));
    setProgress(undefined);
    setFileError(!ok);
  }

  return (
    <Modal open onClose={close} size="full" dismissOnBackdrop={false}
      title={<FormattedMessage id="device.support.dialog" defaultMessage="Remote support · {number}" values={{ number }} />}
      description={<span role="status">{intl.formatMessage(status[phase])}</span>}
      footer={<>
        {phase === 'ready' && <Button variant="primary" onClick={start}>
          <FormattedMessage id="device.support.invite" defaultMessage="Request screen sharing" />
        </Button>}
        {(phase === 'view' || phase === 'declined') && <>
          <span className="v2-support__pilot" id="support-control-note">
            <FormattedMessage id="device.support.pilot" defaultMessage="Control requires the debug agent and user approval. Device testing is pending." />
          </span>
          <Button aria-describedby="support-control-note" onClick={() => session.current?.requestControl()}>
            <FormattedMessage id="device.support.controlButton" defaultMessage="Request control" />
          </Button>
        </>}
        <Button variant={phase === 'ready' || finished ? 'secondary' : 'danger'} onClick={close}>
          {phase === 'ready' || finished
            ? <FormattedMessage id="device.support.close" defaultMessage="Close support" />
            : <FormattedMessage id="device.support.end" defaultMessage="End session" />}
        </Button>
      </>}>
      <div className="v2-support">
        <div className="v2-support__stage">
          <video ref={video} autoPlay muted playsInline disablePictureInPicture aria-label={intl.formatMessage(status.screen)}
            data-control={phase === 'control'} onPointerDown={begin} onPointerUp={finish}
            onPointerCancel={() => { press.current = null; }} onContextMenu={e => e.preventDefault()} />
          {!live && <span>{detail || intl.formatMessage(status[phase])}</span>}
        </div>
        <section className="v2-support__side">
          {live && stats && <div>
            <FormattedMessage id="device.support.dimensions" defaultMessage="{width} × {height} px"
              values={{ width: stats.width, height: stats.height }} />
            {stats.fps != null && <>{' · '}<FormattedMessage id="device.support.fps" defaultMessage="{fps} fps" values={{ fps: stats.fps }} /></>}
            {stats.rttMs != null && <>{' · '}<FormattedMessage id="device.support.rtt" defaultMessage="RTT {ms} ms" values={{ ms: stats.rttMs }} /></>}
            {' · '}<FormattedMessage id="device.support.route"
              defaultMessage="{route, select, direct {Direct connection} operatorRelay {TURN on console} phoneRelay {TURN on phone} bothRelay {TURN on both ends} other {Route unknown}}"
              values={{ route: stats.route ?? 'unknown' }} />
          </div>}
          {!finished && <small><FormattedMessage id="device.support.visible"
            defaultMessage="Keep this tab visible. The phone ends the session after five seconds without video updates." /></small>}
          <h3><FormattedMessage id="device.support.chat" defaultMessage="Session chat" /></h3>
          <div className="v2-support__log" ref={messages} role="log" tabIndex={0}>
            {!log.length && <p><FormattedMessage id="device.support.transient"
              defaultMessage="Chat and files are available during screen sharing. Save incoming files promptly. Only the last five are kept until the session ends." /></p>}
            {log.map((entry, i) => <div key={i} className="v2-support__entry" data-incoming={entry.fromPhone}>
              <strong>{entry.fromPhone ? number : <FormattedMessage id="device.support.you" defaultMessage="You" />}</strong>
              {entry.file ? <Button onClick={() => download(entry)}>
                <FormattedMessage id="device.support.download" defaultMessage="Save {name}" values={{ name: entry.text }} />
              </Button> : <span dir="auto">{entry.text}</span>}
              {entry.receipt === 'received' && <small> · <FormattedMessage id="device.support.fileReceived" defaultMessage="Received on the phone" /></small>}
              {entry.receipt === 'rejected' && <small> · <FormattedMessage id="device.support.fileRejected" defaultMessage="Declined by the phone" /></small>}
              {entry.receipt === 'unconfirmed' && <small> · <FormattedMessage id="device.support.fileUnconfirmed" defaultMessage="Receipt unconfirmed" /></small>}
            </div>)}
          </div>
          <form onSubmit={event => {
            event.preventDefault();
            if (session.current?.chat(text.trim())) setText('');
          }}>
            <Input value={text} onChange={event => setText(event.target.value)} disabled={!live}
              maxLength={2000} aria-label={intl.formatMessage(status.message)} placeholder={intl.formatMessage(status.message)} />
            <Button type="submit" variant="primary" disabled={!live || !text.trim()}>
              <FormattedMessage id="device.support.send" defaultMessage="Send" />
            </Button>
          </form>
          <label>
            <FormattedMessage id="device.support.file" defaultMessage="Send a file (up to {limit} MiB)" values={{ limit: FILE_LIMIT / 1024 / 1024 }} />
            <small><FormattedMessage id="device.support.oneFile"
              defaultMessage="Wait for the user to save each file on the phone before sending another. The phone can only hold one unsaved file." /></small>
            <input type="file" disabled={!live || progress != null} onChange={event => {
              const file = event.target.files?.[0];
              event.target.value = '';
              if (file) void sendFile(file);
            }} />
          </label>
          {progress != null && <progress value={progress} max={1} />}
          {fileError && !finished && <span role="alert">
            <FormattedMessage id="device.support.fileError" defaultMessage="Unable to send this file. Check its size and the connection." />
          </span>}
        </section>
      </div>
    </Modal>
  );
}
