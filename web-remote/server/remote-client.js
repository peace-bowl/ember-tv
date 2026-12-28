import { EventEmitter } from 'node:events';
import pkg from 'androidtv-remote';
import { loadRemoteCert, saveRemoteCert, clearRemoteCert } from './config.js';

const { AndroidRemote, RemoteKeyCode, RemoteDirection } = pkg;

const KEY_MAP = {
  UP: RemoteKeyCode.KEYCODE_DPAD_UP,
  DOWN: RemoteKeyCode.KEYCODE_DPAD_DOWN,
  LEFT: RemoteKeyCode.KEYCODE_DPAD_LEFT,
  RIGHT: RemoteKeyCode.KEYCODE_DPAD_RIGHT,
  OK: RemoteKeyCode.KEYCODE_DPAD_CENTER,
  ENTER: RemoteKeyCode.KEYCODE_ENTER,
  BACK: RemoteKeyCode.KEYCODE_BACK,
  HOME: RemoteKeyCode.KEYCODE_HOME,
  MENU: RemoteKeyCode.KEYCODE_MENU,
  POWER: RemoteKeyCode.KEYCODE_POWER,
  VOL_UP: RemoteKeyCode.KEYCODE_VOLUME_UP,
  VOL_DOWN: RemoteKeyCode.KEYCODE_VOLUME_DOWN,
  MUTE: RemoteKeyCode.KEYCODE_VOLUME_MUTE,
  PLAY_PAUSE: RemoteKeyCode.KEYCODE_MEDIA_PLAY_PAUSE,
  PLAY: RemoteKeyCode.KEYCODE_MEDIA_PLAY,
  PAUSE: RemoteKeyCode.KEYCODE_MEDIA_PAUSE,
  REWIND: RemoteKeyCode.KEYCODE_MEDIA_REWIND,
  FAST_FORWARD: RemoteKeyCode.KEYCODE_MEDIA_FAST_FORWARD,
  NEXT: RemoteKeyCode.KEYCODE_MEDIA_NEXT,
  PREVIOUS: RemoteKeyCode.KEYCODE_MEDIA_PREVIOUS,
  STOP: RemoteKeyCode.KEYCODE_MEDIA_STOP,
  SETTINGS: RemoteKeyCode.KEYCODE_SETTINGS,
  SEARCH: RemoteKeyCode.KEYCODE_SEARCH,
  CAPTIONS: RemoteKeyCode.KEYCODE_CAPTIONS,
  GUIDE: RemoteKeyCode.KEYCODE_GUIDE,
  CHANNEL_UP: RemoteKeyCode.KEYCODE_CHANNEL_UP,
  CHANNEL_DOWN: RemoteKeyCode.KEYCODE_CHANNEL_DOWN,
  INPUT: RemoteKeyCode.KEYCODE_TV_INPUT,
};

const DIRECTION_MAP = {
  SHORT: RemoteDirection.SHORT,
  START_LONG: RemoteDirection.START_LONG,
  END_LONG: RemoteDirection.END_LONG,
};

export class RemoteClient extends EventEmitter {
  constructor() {
    super();
    this.remote = null;
    this.status = 'disconnected'; // disconnected | connecting | pairing | connected
    this.host = '';
    this.powered = null;
    this.volume = null;
    this.maxVolume = null;
    this.muted = null;
    this.currentApp = null;
    this.lastError = null;
    this.hasCert = Boolean(loadRemoteCert());
    this._connectEpoch = 0;
  }

  getState() {
    return {
      status: this.status,
      host: this.host,
      hasCert: this.hasCert,
      powered: this.powered,
      volume: this.volume,
      maxVolume: this.maxVolume,
      muted: this.muted,
      currentApp: this.currentApp,
      lastError: this.lastError,
    };
  }

  _emitState() {
    this.emit('state', this.getState());
  }

  async connect(host) {
    const cleanHost = String(host || '').trim();
    if (!cleanHost) {
      throw new Error('Device IP address is required');
    }

    this.disconnect();
    const epoch = ++this._connectEpoch;
    this.host = cleanHost;
    this.status = 'connecting';
    this.lastError = null;
    this._emitState();

    const savedCert = loadRemoteCert();
    this.hasCert = Boolean(savedCert);

    const options = {
      pairing_port: 6467,
      remote_port: 6466,
      service_name: 'Hearth Remote',
    };
    if (savedCert) {
      options.cert = savedCert;
    }

    const remote = new AndroidRemote(cleanHost, options);
    this.remote = remote;

    remote.on('secret', () => {
      if (epoch !== this._connectEpoch) return;
      this.status = 'pairing';
      this.lastError = null;
      this._emitState();
    });

    remote.on('ready', () => {
      if (epoch !== this._connectEpoch) return;
      try {
        const cert = remote.getCertificate();
        if (cert && cert.key && cert.cert) {
          saveRemoteCert(cert);
          this.hasCert = true;
        }
      } catch {
        // ignore cert persistence errors
      }
      this.status = 'connected';
      this.lastError = null;
      this._emitState();
    });

    remote.on('powered', (powered) => {
      if (epoch !== this._connectEpoch) return;
      this.powered = Boolean(powered);
      this._emitState();
    });

    remote.on('volume', (vol) => {
      if (epoch !== this._connectEpoch) return;
      if (vol && typeof vol === 'object') {
        if (typeof vol.level === 'number') this.volume = vol.level;
        if (typeof vol.maximum === 'number') this.maxVolume = vol.maximum;
        if (typeof vol.muted === 'boolean') this.muted = vol.muted;
      }
      this._emitState();
    });

    remote.on('current_app', (appPkg) => {
      if (epoch !== this._connectEpoch) return;
      this.currentApp = appPkg || null;
      this._emitState();
    });

    remote.on('unpaired', () => {
      if (epoch !== this._connectEpoch) return;
      clearRemoteCert();
      this.hasCert = false;
      this.status = 'disconnected';
      this.lastError = 'TV unpaired this remote. Reconnect to pair again.';
      this._emitState();
    });

    remote.on('error', (err) => {
      if (epoch !== this._connectEpoch) return;
      const msg = err?.message || String(err);
      this.lastError = msg;
      if (this.status !== 'pairing') {
        this.status = 'disconnected';
      }
      this._emitState();
    });

    try {
      const started = await remote.start();
      if (epoch !== this._connectEpoch) return this.getState();
      if (!started && this.status !== 'connected') {
        this.status = 'disconnected';
        if (!this.lastError) {
          this.lastError = 'Could not connect to Android TV Remote service on port 6466/6467.';
        }
        this._emitState();
      }
    } catch (err) {
      if (epoch !== this._connectEpoch) return this.getState();
      this.status = 'disconnected';
      this.lastError = err?.message || String(err);
      this._emitState();
    }

    return this.getState();
  }

  submitCode(code) {
    if (!this.remote || !this.remote.pairingManager) {
      throw new Error('Not currently waiting for a pairing code');
    }
    const clean = String(code || '').trim().toUpperCase();
    if (!/^[0-9A-F]{6}$/.test(clean)) {
      throw new Error('Pairing code must be 6 hexadecimal characters');
    }
    try {
      const ok = this.remote.sendCode(clean);
      if (!ok) {
        this.status = 'disconnected';
        this.lastError = 'Incorrect pairing code. Click Connect to try again.';
        this._emitState();
        return false;
      }
      this.status = 'connecting';
      this.lastError = null;
      this._emitState();
      return true;
    } catch (err) {
      this.status = 'disconnected';
      this.lastError = err?.message || 'Pairing failed';
      this._emitState();
      return false;
    }
  }

  cancelPairing() {
    this.disconnect();
  }

  disconnect() {
    this._connectEpoch++;
    const old = this.remote;
    this.remote = null;
    if (old) {
      try {
        if (old.remoteManager) {
          old.stop();
        }
      } catch {
        // ignore stop errors
      }
      try {
        if (old.pairingManager?.client) {
          old.pairingManager.client.destroy();
        }
      } catch {
        // ignore destroy errors
      }
      old.removeAllListeners();
    }
    this.status = 'disconnected';
    this._emitState();
  }

  clearCert() {
    this.disconnect();
    clearRemoteCert();
    this.hasCert = false;
    this.lastError = null;
    this._emitState();
  }

  sendKey(keyName, direction = 'SHORT') {
    if (this.status !== 'connected' || !this.remote) {
      throw new Error('Remote v2 is not connected');
    }
    const upper = String(keyName || '').toUpperCase();
    if (upper === 'POWER' && direction === 'SHORT') {
      this.remote.sendPower();
      return true;
    }
    const code = KEY_MAP[upper];
    if (code === undefined) {
      throw new Error(`Unknown key: ${keyName}`);
    }
    const dir = DIRECTION_MAP[String(direction || 'SHORT').toUpperCase()] ?? RemoteDirection.SHORT;
    this.remote.sendKey(code, dir);
    return true;
  }

  sendAppLink(url) {
    if (this.status !== 'connected' || !this.remote) {
      throw new Error('Remote v2 is not connected');
    }
    const clean = String(url || '').trim();
    if (!clean) throw new Error('URL is required');
    this.remote.sendAppLink(clean);
    return true;
  }
}
