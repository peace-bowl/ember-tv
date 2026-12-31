import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express from 'express';
import { WebSocketServer, WebSocket } from 'ws';
import { loadConfig, saveConfig } from './config.js';
import { discoverDevices } from './discovery.js';
import { RemoteClient } from './remote-client.js';
import { AdbClient, ScreenStreamer } from './adb-client.js';
import {
  hasLocalDashboardConfig,
  mergeDashboardConfigWithTv,
  normalizeAutoClearMinutes,
  loadDashboardConfig,
  saveDashboardConfig,
  searchShows,
  fetchUpcomingPreview,
  searchWeatherCity,
} from './dashboard-service.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.resolve(__dirname, '..', 'public');
const JMUXER_PATH = path.resolve(__dirname, '..', 'node_modules', 'jmuxer', 'dist', 'jmuxer.min.js');
const PORT = Number(process.env.PORT || 3847);
const HOST = process.env.HOST || '0.0.0.0';

const app = express();
app.use(express.json({ limit: '1mb' }));

// Static assets
app.get('/vendor/jmuxer.min.js', (_req, res) => {
  res.sendFile(JMUXER_PATH);
});
app.use(express.static(PUBLIC_DIR));

const config = loadConfig();
const remote = new RemoteClient();
const adb = new AdbClient();
const streamer = new ScreenStreamer(adb);

let selectedDevice = {
  ip: config.lastHost || '',
  name: config.deviceName || '',
};
let adbSerial = null;
let adbDevices = [];
let streamPreference = {
  mode: config.streamMode || 'h264',
  quality: config.streamQuality || '720p',
};

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws' });

function getLanUrls() {
  const urls = [`http://localhost:${PORT}`];
  const nets = os.networkInterfaces();
  for (const entries of Object.values(nets)) {
    if (!entries) continue;
    for (const net of entries) {
      if (net.family === 'IPv4' && !net.internal) {
        urls.push(`http://${net.address}:${PORT}`);
      }
    }
  }
  return urls;
}

function getUnifiedState() {
  return {
    device: selectedDevice,
    remote: remote.getState(),
    adb: {
      available: Boolean(adb.adbPath),
      connected: Boolean(adbSerial),
      serial: adbSerial,
      devices: adbDevices,
    },
    stream: {
      ...streamer.getState(),
      preferredMode: streamPreference.mode,
      preferredQuality: streamPreference.quality,
      viewers: wss.clients.size,
    },
  };
}

function broadcastJson(payload) {
  const msg = JSON.stringify(payload);
  for (const client of wss.clients) {
    if (client.readyState === WebSocket.OPEN) {
      client.send(msg);
    }
  }
}

function broadcastBinary(tagByte, buffer) {
  if (wss.clients.size === 0) return;
  const packet = Buffer.allocUnsafe(buffer.length + 1);
  packet[0] = tagByte;
  buffer.copy(packet, 1);

  for (const client of wss.clients) {
    if (client.readyState === WebSocket.OPEN && client.bufferedAmount < 4 * 1024 * 1024) {
      client.send(packet, { binary: true });
    }
  }
}

function broadcastState() {
  broadcastJson({ type: 'state', state: getUnifiedState() });
}

function syncStreamer() {
  const shouldRun = Boolean(adbSerial) && wss.clients.size > 0 && streamPreference.mode !== 'off';
  if (!shouldRun) {
    if (streamer.running) {
      streamer.stop();
    }
    broadcastState();
    return;
  }

  const needsRestart =
    !streamer.running ||
    streamer.serial !== adbSerial ||
    streamer.mode !== streamPreference.mode ||
    streamer.quality !== streamPreference.quality;

  if (needsRestart) {
    streamer.start(adbSerial, streamPreference);
  }
  broadcastState();
}

async function refreshAdbDevices() {
  adbDevices = await adb.listDevices();
  const ready = adbDevices.filter((d) => d.state === 'device');
  if (adbSerial && ready.some((d) => d.serial === adbSerial)) {
    return adbDevices;
  }
  if (selectedDevice.ip) {
    const match = ready.find((d) => d.serial.startsWith(`${selectedDevice.ip}:`));
    if (match) {
      adbSerial = match.serial;
      syncStreamer();
      return adbDevices;
    }
  }
  adbSerial = ready.length > 0 ? ready[0].serial : null;
  if (adbSerial && !selectedDevice.ip) {
    const ipMatch = adbSerial.match(/^(\d{1,3}(?:\.\d{1,3}){3}):/);
    if (ipMatch) {
      selectedDevice.ip = ipMatch[1];
      saveConfig({ lastHost: selectedDevice.ip });
    }
  }
  syncStreamer();
  return adbDevices;
}

remote.on('state', () => {
  broadcastState();
});

streamer.on('config', (cfg) => {
  broadcastJson({ type: 'h264-config', codec: cfg.codec });
});

streamer.on('frame', (frame) => {
  broadcastBinary(frame.isKey ? 0x01 : 0x00, frame.data);
});

streamer.on('snapshot', (png) => {
  broadcastBinary(0x02, png);
});

streamer.on('notice', (notice) => {
  if (notice.fallbackMode) {
    streamPreference.mode = notice.fallbackMode;
    saveConfig({ streamMode: streamPreference.mode });
  }
  broadcastJson({ type: 'stream-notice', message: notice.message, fallbackMode: notice.fallbackMode || null });
  broadcastState();
});

streamer.on('state', () => {
  broadcastState();
});

async function dispatchKey(key, direction = 'SHORT') {
  const upperKey = String(key || '').toUpperCase();
  const upperDir = String(direction || 'SHORT').toUpperCase();

  if (remote.status === 'connected') {
    remote.sendKey(upperKey, upperDir);
    return { via: 'remote-v2' };
  }

  if (adbSerial) {
    if (upperDir === 'END_LONG') return { via: 'adb', ignored: true };
    const isLong = upperDir === 'START_LONG';
    await adb.sendKeyEvent(adbSerial, upperKey, isLong);
    return { via: 'adb' };
  }

  throw new Error('No Chromecast connected. Pair Remote v2 or connect ADB first.');
}

// --- WebSocket handling ---
wss.on('connection', (ws) => {
  ws.send(JSON.stringify({ type: 'state', state: getUnifiedState() }));
  if (streamer.running && streamer.lastConfig?.codec) {
    ws.send(JSON.stringify({ type: 'h264-config', codec: streamer.lastConfig.codec }));
  }
  syncStreamer();

  ws.on('message', async (raw, isBinary) => {
    if (isBinary) return;
    let msg;
    try {
      msg = JSON.parse(raw.toString('utf8'));
    } catch {
      return;
    }

    try {
      if (msg.type === 'key') {
        await dispatchKey(msg.key, msg.direction || 'SHORT');
      } else if (msg.type === 'tap') {
        if (!adbSerial) throw new Error('Connect ADB to tap directly on the screen.');
        await adb.sendTap(adbSerial, msg.x, msg.y);
      } else if (msg.type === 'swipe') {
        if (!adbSerial) throw new Error('Connect ADB to swipe directly on the screen.');
        await adb.sendSwipe(adbSerial, msg.x1, msg.y1, msg.x2, msg.y2, msg.durationMs || 260);
      } else if (msg.type === 'stream') {
        if (msg.mode && ['h264', 'snapshot', 'off'].includes(msg.mode)) {
          streamPreference.mode = msg.mode;
        }
        if (msg.quality && ['720p', '540p'].includes(msg.quality)) {
          streamPreference.quality = msg.quality;
        }
        saveConfig({
          streamMode: streamPreference.mode,
          streamQuality: streamPreference.quality,
        });
        syncStreamer();
      } else if (msg.type === 'request-state') {
        ws.send(JSON.stringify({ type: 'state', state: getUnifiedState() }));
      }
    } catch (err) {
      ws.send(JSON.stringify({ type: 'error', message: err.message || 'Command failed' }));
    }
  });

  ws.on('close', () => {
    if (wss.clients.size === 0 && streamer.running) {
      streamer.stop();
    } else {
      broadcastState();
    }
  });
});

// --- REST API ---
app.get('/api/health', (_req, res) => {
  res.json({
    ok: true,
    adbPath: adb.adbPath,
    lanUrls: getLanUrls(),
  });
});

app.get('/api/discover', async (_req, res) => {
  try {
    const [devices, adbList, mdns] = await Promise.all([
      discoverDevices({ scanMs: 2000 }),
      refreshAdbDevices(),
      adb.mdnsServices(),
    ]);
    // Merge adb mdns hints
    for (const svc of mdns) {
      const target = devices.find((d) => d.ip === svc.ip);
      if (target) {
        if (svc.type.includes('connect')) target.adbConnectPort = svc.port;
        if (svc.type.includes('pairing')) target.adbPairPort = svc.port;
      }
    }
    res.json({ devices, adbDevices: adbList });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/status', async (_req, res) => {
  await refreshAdbDevices();
  res.json(getUnifiedState());
});

app.post('/api/device/select', async (req, res) => {
  try {
    const ip = String(req.body?.ip || '').trim();
    const name = String(req.body?.name || '').trim();
    if (!ip) return res.status(400).json({ error: 'Device IP is required' });

    selectedDevice = { ip, name: name || selectedDevice.name || ip };
    saveConfig({ lastHost: ip, deviceName: selectedDevice.name });

    if (remote.hasCert && remote.host !== ip) {
      remote.connect(ip).catch(() => {});
    }
    await refreshAdbDevices();
    broadcastState();
    res.json({ ok: true, state: getUnifiedState() });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/remote/connect', async (req, res) => {
  try {
    const ip = String(req.body?.ip || selectedDevice.ip || '').trim();
    if (!ip) return res.status(400).json({ error: 'Device IP is required' });
    selectedDevice.ip = ip;
    if (req.body?.name) selectedDevice.name = String(req.body.name).trim();
    saveConfig({ lastHost: ip, deviceName: selectedDevice.name });

    // Start connection asynchronously so pairing UI opens immediately when TV emits 'secret'
    remote.connect(ip).catch(() => {});
    res.json({ ok: true, state: remote.getState() });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/remote/pair', (req, res) => {
  try {
    const code = String(req.body?.code || '').trim();
    const ok = remote.submitCode(code);
    if (!ok) {
      return res.status(400).json({ error: remote.lastError || 'Invalid pairing code' });
    }
    res.json({ ok: true, state: remote.getState() });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/remote/cancel', (_req, res) => {
  remote.cancelPairing();
  res.json({ ok: true, state: remote.getState() });
});

app.post('/api/remote/disconnect', (_req, res) => {
  remote.disconnect();
  res.json({ ok: true, state: remote.getState() });
});

app.post('/api/remote/unpair', (_req, res) => {
  remote.clearCert();
  res.json({ ok: true, state: remote.getState() });
});

app.post('/api/adb/connect', async (req, res) => {
  try {
    const target = String(req.body?.target || (selectedDevice.ip ? `${selectedDevice.ip}:5555` : '')).trim();
    if (!target) return res.status(400).json({ error: 'Target IP:port is required' });
    const result = await adb.connect(target);
    adbSerial = result.serial;
    saveConfig({ adbTarget: result.serial });
    await refreshAdbDevices();
    syncStreamer();
    res.json({ ok: true, ...result, state: getUnifiedState() });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/adb/pair', async (req, res) => {
  try {
    const target = String(req.body?.target || '').trim();
    const code = String(req.body?.code || '').trim();
    const result = await adb.pair(target, code);
    res.json({ ok: true, ...result });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/adb/disconnect', async (req, res) => {
  try {
    const serial = req.body?.serial || adbSerial || undefined;
    streamer.stop();
    const result = await adb.disconnect(serial);
    adbSerial = null;
    await refreshAdbDevices();
    broadcastState();
    res.json({ ok: true, ...result, state: getUnifiedState() });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/adb/tcpip', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'ADB device not connected' });
    const port = Number(req.body?.port || 5555);
    const result = await adb.enableTcpip(adbSerial, port);
    res.json({ ok: true, ...result });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.get('/api/apps', async (_req, res) => {
  try {
    if (!adbSerial) {
      return res.json({ connected: false, apps: [] });
    }
    const apps = await adb.listApps(adbSerial);
    res.json({ connected: true, apps });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/apps/launch', async (req, res) => {
  try {
    const packageName = String(req.body?.packageName || '').trim();
    if (!packageName) return res.status(400).json({ error: 'packageName is required' });
    if (adbSerial) {
      await adb.launchApp(adbSerial, packageName);
      return res.json({ ok: true, via: 'adb' });
    }
    if (remote.status === 'connected') {
      remote.sendAppLink(`market://launch?id=${packageName}`);
      return res.json({ ok: true, via: 'remote-v2' });
    }
    res.status(400).json({ error: 'No device connected' });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/apps/stop', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to force-stop apps.' });
    await adb.forceStopApp(adbSerial, req.body?.packageName);
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/apps/info', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to open app info.' });
    await adb.openAppInfo(adbSerial, req.body?.packageName);
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/input/text', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to type text onto the TV.' });
    const text = String(req.body?.text ?? '');
    const submit = Boolean(req.body?.submit);
    await adb.sendText(adbSerial, text, submit);
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/input/url', async (req, res) => {
  try {
    const url = String(req.body?.url || '').trim();
    if (!url) return res.status(400).json({ error: 'URL is required' });
    if (adbSerial) {
      await adb.openUrl(adbSerial, url);
      return res.json({ ok: true, via: 'adb' });
    }
    if (remote.status === 'connected') {
      remote.sendAppLink(url);
      return res.json({ ok: true, via: 'remote-v2' });
    }
    res.status(400).json({ error: 'No device connected' });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.get('/api/system/info', async (_req, res) => {
  try {
    if (!adbSerial) {
      return res.json({
        connected: false,
        info: {
          foregroundApp: remote.currentApp,
          volume: remote.volume,
          maxVolume: remote.maxVolume,
          muted: remote.muted,
          powered: remote.powered,
        },
      });
    }
    const info = await adb.getSystemInfo(adbSerial);
    res.json({ connected: true, info });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/system/volume', async (req, res) => {
  try {
    const action = String(req.body?.action || '').toUpperCase();
    const map = { UP: 'VOL_UP', DOWN: 'VOL_DOWN', MUTE: 'MUTE' };
    if (!map[action]) return res.status(400).json({ error: 'Invalid volume action' });
    const result = await dispatchKey(map[action], 'SHORT');
    res.json({ ok: true, ...result });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/system/settings', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to open specific Settings pages.' });
    await adb.openSettings(adbSerial, req.body?.section || 'main');
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/system/reboot', async (_req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to reboot the Chromecast.' });
    await adb.reboot(adbSerial);
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.get('/api/screen/screenshot', async (_req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to capture screenshots.' });
    const png = await adb.captureScreenshot(adbSerial);
    res.setHeader('Content-Type', 'image/png');
    res.setHeader('Content-Disposition', 'attachment; filename="chromecast-screen.png"');
    res.setHeader('Cache-Control', 'no-store');
    res.send(png);
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

// --- Dashboard companion API ---
async function getHydratedDashboardConfig() {
  const hasLocal = hasLocalDashboardConfig();
  const localCfg = loadDashboardConfig();
  if (!hasLocal && adbSerial) {
    const tvState = await adb.readHearthDashboardState(adbSerial);
    if (tvState) {
      const merged = mergeDashboardConfigWithTv(localCfg, tvState, false);
      saveDashboardConfig(merged);
      return { cfg: merged, tvState };
    }
  }
  return { cfg: localCfg, tvState: null };
}

async function pushDashboardConfigToTv(cfg) {
  if (!adbSerial) return { synced: false };
  try {
    await adb.pushHearthRemoteConfig(adbSerial, cfg);
    return { synced: true };
  } catch (err) {
    return { synced: false, error: err.message };
  }
}

app.get('/api/dashboard', async (_req, res) => {
  try {
    const { cfg: localCfg, tvState: hydratedTvState } = await getHydratedDashboardConfig();
    const tvState = hydratedTvState ?? (adbSerial ? await adb.readHearthDashboardState(adbSerial) : null);
    const effectiveMode = localCfg.upcomingMode || tvState?.upcomingMode || 'AUTO_AND_USER';
    const effectiveUserShows = localCfg.userShows.length > 0 || !tvState?.userShows
      ? localCfg.userShows
      : tvState.userShows;

    let upcoming = tvState?.upcoming || [];
    if (!Array.isArray(upcoming) || upcoming.length === 0) {
      upcoming = await fetchUpcomingPreview(effectiveUserShows, effectiveMode);
    }

    res.json({
      adbConnected: Boolean(adbSerial),
      tvSynced: Boolean(tvState),
      weather: tvState?.weather || null,
      weatherLocation: localCfg.weatherLocation,
      autoClearMinutes: normalizeAutoClearMinutes(localCfg.autoClearMinutes, tvState?.autoClearMinutes ?? 3),
      resumeItems: Array.isArray(tvState?.resumeItems) ? tvState.resumeItems : [],
      upcomingMode: effectiveMode,
      userShows: effectiveUserShows,
      upcoming,
    });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/shows/search', async (req, res) => {
  try {
    const q = String(req.query?.q || '').trim();
    const results = await searchShows(q);
    res.json({ results });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/shows/user', async (req, res) => {
  try {
    const id = Number(req.body?.tvmazeId);
    const name = String(req.body?.name || '').trim();
    if (!Number.isFinite(id) || id <= 0 || !name) {
      return res.status(400).json({ error: 'Valid tvmazeId and name are required' });
    }
    const { cfg } = await getHydratedDashboardConfig();
    const entry = {
      tvmazeId: id,
      name,
      imdbId: req.body?.imdbId || '',
      network: req.body?.network || '',
      imageUrl: req.body?.imageUrl || '',
      status: req.body?.status || '',
    };
    cfg.userShows = [entry, ...cfg.userShows.filter((s) => Number(s.tvmazeId) !== id)];
    saveDashboardConfig(cfg);
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, userShows: cfg.userShows, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.delete('/api/shows/user/:id', async (req, res) => {
  try {
    const id = Number(req.params.id);
    const { cfg } = await getHydratedDashboardConfig();
    cfg.userShows = cfg.userShows.filter((s) => Number(s.tvmazeId) !== id);
    saveDashboardConfig(cfg);
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, userShows: cfg.userShows, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/shows/mode', async (req, res) => {
  try {
    const mode = String(req.body?.mode || '').toUpperCase();
    if (!['AUTO_AND_USER', 'USER_ONLY', 'AUTO_ONLY'].includes(mode)) {
      return res.status(400).json({ error: 'Invalid upcoming mode' });
    }
    const { cfg } = await getHydratedDashboardConfig();
    cfg.upcomingMode = mode;
    saveDashboardConfig(cfg);
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, upcomingMode: cfg.upcomingMode, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.get('/api/weather/search', async (req, res) => {
  try {
    const q = String(req.query?.q || '').trim();
    const results = await searchWeatherCity(q);
    res.json({ results });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/weather/location', async (req, res) => {
  try {
    const { cfg } = await getHydratedDashboardConfig();
    if (req.body?.auto) {
      cfg.weatherLocation = { auto: true };
    } else {
      const name = String(req.body?.name || '').trim();
      const lat = Number(req.body?.lat);
      const lon = Number(req.body?.lon);
      if (!name || Number.isNaN(lat) || Number.isNaN(lon)) {
        return res.status(400).json({ error: 'City name, lat, and lon are required' });
      }
      cfg.weatherLocation = { auto: false, name, lat, lon };
    }
    saveDashboardConfig(cfg);
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, weatherLocation: cfg.weatherLocation, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/dashboard/auto-clear', async (req, res) => {
  try {
    const raw = req.body?.minutes;
    const num = Number(raw);
    if (raw === null || raw === undefined || raw === '' || !Number.isFinite(num) || num < 0 || num > 60) {
      return res.status(400).json({ error: 'Minutes must be a number between 0 and 60' });
    }
    const { cfg } = await getHydratedDashboardConfig();
    cfg.autoClearMinutes = Math.round(num);
    saveDashboardConfig(cfg);
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, autoClearMinutes: cfg.autoClearMinutes, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/dashboard/resume', async (req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to resume media on your TV.' });
    await adb.resumeHearthMedia(adbSerial, {
      mediaId: req.body?.mediaId || '',
      packageName: req.body?.packageName || '',
    });
    res.json({ ok: true });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/dashboard/sync', async (_req, res) => {
  try {
    if (!adbSerial) return res.status(400).json({ error: 'Connect ADB to sync dashboard settings to TV.' });
    const cfg = loadDashboardConfig();
    const sync = await pushDashboardConfigToTv(cfg);
    res.json({ ok: true, sync });
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

// Boot: auto-discover & reconnect if previously configured
server.listen(PORT, HOST, async () => {
  const urls = getLanUrls();
  console.log(`Hearth Remote running at:`);
  for (const u of urls) console.log(`  ${u}`);

  await refreshAdbDevices();

  if (!selectedDevice.ip) {
    const found = await discoverDevices({ scanMs: 1800 }).catch(() => []);
    if (found.length > 0) {
      selectedDevice = { ip: found[0].ip, name: found[0].name };
      saveConfig({ lastHost: selectedDevice.ip, deviceName: selectedDevice.name });
      broadcastState();
    }
  }

  if (selectedDevice.ip && remote.hasCert) {
    remote.connect(selectedDevice.ip).catch(() => {});
  }
});

function shutdown() {
  streamer.stop();
  remote.disconnect();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 1500).unref();
}

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
