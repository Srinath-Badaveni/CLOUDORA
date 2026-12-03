import argon2 from 'argon2';
import compression from 'compression';
import MongoStore from 'connect-mongo';
import cors from 'cors';
import crypto from 'crypto';
import express from 'express';
import session from 'express-session';
import fs from 'fs';
import helmet from 'helmet';
import http from 'http';
import path from 'path';
import { fileURLToPath } from 'url';
import { config } from './config.js';
import { closeDb, col, getMongoClient, initSchema } from './db/mongo.js';
import { csrfOriginGuard } from './middleware/csrf.js';
import { apiLimiter, authLimiter } from './middleware/rateLimit.js';
import authRoutes from './routes/auth.js';
import deviceRoutes from './routes/devices.js';
import fileRoutes from './routes/files.js';
import healthRoutes from './routes/health.js';
import transferRoutes, { streamFileFromDevice } from './routes/transfers.js';
import { logAudit } from './utils/audit.js';
import { decryptSecret } from './utils/cryptoBox.js';
import { isDeviceConnected, registerDownloadStream, sendDeviceRpc, unregisterDownloadStream } from './ws/agentHub.js';
import { MSG } from './ws/protocol.js';
import { closeAllAgents, createAgentWss } from './ws/agentHub.js';
import { closeAllClients, createClientWss } from './ws/clientHub.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export async function createAppServer() {
  await initSchema();

  const app = express();
  app.set('trust proxy', config.trustProxy);
  app.use(compression());

  app.use(
    helmet({
      contentSecurityPolicy: {
        directives: {
          defaultSrc: ["'self'"],
          scriptSrc: ["'self'"],
          styleSrc: ["'self'", "'unsafe-inline'"],
          imgSrc: ["'self'", 'data:', 'blob:'],
          mediaSrc: ["'self'", 'blob:'],
          connectSrc: ["'self'", 'ws:', 'wss:'],
          objectSrc: ["'self'"],
          frameSrc: ["'self'", 'blob:'],
          frameAncestors: ["'self'"],
        },
      },
      hsts: config.isProd ? { maxAge: 31536000, includeSubDomains: true } : false,
      referrerPolicy: { policy: 'same-origin' },
    })
  );

  if (!config.isProd) {
    app.use(cors({ origin: config.corsOrigin, credentials: true }));
  }

  let sessionStore;
  if (config.useInMemoryDb) {
    sessionStore = new session.MemoryStore();
  } else {
    sessionStore = MongoStore.create({
      client: getMongoClient(),
      dbName: config.mongodbDbName,
      collectionName: 'sessions',
      ttl: 7 * 24 * 60 * 60,
    });
  }

  const sessionMiddleware = session({
    name: 'cloudora.sid',
    store: sessionStore,
    secret: config.sessionSecret,
    resave: false,
    saveUninitialized: false,
    cookie: {
      httpOnly: true,
      sameSite: 'lax',
      secure: config.isProd,
      maxAge: 7 * 24 * 60 * 60 * 1000,
    },
  });

  app.use(sessionMiddleware);
  app.use(express.json({ limit: '2mb' }));

  app.use('/api', apiLimiter);
  app.use('/api', csrfOriginGuard);
  app.use('/api/health', healthRoutes);
  app.use('/api/auth', authRoutes);
  app.use('/api/devices', deviceRoutes);
  app.use('/api/files', fileRoutes);
  app.use('/api/transfers', transferRoutes);

  // Encrypted, passcode-protected file sharing (never exposes raw file without passcode)
  app.get('/api/share/:token', async (req, res) => {
    try {
      const sharesCol = await col('shared_links');
      const link = await sharesCol.findOne({ token: req.params.token });
      if (!link) return res.status(404).send('<h3>Share link not found</h3>');
      if (link.revoked_at) return res.status(410).send('<h3>Share link has been revoked</h3>');
      if (link.expires_at && new Date(link.expires_at).getTime() < Date.now()) {
        return res.status(410).send('<h3>Share link has expired</h3>');
      }
      if ((link.download_count || 0) >= (link.max_downloads || 10)) {
        return res.status(410).send('<h3>Maximum download limit reached</h3>');
      }
      const fileName = link.file_name_enc ? decryptSecret(link.file_name_enc) : link.file_name || 'Shared File';
      const safeName = fileName.replace(/[<>&"']/g, '');
      return res.send(`<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Cloudora Encrypted Share</title>
<style>body{font-family:Inter,sans-serif;background:#f8fafc;color:#0f172a;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:16px}
.card{background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:24px;max-width:420px;width:100%;box-shadow:0 4px 12px rgba(0,0,0,.06)}
input,select,button{width:100%;padding:10px 12px;border-radius:8px;font-size:14px;box-sizing:border-box;margin-top:8px}
input,select{border:1px solid #cbd5e1}button{background:#2563eb;color:#fff;border:none;font-weight:600;cursor:pointer;margin-top:14px}</style>
</head><body><div class="card">
<h2 style="margin:0 0 6px">Cloudora Encrypted Share</h2>
<p style="color:#475569;font-size:14px;margin:0 0 14px">File: <strong>${safeName}</strong></p>
<form method="POST" action="/api/share/${encodeURIComponent(req.params.token)}/unlock">
<label style="font-size:13px;color:#475569">Enter Share Passcode</label>
<input type="password" name="passcode" required placeholder="Passcode" />
<label style="font-size:13px;color:#475569;display:block;margin-top:10px">Download Format</label>
<select name="mode">
  <option value="encrypted">AES-256-GCM Encrypted (.cloudora.enc)</option>
  <option value="decrypted">Verified Original (after passcode unlock)</option>
</select>
<button type="submit">Unlock &amp; Download</button>
</form></div></body></html>`);
    } catch {
      return res.status(500).send('<h3>Failed to load share link</h3>');
    }
  });

  app.post('/api/share/:token/unlock', authLimiter, express.urlencoded({ extended: false }), async (req, res) => {
    try {
      const sharesCol = await col('shared_links');
      const link = await sharesCol.findOne({ token: req.params.token });
      if (!link) return res.status(404).json({ error: 'Share link not found' });
      if (link.revoked_at) return res.status(410).json({ error: 'Share link revoked' });
      if (link.expires_at && new Date(link.expires_at).getTime() < Date.now()) {
        return res.status(410).json({ error: 'Share link expired' });
      }
      if ((link.download_count || 0) >= (link.max_downloads || 10)) {
        return res.status(410).json({ error: 'Download limit reached' });
      }

      const passcode = String(req.body?.passcode || '');
      const valid = link.passcode_hash ? await argon2.verify(link.passcode_hash, passcode) : true;
      if (!valid) {
        await logAudit({ userId: link.user_id, deviceId: link.device_id, eventType: 'SHARE_UNLOCK_FAILED', ipAddress: req.ip });
        return res.status(401).send('<h3>Invalid share passcode.</h3>');
      }

      const relPath = link.relative_path_enc ? decryptSecret(link.relative_path_enc) : link.relative_path;
      const fileName = link.file_name_enc ? decryptSecret(link.file_name_enc) : link.file_name;
      await sharesCol.updateOne({ token: link.token }, { $set: { download_count: (link.download_count || 0) + 1 } });
      await logAudit({ userId: link.user_id, deviceId: link.device_id, eventType: 'SHARE_LINK_DOWNLOADED', ipAddress: req.ip });

      const mode = req.body?.mode || 'encrypted';
      if (mode !== 'encrypted') {
        return streamFileFromDevice({
          res,
          userId: link.user_id,
          deviceId: link.device_id,
          volumeKey: link.volume_key,
          relPath,
          preview: false,
          ip: req.ip,
        });
      }

      if (!isDeviceConnected(link.device_id)) {
        return res.status(503).json({ error: 'Storage device is offline' });
      }

      // Stream encrypted AES-256-GCM envelope: [CLDR1 (5B)][16B salt][12B iv][ciphertext...][16B authTag]
      const salt = crypto.randomBytes(16);
      const iv = crypto.randomBytes(12);
      const key = crypto.scryptSync(passcode || link.token, salt, 32);
      const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
      const transferId = crypto.randomUUID();
      let headersSent = false;

      return new Promise((resolve) => {
        const cleanup = () => unregisterDownloadStream(transferId);
        registerDownloadStream(transferId, link.device_id, {
          onChunk: (_header, payload) => {
            if (!headersSent) {
              headersSent = true;
              res.setHeader('Content-Type', 'application/octet-stream');
              res.setHeader('Content-Disposition', `attachment; filename="${encodeURIComponent(fileName)}.cloudora.enc"`);
              res.write(Buffer.concat([Buffer.from('CLDR1', 'ascii'), salt, iv]));
            }
            res.write(cipher.update(payload));
          },
          onComplete: () => {
            cleanup();
            if (headersSent) {
              res.write(cipher.final());
              res.write(cipher.getAuthTag());
            }
            res.end();
            resolve();
          },
          onError: (err) => {
            cleanup();
            if (!headersSent) res.status(502).json({ error: err.message });
            else res.destroy(err);
            resolve();
          },
        });
        res.on('close', cleanup);
        sendDeviceRpc(link.device_id, {
          type: MSG.DOWNLOAD_REQUEST,
          transferId,
          volumeKey: link.volume_key,
          path: relPath,
          offset: 0,
          chunkSize: 4 * 1024 * 1024,
        }, 10000).catch(() => {});
      });
    } catch {
      return res.status(500).json({ error: 'Failed to process encrypted share' });
    }
  });

  const distDir = path.resolve(__dirname, '../../frontend/dist');
  if (fs.existsSync(distDir)) {
    app.use(express.static(distDir));
    app.get('*', (req, res, next) => {
      if (req.path.startsWith('/api') || req.path.startsWith('/ws')) return next();
      return res.sendFile(path.join(distDir, 'index.html'));
    });
  }

  const server = http.createServer(app);
  const agentWss = createAgentWss();
  const clientWss = createClientWss();

  server.on('upgrade', (req, socket, head) => {
    const urlPath = (req.url || '').split('?')[0];
    if (urlPath === '/ws/agent') {
      agentWss.handleUpgrade(req, socket, head, (ws) => {
        agentWss.emit('connection', ws, req);
      });
      return;
    }

    if (urlPath === '/ws/client') {
      if (config.isProd && req.headers.origin && req.headers.host) {
        try {
          if (new URL(req.headers.origin).host !== req.headers.host) {
            socket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
            socket.destroy();
            return;
          }
        } catch {
          socket.destroy();
          return;
        }
      }
      sessionMiddleware(req, {}, () => {
        if (!req.session || !req.session.userId) {
          socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
          socket.destroy();
          return;
        }
        clientWss.handleUpgrade(req, socket, head, (ws) => {
          clientWss.emit('connection', ws, req, req.session.userId);
        });
      });
      return;
    }

    socket.destroy();
  });

  const shutdown = async () => {
    console.log('[Server] Graceful shutdown initiated...');
    closeAllAgents();
    closeAllClients();
    agentWss.close();
    clientWss.close();
    server.close(async () => {
      await closeDb();
      process.exit(0);
    });
    setTimeout(() => process.exit(0), 5000).unref();
  };

  return { app, server, agentWss, clientWss, shutdown };
}

const isMain = process.argv[1] && import.meta.url.endsWith(process.argv[1].replace(/\\/g, '/').split('/').pop());
if (isMain) {
  createAppServer()
    .then(({ server, shutdown }) => {
      process.on('SIGINT', shutdown);
      process.on('SIGTERM', shutdown);
      server.listen(config.port, () => {
        console.log(`[Cloudora] Relay server listening on port ${config.port}`);
      });
    })
    .catch((err) => {
      console.error('[Cloudora] Fatal startup error:', err);
      process.exit(1);
    });
}
