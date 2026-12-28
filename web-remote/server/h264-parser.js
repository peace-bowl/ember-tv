const START_CODE_4 = Buffer.from([0x00, 0x00, 0x00, 0x01]);

function findStartCode(buf, from = 0) {
  for (let i = from; i <= buf.length - 3; i++) {
    if (buf[i] === 0x00 && buf[i + 1] === 0x00) {
      if (buf[i + 2] === 0x01) {
        return { index: i, length: 3 };
      }
      if (i <= buf.length - 4 && buf[i + 2] === 0x00 && buf[i + 3] === 0x01) {
        return { index: i, length: 4 };
      }
    }
  }
  return null;
}

function toHex(byte) {
  return byte.toString(16).padStart(2, '0');
}

/**
 * Streaming Annex-B H.264 parser tailored for `adb exec-out screenrecord --output-format=h264`.
 *
 * Uses an idle-flush timer (default 12ms) because Android's screenrecord stops emitting bytes
 * whenever the TV screen becomes static, which would otherwise stall the final NAL unit.
 */
export class H264Parser {
  constructor({ onConfig, onFrame, idleFlushMs = 12 } = {}) {
    this.onConfig = onConfig || (() => {});
    this.onFrame = onFrame || (() => {});
    this.idleFlushMs = idleFlushMs;

    this.buffer = Buffer.alloc(0);
    this.lastSps = null;
    this.lastPps = null;
    this.lastCodec = null;
    this.hasKeyFrame = false;
    this.flushTimer = null;
  }

  push(chunk) {
    if (!chunk || chunk.length === 0) return;
    this._clearTimer();

    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    this.buffer = this.buffer.length === 0 ? buf : Buffer.concat([this.buffer, buf]);
    this._drain(false);

    if (this.buffer.length > 0 && this.idleFlushMs > 0) {
      this.flushTimer = setTimeout(() => {
        this.flushTimer = null;
        this.flush();
      }, this.idleFlushMs);
      if (typeof this.flushTimer.unref === 'function') {
        this.flushTimer.unref();
      }
    }
  }

  flush() {
    this._clearTimer();
    this._drain(true);
  }

  reset() {
    this._clearTimer();
    this.buffer = Buffer.alloc(0);
    this.lastSps = null;
    this.lastPps = null;
    this.lastCodec = null;
    this.hasKeyFrame = false;
  }

  _clearTimer() {
    if (this.flushTimer) {
      clearTimeout(this.flushTimer);
      this.flushTimer = null;
    }
  }

  _drain(flushTail) {
    while (this.buffer.length > 0) {
      const first = findStartCode(this.buffer, 0);
      if (!first) {
        if (flushTail) {
          this.buffer = Buffer.alloc(0);
        } else if (this.buffer.length > 3) {
          // Discard leading garbage while keeping up to 3 trailing bytes in case of split start code
          this.buffer = this.buffer.subarray(this.buffer.length - 3);
        }
        return;
      }

      if (first.index > 0) {
        this.buffer = this.buffer.subarray(first.index);
      }

      const payloadStart = first.length;
      const next = findStartCode(this.buffer, payloadStart);

      if (next) {
        const nalPayload = this.buffer.subarray(payloadStart, next.index);
        this.buffer = this.buffer.subarray(next.index);
        if (nalPayload.length > 0) {
          this._handleNal(nalPayload);
        }
      } else if (flushTail) {
        const nalPayload = this.buffer.subarray(payloadStart);
        this.buffer = Buffer.alloc(0);
        if (nalPayload.length > 0) {
          this._handleNal(nalPayload);
        }
        return;
      } else {
        // Wait for more bytes or idle flush
        return;
      }
    }
  }

  _handleNal(payload) {
    const nalType = payload[0] & 0x1f;

    if (nalType === 7) {
      // SPS
      this.lastSps = Buffer.from(payload);
      this._maybeEmitConfig();
      return;
    }

    if (nalType === 8) {
      // PPS
      this.lastPps = Buffer.from(payload);
      this._maybeEmitConfig();
      return;
    }

    if (nalType === 5) {
      // IDR Keyframe: prepend SPS + PPS so decoders can recover cleanly
      const parts = [];
      if (this.lastSps) {
        parts.push(START_CODE_4, this.lastSps);
      }
      if (this.lastPps) {
        parts.push(START_CODE_4, this.lastPps);
      }
      parts.push(START_CODE_4, payload);
      this.hasKeyFrame = true;
      this.onFrame({
        isKey: true,
        nalType,
        data: Buffer.concat(parts),
      });
      return;
    }

    if (nalType === 1) {
      // Non-IDR P/B slice: only emit after an IDR keyframe
      if (!this.hasKeyFrame) return;
      this.onFrame({
        isKey: false,
        nalType,
        data: Buffer.concat([START_CODE_4, payload]),
      });
    }
  }

  _maybeEmitConfig() {
    if (!this.lastSps || this.lastSps.length < 4 || !this.lastPps) return;
    const codec = `avc1.${toHex(this.lastSps[1])}${toHex(this.lastSps[2])}${toHex(this.lastSps[3])}`;
    if (codec !== this.lastCodec) {
      this.lastCodec = codec;
    }
    this.onConfig({
      codec,
      sps: this.lastSps,
      pps: this.lastPps,
    });
  }
}
