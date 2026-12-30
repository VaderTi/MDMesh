// From the repo root, after building web/: node scripts/shots/support-loopback.mjs [dist]
// A synthetic phone sends canvas video. Both ends use Chromium's own WebRTC, without media-device permissions.
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { chromium } from 'playwright';
import { DIST, fx, newContext, startServer } from './harness.mjs';

async function answerOffer(offer) {
  const phone = new RTCPeerConnection();
  const canvas = document.createElement('canvas');
  canvas.width = 320;
  canvas.height = 480;
  const ctx = canvas.getContext('2d');
  let ticks = 0;
  const interval = setInterval(() => {
    ctx.fillStyle = ticks++ % 2 ? '#009955' : '#3276d9';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
  }, 50);
  const [track] = canvas.captureStream(20).getVideoTracks();
  const grant = crypto.randomUUID();
  const state = window.testPhone = { packets: [], ended: false };
  phone.ondatachannel = ({ channel }) => {
    state.label = channel.label;
    channel.onmessage = ({ data }) => {
      const msg = JSON.parse(data);
      state.packets.push(msg);
      const send = body => channel.send(JSON.stringify(body));
      if (msg.type === 'chat') send({ type: 'chat', text: 'Reply: ' + msg.text });
      if (msg.type === 'control') send({ type: 'decision', request: msg.request, grant });
      if (msg.type === 'gesture' && msg.grant === grant) {
        state.approvedGesture = msg;
        send({ type: 'decision', request: msg.request, grant: '' });
      }
      if (['file', 'chunk', 'done'].includes(msg.type)) send(msg);
      if (msg.type === 'file') state.fileId = msg.id;
      if (msg.type === 'done') send({ type: 'fileAck', id: state.fileId, accepted: true });
    };
    channel.onclose = () => {
      state.ended = true;
      clearInterval(interval);
      track.stop();
      phone.close();
    };
  };
  await phone.setRemoteDescription({ type: 'offer', sdp: offer });
  phone.addTrack(track);
  await phone.setLocalDescription(await phone.createAnswer());
  if (phone.iceGatheringState !== 'complete') await new Promise((ok, fail) => {
    const timeout = setTimeout(() => fail(new Error('Phone ICE timeout')), 8000);
    phone.onicegatheringstatechange = () => {
      if (phone.iceGatheringState === 'complete') { clearTimeout(timeout); ok(); }
    };
  });
  return phone.localDescription.sdp;
}

const browser = await chromium.launch();
const { server, base } = await startServer(process.argv[2] ? resolve(process.argv[2]) : DIST);
try {
  const context = await newContext(browser, fx.user, { deviceScaleFactor: 1 });
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  page.setDefaultTimeout(15000);
  await page.route('**/*', route =>
    new URL(route.request().url()).origin === base ? route.fallback() : route.abort());
  const actions = [];
  await page.route('**/rest/private/agent/v1/devices/*/wifi-radio-policy', route => route.fulfill({
    json: { status: 'OK', data: { mode: 'inherit', profileMode: 'notManaged', effectiveMode: 'notManaged' } },
  }));
  const sessionId = 'local-test';
  let answer;
  await page.route('**/rest/private/agent/v1/devices/101/support', async route => {
    const request = route.request().postDataJSON();
    actions.push(request.action);
    let data;
    if (request.action === 'ice') data = { state: 'idle' };
    else if (request.action === 'start') {
      answer = await page.evaluate(answerOffer, request.offer);
      assert.match(request.offer, /a=candidate:/, 'Browser found no ICE candidates');
      assert.match(answer, /a=candidate:/, 'Mock phone found no ICE candidates');
      data = { state: 'pending', sessionId };
    } else {
      assert.equal(request.sessionId, sessionId);
      data = request.action === 'poll' ? { state: 'active', sessionId, answer } : { state: 'ended' };
    }
    await route.fulfill({ json: { status: 'OK', data } });
  });

  await page.goto(base + '/devices/WH-SCAN-07');
  const button = name => page.getByRole('button', { name, exact: true });
  await page.getByRole('tab', { name: 'Control', exact: true }).click();
  await button('Open support').click();
  assert.deepEqual(actions, []);
  await button('Request screen sharing').click();
  await page.getByText('320 × 480 px', { exact: false }).first().waitFor();
  await page.waitForFunction(() => window.testPhone.packets.some(m => m.type === 'frame'));
  assert.equal(await page.evaluate(() => window.testPhone.label), 'support');
  const video = page.getByLabel('Shared phone screen');
  await video.click();
  await page.getByLabel('Message to the phone').fill('Привет');
  await button('Send').click();
  await page.getByText('Reply: Привет').waitFor();
  const payload = Buffer.alloc(25000, 67);
  await page.locator('input[type=file]').setInputFiles({ name: 'sample.bin', mimeType: 'application/octet-stream', buffer: payload });
  await button('Save sample.bin').waitFor();
  await page.getByText(/Received on the phone/).waitFor();
  await page.waitForFunction(() => window.testPhone.packets.some(m =>
    m.type === 'fileAck' && m.id === window.testPhone.fileId && m.accepted === true));
  const received = await page.evaluate(() => window.testPhone.packets.filter(m => m.type === 'chunk').map(m => m.data));
  assert.deepEqual(Buffer.concat(received.map(b64 => Buffer.from(b64, 'base64'))), payload);
  assert.equal(await page.evaluate(() => window.testPhone.packets.some(m => m.type === 'gesture')), false);
  await button('Request control').click();
  await page.locator('video[data-control="true"]').waitFor();
  await video.click();
  await button('Request control').waitFor();
  const point = await page.evaluate(() => window.testPhone.approvedGesture);
  assert.ok(Math.abs(point.x - 0.5) < 0.01 && Math.abs(point.y - 0.5) < 0.01);
  await button('End session').click();
  await page.waitForFunction(() => window.testPhone.ended);
  assert.equal(actions.at(-1), 'stop');
  assert.deepEqual(errors, []);
  console.log('PASS: full ICE exchange, 320 × 480 video, frame heartbeat, chat, file echo, approval, gesture, revocation and stop.');
} finally {
  await browser.close();
  server.close();
}
