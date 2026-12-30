import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderInConsole, settled, stubApi } from '../test/console';
import { apiClient } from '../api/client';
import { supportSignal } from '../api/support';
import { DeviceSupport } from './DeviceSupport';
import { FILE_LIMIT, screenPoint, SupportSession, type Entry, type Phase } from './supportSession';

const ice = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/support-ice.json'), 'utf8')) as
  Array<{ name: string; sdp: string; candidate: boolean; relay: boolean }>;
const host = ice.find(row => row.name === 'host')!.sdp;
const relay = ice.find(row => row.name === 'relay')!.sdp;

class Peer {
  static latest: Peer;
  localDescription?: RTCSessionDescriptionInit;
  remoteDescription?: RTCSessionDescriptionInit;
  iceGatheringState = 'gathering';
  onicegatheringstatechange?: () => void;
  onicecandidate?: () => void;
  data = {
    readyState: 'open', bufferedAmount: 0, send: vi.fn(), close: vi.fn(),
    onmessage: (_e: { data: string }) => {},
  };
  constructor() { Peer.latest = this; }
  addTransceiver = vi.fn();
  setConfiguration = vi.fn();
  getStats = vi.fn(async () => new Map<string, object>());
  createDataChannel = vi.fn(() => this.data);
  createOffer = vi.fn(async () => ({ type: 'offer', sdp: 'partial' }));
  setLocalDescription = async (offer: RTCSessionDescriptionInit) => { this.localDescription = offer; };
  setRemoteDescription = async (answer: RTCSessionDescriptionInit) => { this.remoteDescription = answer; };
  close = vi.fn();
  receive(message: object) { this.data.onmessage({ data: JSON.stringify(message) }); }
  packets() { return this.data.send.mock.calls.map(([raw]) => JSON.parse(raw)); }
  complete(sdp = host) {
    this.localDescription!.sdp = sdp;
    this.iceGatheringState = 'complete';
    this.onicegatheringstatechange?.();
  }
}

function videoElement() {
  const video = document.createElement('video');
  Object.defineProperties(video, { paused: { value: false }, videoWidth: { value: 100 }, videoHeight: { value: 200 } });
  video.getBoundingClientRect = () => new DOMRect(10, 20, 200, 200);
  return video;
}

const pending = { state: 'pending', sessionId: 'session' };
const active = { ...pending, state: 'active', answer: 'remote' };

async function setup(iceServers?: RTCIceServer[]) {
  vi.useFakeTimers();
  vi.stubGlobal('RTCPeerConnection', Peer);
  const api = vi.spyOn(apiClient, 'post').mockResolvedValueOnce({ state: 'idle', iceServers })
    .mockResolvedValueOnce(pending).mockResolvedValue(active);
  const states: Phase[] = [], entries: Entry[] = [];
  const video = videoElement();
  const stats = vi.fn();
  const session = new SupportSession(42, video, next => states.push(next), item => entries.push(item), stats);
  await session.start();
  return { peer: Peer.latest, session, video, states, entries, api, stats };
}

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('operator support', () => {
  const documents = JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../proto/vectors/support-file.json'), 'utf8')) as
    Array<{ name: string; size: number; allowed: boolean; id?: string; ack?: boolean }>;
  it.each(documents)('checks shared document metadata for $name ($size bytes)', async ({ name, size, allowed, id, ack }) => {
    const { peer, session } = await setup();
    peer.receive({ type: 'file', name, size, id });
    expect(peer.close.mock.calls.length === 0).toBe(allowed);
    if (allowed && size === 1) {
      peer.receive({ type: 'chunk', data: btoa('x') });
      peer.receive({ type: 'done' });
      expect(peer.packets()).toEqual(ack ? [{ type: 'fileAck', id, accepted: true }] : []);
    }
    session.stop();
  });
  it('shows live video size, inbound fps and selected pair RTT and stops sampling on close', async () => {
    const { peer, session, video, stats } = await setup();
    peer.complete();
    peer.getStats.mockResolvedValueOnce(new Map<string, object>([
      ['transport', { type: 'transport', selectedCandidatePairId: 'live' }],
      ['ignored', { type: 'candidate-pair', currentRoundTripTime: 2 }],
      ['live', { type: 'candidate-pair', currentRoundTripTime: 0.083 }],
      ['video', { type: 'inbound-rtp', kind: 'video', framesPerSecond: 29.8 }],
    ])).mockRejectedValueOnce(new Error('Unavailable'));
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(1000);
    expect(stats).toHaveBeenLastCalledWith({ width: 100, height: 200, fps: 30, rttMs: 83 });
    video.currentTime = 2;
    await vi.advanceTimersByTimeAsync(1000);
    expect(stats).toHaveBeenLastCalledWith({ width: 100, height: 200 });
    session.stop();
    await vi.advanceTimersByTimeAsync(5000);
    expect(peer.getStats).toHaveBeenCalledTimes(2);
  });

  it.each([
    ['host', 'srflx', 'direct'],
    ['relay', 'prflx', 'operatorRelay'],
    ['host', 'relay', 'phoneRelay'],
    ['relay', 'relay', 'bothRelay'],
    ['host', undefined, undefined],
  ])('reports only the selected video route for %s / %s', async (local, remote, route) => {
    const { peer, session, video, stats } = await setup();
    peer.complete();
    peer.getStats.mockResolvedValueOnce(new Map<string, object>([
      ['video', { type: 'inbound-rtp', kind: 'video', transportId: 'media' }],
      ['media', { type: 'transport', selectedCandidatePairId: 'live' }],
      ['live', { type: 'candidate-pair', localCandidateId: 'here', remoteCandidateId: 'there' }],
      ['here', { type: 'local-candidate', candidateType: local, address: '192.0.2.1' }],
      ['there', { type: 'remote-candidate', candidateType: remote, address: '192.0.2.2' }],
      ['other', { type: 'transport', selectedCandidatePairId: 'ignored' }],
      ['ignored', { type: 'candidate-pair', currentRoundTripTime: 2 }],
    ]));
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(1000);
    expect(stats).toHaveBeenLastCalledWith({ width: 100, height: 200, route });
    session.stop();
  });

  it('only starts on an explicit request and closes on leaving the dialog', async () => {
    vi.stubGlobal('RTCPeerConnection', Peer);
    const api = stubApi(() => ({ state: 'idle' }));
    renderInConsole(<DeviceSupport id={42} number="Phone 42" />);
    await settled();
    fireEvent.click(screen.getByRole('button', { name: 'Open support' }));
    expect(screen.getByText(/one unsaved file/)).toBeTruthy();
    expect(screen.getByText(/Keep this tab visible/)).toBeTruthy();
    expect(api.mock.calls.some(([url]) => String(url).endsWith('/support'))).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: 'Request screen sharing' }));
    await settled();
    const peer = Peer.latest;
    expect(peer.addTransceiver).toHaveBeenCalledWith('video', { direction: 'recvonly' });
    expect(peer.createDataChannel).toHaveBeenCalledWith('support', { ordered: true });
    expect(screen.queryByRole('button', { name: 'Request control' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'End session' }));
    expect(peer.close).toHaveBeenCalledOnce();
  });

  it('posts the complete SDP once, polls for an answer, and stops on remote end', async () => {
    const { session, peer, api } = await setup();
    expect(api).toHaveBeenCalledOnce();
    expect(peer.setConfiguration).not.toHaveBeenCalled();
    peer.complete();
    peer.complete();
    await vi.advanceTimersByTimeAsync(2100);
    expect(api.mock.calls[0][0]).toBe('/private/agent/v1/devices/42/support');
    expect(api.mock.calls.map(([,body]) => body)).toEqual([
      { action: 'ice' }, { action: 'start', offer: host }, { action: 'poll', sessionId: 'session' },
    ]);
    expect(peer.remoteDescription).toEqual({ type: 'answer', sdp: 'remote' });
    peer.receive({ type: 'stop' });
    session.stop();
    expect(peer.close).toHaveBeenCalledOnce();
    expect(api.mock.calls[3][1]).toEqual({ action: 'stop', sessionId: 'session' });
  });

  it('uses the server-supplied TURN credentials before gathering candidates', async () => {
    const iceServers = [{ urls: 'turn:relay.example.test', username: 'operator', credential: 'temporary' }];
    const { session, peer } = await setup(iceServers);
    expect(peer.setConfiguration).toHaveBeenCalledWith({ iceServers });
    expect(peer.setConfiguration).toHaveBeenCalledBefore(peer.createOffer);
    session.stop();
  });

  it.each(ice)('respects the TURN budget for $name and never sends empty SDP', async row => {
    const { session, peer, api, states } = await setup([{ urls: 'turns:relay.example.test' }]);
    peer.complete(row.sdp);
    expect(api.mock.calls.length).toBe(row.relay ? 2 : 1);
    await vi.advanceTimersByTimeAsync(8000);
    expect(api.mock.calls[1]?.[1]).toEqual(row.candidate ? { action: 'start', offer: row.sdp } : undefined);
    expect(states.includes('failed')).toBe(!row.candidate);
    session.stop();
  });

  it('includes a late relay after the initial gathering pass and posts only once', async () => {
    const { session, peer, api } = await setup([{ urls: ['turn:relay.example.test'] }]);
    peer.complete();
    await vi.advanceTimersByTimeAsync(7900);
    expect(api).toHaveBeenCalledOnce();
    peer.localDescription!.sdp = relay;
    peer.onicecandidate?.();
    expect(api.mock.calls[1][1]).toEqual({ action: 'start', offer: relay });
    peer.complete();
    await vi.advanceTimersByTimeAsync(200);
    expect(api).toHaveBeenCalledTimes(2);
    session.stop();
  });

  it('does not extend the deadline on host candidates while gathering is still in progress', async () => {
    const { session, peer, api } = await setup([{ urls: 'turn:relay.example.test' }]);
    await vi.advanceTimersByTimeAsync(7999);
    peer.localDescription!.sdp = host;
    peer.onicecandidate?.();
    expect(api).toHaveBeenCalledOnce();
    await vi.advanceTimersByTimeAsync(1);
    expect(api.mock.calls[1][1]).toEqual({ action: 'start', offer: host });
    session.stop();
  });

  it('cancels the TURN deadline when closing before an invitation', async () => {
    const { session, peer, api } = await setup([{ urls: 'turn:relay.example.test' }]);
    peer.complete();
    session.stop();
    peer.complete(relay);
    await vi.advanceTimersByTimeAsync(16000);
    expect(api).toHaveBeenCalledOnce();
  });

  it('lets the browser finish a session-bound stop on navigation', async () => {
    const fetch = stubApi(() => ({ state: 'ended' }));
    await supportSignal(42, { action: 'stop', sessionId: 'session' });
    expect(fetch.mock.calls[0][1]?.keepalive).toBe(true);
    await settled();
  });

  it('stops polling when a tab closes during a pending invitation', async () => {
    const { peer, api } = await setup();
    peer.complete();
    await vi.advanceTimersByTimeAsync(500);
    window.dispatchEvent(new Event('pagehide'));
    await vi.advanceTimersByTimeAsync(5000);
    expect(api.mock.calls.map(([,body]) => body)).toEqual([
      { action: 'ice' }, { action: 'start', offer: host }, { action: 'stop', sessionId: 'session' },
    ]);
  });

  it('does not acknowledge video or accept input while the tab is hidden', async () => {
    const { peer, video, session } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(2100);
    expect(peer.packets()).toEqual([{ type: 'frame' }]);
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    session.requestControl();
    video.currentTime = 5;
    await vi.advanceTimersByTimeAsync(5500);
    expect(peer.packets()).toEqual([{ type: 'frame' }]);
    session.stop();
  });

  it('pauses input on a frozen picture even when the clock advances and dropped frames accumulate', async () => {
    const { session, video, peer, states } = await setup();
    peer.complete();
    const quality = { totalVideoFrames: 10, droppedVideoFrames: 1 };
    Object.defineProperty(video, 'getVideoPlaybackQuality', { value: () => quality });
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(2100);
    session.requestControl();
    peer.receive({ type: 'decision', request: 1, grant: 'test' });
    video.currentTime = 4;
    quality.totalVideoFrames += 3;
    quality.droppedVideoFrames += 3;
    await vi.advanceTimersByTimeAsync(2000);
    session.gesture({ x: 0.1, y: 0.2 }, { x: 0.1, y: 0.2 }, 100);
    expect(states[states.length - 1]).toBe('stalled');
    expect(peer.packets().map(packet => packet.type)).toEqual(['frame', 'control']);
    quality.totalVideoFrames++;
    await vi.advanceTimersByTimeAsync(1000);
    expect(peer.packets().map(packet => packet.type)).toEqual(['frame', 'control', 'frame']);
    session.stop();
  });

  it('ignores a late grant when the phone did not respond for a minute', async () => {
    const { peer, session, video, states } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(2100);
    session.requestControl();
    await vi.advanceTimersByTimeAsync(60000);
    video.currentTime = 65;
    await vi.advanceTimersByTimeAsync(1000);
    peer.receive({ type: 'decision', request: 1, grant: 'late' });
    expect(states[states.length - 1]).toBe('declined');
    session.stop();
  });

  it('drops gestures without matching approval, on revocation and when frames stop', async () => {
    const { session, peer, video } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(2100);
    const point = { x: 0.3, y: 0.8 };
    const gesture = () => session.gesture(point, point, 1);
    gesture();
    session.requestControl();
    peer.receive({ type: 'decision', request: 2, grant: 'wrong' });
    gesture();
    const approval = { type: 'decision', request: 1, grant: 'granted' };
    peer.receive(approval);
    gesture();
    peer.receive({ ...approval, grant: '' });
    peer.receive(approval);
    gesture();
    session.requestControl();
    peer.receive({ ...approval, request: 2 });
    await vi.advanceTimersByTimeAsync(2000);
    gesture();
    expect(peer.packets().filter(p => p.type === 'gesture')).toEqual([
      { type: 'gesture', request: 1, sequence: 1, grant: 'granted', ...point, toX: point.x, toY: point.y, duration: 50 },
    ]);
    session.stop();
  });

  it('maps the actual screen and ignores letterboxing', () => {
    const video = videoElement();
    expect(screenPoint(video, 50, 30)).toBeUndefined();
    expect(screenPoint(video, 110, 120)).toEqual({ x: 0.5, y: 0.5 });
  });

  it('cancels the invitation when the operator closes before the start reply arrives', async () => {
    const { session, peer, api } = await setup();
    peer.complete();
    session.stop();
    await vi.advanceTimersByTimeAsync(5000);
    expect(api.mock.calls.map(([,body]) => body)).toEqual([
      { action: 'ice' }, { action: 'start', offer: host }, { action: 'stop', sessionId: 'session' },
    ]);
  });

  it('discards a truncated incoming file and closes the session', async () => {
    const { peer, entries, states } = await setup();
    peer.receive({ type: 'file', name: 'cut.bin', size: 2 });
    peer.receive({ type: 'chunk', data: btoa('x') });
    peer.receive({ type: 'done' });
    expect(entries).toEqual([]);
    expect(states).toContain('failed');
  });

  it('pauses file chunks on a slow channel while letting video acknowledgements through', async () => {
    const { session, peer, video } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(1000);
    peer.data.bufferedAmount = 48 * 1024;
    const progress = vi.fn();
    const sent = session.sendFile(new File([new Uint8Array(12 * 1024)], 'slow.bin'), progress);
    video.currentTime = 2;
    await vi.advanceTimersByTimeAsync(1000);
    expect(progress).not.toHaveBeenCalled();
    expect(peer.packets().map(packet => packet.type)).toEqual(['frame', 'file', 'frame']);
    peer.data.bufferedAmount = 44 * 1024;
    await vi.advanceTimersByTimeAsync(25);
    expect(await sent).toBe(true);
    expect(progress).toHaveBeenCalledWith(12 * 1024);
    expect(peer.packets().slice(-2).map(packet => packet.type)).toEqual(['chunk', 'done']);
    session.stop();
  });

  it('matches reordered file receipts, ignores duplicates and expires legacy transfers', async () => {
    const { session, peer, video, entries } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(1000);
    for (const name of ['first', 'second', 'legacy'])
      expect(await session.sendFile(new File(['ok'], name), vi.fn())).toBe(true);
    const [a, b, c] = peer.packets().filter(packet => packet.type === 'file');
    const ack = (id: string, accepted: unknown) => peer.receive({ type: 'fileAck', id, accepted });
    ack('unknown', true);
    ack(a.id, 'true');
    ack(b.id, false);
    ack(b.id, true);
    ack(a.id, true);
    expect(entries.map(e => [e.text, e.receipt])).toEqual([['second', 'rejected'], ['first', 'received']]);
    for (let i = 0; i < 15; i++) {
      video.currentTime++;
      await vi.advanceTimersByTimeAsync(1000);
    }
    ack(c.id, true);
    expect(entries.map(e => e.receipt)).toEqual(['rejected', 'received', 'unconfirmed']);
    session.stop();
  });

  it('acknowledges only complete identified documents even before live video', async () => {
    const { session, peer } = await setup();
    peer.receive({ type: 'file', name: 'ok', size: 2, id: 'rx' });
    peer.receive({ type: 'chunk', data: btoa('ok') });
    expect(peer.packets()).toEqual([]);
    peer.receive({ type: 'done' });
    expect(peer.packets()).toEqual([{ type: 'fileAck', id: 'rx', accepted: true }]);
    session.stop();
  });

  it('bounds chat and files and only exposes a file after exact assembly', async () => {
    const { session, peer, video, entries } = await setup();
    peer.complete();
    video.currentTime = 1;
    await vi.advanceTimersByTimeAsync(2100);
    expect(session.chat('x'.repeat(2001))).toBe(false);
    expect(session.chat('Привіт')).toBe(true);
    peer.receive({ type: 'chat', text: 'Добрый день' });
    peer.receive({ type: 'file', name: 'ok.txt', size: 2 });
    peer.receive({ type: 'chunk', data: btoa('ok') });
    expect(entries).toHaveLength(2);
    peer.receive({ type: 'done' });
    expect(entries[2].file?.size).toBe(2);
    const file = new File(['ok'], 'test.txt');
    const onProgress = vi.fn();
    expect(await session.sendFile(new File([], 'empty.txt'), onProgress)).toBe(false);
    expect(await session.sendFile(file, onProgress)).toBe(true);
    expect(onProgress).toHaveBeenCalledWith(2);
    expect(peer.packets().slice(-3)).toEqual([
      { type: 'file', name: 'test.txt', size: 2, id: expect.any(String) }, { type: 'chunk', data: btoa('ok') }, { type: 'done' },
    ]);
    peer.receive({ type: 'file', name: 'big.bin', size: FILE_LIMIT + 1 });
    expect(peer.close).toHaveBeenCalledOnce();
  });
});
