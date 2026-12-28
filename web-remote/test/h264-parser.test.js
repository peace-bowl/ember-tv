import test from 'node:test';
import assert from 'node:assert/strict';
import { H264Parser } from '../server/h264-parser.js';

const SC4 = Buffer.from([0x00, 0x00, 0x00, 0x01]);
const SC3 = Buffer.from([0x00, 0x00, 0x01]);

const SPS = Buffer.from([0x67, 0x42, 0xc0, 0x1f, 0xda, 0x01]); // Baseline 42c01f
const PPS = Buffer.from([0x68, 0xce, 0x3c, 0x80]);
const IDR = Buffer.from([0x65, 0x88, 0x84, 0x21, 0xa0]);
const PFRAME = Buffer.from([0x41, 0x9a, 0x22, 0x11]);

test('parses SPS/PPS config and prepends them to IDR keyframes', () => {
  const configs = [];
  const frames = [];
  const parser = new H264Parser({
    idleFlushMs: 0,
    onConfig: (c) => configs.push(c),
    onFrame: (f) => frames.push(f),
  });

  const stream = Buffer.concat([SC4, SPS, SC4, PPS, SC4, IDR, SC4, PFRAME]);
  parser.push(stream);
  parser.flush();

  assert.equal(configs.length, 1);
  assert.equal(configs[0].codec, 'avc1.42c01f');
  assert.deepEqual(configs[0].sps, SPS);
  assert.deepEqual(configs[0].pps, PPS);

  assert.equal(frames.length, 2);
  assert.equal(frames[0].isKey, true);
  assert.deepEqual(frames[0].data, Buffer.concat([SC4, SPS, SC4, PPS, SC4, IDR]));
  assert.equal(frames[1].isKey, false);
  assert.deepEqual(frames[1].data, Buffer.concat([SC4, PFRAME]));
});

test('supports 3-byte start codes and drops P-frames before first IDR', () => {
  const frames = [];
  const parser = new H264Parser({
    idleFlushMs: 0,
    onFrame: (f) => frames.push(f),
  });

  const stream = Buffer.concat([SC3, PFRAME, SC3, SPS, SC3, PPS, SC3, IDR, SC3, PFRAME]);
  parser.push(stream);
  parser.flush();

  assert.equal(frames.length, 2);
  assert.equal(frames[0].isKey, true);
  assert.equal(frames[1].isKey, false);
});

test('reassembles start codes and payloads split across arbitrary chunks', () => {
  const configs = [];
  const frames = [];
  const parser = new H264Parser({
    idleFlushMs: 0,
    onConfig: (c) => configs.push(c),
    onFrame: (f) => frames.push(f),
  });

  const stream = Buffer.concat([SC4, SPS, SC4, PPS, SC4, IDR, SC4, PFRAME]);
  for (let i = 0; i < stream.length; i += 2) {
    parser.push(stream.subarray(i, i + 2));
  }
  parser.flush();

  assert.equal(configs.length, 1);
  assert.equal(configs[0].codec, 'avc1.42c01f');
  assert.equal(frames.length, 2);
  assert.equal(frames[0].isKey, true);
  assert.equal(frames[1].isKey, false);
});

test('flushes trailing frame automatically after idleFlushMs', async () => {
  const frames = [];
  const parser = new H264Parser({
    idleFlushMs: 12,
    onFrame: (f) => frames.push(f),
  });

  parser.push(Buffer.concat([SC4, SPS, SC4, PPS, SC4, IDR]));
  // IDR is at the tail with no following start code yet
  assert.equal(frames.length, 0);

  await new Promise((r) => setTimeout(r, 40));
  assert.equal(frames.length, 1);
  assert.equal(frames[0].isKey, true);
});
