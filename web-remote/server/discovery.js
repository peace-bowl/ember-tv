import { execFile } from 'node:child_process';
import net from 'node:net';
import { Bonjour } from 'bonjour-service';

function tcpProbe(ip, port, timeoutMs = 250) {
  return new Promise((resolve) => {
    const socket = new net.Socket();
    let settled = false;

    const done = (open) => {
      if (settled) return;
      settled = true;
      socket.destroy();
      resolve(open);
    };

    socket.setTimeout(timeoutMs);
    socket.once('connect', () => done(true));
    socket.once('timeout', () => done(false));
    socket.once('error', () => done(false));

    try {
      socket.connect(port, ip);
    } catch {
      done(false);
    }
  });
}

function getArpIps() {
  return new Promise((resolve) => {
    execFile('arp', ['-a'], { timeout: 2000, windowsHide: true }, (err, stdout) => {
      if (err || !stdout) return resolve([]);
      const ips = new Set();
      const regex = /\b((?:192\.168|10\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3})\b/g;
      let match;
      while ((match = regex.exec(stdout)) !== null) {
        const ip = match[1];
        if (!ip.endsWith('.255') && !ip.endsWith('.1') && !ip.endsWith('.0')) {
          ips.add(ip);
        }
      }
      resolve(Array.from(ips));
    });
  });
}

async function fetchEurekaInfo(ip, timeoutMs = 1500) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const url = `http://${ip}:8008/setup/eureka_info?params=name,version,build_version,cast_build_revision,uptime`;
    const res = await fetch(url, { signal: controller.signal });
    if (!res.ok) return null;
    const data = await res.json();
    return {
      name: data.name || null,
      buildVersion: data.cast_build_revision || data.build_version || null,
      uptime: typeof data.uptime === 'number' ? data.uptime : null,
      version: data.version ?? null,
    };
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

function pickIpv4(service) {
  if (Array.isArray(service.addresses)) {
    const v4 = service.addresses.find((a) => /^\d{1,3}(\.\d{1,3}){3}$/.test(a));
    if (v4) return v4;
  }
  if (service.referer && /^\d{1,3}(\.\d{1,3}){3}$/.test(service.referer.address)) {
    return service.referer.address;
  }
  return null;
}

export async function discoverDevices({ scanMs = 2000 } = {}) {
  const devices = new Map();

  const ensure = (ip) => {
    if (!devices.has(ip)) {
      devices.set(ip, {
        ip,
        name: null,
        model: null,
        hasRemoteV2: false,
        hasCast: false,
        adbConnectPort: null,
        adbPairPort: null,
        buildVersion: null,
        uptime: null,
      });
    }
    return devices.get(ip);
  };

  // 1. Bonjour mDNS discovery
  const bonjour = new Bonjour();
  const browsers = [];
  const types = [
    { type: 'googlecast', handler: (entry, svc) => {
      entry.hasCast = true;
      if (svc.txt?.fn && !entry.name) entry.name = svc.txt.fn;
      if (svc.txt?.md && !entry.model) entry.model = svc.txt.md;
      if (!entry.name && svc.name) entry.name = svc.name;
    }},
    { type: 'androidtvremote2', handler: (entry, svc) => {
      entry.hasRemoteV2 = true;
      if (!entry.name && svc.name) entry.name = svc.name;
    }},
    { type: 'adb-tls-connect', handler: (entry, svc) => {
      if (svc.port) entry.adbConnectPort = svc.port;
    }},
    { type: 'adb-tls-pairing', handler: (entry, svc) => {
      if (svc.port) entry.adbPairPort = svc.port;
    }},
  ];

  for (const { type, handler } of types) {
    try {
      const browser = bonjour.find({ type }, (svc) => {
        const ip = pickIpv4(svc);
        if (!ip) return;
        const entry = ensure(ip);
        handler(entry, svc);
      });
      browsers.push(browser);
    } catch {
      // ignore mDNS interface errors
    }
  }

  // 2. Parallel ARP probe for Remote v2 (6466) and Cast (8008)
  const arpScanPromise = (async () => {
    const ips = await getArpIps();
    await Promise.all(
      ips.map(async (ip) => {
        const [has6466, has8008] = await Promise.all([
          tcpProbe(ip, 6466, 250),
          tcpProbe(ip, 8008, 250),
        ]);
        if (has6466 || has8008) {
          const entry = ensure(ip);
          if (has6466) entry.hasRemoteV2 = true;
          if (has8008) entry.hasCast = true;
        }
      })
    );
  })();

  await Promise.all([
    arpScanPromise,
    new Promise((resolve) => setTimeout(resolve, scanMs)),
  ]);

  for (const b of browsers) {
    try { b.stop(); } catch { /* ignore */ }
  }
  try { bonjour.destroy(); } catch { /* ignore */ }

  // 3. Enrich any Cast device with eureka_info
  const entries = Array.from(devices.values());
  await Promise.all(
    entries.map(async (entry) => {
      if (!entry.hasCast) return;
      const info = await fetchEurekaInfo(entry.ip, 1500);
      if (info) {
        if (info.name) entry.name = info.name;
        if (info.buildVersion) entry.buildVersion = info.buildVersion;
        if (info.uptime !== null) entry.uptime = info.uptime;
      }
    })
  );

  // Clean fallback names and sort (Remote v2 + Cast first)
  return entries
    .filter((d) => d.hasRemoteV2 || d.hasCast || d.adbConnectPort || d.adbPairPort)
    .map((d) => ({
      ...d,
      name: d.name || `Android TV (${d.ip})`,
      model: d.model || (d.hasRemoteV2 ? 'Chromecast / Google TV' : 'Cast device'),
    }))
    .sort((a, b) => {
      const score = (x) => (x.hasRemoteV2 ? 4 : 0) + (x.hasCast ? 2 : 0) + (x.adbConnectPort ? 1 : 0);
      return score(b) - score(a) || a.ip.localeCompare(b.ip);
    });
}
