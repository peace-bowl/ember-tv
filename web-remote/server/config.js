import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const ROOT_DIR = path.resolve(__dirname, '..');
export const DATA_DIR = path.join(ROOT_DIR, 'data');
export const CONFIG_PATH = path.join(DATA_DIR, 'config.json');
export const CERT_PATH = path.join(DATA_DIR, 'remote-cert.json');

const DEFAULT_CONFIG = {
  lastHost: '',
  deviceName: '',
  adbTarget: '',
  streamMode: 'h264',
  streamQuality: '720p',
};

function ensureDataDir() {
  if (!fs.existsSync(DATA_DIR)) {
    fs.mkdirSync(DATA_DIR, { recursive: true });
  }
}

export function loadConfig() {
  ensureDataDir();
  try {
    if (!fs.existsSync(CONFIG_PATH)) return { ...DEFAULT_CONFIG };
    const raw = fs.readFileSync(CONFIG_PATH, 'utf8');
    return { ...DEFAULT_CONFIG, ...JSON.parse(raw) };
  } catch {
    return { ...DEFAULT_CONFIG };
  }
}

export function saveConfig(partial) {
  ensureDataDir();
  const next = { ...loadConfig(), ...partial };
  fs.writeFileSync(CONFIG_PATH, JSON.stringify(next, null, 2), 'utf8');
  return next;
}

export function loadRemoteCert() {
  ensureDataDir();
  try {
    if (!fs.existsSync(CERT_PATH)) return null;
    const raw = fs.readFileSync(CERT_PATH, 'utf8');
    const parsed = JSON.parse(raw);
    if (parsed && parsed.key && parsed.cert) {
      return { key: parsed.key, cert: parsed.cert };
    }
    return null;
  } catch {
    return null;
  }
}

export function saveRemoteCert(certObj) {
  ensureDataDir();
  if (!certObj || !certObj.key || !certObj.cert) return;
  fs.writeFileSync(
    CERT_PATH,
    JSON.stringify({ key: certObj.key, cert: certObj.cert }, null, 2),
    'utf8'
  );
}

export function clearRemoteCert() {
  try {
    if (fs.existsSync(CERT_PATH)) {
      fs.unlinkSync(CERT_PATH);
    }
  } catch {
    // ignore unlink errors
  }
}

export function findAdbPath() {
  if (process.env.ADB_PATH && fs.existsSync(process.env.ADB_PATH)) {
    return process.env.ADB_PATH;
  }

  const exeName = process.platform === 'win32' ? 'adb.exe' : 'adb';

  // Check ../local.properties for sdk.dir
  const localPropsPath = path.resolve(ROOT_DIR, '..', 'local.properties');
  if (fs.existsSync(localPropsPath)) {
    try {
      const content = fs.readFileSync(localPropsPath, 'utf8');
      const match = content.match(/^sdk\.dir=(.+)$/m);
      if (match) {
        let sdkDir = match[1].trim();
        // Unescape Java properties escaping (e.g. C\:\\Users\\...)
        sdkDir = sdkDir.replace(/\\:/g, ':').replace(/\\\\/g, '\\');
        const candidate = path.join(sdkDir, 'platform-tools', exeName);
        if (fs.existsSync(candidate)) {
          return candidate;
        }
      }
    } catch {
      // ignore parse errors
    }
  }

  if (process.env.LOCALAPPDATA) {
    const candidate = path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk', 'platform-tools', exeName);
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }

  if (process.env.ANDROID_HOME) {
    const candidate = path.join(process.env.ANDROID_HOME, 'platform-tools', exeName);
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }

  return exeName;
}
