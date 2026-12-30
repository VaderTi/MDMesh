import { supportSignal } from '../api/support';

const RELAY_WAIT_MS = 8000;
const ICE_CANDIDATE = /^a=candidate:\S+(?:[ \t]+\S+){5}[ \t]+typ[ \t]+(host|srflx|prflx|relay)(?:[ \t]|$)/;

export const FILE_LIMIT = 5 * 1024 * 1024;
const CHUNK = 12 * 1024;
const BUFFER_LIMIT = 64 * 1024;
// Reserve space for the next Base64 chunk with JSON framing and control packets.
const FILE_WATERMARK = BUFFER_LIMIT - 20 * 1024;
export type Point = { x: number; y: number };
export type Phase = 'connecting' | 'waiting' | 'stalled' | 'view' | 'requested' | 'control' | 'declined' | 'ended' | 'failed';
export type Entry = { fromPhone: boolean; text: string; file?: Blob; receipt?: 'received' | 'rejected' | 'unconfirmed' };
type Route = 'direct' | 'operatorRelay' | 'phoneRelay' | 'bothRelay';
export type LiveStats = { width: number; height: number; fps?: number; rttMs?: number; route?: Route };

function selectedRoute(local: string, remote: string): Route | undefined {
  const known = ['host', 'srflx', 'prflx', 'relay'];
  if (!known.includes(local) || !known.includes(remote)) return;
  if (local === 'relay') return remote === 'relay' ? 'bothRelay' : 'operatorRelay';
  return remote === 'relay' ? 'phoneRelay' : 'direct';
}

/** Ignore the letterbox margins. Coordinates are relative to the actual captured screen. */
export function screenPoint(video: HTMLVideoElement, clientX: number, clientY: number): Point | undefined {
  const box = video.getBoundingClientRect();
  const scale = Math.min(box.width / video.videoWidth, box.height / video.videoHeight);
  const width = video.videoWidth * scale, height = video.videoHeight * scale;
  const x = (clientX - box.left - (box.width - width) / 2) / width;
  const y = (clientY - box.top - (box.height - height) / 2) / height;
  if (x >= 0 && x <= 1 && y >= 0 && y <= 1) return { x, y };
}

function validDocument(name: string, size: number) {
  return typeof name === 'string' && name.trim() && name.length <= 255 && !/[\\/\p{Cc}\p{Cf}]/u.test(name)
    && Number.isInteger(size) && size > 0 && size <= FILE_LIMIT;
}

class IncomingFile {
  private chunks: Uint8Array<ArrayBuffer>[] = [];
  private received = 0;
  constructor(readonly name: string, private size: number, readonly id?: string) {
    if (!validDocument(name, size)) throw new Error();
  }

  append(data: string) {
    if (typeof data !== 'string' || data.length > CHUNK * 4 / 3 || !data.length) throw new Error();
    const bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0));
    if (!bytes.length || this.received + bytes.length > this.size || this.chunks.length >= 1024) throw new Error();
    this.received += bytes.length;
    this.chunks.push(bytes);
  }

  finish(): Entry {
    if (this.received !== this.size) throw new Error();
    return { fromPhone: true, text: this.name, file: new Blob(this.chunks, { type: 'application/octet-stream' }) };
  }
}

/** One foreground operator session. No camera, microphone, or local screen capture. */
export class SupportSession {
  private readonly peer = new RTCPeerConnection();
  private readonly channel = this.peer.createDataChannel('support', { ordered: true });
  private sessionId?: string;
  private closed = false;
  private pollTimer?: number;
  private tickTimer?: number;
  private deadline?: number;
  private relayTimer?: number;
  private controlTimeout?: number;
  private lastFrame = 0;
  private lastPresented = 0;
  private grant = '';
  private request = 0;
  private sequence = 0;
  private mode: 'view' | 'requested' | 'control' | 'declined' = 'view';
  private incoming?: IncomingFile;
  private receipts = new Map<string, { name: string; timer: number }>();
  private fileSequence = 0;
  private sending = false;
  private readingStats = false;

  constructor(
    private device: number, private video: HTMLVideoElement, private phase: (state: Phase, error?: unknown) => void,
    private append: (entry: Entry) => void,
    private showStats: (stats: LiveStats) => void,
  ) {}

  async start() {
    try {
      this.phase('connecting');
      this.peer.addTransceiver('video', { direction: 'recvonly' });
      this.peer.ontrack = ({ track }) => {
        if (this.closed || track.kind !== 'video') return;
        this.video.srcObject = new MediaStream([track]);
        track.onended = () => this.stop();
      };
      this.peer.onconnectionstatechange = () => {
        if (['failed', 'disconnected', 'closed'].includes(this.peer.connectionState)) this.stop('failed');
      };
      this.channel.onclose = () => this.stop();
      this.channel.onerror = () => this.stop('failed');
      this.channel.onmessage = event => {
        if (this.closed) return;
        try { this.receive(event.data); } catch { this.stop('failed'); }
      };
      this.tickTimer = window.setInterval(() => this.tick(), 1000);
      this.deadline = window.setTimeout(() => this.stop('failed'), 15000);
      window.addEventListener('pagehide', this.stopOnLeave);
      const { iceServers } = await supportSignal(this.device, { action: 'ice' });
      if (this.closed) return;
      if (iceServers?.length) this.peer.setConfiguration({ iceServers });
      await this.peer.setLocalDescription(await this.peer.createOffer());
      if (this.closed) return;
      // Signalling carries a single offer. Give late TURN allocations a fixed
      // budget, even if an initial gathering pass completed with only hosts.
      if (iceServers?.some(server => [server.urls].flat().some(url => /^turns?:/.test(url)))) {
        window.clearTimeout(this.deadline);
        this.relayTimer = window.setTimeout(() => this.offerWhenReady(true), RELAY_WAIT_MS);
      }
      this.peer.onicegatheringstatechange = () => this.offerWhenReady();
      this.peer.onicecandidate = () => this.offerWhenReady();
      this.offerWhenReady();
    } catch (error) { this.stop('failed', error); }
  }

  private offerWhenReady(fallback = false) {
    if (this.closed || !this.peer.onicegatheringstatechange) return;
    const turn = this.relayTimer !== undefined;
    if (!turn && this.peer.iceGatheringState !== 'complete') return;
    const offer = this.peer.localDescription?.sdp;
    const ready = offer?.split(/\r?\n/).some(line => {
      const type = ICE_CANDIDATE.exec(line)?.[1];
      return type && (!turn || fallback || type === 'relay');
    });
    if (!offer || !ready) {
      if (fallback) this.stop('failed');
      return;
    }
    this.peer.onicegatheringstatechange = null;
    this.peer.onicecandidate = null;
    window.clearTimeout(this.relayTimer);
    window.clearTimeout(this.deadline);
    this.deadline = window.setTimeout(() => this.stop('failed'), 10000);
    void this.signal({ action: 'start', offer });
  }

  private async signal(body: Parameters<typeof supportSignal>[1]) {
    try {
      const reply = await supportSignal(this.device, body);
      // A late start reply still owns an invitation. Cancel it even if the dialog has already closed.
      if (body.action === 'start' && reply.sessionId) {
        this.sessionId = reply.sessionId;
        if (this.closed) return this.cancelInvitation();
      }
      if (this.closed) return;
      if (reply.state === 'ended' || reply.state === 'idle') return this.stop();
      if (!this.sessionId || reply.sessionId !== this.sessionId) return this.stop('failed');
      window.clearTimeout(this.deadline);
      this.deadline = window.setTimeout(() => this.stop('failed'), 10000);
      if (reply.state === 'pending') {
        if (this.peer.remoteDescription) return this.stop('failed');
        this.phase('waiting');
      } else if (reply.state === 'active' && !this.peer.remoteDescription && reply.answer) {
        this.phase('connecting');
        await this.peer.setRemoteDescription({ type: 'answer', sdp: reply.answer });
      }
      const sessionId = this.sessionId;
      if (!this.closed) this.pollTimer = window.setTimeout(() => void this.signal({ action: 'poll', sessionId }), 2000);
    } catch (error) { this.stop('failed', error); }
  }

  private get live() {
    return !this.closed && this.channel.readyState === 'open' && this.lastFrame > 0
      && performance.now() - this.lastFrame < 2000 && !this.video.paused && !document.hidden;
  }

  private tick() {
    if (this.closed || this.channel.readyState !== 'open') return;
    // A MediaStream's clock can keep advancing while its picture is frozen. Only
    // fall back to the playback clock on browsers without frame counters.
    const quality = this.video.getVideoPlaybackQuality?.();
    const presented = quality ? quality.totalVideoFrames - quality.droppedVideoFrames : this.video.currentTime;
    if (presented > this.lastPresented && this.video.videoWidth && !this.video.paused && !document.hidden) {
      this.lastFrame = performance.now();
      this.send({ type: 'frame' });
    }
    this.lastPresented = presented;
    this.phase(this.live ? this.mode : 'stalled');
    if (this.live && !this.readingStats) void this.sampleStats();
  }

  /** Reuse the frame heartbeat so closing a session also stops sampling. */
  private async sampleStats() {
    this.readingStats = true;
    const stats: LiveStats = { width: this.video.videoWidth, height: this.video.videoHeight };
    try {
      const report = await this.peer.getStats();
      report.forEach(row => {
        if (row.type === 'inbound-rtp' && row.kind === 'video' && Number.isFinite(row.framesPerSecond))
          stats.fps = Math.round(row.framesPerSecond);
      });
      const rows = [...report.values()];
      const video = rows.find(row => row.type === 'inbound-rtp' && row.kind === 'video');
      const transports = rows.filter(row => row.type === 'transport' && row.selectedCandidatePairId);
      const transport = video?.transportId ? report.get(video.transportId) : transports.length === 1 ? transports[0] : null;
      const pair = transport?.selectedCandidatePairId && report.get(transport.selectedCandidatePairId);
      if (pair) {
        if (Number.isFinite(pair.currentRoundTripTime)) stats.rttMs = Math.round(pair.currentRoundTripTime * 1000);
        stats.route = selectedRoute(report.get(pair.localCandidateId)?.candidateType,
          report.get(pair.remoteCandidateId)?.candidateType);
      }
    } catch { /* The browser may expose only the video element's dimensions. */ }
    this.readingStats = false;
    if (this.live) this.showStats(stats);
  }

  private send(body: object) {
    if (!this.live) return false;
    try {
      this.channel.send(JSON.stringify(body));
      return true;
    } catch { this.stop('failed'); return false; }
  }

  requestControl() {
    if (this.mode === 'control' || this.mode === 'requested') return;
    if (!this.send({ type: 'control', request: ++this.request })) return;
    this.mode = 'requested';
    this.phase(this.mode);
    this.controlTimeout = window.setTimeout(() => {
      if (this.closed || this.mode !== 'requested') return;
      this.mode = 'declined';
      if (this.live) this.phase(this.mode);
    }, 60000);
  }

  gesture(from: Point, to: Point, ms: number) {
    if (!this.grant || this.mode !== 'control') return;
    this.send({
      type: 'gesture', request: this.request, grant: this.grant, sequence: ++this.sequence,
      ...from, toX: to.x, toY: to.y, duration: Math.max(50, Math.min(800, Math.round(ms))),
    });
  }

  chat(text: string) {
    if (!text.trim() || text.length > 2000 || !this.send({ type: 'chat', text })) return false;
    this.append({ text, fromPhone: false });
    return true;
  }

  async sendFile(file: File, progress: (sent: number) => void) {
    if (this.receipts.size >= 16 || this.sending || !validDocument(file.name, file.size) || !this.live) return false;
    this.sending = true;
    try {
      const id = String(++this.fileSequence);
      if (!this.send({ type: 'file', name: file.name, size: file.size, id })) return false;
      for (let offset = 0; offset < file.size; offset += CHUNK) {
        const bytes = new Uint8Array(await file.slice(offset, offset + CHUNK).arrayBuffer());
        while (this.live && this.channel.bufferedAmount > FILE_WATERMARK) {
          await new Promise(resolve => window.setTimeout(resolve, 25));
        }
        if (!this.send({ type: 'chunk', data: btoa(String.fromCharCode(...bytes)) })) throw new Error();
        progress(offset + bytes.length);
      }
      if (!this.send({ type: 'done' })) throw new Error();
      const timer = window.setTimeout(() => this.finishReceipt(id, 'unconfirmed'), 15000);
      this.receipts.set(id, { name: file.name, timer });
      return true;
    } catch { this.stop('failed'); return false; }
    finally { this.sending = false; }
  }

  private finishReceipt(id: string, receipt: NonNullable<Entry['receipt']>) {
    const pending = this.receipts.get(id);
    if (!pending) return;
    this.receipts.delete(id);
    window.clearTimeout(pending.timer);
    this.append({ text: pending.name, fromPhone: false, receipt });
  }

  private receive(raw: unknown) {
    if (typeof raw !== 'string' || raw.length > 20000) throw new Error();
    const msg = JSON.parse(raw);
    switch (msg.type) {
      case 'stop': return this.stop();
      case 'decision':
        if (msg.request !== this.request || !this.request || typeof msg.grant !== 'string') return;
        if (msg.grant && this.mode !== 'requested') return;
        window.clearTimeout(this.controlTimeout);
        this.grant = msg.grant;
        this.mode = msg.grant ? 'control' : 'declined';
        if (this.live) this.phase(this.mode);
        return;
      case 'chat':
        if (typeof msg.text === 'string' && msg.text.trim() && msg.text.length <= 2000)
          this.append({ fromPhone: true, text: msg.text });
        return;
      case 'file':
        if (this.incoming) throw new Error();
        this.incoming = new IncomingFile(msg.name, msg.size,
          typeof msg.id === 'string' && msg.id.length <= 64 ? msg.id : undefined);
        return;
      case 'chunk':
        if (!this.incoming) throw new Error();
        return this.incoming.append(msg.data);
      case 'done':
        if (!this.incoming) throw new Error();
        this.append(this.incoming.finish());
        if (this.incoming.id && this.channel.readyState === 'open')
          this.channel.send(JSON.stringify({ type: 'fileAck', id: this.incoming.id, accepted: true }));
        this.incoming = undefined;
        return;
      case 'fileAck':
        if (typeof msg.id === 'string' && typeof msg.accepted === 'boolean')
          this.finishReceipt(msg.id, msg.accepted ? 'received' : 'rejected');
    }
  }

  private stopOnLeave = () => this.stop();

  private cancelInvitation() {
    if (this.sessionId)
      void supportSignal(this.device, { action: 'stop', sessionId: this.sessionId }).catch(() => undefined);
  }

  stop(reason: 'failed' | 'ended' = 'ended', error?: unknown) {
    if (this.closed) return;
    this.closed = true;
    window.removeEventListener('pagehide', this.stopOnLeave);
    window.clearTimeout(this.relayTimer);
    this.peer.onicegatheringstatechange = null;
    this.peer.onicecandidate = null;
    window.clearTimeout(this.deadline);
    window.clearTimeout(this.pollTimer);
    window.clearTimeout(this.controlTimeout);
    window.clearInterval(this.tickTimer);
    this.grant = '';
    this.incoming = undefined;
    this.receipts.forEach(item => window.clearTimeout(item.timer));
    this.receipts.clear();
    this.cancelInvitation();
    if (this.channel.readyState === 'open') {
      try { this.channel.send(JSON.stringify({ type: 'stop' })); } catch { /* Already closing. */ }
    }
    this.channel.close();
    this.peer.close();
    this.video.srcObject = null;
    this.phase(reason, error);
  }
}
