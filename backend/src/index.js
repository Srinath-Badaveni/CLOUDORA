import argon2 from 'argon2';
import compression from 'compression';
import MongoStore from 'connect-mongo';
import cors from 'cors';
import crypto from 'crypto';
import express from 'express';
import session from 'express-session';
import helmet from 'helmet';
import http from 'http';
import { config } from './config.js';
import { closeDb, col, getMongoClient, initSchema } from './db/mongo.js';
import { csrfOriginGuard, isAllowedFrontendOrigin } from './middleware/csrf.js';
import { agentSyncLimiter, apiLimiter, authLimiter } from './middleware/rateLimit.js';
import authRoutes from './routes/auth.js';
import cloudRoutes from './routes/cloud.js';
import deliveryRoutes from './routes/delivery.js';
import deviceRoutes from './routes/devices.js';
import encryptionRoutes from './routes/encryption.js';
import { runDeliveryCleanup } from './services/deliveryCleanup.js';
import { pruneUntouchedAgentRetrieveCache } from './services/storage/StorageProviderRouter.js';
import fileRoutes from './routes/files.js';
import healthRoutes from './routes/health.js';
import keyRoutes from './routes/keys.js';
import photosRoutes from './routes/photos.js';
import intelligenceRoutes from './routes/intelligence.js';
import timelineV1Routes from './modules/timeline/timelineRouter.js';
import capsuleV1Routes from './modules/capsule/capsuleRouter.js';
import agentV1Routes from './modules/agent/agentRouter.js';
import automationV1Routes from './modules/automation/automationRouter.js';
import transferRoutes, { streamFileFromDevice, streamFromAnyCloudCache } from './routes/transfers.js';
import { runGlobalIntelligenceSweep } from './services/intelligence/scheduler.js';
import { logAudit } from './utils/audit.js';
import { closeAllAgents, createAgentWss, getDevicePresence, isDeviceConnected } from './ws/agentHub.js';
import { closeAllClients, consumeClientTicket, createClientWss } from './ws/clientHub.js';

export async function createAppServer() {
  await initSchema();

  const app = express();
  app.set('trust proxy', config.trustProxy);
  app.use(compression());

  const storageOrigins = new Set([
    'https://fly.storage.tigris.dev',
    'https://s3.dbbyte.com',
    'https://s3.filebase.io',
    'https://*.backblazeb2.com',
    'https://www.googleapis.com',
    'https://oauth2.googleapis.com',
    'https://*.googleapis.com',
    'https://*.googleusercontent.com',
  ]);
  for (const ep of [
    config.b2?.endpoint,
    config.tigris?.endpoint,
    config.dbbyte?.endpoint,
    config.filebase?.endpoint,
  ]) {
    if (!ep) continue;
    try {
      storageOrigins.add(new URL(ep.startsWith('http') ? ep : `https://${ep}`).origin);
    } catch {
      // ignore malformed endpoint
    }
  }

  app.use(
    helmet({
      contentSecurityPolicy: {
        directives: {
          defaultSrc: ["'self'"],
          scriptSrc: ["'self'", "'wasm-unsafe-eval'"],
          styleSrc: ["'self'", "'unsafe-inline'"],
          imgSrc: ["'self'", 'data:', 'blob:'],
          mediaSrc: ["'self'", 'blob:'],
          connectSrc: ["'self'", 'ws:', 'wss:', ...storageOrigins],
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
  app.use('/api/files/e2ee/batch', agentSyncLimiter);
  app.use('/api/files/thumbnail', agentSyncLimiter);
  app.use('/api', csrfOriginGuard);
  app.use('/api/health', healthRoutes);
  app.use('/api/auth', authRoutes);
  app.use('/api/cloud', cloudRoutes);
  app.use('/api/devices', deviceRoutes);
  app.use('/api/delivery', deliveryRoutes);
  app.use('/api/encryption', encryptionRoutes);
  app.use('/api/keys', keyRoutes);
  app.use('/api/files', fileRoutes);
  app.use('/api/photos', photosRoutes);
  app.use('/api/intelligence', intelligenceRoutes);
  app.use('/api/v1/timeline', timelineV1Routes);
  app.use('/api/v1/capsules', capsuleV1Routes);
  app.use('/api/v1/agent', agentV1Routes);
  app.use('/api/v1/automations', automationV1Routes);
  app.use('/api/transfers', transferRoutes);

  // Zero-knowledge E2EE share endpoints: server NEVER decrypts filenames or file contents
  app.get('/api/share/:token', (req, res) => {
    return res.redirect(302, `/#/share/${encodeURIComponent(req.params.token)}`);
  });

  app.get('/api/share/:token/info', async (req, res) => {
    try {
      const sharesCol = await col('shared_links');
      const link = await sharesCol.findOne({ token: req.params.token });
      if (!link) return res.status(404).json({ error: 'Share link not found' });
      if (link.revoked_at) return res.status(410).json({ error: 'Share link has been revoked' });
      if (link.expires_at && new Date(link.expires_at).getTime() < Date.now()) {
        return res.status(410).json({ error: 'Share link has expired' });
      }
      if ((link.download_count || 0) >= (link.max_downloads || 10)) {
        return res.status(410).json({ error: 'Maximum download limit reached' });
      }
      return res.json({
        token: link.token,
        kdfSalt: link.kdf_salt || null,
        requiresPasscode: Boolean(link.kdf_salt),
        wrappedShareFek: link.wrapped_share_fek,
        encryptedShareMeta: link.encrypted_share_meta,
        encryptionVersion: link.encryption_version || 'e2ee-v1',
        downloadCount: link.download_count || 0,
        maxDownloads: link.max_downloads || 10,
        expiresAt: link.expires_at,
      });
    } catch {
      return res.status(500).json({ error: 'Failed to load share metadata' });
    }
  });

  app.post('/api/share/:token/ciphertext', authLimiter, async (req, res) => {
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

      const provided = String(req.body?.authVerifier || '');
      const expected = String(link.auth_verifier || '');
      const a = Buffer.from(provided, 'utf8');
      const b = Buffer.from(expected, 'utf8');
      if (a.length === 0 || a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
        await logAudit({
          userId: link.user_id,
          deviceId: link.device_id,
          eventType: 'E2EE_SHARE_AUTH_FAILED',
          ipAddress: req.ip,
        });
        return res.status(401).json({ error: 'Invalid share credentials' });
      }

      await sharesCol.updateOne({ token: link.token }, { $set: { download_count: (link.download_count || 0) + 1 } });
      await logAudit({
        userId: link.user_id,
        deviceId: link.device_id,
        eventType: 'E2EE_SHARE_CIPHERTEXT_DOWNLOADED',
        ipAddress: req.ip,
        details: { fileId: link.file_id },
      });

      const servedFromCloud = await streamFromAnyCloudCache({
        res,
        userId: link.user_id,
        deviceId: link.device_id,
        volumeKey: link.volume_key,
        fileId: link.file_id,
      });
      if (servedFromCloud) return;

      const sharePresence = getDevicePresence(link.device_id);
      if (!sharePresence.connected) {
        return res.status(503).json({
          error: sharePresence.reason || 'Storage device is offline',
          code: sharePresence.code,
        });
      }

      const storagePath = link.storage_path || `.cloudora-vault/${link.file_id}.clde`;
      return streamFileFromDevice({
        res,
        userId: link.user_id,
        deviceId: link.device_id,
        volumeKey: link.volume_key,
        relPath: storagePath,
        fileId: link.file_id,
        e2eeMeta: {
          fileId: link.file_id,
          wrappedFek: link.wrapped_share_fek,
          streamHeader: '',
          keyVersion: 1,
        },
        ip: req.ip,
      });
    } catch {
      return res.status(500).json({ error: 'Failed to stream encrypted share' });
    }
  });

  const server = http.createServer(app);
  const agentWss = createAgentWss();
  const clientWss = createClientWss();

  server.on('upgrade', async (req, socket, head) => {
    try {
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
            if (
              new URL(req.headers.origin).host !== req.headers.host &&
              !isAllowedFrontendOrigin(req.headers.origin)
            ) {
              socket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
              socket.destroy();
              return;
            }
          } catch {
            socket.destroy();
            return;
          }
        }
        const ticket = new URL(req.url || '/', 'http://localhost').searchParams.get('ticket');
        if (ticket) {
          const ticketUserId = await consumeClientTicket(ticket);
          if (!ticketUserId) {
            socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
            socket.destroy();
            return;
          }
          clientWss.handleUpgrade(req, socket, head, (ws) => {
            clientWss.emit('connection', ws, req, ticketUserId);
          });
          return;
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
    } catch (err) {
      console.error('[WebSocket] Upgrade authentication failed:', err);
      socket.destroy();
    }
  });

  const cleanupTimer = setInterval(() => {
    runDeliveryCleanup().catch(() => {});
  }, 15 * 60 * 1000);
  if (typeof cleanupTimer.unref === 'function') cleanupTimer.unref();

  const retrievePruneTimer = setInterval(() => {
    pruneUntouchedAgentRetrieveCache().catch(() => {});
  }, 6 * 60 * 60 * 1000);
  if (typeof retrievePruneTimer.unref === 'function') retrievePruneTimer.unref();

  const intelligenceTimer = setInterval(() => {
    runGlobalIntelligenceSweep().catch(() => {});
  }, 15 * 60 * 1000);
  if (typeof intelligenceTimer.unref === 'function') intelligenceTimer.unref();

  const shutdown = async () => {
    console.log('[Server] Graceful shutdown initiated...');
    clearInterval(cleanupTimer);
    clearInterval(retrievePruneTimer);
    clearInterval(intelligenceTimer);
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
