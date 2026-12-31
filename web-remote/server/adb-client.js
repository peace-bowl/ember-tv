import { execFile, spawn } from 'node:child_process';
import { EventEmitter } from 'node:events';
import { findAdbPath } from './config.js';
import { H264Parser } from './h264-parser.js';

const KEYEVENT_MAP = {
  UP: 'KEYCODE_DPAD_UP',
  DOWN: 'KEYCODE_DPAD_DOWN',
  LEFT: 'KEYCODE_DPAD_LEFT',
  RIGHT: 'KEYCODE_DPAD_RIGHT',
  OK: 'KEYCODE_DPAD_CENTER',
  ENTER: 'KEYCODE_ENTER',
  BACK: 'KEYCODE_BACK',
  HOME: 'KEYCODE_HOME',
  MENU: 'KEYCODE_MENU',
  POWER: 'KEYCODE_POWER',
  WAKE: 'KEYCODE_WAKEUP',
  SLEEP: 'KEYCODE_SLEEP',
  VOL_UP: 'KEYCODE_VOLUME_UP',
  VOL_DOWN: 'KEYCODE_VOLUME_DOWN',
  MUTE: 'KEYCODE_VOLUME_MUTE',
  PLAY_PAUSE: 'KEYCODE_MEDIA_PLAY_PAUSE',
  PLAY: 'KEYCODE_MEDIA_PLAY',
  PAUSE: 'KEYCODE_MEDIA_PAUSE',
  REWIND: 'KEYCODE_MEDIA_REWIND',
  FAST_FORWARD: 'KEYCODE_MEDIA_FAST_FORWARD',
  NEXT: 'KEYCODE_MEDIA_NEXT',
  PREVIOUS: 'KEYCODE_MEDIA_PREVIOUS',
  STOP: 'KEYCODE_MEDIA_STOP',
  SETTINGS: 'KEYCODE_SETTINGS',
  SEARCH: 'KEYCODE_SEARCH',
  CAPTIONS: 'KEYCODE_CAPTIONS',
  GUIDE: 'KEYCODE_GUIDE',
  CHANNEL_UP: 'KEYCODE_CHANNEL_UP',
  CHANNEL_DOWN: 'KEYCODE_CHANNEL_DOWN',
  INPUT: 'KEYCODE_TV_INPUT',
  DEL: 'KEYCODE_DEL',
};

const KNOWN_APP_LABELS = {
  'com.serban.hearthlauncher': 'Ember TV',
  'com.netflix.ninja': 'Netflix',
  'com.google.android.youtube.tv': 'YouTube',
  'com.teamsmart.videomanager.tv': 'SmartTube',
  'org.smarttube.stable': 'SmartTube',
  'org.smarttube.beta': 'SmartTube Beta',
  'com.plexapp.android': 'Plex',
  'com.stremio.one': 'Stremio',
  'ro.rcsrds.digionline': 'Digi Online',
  'ro.rds.digionline': 'Digi Online',
  'com.amazon.amazonvideo.livingroom': 'Prime Video',
  'com.disney.disneyplus': 'Disney+',
  'com.spotify.tv.android': 'Spotify',
  'org.xbmc.kodi': 'Kodi',
  'com.esaba.downloader': 'Downloader',
  'flar2.homebutton': 'Button Mapper',
  'com.android.tv.settings': 'Settings',
  'com.google.android.apps.tv.launcherx': 'Google TV Home',
  'com.wbd.stream': 'Max',
  'com.hbo.hbonow': 'HBO Max',
  'com.apple.atve.androidtv.appletv': 'Apple TV',
  'tv.twitch.android.app': 'Twitch',
  'org.videolan.vlc': 'VLC',
  'com.cxinventor.file.explorer': 'Cx File Explorer',
};

const SETTINGS_INTENTS = {
  main: 'android.settings.SETTINGS',
  wifi: 'android.settings.WIFI_SETTINGS',
  bluetooth: 'android.settings.BLUETOOTH_SETTINGS',
  display: 'android.settings.DISPLAY_SETTINGS',
  sound: 'android.settings.SOUND_SETTINGS',
  apps: 'android.settings.APPLICATION_SETTINGS',
  developer: 'android.settings.APPLICATION_DEVELOPMENT_SETTINGS',
  device: 'android.settings.DEVICE_INFO_SETTINGS',
};

function labelFromPackage(pkg) {
  if (KNOWN_APP_LABELS[pkg]) return KNOWN_APP_LABELS[pkg];
  const parts = pkg.split('.');
  const candidate = parts.findLast((p) => p && !['android', 'tv', 'app', 'one', 'ninja', 'mobile', 'livingroom'].includes(p)) || parts[parts.length - 1];
  return candidate
    .replace(/[_-]+/g, ' ')
    .replace(/\b\w/g, (c) => c.toUpperCase());
}

export function escapeAndroidInputText(text) {
  // Normalize newlines to spaces and escape characters interpreted by Android's sh when `input text` runs
  return String(text)
    .replace(/[\r\n]+/g, ' ')
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/'/g, "\\'")
    .replace(/`/g, '\\`')
    .replace(/\$/g, '\\$')
    .replace(/&/g, '\\&')
    .replace(/;/g, '\\;')
    .replace(/\|/g, '\\|')
    .replace(/</g, '\\<')
    .replace(/>/g, '\\>')
    .replace(/\(/g, '\\(')
    .replace(/\)/g, '\\)')
    .replace(/\*/g, '\\*')
    .replace(/\?/g, '\\?')
    .replace(/~/g, '\\~')
    .replace(/#/g, '\\#')
    .replace(/ /g, '%s');
}

export class AdbClient {
  constructor() {
    this.adbPath = findAdbPath();
    this.sizeCache = new Map();
  }

  _run(args, { timeout = 10000, encoding = 'utf8', maxBuffer = 8 * 1024 * 1024 } = {}) {
    return new Promise((resolve, reject) => {
      execFile(
        this.adbPath,
        args,
        { timeout, encoding, maxBuffer, windowsHide: true },
        (err, stdout, stderr) => {
          if (err) {
            const detail = (stderr || stdout || err.message || '').toString().trim();
            const wrapped = new Error(detail || `adb failed (${args[0]})`);
            wrapped.code = err.code;
            return reject(wrapped);
          }
          resolve({ stdout, stderr });
        }
      );
    });
  }

  async listDevices() {
    try {
      const { stdout } = await this._run(['devices', '-l'], { timeout: 4000 });
      const lines = stdout.split(/\r?\n/).slice(1);
      const devices = [];
      for (const raw of lines) {
        const line = raw.trim();
        if (!line) continue;
        const parts = line.split(/\s+/);
        const serial = parts[0];
        const state = parts[1] || 'unknown';
        const modelMatch = line.match(/model:(\S+)/);
        const deviceMatch = line.match(/device:(\S+)/);
        devices.push({
          serial,
          state,
          model: modelMatch ? modelMatch[1].replace(/_/g, ' ') : null,
          device: deviceMatch ? deviceMatch[1] : null,
        });
      }
      return devices;
    } catch {
      return [];
    }
  }

  async mdnsServices() {
    try {
      const { stdout } = await this._run(['mdns', 'services'], { timeout: 4000 });
      const services = [];
      for (const raw of stdout.split(/\r?\n/)) {
        const match = raw.trim().match(/^(\S+)\s+(\S+)\s+([\d.]+):(\d+)$/);
        if (match) {
          services.push({
            name: match[1],
            type: match[2],
            ip: match[3],
            port: Number(match[4]),
          });
        }
      }
      return services;
    } catch {
      return [];
    }
  }

  async connect(target) {
    const clean = String(target || '').trim();
    if (!clean) throw new Error('Target IP:port is required');
    const addr = clean.includes(':') ? clean : `${clean}:5555`;
    const { stdout, stderr } = await this._run(['connect', addr], { timeout: 10000 });
    const msg = `${stdout || ''} ${stderr || ''}`.trim();
    const ok = /connected to|already connected/i.test(msg);
    if (!ok) {
      throw new Error(msg || `Failed to connect to ${addr}`);
    }
    return { serial: addr, message: msg };
  }

  async disconnect(serial) {
    const args = serial ? ['disconnect', serial] : ['disconnect'];
    const { stdout } = await this._run(args, { timeout: 5000 });
    return { message: stdout.trim() };
  }

  async pair(target, code) {
    const cleanTarget = String(target || '').trim();
    const cleanCode = String(code || '').trim();
    if (!cleanTarget || !cleanTarget.includes(':')) {
      throw new Error('Pairing address must include port (e.g. 192.168.1.100:37123)');
    }
    if (!/^\d{6}$/.test(cleanCode)) {
      throw new Error('Wireless debugging pairing code must be 6 digits');
    }
    const { stdout, stderr } = await this._run(['pair', cleanTarget, cleanCode], { timeout: 15000 });
    const msg = `${stdout || ''} ${stderr || ''}`.trim();
    if (!/successfully paired/i.test(msg)) {
      throw new Error(msg || 'ADB pairing failed');
    }
    return { message: msg };
  }

  async enableTcpip(serial, port = 5555) {
    const { stdout } = await this._run(['-s', serial, 'tcpip', String(port)], { timeout: 8000 });
    return { message: stdout.trim() || `TCP/IP enabled on port ${port}` };
  }

  async getScreenSize(serial) {
    if (this.sizeCache.has(serial)) return this.sizeCache.get(serial);
    try {
      const { stdout } = await this._run(['-s', serial, 'shell', 'wm', 'size'], { timeout: 4000 });
      const override = stdout.match(/Override size:\s*(\d+)x(\d+)/i);
      const physical = stdout.match(/Physical size:\s*(\d+)x(\d+)/i);
      const m = override || physical;
      const size = m ? { width: Number(m[1]), height: Number(m[2]) } : { width: 1920, height: 1080 };
      this.sizeCache.set(serial, size);
      return size;
    } catch {
      return { width: 1920, height: 1080 };
    }
  }

  async sendKeyEvent(serial, keyName, longPress = false) {
    const upper = String(keyName || '').toUpperCase();
    const keycode = KEYEVENT_MAP[upper];
    if (!keycode) {
      throw new Error(`Unsupported ADB key: ${keyName}`);
    }
    const args = ['-s', serial, 'shell', 'input', 'keyevent'];
    if (longPress) args.push('--longpress');
    args.push(keycode);
    await this._run(args, { timeout: 5000 });
    return true;
  }

  async sendTap(serial, normX, normY) {
    const size = await this.getScreenSize(serial);
    const x = Math.round(Math.max(0, Math.min(1, Number(normX))) * size.width);
    const y = Math.round(Math.max(0, Math.min(1, Number(normY))) * size.height);
    await this._run(['-s', serial, 'shell', 'input', 'tap', String(x), String(y)], { timeout: 5000 });
    return { x, y };
  }

  async sendSwipe(serial, x1, y1, x2, y2, durationMs = 260) {
    const size = await this.getScreenSize(serial);
    const px1 = Math.round(Math.max(0, Math.min(1, Number(x1))) * size.width);
    const py1 = Math.round(Math.max(0, Math.min(1, Number(y1))) * size.height);
    const px2 = Math.round(Math.max(0, Math.min(1, Number(x2))) * size.width);
    const py2 = Math.round(Math.max(0, Math.min(1, Number(y2))) * size.height);
    const dur = Math.max(80, Math.min(1500, Math.round(Number(durationMs) || 260)));
    await this._run(
      ['-s', serial, 'shell', 'input', 'swipe', String(px1), String(py1), String(px2), String(py2), String(dur)],
      { timeout: 6000 }
    );
    return { x1: px1, y1: py1, x2: px2, y2: py2, durationMs: dur };
  }

  async sendText(serial, text, submit = false) {
    const value = String(text ?? '');
    if (value.length > 0) {
      const escaped = escapeAndroidInputText(value);
      await this._run(['-s', serial, 'shell', 'input', 'text', escaped], { timeout: 8000 });
    }
    if (submit) {
      await this._run(['-s', serial, 'shell', 'input', 'keyevent', 'KEYCODE_ENTER'], { timeout: 5000 });
    }
    return true;
  }

  async openUrl(serial, url) {
    const clean = String(url || '').trim();
    if (!/^https?:\/\//i.test(clean) && !/^[a-z][a-z0-9+.-]*:\/\//i.test(clean)) {
      throw new Error('URL must include a scheme (e.g. https://...)');
    }
    await this._run(['-s', serial, 'shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-d', clean], { timeout: 8000 });
    return true;
  }

  async listApps(serial) {
    const leanbackSet = new Set();
    const allThirdParty = new Set();

    try {
      const { stdout } = await this._run(
        ['-s', serial, 'shell', 'cmd', 'package', 'query-activities', '--brief', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LEANBACK_LAUNCHER'],
        { timeout: 8000 }
      );
      for (const line of stdout.split(/\r?\n/)) {
        const m = line.trim().match(/^([a-zA-Z0-9._-]+)\/\S+/);
        if (m) leanbackSet.add(m[1]);
      }
    } catch {
      // Fallback if query-activities unavailable
    }

    try {
      const { stdout } = await this._run(['-s', serial, 'shell', 'pm', 'list', 'packages', '-3'], { timeout: 8000 });
      for (const line of stdout.split(/\r?\n/)) {
        const m = line.trim().match(/^package:([a-zA-Z0-9._-]+)$/);
        if (m) allThirdParty.add(m[1]);
      }
    } catch {
      // ignore
    }

    const merged = new Set([...leanbackSet, ...allThirdParty]);
    // Ensure Settings is always accessible
    merged.add('com.android.tv.settings');

    const apps = Array.from(merged)
      .filter((pkg) => !pkg.endsWith('.test'))
      .map((packageName) => ({
        packageName,
        label: labelFromPackage(packageName),
        category: leanbackSet.has(packageName) || packageName === 'com.android.tv.settings' ? 'tv' : 'app',
      }))
      .sort((a, b) => {
        if (a.packageName === 'com.serban.hearthlauncher') return -1;
        if (b.packageName === 'com.serban.hearthlauncher') return 1;
        if (a.category !== b.category) return a.category === 'tv' ? -1 : 1;
        return a.label.localeCompare(b.label);
      });

    return apps;
  }

  async launchApp(serial, packageName) {
    const pkg = String(packageName || '').trim();
    if (!/^[a-zA-Z0-9._-]+$/.test(pkg)) {
      throw new Error('Invalid package name');
    }
    try {
      await this._run(['-s', serial, 'shell', 'monkey', '-p', pkg, '-c', 'android.intent.category.LEANBACK_LAUNCHER', '1'], { timeout: 8000 });
      return true;
    } catch {
      await this._run(['-s', serial, 'shell', 'monkey', '-p', pkg, '-c', 'android.intent.category.LAUNCHER', '1'], { timeout: 8000 });
      return true;
    }
  }

  async forceStopApp(serial, packageName) {
    const pkg = String(packageName || '').trim();
    if (!/^[a-zA-Z0-9._-]+$/.test(pkg)) {
      throw new Error('Invalid package name');
    }
    await this._run(['-s', serial, 'shell', 'am', 'force-stop', pkg], { timeout: 6000 });
    return true;
  }

  async openAppInfo(serial, packageName) {
    const pkg = String(packageName || '').trim();
    if (!/^[a-zA-Z0-9._-]+$/.test(pkg)) {
      throw new Error('Invalid package name');
    }
    await this._run(
      ['-s', serial, 'shell', 'am', 'start', '-a', 'android.settings.APPLICATION_DETAILS_SETTINGS', '-d', `package:${pkg}`],
      { timeout: 6000 }
    );
    return true;
  }

  async openSettings(serial, section = 'main') {
    const action = SETTINGS_INTENTS[section] || SETTINGS_INTENTS.main;
    await this._run(['-s', serial, 'shell', 'am', 'start', '-a', action], { timeout: 6000 });
    return true;
  }

  async reboot(serial) {
    await this._run(['-s', serial, 'reboot'], { timeout: 8000 });
    return true;
  }

  async captureScreenshot(serial) {
    const { stdout } = await this._run(['-s', serial, 'exec-out', 'screencap', '-p'], {
      timeout: 12000,
      encoding: 'buffer',
      maxBuffer: 20 * 1024 * 1024,
    });
    return Buffer.isBuffer(stdout) ? stdout : Buffer.from(stdout);
  }

  async readHearthDashboardState(serial) {
    try {
      const { stdout } = await this._run(
        ['-s', serial, 'shell', 'cat', '/sdcard/Android/data/com.serban.hearthlauncher/files/dashboard_state.json'],
        { timeout: 5000 }
      );
      const trimmed = (stdout || '').trim();
      if (!trimmed.startsWith('{')) return null;
      return JSON.parse(trimmed);
    } catch {
      return null;
    }
  }

  pushHearthRemoteConfig(serial, configObj) {
    const payload = JSON.stringify(configObj);
    const remoteDir = '/sdcard/Android/data/com.serban.hearthlauncher/files';
    const remoteFile = `${remoteDir}/remote_config.json`;

    return new Promise((resolve, reject) => {
      const proc = spawn(
        this.adbPath,
        ['-s', serial, 'shell', `mkdir -p ${remoteDir} && cat > ${remoteFile}`],
        { windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] }
      );
      let stderr = '';
      proc.stderr.on('data', (d) => { stderr += d.toString('utf8'); });
      proc.once('error', reject);
      proc.once('close', async (code) => {
        if (code !== 0) {
          return reject(new Error(stderr.trim() || `Failed to write remote_config.json (exit ${code})`));
        }
        try {
          await this._run(
            [
              '-s', serial, 'shell', 'am', 'broadcast',
              '-n', 'com.serban.hearthlauncher/.data.HearthSyncReceiver',
              '-a', 'com.serban.hearthlauncher.ACTION_SYNC_DASHBOARD',
            ],
            { timeout: 5000 }
          );
          resolve({ ok: true });
        } catch (err) {
          resolve({ ok: true, warning: err.message });
        }
      });
      proc.stdin.write(payload, 'utf8');
      proc.stdin.end();
    });
  }

  async resumeHearthMedia(serial, { mediaId = '', packageName = '' } = {}) {
    const args = [
      '-s', serial, 'shell', 'am', 'broadcast',
      '-n', 'com.serban.hearthlauncher/.data.HearthSyncReceiver',
      '-a', 'com.serban.hearthlauncher.ACTION_RESUME_MEDIA',
    ];
    if (mediaId) args.push('--es', 'media_id', String(mediaId));
    if (packageName) args.push('--es', 'package_name', String(packageName));
    await this._run(args, { timeout: 6000 });
    return { ok: true };
  }

  async getSystemInfo(serial) {
    const size = await this.getScreenSize(serial);

    const safeShell = async (args, timeout = 5000) => {
      try {
        const { stdout } = await this._run(['-s', serial, 'shell', ...args], { timeout });
        return stdout.trim();
      } catch {
        return '';
      }
    };

    const [androidVersion, model, meminfo, dfData, focusOut, volOut, mediaOut] = await Promise.all([
      safeShell(['getprop', 'ro.build.version.release']),
      safeShell(['getprop', 'ro.product.model']),
      safeShell(['cat', '/proc/meminfo']),
      safeShell(['df', '-h', '/data']),
      safeShell(['dumpsys', 'window', 'displays']),
      safeShell(['cmd', 'media_session', 'volume', '--get']),
      safeShell(['dumpsys', 'media_session'], 6000),
    ]);

    let memAvailMb = null;
    let memTotalMb = null;
    const mAvail = meminfo.match(/MemAvailable:\s*(\d+)\s*kB/i);
    const mTotal = meminfo.match(/MemTotal:\s*(\d+)\s*kB/i);
    if (mAvail) memAvailMb = Math.round(Number(mAvail[1]) / 1024);
    if (mTotal) memTotalMb = Math.round(Number(mTotal[1]) / 1024);

    let storageFree = null;
    let storageTotal = null;
    const dfLines = dfData.split(/\r?\n/);
    if (dfLines.length >= 2) {
      const cols = dfLines[dfLines.length - 1].trim().split(/\s+/);
      if (cols.length >= 4) {
        storageTotal = cols[1];
        storageFree = cols[3];
      }
    }

    let foregroundApp = null;
    const focusMatch = focusOut.match(/mCurrentFocus=Window\{[^}]*\s([a-zA-Z0-9._-]+)\/[^}\s]+/);
    if (focusMatch) foregroundApp = focusMatch[1];

    let volume = null;
    let maxVolume = null;
    const volMatch = volOut.match(/volume is (\d+) in range \[0\.\.(\d+)\]/i);
    if (volMatch) {
      volume = Number(volMatch[1]);
      maxVolume = Number(volMatch[2]);
    }

    const media = parseMediaSession(mediaOut);

    return {
      serial,
      model: model || 'Chromecast with Google TV',
      androidVersion: androidVersion || null,
      resolution: `${size.width}x${size.height}`,
      width: size.width,
      height: size.height,
      memAvailMb,
      memTotalMb,
      storageFree,
      storageTotal,
      foregroundApp,
      foregroundLabel: foregroundApp ? labelFromPackage(foregroundApp) : null,
      volume,
      maxVolume,
      media,
    };
  }
}

function parseMediaSession(output) {
  if (!output) return null;
  const blocks = output.split(/\n\s{2,4}(?=[a-zA-Z0-9._-]+\s)/);
  let active = null;

  for (const block of blocks) {
    const isPlaying = /state=PlaybackState\s*\{state=3\b/i.test(block);
    const isPaused = /state=PlaybackState\s*\{state=2\b/i.test(block);
    if (!isPlaying && !isPaused) continue;

    const descMatch = block.match(/metadata:size=\d+,\s*description=(.+)/i);
    const pkgMatch = block.match(/package=([a-zA-Z0-9._-]+)/i);
    const desc = descMatch ? descMatch[1].trim() : '';
    const parts = desc.split(',').map((s) => s.trim()).filter((s) => s && s !== 'null');
    const title = parts[0] || null;
    const artist = parts[1] || null;
    const appPkg = pkgMatch ? pkgMatch[1] : null;

    const candidate = {
      appPackage: appPkg,
      appLabel: appPkg ? labelFromPackage(appPkg) : null,
      state: isPlaying ? 'playing' : 'paused',
      title,
      artist,
    };

    if (isPlaying) return candidate;
    if (!active) active = candidate;
  }

  return active;
}

export class ScreenStreamer extends EventEmitter {
  constructor(adbClient) {
    super();
    this.adb = adbClient;
    this.serial = null;
    this.mode = 'off'; // 'off' | 'h264' | 'snapshot'
    this.quality = '720p'; // '720p' | '540p'
    this.running = false;
    this.proc = null;
    this.parser = null;
    this.snapshotTimer = null;
    this.snapshotInFlight = false;
    this.useExplicitSize = true;
    this.frameCount = 0;
    this.lastConfig = null;
  }

  getState() {
    return {
      mode: this.mode,
      quality: this.quality,
      active: this.running,
      serial: this.serial,
      codec: this.lastConfig?.codec || null,
    };
  }

  start(serial, { mode = 'h264', quality = '720p' } = {}) {
    this.stop();
    if (!serial || mode === 'off') {
      this.mode = 'off';
      this.quality = quality;
      this.serial = serial || null;
      this.emit('state', this.getState());
      return;
    }

    this.serial = serial;
    this.mode = mode === 'snapshot' ? 'snapshot' : 'h264';
    this.quality = quality === '540p' ? '540p' : '720p';
    this.running = true;
    this.useExplicitSize = true;
    this.frameCount = 0;

    if (this.mode === 'h264') {
      this._startH264();
    } else {
      this._startSnapshotLoop();
    }
    this.emit('state', this.getState());
  }

  stop() {
    this.running = false;
    if (this.snapshotTimer) {
      clearTimeout(this.snapshotTimer);
      this.snapshotTimer = null;
    }
    if (this.parser) {
      this.parser.reset();
      this.parser = null;
    }
    if (this.proc) {
      const p = this.proc;
      this.proc = null;
      try {
        p.removeAllListeners();
        p.stdout?.removeAllListeners();
        p.stderr?.removeAllListeners();
        p.kill();
      } catch {
        // ignore kill errors
      }
    }
    this.lastConfig = null;
    this.emit('state', this.getState());
  }

  _startH264() {
    if (!this.running || !this.serial) return;

    const startedAt = Date.now();
    let framesThisRun = 0;
    let stderrText = '';

    const parser = new H264Parser({
      idleFlushMs: 12,
      onConfig: (cfg) => {
        this.lastConfig = cfg;
        this.emit('config', cfg);
      },
      onFrame: (frame) => {
        framesThisRun++;
        this.frameCount++;
        this.emit('frame', frame);
      },
    });
    this.parser = parser;

    const args = ['-s', this.serial, 'exec-out', 'screenrecord', '--output-format=h264', '--time-limit=175'];
    if (this.useExplicitSize) {
      if (this.quality === '540p') {
        args.push('--size', '960x540', '--bit-rate', '2500000');
      } else {
        args.push('--size', '1280x720', '--bit-rate', '4000000');
      }
    } else {
      args.push('--bit-rate', '3000000');
    }
    args.push('-');

    const proc = spawn(this.adb.adbPath, args, {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    this.proc = proc;

    proc.stdout.on('data', (chunk) => {
      if (!this.running || this.proc !== proc) return;
      parser.push(chunk);
    });

    proc.stderr.on('data', (chunk) => {
      if (stderrText.length < 1000) {
        stderrText += chunk.toString('utf8');
      }
    });

    proc.once('error', (err) => {
      if (!this.running || this.proc !== proc) return;
      this.proc = null;
      this.emit('notice', {
        message: `H.264 stream failed (${err.message}). Switching to Snapshot stream.`,
        fallbackMode: 'snapshot',
      });
      this.mode = 'snapshot';
      this._startSnapshotLoop();
      this.emit('state', this.getState());
    });

    proc.once('close', (code) => {
      if (!this.running || this.proc !== proc) return;
      this.proc = null;
      const elapsed = Date.now() - startedAt;

      if (elapsed < 3000 && framesThisRun === 0) {
        if (this.useExplicitSize) {
          this.useExplicitSize = false;
          this.emit('notice', {
            message: 'Retrying H.264 stream using native display resolution.',
          });
          setTimeout(() => this._startH264(), 150);
          return;
        }
        const detail = stderrText.trim() ? `: ${stderrText.trim()}` : '';
        this.emit('notice', {
          message: `H.264 screenrecord unavailable (exit ${code})${detail}. Switching to Snapshot stream.`,
          fallbackMode: 'snapshot',
        });
        this.mode = 'snapshot';
        this._startSnapshotLoop();
        this.emit('state', this.getState());
        return;
      }

      // Normal 175s rollover or transient drop: restart seamlessly
      setTimeout(() => this._startH264(), 120);
    });
  }

  _startSnapshotLoop() {
    if (!this.running || !this.serial) return;
    const tick = async () => {
      if (!this.running || this.mode !== 'snapshot' || !this.serial) return;
      if (this.snapshotInFlight) return;
      this.snapshotInFlight = true;
      const started = Date.now();
      try {
        const png = await this.adb.captureScreenshot(this.serial);
        if (this.running && this.mode === 'snapshot' && png.length > 0) {
          this.frameCount++;
          this.emit('snapshot', png);
        }
      } catch (err) {
        if (this.running && this.mode === 'snapshot') {
          this.emit('notice', { message: `Snapshot error: ${err.message}` });
        }
      } finally {
        this.snapshotInFlight = false;
        if (this.running && this.mode === 'snapshot') {
          const elapsed = Date.now() - started;
          const delay = Math.max(80, 450 - elapsed);
          this.snapshotTimer = setTimeout(tick, delay);
        }
      }
    };
    tick();
  }
}
