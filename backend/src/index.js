import MongoStore from 'connect-mongo';
import cors from 'cors';
import express from 'express';
import session from 'express-session';
import fs from 'fs';
import helmet from 'helmet';
import http from 'http';
import path from 'path';
import { fileURLToPath } from 'url';
import { config } from './config.js';
import { closeDb, col, getMongoClient, initSchema } from './db/mongo.js';
import { apiLimiter } from './middleware/rateLimit.js';
import authRoutes from './routes/auth.js';
import deviceRoutes from './routes/devices.js';
import fileRoutes from './routes/files.js';
import healthRoutes from './routes/health.js';
import transferRoutes, { streamFileFromDevice } from './routes/transfers.js';
import { closeAllAgents, createAgentWss } from './ws/agentHub.js';
import { closeAllClients, createClientWss } from './ws/clientHub.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export async function createAppServer() {
  await initSchema();

  const app = express();
  app.set('trust proxy', config.trustProxy);

  app.use(helmet({ contentSecurityPolicy: false }));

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
  app.use('/api/health', healthRoutes);
  app.use('/api/auth', authRoutes);
  app.use('/api/devices', deviceRoutes);
  app.use('/api/files', fileRoutes);
  app.use('/api/transfers', transferRoutes);

  app.get('/api/share/:token', async (req, res) => {
    try {
      const sharesCol = await col('shared_links');
      const link = await sharesCol.findOne({ token: req.params.token });
      if (!link) return res.status(404).json({ error: 'Share link not found' });
      if (link.revoked_at) return res.status(410).json({ error: 'Share link has been revoked' });
      if (link.expires_at && new Date(link.expires_at).getTime() < Date.now()) {
        return res.status(410).json({ error: 'Share link has expired' });
      }
      return streamFileFromDevice({
        res,
        userId: link.user_id,
        deviceId: link.device_id,
        volumeKey: link.volume_key,
        relPath: link.relative_path,
        preview: false,
        ip: req.ip,
      });
    } catch {
      return res.status(500).json({ error: 'Failed to process share link' });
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
