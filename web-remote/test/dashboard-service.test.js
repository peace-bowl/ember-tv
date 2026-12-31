import test from 'node:test';
import assert from 'node:assert/strict';
import {
  normalizeSearchShow,
  formatEpisodeCode,
  computeCountdown,
  sortUpcomingItems,
  stripHtml,
  extractImageUrl,
  mergeDashboardConfigWithTv,
  normalizeAutoClearMinutes,
} from '../server/dashboard-service.js';
import { escapeAndroidInputText } from '../server/adb-client.js';

test('stripHtml removes tags and collapses whitespace', () => {
  assert.equal(stripHtml('<p>Hello <b>world</b></p>\n  now'), 'Hello world now');
  assert.equal(stripHtml(''), null);
});

test('formatEpisodeCode pads season and episode', () => {
  assert.equal(formatEpisodeCode(2, 5), 'S02E05');
  assert.equal(formatEpisodeCode(10, 12), 'S10E12');
  assert.equal(formatEpisodeCode(0, 1), '');
});

test('normalizeSearchShow extracts essential metadata', () => {
  const show = normalizeSearchShow({
    id: 44933,
    name: 'Severance',
    premiered: '2022-02-18',
    status: 'Running',
    webChannel: { name: 'Apple TV+' },
    externals: { imdb: 'tt11280740' },
    image: { original: 'https://example.com/sev.jpg' },
    summary: '<p>Mark leads a team.</p>',
  });
  assert.deepEqual(show, {
    tvmazeId: 44933,
    name: 'Severance',
    premieredYear: '2022',
    network: 'Apple TV+',
    status: 'Running',
    imageUrl: 'https://example.com/sev.jpg',
    imdbId: 'tt11280740',
    summary: 'Mark leads a team.',
  });
});

test('computeCountdown formats relative dates accurately', () => {
  const today = new Date('2026-12-27T12:00:00Z');
  assert.deepEqual(computeCountdown('2026-12-27', today), { label: 'Today', days: 0, isImminent: true });
  assert.deepEqual(computeCountdown('2026-12-28', today), { label: 'Tomorrow', days: 1, isImminent: true });
  assert.deepEqual(computeCountdown('2026-12-30', today), { label: 'In 3d', days: 3, isImminent: false });
  assert.equal(computeCountdown('', today).label, 'TBA');
});

test('sortUpcomingItems orders soonest first and boosts user shows on ties', () => {
  const sorted = sortUpcomingItems([
    { showName: 'Beta', daysUntil: 3, isUserChosen: false },
    { showName: 'Auto Same Day', daysUntil: 1, isUserChosen: false },
    { showName: 'My Show Same Day', daysUntil: 1, isUserChosen: true },
    { showName: 'TBA Show', daysUntil: Number.MAX_SAFE_INTEGER, isUserChosen: true },
  ]);
  assert.deepEqual(
    sorted.map((s) => s.showName),
    ['My Show Same Day', 'Auto Same Day', 'Beta', 'TBA Show']
  );
});

test('extractImageUrl upgrades http TVMaze URLs to https', () => {
  assert.equal(
    extractImageUrl({ image: { original: 'http://static.tvmaze.com/uploads/show.jpg' } }),
    'https://static.tvmaze.com/uploads/show.jpg'
  );
  assert.equal(
    extractImageUrl({ image: { medium: 'https://static.tvmaze.com/uploads/med.jpg' } }),
    'https://static.tvmaze.com/uploads/med.jpg'
  );
  assert.equal(extractImageUrl({}), null);
});

test('mergeDashboardConfigWithTv hydrates TV-pinned shows when no local config exists', () => {
  const localCfg = { upcomingMode: 'AUTO_AND_USER', userShows: [], weatherLocation: { auto: true } };
  const tvState = {
    upcomingMode: 'USER_ONLY',
    userShows: [{ tvmazeId: 44933, name: 'Severance' }],
  };
  const hydrated = mergeDashboardConfigWithTv(localCfg, tvState, false);
  assert.equal(hydrated.upcomingMode, 'USER_ONLY');
  assert.deepEqual(hydrated.userShows, [{ tvmazeId: 44933, name: 'Severance' }]);

  const localWins = mergeDashboardConfigWithTv(localCfg, tvState, true);
  assert.equal(localWins.upcomingMode, 'AUTO_AND_USER');
  assert.deepEqual(localWins.userShows, []);
});

test('escapeAndroidInputText strips newlines and escapes shell metacharacters', () => {
  assert.equal(
    escapeAndroidInputText('hello\r\nworld; $(id)'),
    'hello%sworld\\;%s\\$\\(id\\)'
  );
});

test('normalizeAutoClearMinutes clamps, rounds, and falls back to 3', () => {
  assert.equal(normalizeAutoClearMinutes(undefined), 3);
  assert.equal(normalizeAutoClearMinutes(''), 3);
  assert.equal(normalizeAutoClearMinutes('abc'), 3);
  assert.equal(normalizeAutoClearMinutes(-5), 0);
  assert.equal(normalizeAutoClearMinutes(90), 60);
  assert.equal(normalizeAutoClearMinutes(4.6), 5);
  assert.equal(normalizeAutoClearMinutes(0), 0);
});

test('mergeDashboardConfigWithTv hydrates autoClearMinutes when no local config exists', () => {
  const localCfg = { upcomingMode: 'AUTO_AND_USER', userShows: [], weatherLocation: { auto: true }, autoClearMinutes: 3 };
  const tvState = { upcomingMode: 'AUTO_AND_USER', userShows: [], autoClearMinutes: 5 };
  assert.equal(mergeDashboardConfigWithTv(localCfg, tvState, false).autoClearMinutes, 5);
  assert.equal(mergeDashboardConfigWithTv(localCfg, tvState, true).autoClearMinutes, 3);
});
