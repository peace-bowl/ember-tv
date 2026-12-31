import fs from 'node:fs';
import path from 'node:path';
import { DATA_DIR } from './config.js';

export const DASHBOARD_CONFIG_PATH = path.join(DATA_DIR, 'dashboard.json');

const VALID_MODES = new Set(['AUTO_AND_USER', 'USER_ONLY', 'AUTO_ONLY']);
const MAJOR_NETWORKS = [
  'netflix',
  'apple tv',
  'hbo',
  'max',
  'prime video',
  'amazon',
  'disney+',
  'hulu',
  'paramount+',
  'peacock',
  'fx',
  'amc',
  'bbc',
  'showtime',
];

export const DEFAULT_AUTO_CLEAR_MINUTES = 3;

const DEFAULT_DASHBOARD = {
  upcomingMode: 'AUTO_AND_USER',
  userShows: [],
  weatherLocation: { auto: true },
  autoClearMinutes: DEFAULT_AUTO_CLEAR_MINUTES,
};

export function normalizeAutoClearMinutes(value, fallback = DEFAULT_AUTO_CLEAR_MINUTES) {
  if (value === null || value === undefined || value === '') return fallback;
  const num = Number(value);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(0, Math.min(60, Math.round(num)));
}

function ensureDataDir() {
  if (!fs.existsSync(DATA_DIR)) {
    fs.mkdirSync(DATA_DIR, { recursive: true });
  }
}

export function hasLocalDashboardConfig() {
  return fs.existsSync(DASHBOARD_CONFIG_PATH);
}

export function mergeDashboardConfigWithTv(localCfg, tvState, hasLocalFile = true) {
  const base = {
    upcomingMode: VALID_MODES.has(localCfg?.upcomingMode) ? localCfg.upcomingMode : 'AUTO_AND_USER',
    userShows: Array.isArray(localCfg?.userShows) ? localCfg.userShows : [],
    weatherLocation: localCfg?.weatherLocation && !localCfg.weatherLocation.auto && localCfg.weatherLocation.name
      ? localCfg.weatherLocation
      : { auto: true },
    autoClearMinutes: normalizeAutoClearMinutes(localCfg?.autoClearMinutes, DEFAULT_AUTO_CLEAR_MINUTES),
  };
  if (hasLocalFile || !tvState) return base;

  const tvMode = VALID_MODES.has(tvState.upcomingMode) ? tvState.upcomingMode : base.upcomingMode;
  const tvShows = Array.isArray(tvState.userShows)
    ? tvState.userShows.filter((s) => s && Number(s.tvmazeId) > 0 && s.name)
    : base.userShows;
  const tvAutoClear = normalizeAutoClearMinutes(tvState.autoClearMinutes, base.autoClearMinutes);

  return {
    upcomingMode: tvMode,
    userShows: tvShows,
    weatherLocation: base.weatherLocation,
    autoClearMinutes: tvAutoClear,
  };
}

export function loadDashboardConfig() {
  ensureDataDir();
  try {
    if (!fs.existsSync(DASHBOARD_CONFIG_PATH)) {
      return { ...DEFAULT_DASHBOARD, userShows: [] };
    }
    const raw = JSON.parse(fs.readFileSync(DASHBOARD_CONFIG_PATH, 'utf8'));
    const mode = VALID_MODES.has(raw?.upcomingMode) ? raw.upcomingMode : 'AUTO_AND_USER';
    const userShows = Array.isArray(raw?.userShows) ? raw.userShows.filter((s) => s && s.tvmazeId && s.name) : [];
    const weatherLocation = raw?.weatherLocation && !raw.weatherLocation.auto && raw.weatherLocation.name
      ? {
          auto: false,
          name: String(raw.weatherLocation.name),
          lat: Number(raw.weatherLocation.lat),
          lon: Number(raw.weatherLocation.lon),
        }
      : { auto: true };
    const autoClearMinutes = normalizeAutoClearMinutes(raw?.autoClearMinutes, DEFAULT_AUTO_CLEAR_MINUTES);
    return { upcomingMode: mode, userShows, weatherLocation, autoClearMinutes };
  } catch {
    return { ...DEFAULT_DASHBOARD, userShows: [] };
  }
}

export function saveDashboardConfig(config) {
  ensureDataDir();
  const mode = VALID_MODES.has(config?.upcomingMode) ? config.upcomingMode : 'AUTO_AND_USER';
  const userShows = Array.isArray(config?.userShows) ? config.userShows : [];
  const weatherLocation = config?.weatherLocation?.auto === false && config.weatherLocation.name
    ? {
        auto: false,
        name: String(config.weatherLocation.name).trim(),
        lat: Number(config.weatherLocation.lat),
        lon: Number(config.weatherLocation.lon),
      }
    : { auto: true };
  const autoClearMinutes = normalizeAutoClearMinutes(config?.autoClearMinutes, DEFAULT_AUTO_CLEAR_MINUTES);
  const payload = { upcomingMode: mode, userShows, weatherLocation, autoClearMinutes };
  fs.writeFileSync(DASHBOARD_CONFIG_PATH, JSON.stringify(payload, null, 2), 'utf8');
  return payload;
}

export function stripHtml(raw) {
  if (!raw) return null;
  const text = String(raw).replace(/<[^>]*>/g, '').replace(/\s+/g, ' ').trim();
  return text || null;
}

export function extractNetwork(show) {
  return show?.webChannel?.name || show?.network?.name || null;
}

export function extractImageUrl(obj) {
  const url = obj?.image?.original || obj?.image?.medium || null;
  if (!url) return null;
  return String(url).replace(/^http:\/\//i, 'https://');
}

export function normalizeSearchShow(show) {
  if (!show || !show.id || !show.name) return null;
  return {
    tvmazeId: Number(show.id),
    name: String(show.name).trim(),
    premieredYear: show.premiered ? String(show.premiered).slice(0, 4) : null,
    network: extractNetwork(show),
    status: show.status || null,
    imageUrl: extractImageUrl(show),
    imdbId: show?.externals?.imdb && String(show.externals.imdb).startsWith('tt')
      ? String(show.externals.imdb)
      : null,
    summary: stripHtml(show.summary),
  };
}

export function formatEpisodeCode(season, episodeNumber) {
  const s = Number(season);
  const e = Number(episodeNumber);
  if (!Number.isFinite(s) || !Number.isFinite(e) || s <= 0 || e <= 0) return '';
  return `S${String(s).padStart(2, '0')}E${String(e).padStart(2, '0')}`;
}

export function computeCountdown(airDateStr, todayDate = new Date()) {
  if (!airDateStr) return { label: 'TBA', days: Number.MAX_SAFE_INTEGER, isImminent: false };
  const parts = String(airDateStr).split('-').map(Number);
  if (parts.length !== 3 || parts.some(Number.isNaN)) {
    return { label: 'Upcoming', days: Number.MAX_SAFE_INTEGER, isImminent: false };
  }
  const todayUtc = Date.UTC(todayDate.getUTCFullYear(), todayDate.getUTCMonth(), todayDate.getUTCDate());
  const targetUtc = Date.UTC(parts[0], parts[1] - 1, parts[2]);
  const days = Math.round((targetUtc - todayUtc) / 86_400_000);
  if (days < 0) return { label: 'Aired', days: Number.MAX_SAFE_INTEGER - 1, isImminent: false };
  if (days === 0) return { label: 'Today', days: 0, isImminent: true };
  if (days === 1) return { label: 'Tomorrow', days: 1, isImminent: true };
  if (days <= 6) return { label: `In ${days}d`, days, isImminent: false };
  const label = new Date(targetUtc).toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' });
  return { label, days, isImminent: false };
}

export function sortUpcomingItems(items) {
  return [...items].sort((a, b) => {
    const da = Number.isFinite(a.daysUntil) ? a.daysUntil : Number.MAX_SAFE_INTEGER;
    const db = Number.isFinite(b.daysUntil) ? b.daysUntil : Number.MAX_SAFE_INTEGER;
    if (da !== db) return da - db;
    if (Boolean(a.isUserChosen) !== Boolean(b.isUserChosen)) {
      return a.isUserChosen ? -1 : 1;
    }
    return String(a.showName || '').localeCompare(String(b.showName || ''));
  });
}

function isoDateOffset(baseDate, offsetDays) {
  const d = new Date(Date.UTC(baseDate.getUTCFullYear(), baseDate.getUTCMonth(), baseDate.getUTCDate() + offsetDays));
  return d.toISOString().slice(0, 10);
}

async function fetchJson(url, timeoutMs = 6000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(url, {
      signal: controller.signal,
      headers: { 'User-Agent': 'HearthRemote/1.0' },
    });
    if (!res.ok) return null;
    return await res.json();
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

export async function searchShows(query) {
  const trimmed = String(query || '').trim();
  if (trimmed.length < 2) return [];
  const data = await fetchJson(`https://api.tvmaze.com/search/shows?q=${encodeURIComponent(trimmed)}`);
  if (!Array.isArray(data)) return [];
  return data
    .slice(0, 10)
    .map((entry) => normalizeSearchShow(entry?.show))
    .filter(Boolean);
}

export async function fetchShowDetails(tvmazeId) {
  const id = Number(tvmazeId);
  if (!Number.isFinite(id) || id <= 0) return null;
  return await fetchJson(`https://api.tvmaze.com/shows/${id}?embed=nextepisode`);
}

export async function fetchUpcomingPreview(userShows = [], mode = 'AUTO_AND_USER') {
  const today = new Date();
  const merged = new Map();

  if (mode !== 'AUTO_ONLY') {
    const details = await Promise.all(
      userShows.slice(0, 12).map(async (show) => {
        const obj = await fetchShowDetails(show.tvmazeId);
        const ep = obj?._embedded?.nextepisode || null;
        const airDate = ep?.airdate || '';
        const cd = computeCountdown(airDate, today);
        return {
          tvmazeId: Number(show.tvmazeId),
          showName: obj?.name || show.name,
          episodeTitle: ep?.name || obj?.status || show.status || '',
          episodeCode: ep ? formatEpisodeCode(ep.season, ep.number) : '',
          airDate,
          countdown: cd.label,
          daysUntil: cd.days,
          isImminent: cd.isImminent,
          network: extractNetwork(obj) || show.network || '',
          imageUrl: extractImageUrl(ep) || extractImageUrl(obj) || show.imageUrl || '',
          imdbId: obj?.externals?.imdb || show.imdbId || '',
          isUserChosen: true,
          isFromWatched: false,
        };
      })
    );
    for (const item of details) {
      merged.set(item.tvmazeId, item);
    }
  }

  if (mode === 'AUTO_AND_USER' || mode === 'AUTO_ONLY') {
    const dates = [0, 1, 2, 3].map((d) => isoDateOffset(today, d));
    const webPages = await Promise.all(
      dates.map((d) => fetchJson(`https://api.tvmaze.com/schedule/web?date=${d}`))
    );
    const autoCandidates = new Map();
    for (const page of webPages) {
      if (!Array.isArray(page)) continue;
      for (const ep of page) {
        const show = ep?._embedded?.show || ep?.show;
        if (!show || !show.id || !show.name) continue;
        const showId = Number(show.id);
        if (merged.has(showId) || autoCandidates.has(showId)) continue;
        const img = extractImageUrl(show);
        if (!img) continue;
        const network = extractNetwork(show) || '';
        const weight = Number(show.weight || 0);
        const isMajor = MAJOR_NETWORKS.some((n) => network.toLowerCase().includes(n));
        if (weight < 80 && !isMajor) continue;
        const cd = computeCountdown(ep.airdate, today);
        if (cd.label === 'Aired') continue;
        autoCandidates.set(showId, {
          weight,
          item: {
            tvmazeId: showId,
            showName: show.name,
            episodeTitle: ep.name || '',
            episodeCode: formatEpisodeCode(ep.season, ep.number),
            airDate: ep.airdate || '',
            countdown: cd.label,
            daysUntil: cd.days,
            isImminent: cd.isImminent,
            network,
            imageUrl: img,
            imdbId: show?.externals?.imdb || '',
            isUserChosen: false,
            isFromWatched: false,
          },
        });
      }
    }
    const topAuto = [...autoCandidates.values()]
      .sort((a, b) => a.item.daysUntil - b.item.daysUntil || b.weight - a.weight)
      .slice(0, 10)
      .map((x) => x.item);
    for (const item of topAuto) {
      merged.set(item.tvmazeId, item);
    }
  }

  return sortUpcomingItems([...merged.values()]).slice(0, 12);
}

export async function searchWeatherCity(query) {
  const trimmed = String(query || '').trim();
  if (trimmed.length < 2) return [];
  const data = await fetchJson(
    `https://geocoding-api.open-meteo.com/v1/search?name=${encodeURIComponent(trimmed)}&count=5&language=en&format=json`
  );
  if (!Array.isArray(data?.results)) return [];
  return data.results
    .filter((r) => r && r.name && Number.isFinite(r.latitude) && Number.isFinite(r.longitude))
    .map((r) => ({
      name: String(r.name),
      admin1: r.admin1 ? String(r.admin1) : '',
      country: r.country ? String(r.country) : '',
      lat: Number(r.latitude),
      lon: Number(r.longitude),
    }));
}
