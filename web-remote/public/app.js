const state = {
  data: null,
  ws: null,
  reconnectTimer: null,
  keyboardMode: false,
  decoder: null,
  decoderMode: 'none', // 'webcodecs' | 'jmuxer' | 'snapshot' | 'none'
  jmuxer: null,
  currentCodec: null,
  hasKeyFrame: false,
  frameCountWindow: 0,
  lastFpsTick: performance.now(),
  fps: 0,
  snapshotObjectUrl: null,
  toastTimer: null,
  appsLoadedForSerial: null,
  systemLoadedForSerial: null,
  pointerStart: null,
};

const el = (id) => document.getElementById(id);

const headerDeviceLabel = el('headerDeviceLabel');
const connectRemoteBtn = el('connectRemoteBtn');
const remoteBtnText = el('remoteBtnText');
const keyboardToggleBtn = el('keyboardToggleBtn');
const keyboardLegend = el('keyboardLegend');
const openDevicesBtn = el('openDevicesBtn');

const screenFrame = el('screenFrame');
const screenCanvas = el('screenCanvas');
const screenVideo = el('screenVideo');
const screenImg = el('screenImg');
const tapRipple = el('tapRipple');
const screenOverlay = el('screenOverlay');
const overlayDisconnected = el('overlayDisconnected');
const overlayStreamOff = el('overlayStreamOff');
const overlayCurrentApp = el('overlayCurrentApp');
const adbTargetInput = el('adbTargetInput');
const adbConnectForm = el('adbConnectForm');
const toggleAdbPairBtn = el('toggleAdbPairBtn');
const adbPairFields = el('adbPairFields');
const adbPairTargetInput = el('adbPairTargetInput');
const adbPairCodeInput = el('adbPairCodeInput');
const adbPairSubmitBtn = el('adbPairSubmitBtn');
const adbMdnsHint = el('adbMdnsHint');
const streamMetrics = el('streamMetrics');
const streamNotice = el('streamNotice');
const screenshotBtn = el('screenshotBtn');
const fullscreenBtn = el('fullscreenBtn');

const appsGrid = el('appsGrid');
const appsEmpty = el('appsEmpty');
const mediaTitle = el('mediaTitle');
const mediaSubtitle = el('mediaSubtitle');
const mediaVolumeText = el('mediaVolumeText');
const remoteVolValue = el('remoteVolValue');
const remoteVolFill = el('remoteVolFill');

const devicesModal = el('devicesModal');
const deviceList = el('deviceList');
const manualDeviceForm = el('manualDeviceForm');
const manualIpInput = el('manualIpInput');

const pairingModal = el('pairingModal');
const pairingForm = el('pairingForm');
const pairingCodeInput = el('pairingCodeInput');
const pairingError = el('pairingError');
const cancelPairingBtn = el('cancelPairingBtn');
const toastSlot = el('toastSlot');

function showToast(message, isError = false) {
  if (state.toastTimer) clearTimeout(state.toastTimer);
  toastSlot.textContent = message;
  toastSlot.classList.toggle('error', isError);
  state.toastTimer = setTimeout(() => {
    toastSlot.textContent = '';
    toastSlot.classList.remove('error');
  }, 3600);
}

async function api(path, options = {}) {
  const res = await fetch(path, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new Error(data.error || `Request failed (${res.status})`);
  }
  return data;
}

// --- WebSocket ---
function connectWebSocket() {
  if (state.ws && (state.ws.readyState === WebSocket.OPEN || state.ws.readyState === WebSocket.CONNECTING)) {
    return;
  }
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = new WebSocket(`${proto}//${location.host}/ws`);
  ws.binaryType = 'arraybuffer';
  state.ws = ws;

  ws.addEventListener('message', (event) => {
    if (event.data instanceof ArrayBuffer) {
      handleBinaryFrame(new Uint8Array(event.data));
      return;
    }
    let msg;
    try {
      msg = JSON.parse(event.data);
    } catch {
      return;
    }
    if (msg.type === 'state') {
      applyServerState(msg.state);
    } else if (msg.type === 'h264-config') {
      setupH264Decoder(msg.codec);
    } else if (msg.type === 'stream-notice') {
      streamNotice.textContent = msg.message;
      streamNotice.hidden = false;
      setTimeout(() => {
        if (streamNotice.textContent === msg.message) {
          streamNotice.hidden = true;
        }
      }, 6500);
    } else if (msg.type === 'error') {
      showToast(msg.message, true);
    }
  });

  ws.addEventListener('close', () => {
    state.ws = null;
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = setTimeout(connectWebSocket, 1800);
  });
}

function wsSend(payload) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
    showToast('Connecting to local server...', true);
    return false;
  }
  state.ws.send(JSON.stringify(payload));
  return true;
}

// --- H.264 / Snapshot Decoders ---
function teardownDecoders() {
  if (state.decoder) {
    try { state.decoder.close(); } catch { /* ignore */ }
    state.decoder = null;
  }
  if (state.jmuxer) {
    try { state.jmuxer.destroy(); } catch { /* ignore */ }
    state.jmuxer = null;
  }
  if (state.snapshotObjectUrl) {
    URL.revokeObjectURL(state.snapshotObjectUrl);
    state.snapshotObjectUrl = null;
  }
  state.currentCodec = null;
  state.hasKeyFrame = false;
  state.decoderMode = 'none';
  screenCanvas.classList.remove('visible');
  screenVideo.classList.remove('visible');
  screenImg.classList.remove('visible');
}

function setupH264Decoder(codec) {
  if (!codec) return;
  if (state.currentCodec === codec && state.decoderMode !== 'none' && state.decoderMode !== 'snapshot') {
    return;
  }
  teardownDecoders();
  state.currentCodec = codec;

  if ('VideoDecoder' in window) {
    try {
      const ctx = screenCanvas.getContext('2d');
      const decoder = new VideoDecoder({
        output: (frame) => {
          if (screenCanvas.width !== frame.displayWidth || screenCanvas.height !== frame.displayHeight) {
            screenCanvas.width = frame.displayWidth;
            screenCanvas.height = frame.displayHeight;
          }
          ctx.drawImage(frame, 0, 0);
          frame.close();
          recordFrame();
        },
        error: () => {
          fallbackToJmuxer();
        },
      });
      decoder.configure({
        codec,
        optimizeForLatency: true,
        hardwareAcceleration: 'prefer-hardware',
      });
      state.decoder = decoder;
      state.decoderMode = 'webcodecs';
      screenCanvas.classList.add('visible');
      return;
    } catch {
      fallbackToJmuxer();
      return;
    }
  }
  fallbackToJmuxer();
}

function fallbackToJmuxer() {
  if (state.decoder) {
    try { state.decoder.close(); } catch { /* ignore */ }
    state.decoder = null;
  }
  if (typeof window.JMuxer !== 'function') {
    state.decoderMode = 'none';
    return;
  }
  state.jmuxer = new window.JMuxer({
    node: 'screenVideo',
    mode: 'video',
    flushingTime: 0,
    fps: 30,
    clearBuffer: true,
    debug: false,
  });
  state.decoderMode = 'jmuxer';
  screenCanvas.classList.remove('visible');
  screenVideo.classList.add('visible');
}

function handleBinaryFrame(bytes) {
  if (bytes.length < 2) return;
  const tag = bytes[0];
  const payload = bytes.subarray(1);

  if (tag === 0x02) {
    if (state.decoderMode !== 'snapshot') {
      teardownDecoders();
      state.decoderMode = 'snapshot';
      screenImg.classList.add('visible');
    }
    const blob = new Blob([payload], { type: 'image/png' });
    const nextUrl = URL.createObjectURL(blob);
    screenImg.src = nextUrl;
    if (state.snapshotObjectUrl) {
      URL.revokeObjectURL(state.snapshotObjectUrl);
    }
    state.snapshotObjectUrl = nextUrl;
    recordFrame();
    return;
  }

  const isKey = tag === 0x01;
  if (state.decoderMode === 'webcodecs' && state.decoder && state.decoder.state === 'configured') {
    if (isKey) state.hasKeyFrame = true;
    if (!state.hasKeyFrame) return;
    try {
      const chunk = new EncodedVideoChunk({
        type: isKey ? 'key' : 'delta',
        timestamp: performance.now() * 1000,
        data: payload,
      });
      state.decoder.decode(chunk);
    } catch {
      fallbackToJmuxer();
    }
  } else if (state.decoderMode === 'jmuxer' && state.jmuxer) {
    state.jmuxer.feed({ video: payload });
    recordFrame();
  }
}

function recordFrame() {
  state.frameCountWindow++;
  const now = performance.now();
  const elapsed = now - state.lastFpsTick;
  if (elapsed >= 1000) {
    state.fps = Math.round((state.frameCountWindow * 1000) / elapsed);
    state.frameCountWindow = 0;
    state.lastFpsTick = now;
    updateStreamMetrics();
  }
}

function updateStreamMetrics() {
  const s = state.data;
  if (!s || !s.adb?.connected) {
    streamMetrics.textContent = 'ADB disconnected';
    return;
  }
  const mode = s.stream?.preferredMode || 'h264';
  if (mode === 'off') {
    streamMetrics.textContent = 'Paused';
    return;
  }
  const label = mode === 'snapshot'
    ? 'Snapshot'
    : state.decoderMode === 'webcodecs' ? 'H.264' : state.decoderMode === 'jmuxer' ? 'H.264 MSE' : 'Connecting';
  streamMetrics.textContent = state.fps > 0 ? `${label} · ${state.fps} fps` : `${label} · waiting`;
}

// --- State application ---
function applyServerState(s) {
  state.data = s;

  // Header device label
  const name = s.device?.name || s.device?.ip || 'No device selected';
  const ip = s.device?.ip;
  headerDeviceLabel.textContent = ip && name !== ip ? `${name} · ${ip}` : name;

  if (ip && !adbTargetInput.value) {
    adbTargetInput.value = `${ip}:5555`;
  }

  // Remote status button
  const rs = s.remote?.status || 'disconnected';
  connectRemoteBtn.dataset.state = rs;
  if (rs === 'connected') {
    remoteBtnText.textContent = 'Remote connected';
  } else if (rs === 'connecting') {
    remoteBtnText.textContent = 'Connecting...';
  } else if (rs === 'pairing') {
    remoteBtnText.textContent = 'Enter code';
  } else {
    remoteBtnText.textContent = s.remote?.hasCert ? 'Connect remote' : 'Pair remote';
  }

  // Pairing modal auto-open/close
  if (rs === 'pairing') {
    if (!pairingModal.open) {
      pairingError.hidden = true;
      pairingCodeInput.value = '';
      pairingModal.showModal();
      setTimeout(() => pairingCodeInput.focus(), 50);
    }
  } else if (pairingModal.open) {
    pairingModal.close();
  }

  if (s.remote?.lastError && rs === 'disconnected') {
    showToast(s.remote.lastError, true);
  }

  // Volume readout
  if (typeof s.remote?.volume === 'number' && typeof s.remote?.maxVolume === 'number' && s.remote.maxVolume > 0) {
    const pct = Math.round((s.remote.volume / s.remote.maxVolume) * 100);
    remoteVolValue.textContent = s.remote.muted ? 'Muted' : `${s.remote.volume}/${s.remote.maxVolume}`;
    remoteVolFill.style.width = `${pct}%`;
    mediaVolumeText.textContent = s.remote.muted ? 'Muted' : `${s.remote.volume} / ${s.remote.maxVolume}`;
  }

  // Current app hint on overlay
  if (s.remote?.currentApp) {
    overlayCurrentApp.textContent = `Active on TV: ${s.remote.currentApp}`;
    overlayCurrentApp.hidden = false;
  } else {
    overlayCurrentApp.hidden = true;
  }

  // Stream overlay state
  const adbOn = Boolean(s.adb?.connected);
  const mode = s.stream?.preferredMode || 'h264';
  const quality = s.stream?.preferredQuality || '720p';

  document.querySelectorAll('[data-stream-mode]').forEach((btn) => {
    btn.classList.toggle('active', btn.dataset.streamMode === mode);
  });
  document.querySelectorAll('[data-stream-quality]').forEach((btn) => {
    btn.classList.toggle('active', btn.dataset.streamQuality === quality);
  });

  screenshotBtn.disabled = !adbOn;
  screenFrame.classList.toggle('streaming', adbOn && mode !== 'off');

  if (!adbOn) {
    teardownDecoders();
    screenOverlay.hidden = false;
    overlayDisconnected.hidden = false;
    overlayStreamOff.hidden = true;
    state.appsLoadedForSerial = null;
    state.systemLoadedForSerial = null;
    appsEmpty.hidden = false;
    appsGrid.innerHTML = '';
  } else if (mode === 'off') {
    teardownDecoders();
    screenOverlay.hidden = false;
    overlayDisconnected.hidden = true;
    overlayStreamOff.hidden = false;
  } else {
    screenOverlay.hidden = true;
    overlayDisconnected.hidden = true;
    overlayStreamOff.hidden = true;
    if (state.appsLoadedForSerial !== s.adb.serial) {
      loadApps(s.adb.serial);
    }
    if (state.systemLoadedForSerial !== s.adb.serial) {
      loadSystemInfo(s.adb.serial);
    }
  }

  updateStreamMetrics();
}

// --- Data loaders ---
async function loadApps(serial) {
  state.appsLoadedForSerial = serial;
  try {
    const res = await api('/api/apps');
    appsGrid.innerHTML = '';
    if (!res.connected || !res.apps.length) {
      appsEmpty.hidden = false;
      return;
    }
    appsEmpty.hidden = true;
    for (const app of res.apps) {
      const tile = document.createElement('div');
      tile.className = 'app-tile';

      const launchBtn = document.createElement('button');
      launchBtn.type = 'button';
      launchBtn.className = 'app-tile-launch';
      launchBtn.addEventListener('click', () => launchApp(app.packageName, app.label));

      const nameEl = document.createElement('span');
      nameEl.className = 'app-tile-name';
      nameEl.textContent = app.label;

      const pkgEl = document.createElement('span');
      pkgEl.className = 'app-tile-pkg';
      pkgEl.textContent = app.packageName;

      launchBtn.append(nameEl, pkgEl);

      const actions = document.createElement('div');
      actions.className = 'app-tile-actions';

      const stopBtn = document.createElement('button');
      stopBtn.type = 'button';
      stopBtn.className = 'app-mini-btn';
      stopBtn.textContent = 'Force stop';
      stopBtn.addEventListener('click', () => forceStopApp(app.packageName, app.label));

      const infoBtn = document.createElement('button');
      infoBtn.type = 'button';
      infoBtn.className = 'app-mini-btn';
      infoBtn.textContent = 'App info';
      infoBtn.addEventListener('click', () => openAppInfo(app.packageName));

      actions.append(stopBtn, infoBtn);
      tile.append(launchBtn, actions);
      appsGrid.append(tile);
    }
  } catch (err) {
    showToast(err.message, true);
  }
}

async function loadSystemInfo(serial) {
  state.systemLoadedForSerial = serial;
  try {
    const res = await api('/api/system/info');
    const info = res.info || {};
    el('statModel').textContent = info.model || 'Unknown';
    el('statAndroid').textContent = info.androidVersion ? `Android ${info.androidVersion}` : 'Unknown';
    el('statRes').textContent = info.resolution || 'Unknown';
    el('statRam').textContent = info.memAvailMb != null ? `${info.memAvailMb} MB free` : 'Unknown';
    el('statStorage').textContent = info.storageFree ? `${info.storageFree} free` : 'Unknown';
    el('statApp').textContent = info.foregroundLabel || info.foregroundApp || 'Unknown';

    if (typeof info.volume === 'number' && typeof info.maxVolume === 'number' && info.maxVolume > 0) {
      remoteVolValue.textContent = `${info.volume}/${info.maxVolume}`;
      remoteVolFill.style.width = `${Math.round((info.volume / info.maxVolume) * 100)}%`;
      mediaVolumeText.textContent = `${info.volume} / ${info.maxVolume}`;
    }

    if (info.media) {
      mediaTitle.textContent = info.media.title || info.media.appLabel || 'Active media';
      const parts = [info.media.state, info.media.appLabel, info.media.artist].filter(Boolean);
      mediaSubtitle.textContent = parts.join(' · ');
    } else {
      mediaTitle.textContent = 'Nothing playing';
      mediaSubtitle.textContent = info.foregroundLabel ? `Foreground app: ${info.foregroundLabel}` : 'No active media session detected.';
    }
  } catch (err) {
    showToast(err.message, true);
  }
}

async function launchApp(packageName, label) {
  try {
    await api('/api/apps/launch', { method: 'POST', body: JSON.stringify({ packageName }) });
    showToast(`Opening ${label}`);
  } catch (err) {
    showToast(err.message, true);
  }
}

async function forceStopApp(packageName, label) {
  try {
    await api('/api/apps/stop', { method: 'POST', body: JSON.stringify({ packageName }) });
    showToast(`Stopped ${label}`);
  } catch (err) {
    showToast(err.message, true);
  }
}

async function openAppInfo(packageName) {
  try {
    await api('/api/apps/info', { method: 'POST', body: JSON.stringify({ packageName }) });
    showToast('Opened App info on TV');
  } catch (err) {
    showToast(err.message, true);
  }
}

// --- Discovery & Devices Modal ---
async function openDevicesModal() {
  deviceList.innerHTML = '<p class="panel-empty">Scanning local network...</p>';
  devicesModal.showModal();
  try {
    const res = await api('/api/discover');
    deviceList.innerHTML = '';
    const devices = res.devices || [];
    if (devices.length === 0) {
      deviceList.innerHTML = '<p class="panel-empty">No Chromecasts discovered automatically. Enter the IP address below.</p>';
      return;
    }
    for (const d of devices) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'device-row';
      if (state.data?.device?.ip === d.ip) btn.classList.add('selected');

      const left = document.createElement('div');
      const name = document.createElement('div');
      name.className = 'device-row-name';
      name.textContent = d.name;

      const meta = document.createElement('div');
      meta.className = 'device-row-meta';
      const caps = [];
      if (d.hasRemoteV2) caps.push('Remote v2');
      if (d.adbConnectPort) caps.push(`ADB ${d.adbConnectPort}`);
      meta.textContent = [d.ip, ...caps].join(' · ');

      left.append(name, meta);
      btn.append(left);

      btn.addEventListener('click', async () => {
        try {
          await api('/api/device/select', {
            method: 'POST',
            body: JSON.stringify({ ip: d.ip, name: d.name }),
          });
          adbTargetInput.value = `${d.ip}:${d.adbConnectPort || 5555}`;
          if (d.adbPairPort) {
            adbPairTargetInput.value = `${d.ip}:${d.adbPairPort}`;
            adbMdnsHint.textContent = `Pairing port detected: ${d.adbPairPort}`;
          }
          devicesModal.close();
          showToast(`Selected ${d.name}`);
        } catch (err) {
          showToast(err.message, true);
        }
      });

      deviceList.append(btn);
    }
  } catch (err) {
    deviceList.innerHTML = `<p class="panel-empty">${err.message}</p>`;
  }
}

// --- Direct screen click / swipe ---
function showTapRipple(clientX, clientY) {
  const rect = screenFrame.getBoundingClientRect();
  tapRipple.style.left = `${clientX - rect.left}px`;
  tapRipple.style.top = `${clientY - rect.top}px`;
  tapRipple.classList.remove('active');
  void tapRipple.offsetWidth;
  tapRipple.classList.add('active');
}

screenFrame.addEventListener('pointerdown', (e) => {
  if (e.button !== 0 || !screenOverlay.hidden || !state.data?.adb?.connected) return;
  state.pointerStart = { x: e.clientX, y: e.clientY, t: performance.now() };
});

screenFrame.addEventListener('pointerup', (e) => {
  if (!state.pointerStart || !screenOverlay.hidden || !state.data?.adb?.connected) return;
  const start = state.pointerStart;
  state.pointerStart = null;

  const rect = screenFrame.getBoundingClientRect();
  const nx1 = (start.x - rect.left) / rect.width;
  const ny1 = (start.y - rect.top) / rect.height;
  const nx2 = (e.clientX - rect.left) / rect.width;
  const ny2 = (e.clientY - rect.top) / rect.height;
  const dist = Math.hypot(e.clientX - start.x, e.clientY - start.y);

  if (dist < 14) {
    showTapRipple(e.clientX, e.clientY);
    wsSend({ type: 'tap', x: nx2, y: ny2 });
  } else {
    const dur = Math.min(800, Math.max(120, Math.round(performance.now() - start.t)));
    wsSend({ type: 'swipe', x1: nx1, y1: ny1, x2: nx2, y2: ny2, durationMs: dur });
  }
});

// --- Remote buttons & long-press OK ---
document.querySelectorAll('[data-key]').forEach((btn) => {
  const key = btn.dataset.key;
  if (key === 'OK') return;
  btn.addEventListener('click', () => {
    wsSend({ type: 'key', key, direction: 'SHORT' });
  });
});

const okBtn = el('dpadOkBtn');
let okHoldTimer = null;
let okLongSent = false;
let okPressActive = false;

okBtn.addEventListener('pointerdown', (e) => {
  if (e.button !== 0) return;
  okPressActive = true;
  okLongSent = false;
  try {
    okBtn.setPointerCapture(e.pointerId);
  } catch {
    // ignore pointer capture failures on unsupported environments
  }
  clearTimeout(okHoldTimer);
  okHoldTimer = setTimeout(() => {
    if (!okPressActive) return;
    okLongSent = true;
    wsSend({ type: 'key', key: 'OK', direction: 'START_LONG' });
  }, 420);
});

const endOkPress = () => {
  if (!okPressActive) return;
  okPressActive = false;
  clearTimeout(okHoldTimer);
  if (okLongSent) {
    wsSend({ type: 'key', key: 'OK', direction: 'END_LONG' });
    okLongSent = false;
  } else {
    wsSend({ type: 'key', key: 'OK', direction: 'SHORT' });
  }
};

okBtn.addEventListener('pointerup', endOkPress);
okBtn.addEventListener('pointercancel', () => {
  clearTimeout(okHoldTimer);
  if (okPressActive && okLongSent) {
    wsSend({ type: 'key', key: 'OK', direction: 'END_LONG' });
  }
  okPressActive = false;
  okLongSent = false;
});

// --- PC Keyboard control ---
function setKeyboardMode(enabled) {
  state.keyboardMode = Boolean(enabled);
  keyboardToggleBtn.setAttribute('aria-pressed', String(state.keyboardMode));
  keyboardLegend.hidden = !state.keyboardMode;
}

keyboardToggleBtn.addEventListener('click', () => setKeyboardMode(!state.keyboardMode));

window.addEventListener('keydown', (e) => {
  const tag = document.activeElement?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || pairingModal.open || devicesModal.open) return;

  if (e.key.toLowerCase() === 'k' && !e.ctrlKey && !e.metaKey && !e.altKey) {
    e.preventDefault();
    setKeyboardMode(!state.keyboardMode);
    return;
  }

  if (!state.keyboardMode) return;

  const map = {
    ArrowUp: 'UP',
    ArrowDown: 'DOWN',
    ArrowLeft: 'LEFT',
    ArrowRight: 'RIGHT',
    Enter: 'OK',
    Escape: 'BACK',
    Backspace: 'BACK',
    ' ': 'PLAY_PAUSE',
    h: 'HOME',
    H: 'HOME',
    m: 'MUTE',
    M: 'MUTE',
    '+': 'VOL_UP',
    '=': 'VOL_UP',
    '-': 'VOL_DOWN',
  };
  const key = map[e.key];
  if (!key) return;
  e.preventDefault();
  wsSend({ type: 'key', key, direction: 'SHORT' });
});

// --- UI Event bindings ---
connectRemoteBtn.addEventListener('click', async () => {
  const rs = state.data?.remote?.status;
  if (rs === 'pairing') {
    pairingModal.showModal();
    return;
  }
  const ip = state.data?.device?.ip;
  if (!ip) {
    openDevicesModal();
    return;
  }
  try {
    await api('/api/remote/connect', { method: 'POST', body: JSON.stringify({ ip }) });
  } catch (err) {
    showToast(err.message, true);
  }
});

openDevicesBtn.addEventListener('click', openDevicesModal);

document.querySelectorAll('[data-close-modal]').forEach((btn) => {
  btn.addEventListener('click', () => el(btn.dataset.closeModal).close());
});

manualDeviceForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const ip = manualIpInput.value.trim();
  if (!ip) return;
  try {
    await api('/api/device/select', { method: 'POST', body: JSON.stringify({ ip, name: ip }) });
    adbTargetInput.value = `${ip}:5555`;
    devicesModal.close();
    showToast(`Selected ${ip}`);
  } catch (err) {
    showToast(err.message, true);
  }
});

pairingForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const code = pairingCodeInput.value.trim().toUpperCase();
  pairingError.hidden = true;
  try {
    await api('/api/remote/pair', { method: 'POST', body: JSON.stringify({ code }) });
    pairingModal.close();
    showToast('Pairing code submitted');
  } catch (err) {
    pairingError.textContent = err.message;
    pairingError.hidden = false;
  }
});

cancelPairingBtn.addEventListener('click', async () => {
  pairingModal.close();
  await api('/api/remote/cancel', { method: 'POST' }).catch(() => {});
});

toggleAdbPairBtn.addEventListener('click', () => {
  const expanded = toggleAdbPairBtn.getAttribute('aria-expanded') === 'true';
  toggleAdbPairBtn.setAttribute('aria-expanded', String(!expanded));
  adbPairFields.hidden = expanded;
});

adbPairSubmitBtn.addEventListener('click', async () => {
  const target = adbPairTargetInput.value.trim();
  const code = adbPairCodeInput.value.trim();
  try {
    const res = await api('/api/adb/pair', { method: 'POST', body: JSON.stringify({ target, code }) });
    showToast(res.message || 'Paired with ADB Wireless Debugging');
    adbPairFields.hidden = true;
    toggleAdbPairBtn.setAttribute('aria-expanded', 'false');
  } catch (err) {
    showToast(err.message, true);
  }
});

adbConnectForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const target = adbTargetInput.value.trim();
  try {
    await api('/api/adb/connect', { method: 'POST', body: JSON.stringify({ target }) });
    showToast(`ADB connected to ${target}`);
  } catch (err) {
    showToast(err.message, true);
  }
});

document.querySelectorAll('[data-stream-mode]').forEach((btn) => {
  btn.addEventListener('click', () => {
    wsSend({ type: 'stream', mode: btn.dataset.streamMode });
  });
});

document.querySelectorAll('[data-stream-quality]').forEach((btn) => {
  btn.addEventListener('click', () => {
    wsSend({ type: 'stream', quality: btn.dataset.streamQuality });
  });
});

screenshotBtn.addEventListener('click', () => {
  window.open('/api/screen/screenshot', '_blank');
});

fullscreenBtn.addEventListener('click', () => {
  if (document.fullscreenElement) {
    document.exitFullscreen().catch(() => {});
  } else {
    screenFrame.requestFullscreen().catch(() => {});
  }
});

document.querySelectorAll('.tab-btn').forEach((tab) => {
  tab.addEventListener('click', () => {
    const name = tab.dataset.tab;
    document.querySelectorAll('.tab-btn').forEach((t) => {
      const active = t === tab;
      t.classList.toggle('active', active);
      t.setAttribute('aria-selected', String(active));
    });
    document.querySelectorAll('.tab-panel').forEach((panel) => {
      panel.hidden = panel.id !== `panel-${name}`;
    });
  });
});

el('refreshAppsBtn').addEventListener('click', () => {
  if (state.data?.adb?.serial) loadApps(state.data.adb.serial);
});
el('refreshMediaBtn').addEventListener('click', () => {
  if (state.data?.adb?.serial) loadSystemInfo(state.data.adb.serial);
});
el('refreshSystemBtn').addEventListener('click', () => {
  if (state.data?.adb?.serial) loadSystemInfo(state.data.adb.serial);
});

el('textForm').addEventListener('submit', async (e) => {
  e.preventDefault();
  const text = el('tvTextInput').value;
  const submit = el('tvTextSubmit').checked;
  if (!text) return;
  try {
    await api('/api/input/text', { method: 'POST', body: JSON.stringify({ text, submit }) });
    el('tvTextInput').value = '';
    showToast('Sent text to TV');
  } catch (err) {
    showToast(err.message, true);
  }
});

el('urlForm').addEventListener('submit', async (e) => {
  e.preventDefault();
  const url = el('tvUrlInput').value.trim();
  if (!url) return;
  try {
    await api('/api/input/url', { method: 'POST', body: JSON.stringify({ url }) });
    showToast('Opened link on TV');
  } catch (err) {
    showToast(err.message, true);
  }
});

document.querySelectorAll('[data-settings]').forEach((btn) => {
  btn.addEventListener('click', async () => {
    try {
      await api('/api/system/settings', {
        method: 'POST',
        body: JSON.stringify({ section: btn.dataset.settings }),
      });
      showToast(`Opened ${btn.textContent} on TV`);
    } catch (err) {
      showToast(err.message, true);
    }
  });
});

el('enableTcpipBtn').addEventListener('click', async () => {
  try {
    const res = await api('/api/adb/tcpip', { method: 'POST', body: JSON.stringify({ port: 5555 }) });
    showToast(res.message || 'Enabled TCP 5555');
  } catch (err) {
    showToast(err.message, true);
  }
});

el('disconnectAdbBtn').addEventListener('click', async () => {
  try {
    await api('/api/adb/disconnect', { method: 'POST' });
    showToast('ADB disconnected');
  } catch (err) {
    showToast(err.message, true);
  }
});

el('unpairRemoteBtn').addEventListener('click', async () => {
  try {
    await api('/api/remote/unpair', { method: 'POST' });
    showToast('Remote pairing cleared');
  } catch (err) {
    showToast(err.message, true);
  }
});

el('rebootBtn').addEventListener('click', async () => {
  if (!confirm('Reboot your Chromecast now?')) return;
  try {
    await api('/api/system/reboot', { method: 'POST' });
    showToast('Reboot command sent');
  } catch (err) {
    showToast(err.message, true);
  }
});

// --- Dashboard companion ---
let dashboardState = null;

async function loadDashboard() {
  try {
    const data = await api('/api/dashboard');
    dashboardState = data;
    renderDashboard(data);
  } catch (err) {
    showToast(err.message, true);
  }
}

function renderDashboard(data) {
  // Weather
  const w = data.weather;
  const loc = data.weatherLocation;
  const tempEl = el('dashWeatherTemp');
  const condEl = el('dashWeatherCond');
  const metaEl = el('dashWeatherMeta');
  const daysEl = el('dashWeatherDays');
  if (w) {
    tempEl.textContent = `${w.tempC}°`;
    condEl.textContent = `${w.conditionLabel} · ${w.city}`;
    metaEl.textContent = `Feels ${w.feelsLikeC}° · H ${w.highC}° L ${w.lowC}° · Wind ${w.windKmh} km/h`;
    daysEl.innerHTML = '';
    (w.daily || []).slice(0, 4).forEach((d) => {
      const pill = document.createElement('div');
      pill.className = 'dash-day-pill tabular';
      const label = document.createElement('span');
      label.textContent = d.dayLabel === 'Tomorrow' ? 'Tmrw' : d.dayLabel;
      const val = document.createElement('strong');
      val.textContent = `${d.tempMaxC}° / ${d.tempMinC}°`;
      pill.append(label, val);
      daysEl.append(pill);
    });
  } else {
    tempEl.textContent = '--°';
    condEl.textContent = loc && !loc.auto && loc.name ? `City: ${loc.name}` : 'Weather location: Auto';
    metaEl.textContent = data.adbConnected
      ? 'Open Ember TV on your TV to refresh live weather.'
      : 'Connect ADB to pull live TV weather, or set a custom city below.';
    daysEl.innerHTML = '';
  }

  // Continue Watching
  const autoClearMins = Number.isFinite(Number(data.autoClearMinutes)) ? Number(data.autoClearMinutes) : 3;
  const autoClearInput = el('dashAutoClearInput');
  if (autoClearInput && document.activeElement !== autoClearInput) {
    autoClearInput.value = String(autoClearMins);
  }
  const resumeHint = el('dashResumeHint');
  if (resumeHint) {
    resumeHint.textContent = autoClearMins > 0 ? `Auto-clears under ${autoClearMins} min left` : 'Auto-clear off';
  }
  const resumeItems = Array.isArray(data.resumeItems) ? data.resumeItems : [];
  const resumeGrid = el('dashResumeGrid');
  const resumeEmpty = el('dashResumeEmpty');
  resumeGrid.innerHTML = '';
  if (resumeItems.length === 0) {
    resumeEmpty.hidden = false;
  } else {
    resumeEmpty.hidden = true;
    resumeItems.forEach((item) => {
      const card = document.createElement('div');
      card.className = 'dash-resume-card';

      const top = document.createElement('div');
      top.className = 'dash-resume-top';
      const badge = document.createElement('span');
      badge.className = `dash-badge${item.isPlaying ? ' imminent' : ''}`;
      badge.textContent = item.isPlaying ? `${item.appLabel} · Playing` : item.appLabel;
      const time = document.createElement('span');
      time.className = 'dash-result-sub';
      time.textContent = item.timeAgo || '';
      top.append(badge, time);

      const title = document.createElement('div');
      title.className = 'dash-result-title';
      title.textContent = item.title;

      card.append(top, title);
      if (item.subtitle) {
        const sub = document.createElement('div');
        sub.className = 'dash-result-sub';
        sub.textContent = item.subtitle;
        card.append(sub);
      }

      if (item.progress > 0.01 && !item.isSnapshotFallback) {
        const bar = document.createElement('div');
        bar.className = 'dash-progress';
        const fill = document.createElement('span');
        fill.style.width = `${Math.round(Math.min(1, item.progress) * 100)}%`;
        bar.append(fill);
        card.append(bar);
      }

      const resumeBtn = document.createElement('button');
      resumeBtn.type = 'button';
      resumeBtn.className = 'btn-secondary';
      resumeBtn.textContent = 'Resume on TV';
      resumeBtn.disabled = !data.adbConnected;
      resumeBtn.addEventListener('click', async () => {
        try {
          await api('/api/dashboard/resume', {
            method: 'POST',
            body: JSON.stringify({ mediaId: item.id, packageName: item.packageName }),
          });
          showToast(`Resuming ${item.title}`);
        } catch (err) {
          showToast(err.message, true);
        }
      });
      card.append(resumeBtn);
      resumeGrid.append(card);
    });
  }

  // Upcoming mode buttons
  document.querySelectorAll('[data-upcoming-mode]').forEach((btn) => {
    btn.classList.toggle('active', btn.dataset.upcomingMode === data.upcomingMode);
  });

  // Tracked user shows chips
  const userShows = Array.isArray(data.userShows) ? data.userShows : [];
  const trackedWrap = el('dashTrackedWrap');
  const trackedChips = el('dashTrackedChips');
  trackedChips.innerHTML = '';
  if (userShows.length === 0) {
    trackedWrap.hidden = true;
  } else {
    trackedWrap.hidden = false;
    userShows.forEach((s) => {
      const chip = document.createElement('span');
      chip.className = 'dash-chip';
      const name = document.createElement('span');
      name.textContent = s.name;
      const removeBtn = document.createElement('button');
      removeBtn.type = 'button';
      removeBtn.setAttribute('aria-label', `Remove ${s.name}`);
      removeBtn.textContent = '×';
      removeBtn.addEventListener('click', async () => {
        try {
          await api(`/api/shows/user/${s.tvmazeId}`, { method: 'DELETE' });
          showToast(`Removed ${s.name}`);
          loadDashboard();
        } catch (err) {
          showToast(err.message, true);
        }
      });
      chip.append(name, removeBtn);
      trackedChips.append(chip);
    });
  }

  // Upcoming schedule cards
  const upcoming = Array.isArray(data.upcoming) ? data.upcoming : [];
  const upcomingList = el('dashUpcomingList');
  const upcomingEmpty = el('dashUpcomingEmpty');
  upcomingList.innerHTML = '';
  if (upcoming.length === 0) {
    upcomingEmpty.hidden = false;
  } else {
    upcomingEmpty.hidden = true;
    upcoming.forEach((u) => {
      const card = document.createElement('div');
      card.className = 'dash-upcoming-card';

      const head = document.createElement('div');
      head.className = 'dash-upcoming-head';
      const cd = document.createElement('span');
      cd.className = `dash-badge${u.isImminent ? ' imminent' : ''}`;
      cd.textContent = u.countdown || 'Upcoming';
      const src = document.createElement('span');
      src.className = 'dash-badge';
      src.textContent = u.isUserChosen ? 'My Show' : (u.isFromWatched ? 'History' : 'Auto');
      head.append(cd, src);

      const title = document.createElement('div');
      title.className = 'dash-result-title';
      title.textContent = u.showName;

      const meta = document.createElement('div');
      meta.className = 'dash-result-sub';
      meta.textContent = [u.episodeCode, u.episodeTitle, u.network].filter(Boolean).join(' · ') || 'Series';

      card.append(head, title, meta);
      upcomingList.append(card);
    });
  }
}

el('dashAutoClearForm')?.addEventListener('submit', async (e) => {
  e.preventDefault();
  const raw = el('dashAutoClearInput').value.trim();
  const minutes = Number(raw);
  if (raw === '' || !Number.isFinite(minutes) || minutes < 0 || minutes > 60) {
    showToast('Enter a value between 0 and 60 minutes', true);
    return;
  }
  try {
    const res = await api('/api/dashboard/auto-clear', {
      method: 'POST',
      body: JSON.stringify({ minutes: Math.round(minutes) }),
    });
    const saved = res.autoClearMinutes;
    showToast(saved > 0 ? `Auto-clear set to < ${saved} min` : 'Auto-clear turned off');
    setTimeout(loadDashboard, 400);
  } catch (err) {
    showToast(err.message, true);
  }
});

el('dashRefreshBtn')?.addEventListener('click', loadDashboard);
el('dashSyncBtn')?.addEventListener('click', async () => {
  try {
    await api('/api/dashboard/sync', { method: 'POST' });
    showToast('Synced dashboard settings to TV');
    loadDashboard();
  } catch (err) {
    showToast(err.message, true);
  }
});

document.querySelectorAll('[data-upcoming-mode]').forEach((btn) => {
  btn.addEventListener('click', async () => {
    try {
      await api('/api/shows/mode', {
        method: 'POST',
        body: JSON.stringify({ mode: btn.dataset.upcomingMode }),
      });
      loadDashboard();
    } catch (err) {
      showToast(err.message, true);
    }
  });
});

el('dashShowSearchForm')?.addEventListener('submit', async (e) => {
  e.preventDefault();
  const q = el('dashShowSearchInput').value.trim();
  const container = el('dashShowSearchResults');
  if (q.length < 2) return;
  container.hidden = false;
  container.innerHTML = '<div class="dash-result-sub">Searching TVMaze...</div>';
  try {
    const res = await api(`/api/shows/search?q=${encodeURIComponent(q)}`);
    const results = res.results || [];
    container.innerHTML = '';
    if (results.length === 0) {
      container.innerHTML = '<div class="dash-result-sub">No matching shows found.</div>';
      return;
    }
    const trackedIds = new Set((dashboardState?.userShows || []).map((s) => Number(s.tvmazeId)));
    results.forEach((show) => {
      const row = document.createElement('div');
      row.className = 'dash-result-row';
      const meta = document.createElement('div');
      meta.className = 'dash-result-meta';
      const title = document.createElement('div');
      title.className = 'dash-result-title';
      title.textContent = show.name;
      const sub = document.createElement('div');
      sub.className = 'dash-result-sub';
      sub.textContent = [show.premieredYear, show.network, show.status].filter(Boolean).join(' · ') || 'TV Series';
      meta.append(title, sub);

      const btn = document.createElement('button');
      btn.type = 'button';
      const isTracked = trackedIds.has(Number(show.tvmazeId));
      btn.className = isTracked ? 'btn-ghost' : 'btn-secondary';
      btn.textContent = isTracked ? 'Tracking' : '+ Track';
      btn.disabled = isTracked;
      btn.addEventListener('click', async () => {
        try {
          await api('/api/shows/user', { method: 'POST', body: JSON.stringify(show) });
          showToast(`Added ${show.name}`);
          btn.textContent = 'Tracking';
          btn.disabled = true;
          loadDashboard();
        } catch (err) {
          showToast(err.message, true);
        }
      });
      row.append(meta, btn);
      container.append(row);
    });
  } catch (err) {
    container.innerHTML = `<div class="dash-result-sub">${err.message}</div>`;
  }
});

el('dashCityForm')?.addEventListener('submit', async (e) => {
  e.preventDefault();
  const q = el('dashCityInput').value.trim();
  const container = el('dashCityResults');
  if (q.length < 2) return;
  container.hidden = false;
  container.innerHTML = '<div class="dash-result-sub">Searching cities...</div>';
  try {
    const res = await api(`/api/weather/search?q=${encodeURIComponent(q)}`);
    const results = res.results || [];
    container.innerHTML = '';
    if (results.length === 0) {
      container.innerHTML = '<div class="dash-result-sub">No cities found.</div>';
      return;
    }
    results.forEach((loc) => {
      const row = document.createElement('div');
      row.className = 'dash-result-row';
      const label = document.createElement('div');
      label.className = 'dash-result-title';
      label.textContent = [loc.name, loc.admin1, loc.country].filter(Boolean).join(', ');
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'btn-secondary';
      btn.textContent = 'Use';
      btn.addEventListener('click', async () => {
        try {
          await api('/api/weather/location', {
            method: 'POST',
            body: JSON.stringify({ name: loc.name, lat: loc.lat, lon: loc.lon }),
          });
          container.hidden = true;
          el('dashCityInput').value = '';
          showToast(`Weather city set to ${loc.name}`);
          loadDashboard();
        } catch (err) {
          showToast(err.message, true);
        }
      });
      row.append(label, btn);
      container.append(row);
    });
  } catch (err) {
    container.innerHTML = `<div class="dash-result-sub">${err.message}</div>`;
  }
});

el('dashCityAutoBtn')?.addEventListener('click', async () => {
  try {
    await api('/api/weather/location', { method: 'POST', body: JSON.stringify({ auto: true }) });
    el('dashCityResults').hidden = true;
    showToast('Weather location set to Automatic');
    loadDashboard();
  } catch (err) {
    showToast(err.message, true);
  }
});

// Boot
connectWebSocket();
api('/api/status').then(applyServerState).catch(() => {});
loadDashboard();
