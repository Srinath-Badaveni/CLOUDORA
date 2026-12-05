import net from 'net';
import tls from 'tls';
import { config } from '../config.js';

/**
 * Lightweight optional Redis RESP2 coordinator (presence, short-lived locks, live progress, pub/sub).
 * MongoDB remains the durable source of truth: if REDIS_URL is unset or Redis is unavailable,
 * every operation degrades gracefully without failing transfers or losing delivery jobs.
 */
class RedisCoordinator {
  constructor() {
    this.available = false;
    this.socket = null;
    this.queue = [];
    this.buf = '';
    this.inFlight = null;
    this.localFallbackPresence = new Map();
  }

  isConfigured() {
    return Boolean(config.redis.url);
  }

  async _ensureConnected() {
    if (!this.isConfigured()) return false;
    if (this.socket && !this.socket.destroyed && this.available) return true;

    return new Promise((resolve) => {
      try {
        const u = new URL(config.redis.url);
        const isTls = u.protocol === 'rediss:';
        const port = Number(u.port || (isTls ? 6380 : 6379));
        const host = u.hostname;
        const sock = isTls
          ? tls.connect({ host, port, servername: host })
          : net.connect({ host, port });

        sock.setTimeout(4000);
        sock.once('connect', async () => {
          this.socket = sock;
          this.available = true;
          sock.on('data', (chunk) => this._onData(chunk.toString('utf8')));
          sock.on('error', () => { this.available = false; });
          sock.on('close', () => { this.available = false; });
          if (u.password) {
            await this._sendCmd(u.username ? ['AUTH', u.username, u.password] : ['AUTH', u.password]).catch(() => {});
          }
          resolve(true);
        });
        sock.once('error', () => {
          this.available = false;
          resolve(false);
        });
        sock.once('timeout', () => {
          sock.destroy();
          this.available = false;
          resolve(false);
        });
      } catch {
        this.available = false;
        resolve(false);
      }
    });
  }

  _onData(text) {
    this.buf += text;
    while (this.inFlight) {
      const idx = this.buf.indexOf('\r\n');
      if (idx === -1) break;
      const line = this.buf.slice(0, idx);
      if (line.startsWith('+') || line.startsWith('-') || line.startsWith(':')) {
        this.buf = this.buf.slice(idx + 2);
        const cur = this.inFlight;
        this.inFlight = null;
        if (line.startsWith('-')) cur.reject(new Error(line.slice(1)));
        else cur.resolve(line.slice(1));
        this._drain();
      } else if (line.startsWith('$')) {
        const len = parseInt(line.slice(1), 10);
        if (len === -1) {
          this.buf = this.buf.slice(idx + 2);
          const cur = this.inFlight;
          this.inFlight = null;
          cur.resolve(null);
          this._drain();
        } else if (this.buf.length >= idx + 2 + len + 2) {
          const val = this.buf.slice(idx + 2, idx + 2 + len);
          this.buf = this.buf.slice(idx + 2 + len + 2);
          const cur = this.inFlight;
          this.inFlight = null;
          cur.resolve(val);
          this._drain();
        } else {
          break;
        }
      } else {
        this.buf = this.buf.slice(idx + 2);
        const cur = this.inFlight;
        this.inFlight = null;
        cur.resolve(line);
        this._drain();
      }
    }
  }

  _drain() {
    if (this.inFlight || this.queue.length === 0 || !this.socket || this.socket.destroyed) return;
    const next = this.queue.shift();
    this.inFlight = next;
    const encoded = `*${next.args.length}\r\n` + next.args.map((a) => `$${Buffer.byteLength(String(a))}\r\n${a}\r\n`).join('');
    this.socket.write(encoded);
  }

  _sendCmd(args) {
    return new Promise((resolve, reject) => {
      this.queue.push({ args, resolve, reject });
      this._drain();
    });
  }

  async setPresence(deviceId, online, ttlSec = 95) {
    if (online) {
      this.localFallbackPresence.set(deviceId, { online: true, at: Date.now() });
    } else {
      this.localFallbackPresence.delete(deviceId);
    }
    if (await this._ensureConnected()) {
      await this._sendCmd(
        online ? ['SET', `presence:${deviceId}`, 'online', 'EX', String(ttlSec)] : ['DEL', `presence:${deviceId}`]
      ).catch(() => {});
    }
  }

  async setTransferProgress(jobId, bytes, totalBytes) {
    if (await this._ensureConnected()) {
      await this._sendCmd([
        'SET',
        `progress:${jobId}`,
        JSON.stringify({ bytes, totalBytes, ts: Date.now() }),
        'EX',
        '3600',
      ]).catch(() => {});
    }
  }

  async acquireLock(lockKey, ttlSec = 30) {
    if (!(await this._ensureConnected())) return true; // MongoDB atomic updates remain authoritative
    try {
      const res = await this._sendCmd(['SET', `lock:${lockKey}`, '1', 'EX', String(ttlSec), 'NX']);
      return res === 'OK';
    } catch {
      return true;
    }
  }

  async releaseLock(lockKey) {
    if (await this._ensureConnected()) {
      await this._sendCmd(['DEL', `lock:${lockKey}`]).catch(() => {});
    }
  }

  async publish(channel, payload) {
    if (await this._ensureConnected()) {
      await this._sendCmd(['PUBLISH', channel, JSON.stringify(payload)]).catch(() => {});
    }
  }

  status() {
    return {
      configured: this.isConfigured(),
      connected: this.available,
    };
  }
}

export const redisCoordinator = new RedisCoordinator();
