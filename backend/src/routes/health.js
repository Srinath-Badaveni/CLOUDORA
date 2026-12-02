import { Router } from 'express';
import { pingDb } from '../db/mongo.js';
import { getConnectedDeviceCount } from '../ws/agentHub.js';

const router = Router();

router.get('/', async (_req, res) => {
  try {
    await pingDb();
    res.json({
      status: 'ok',
      service: 'cloudora-relay',
      database: 'mongodb',
      timestamp: new Date().toISOString(),
      connectedDevices: getConnectedDeviceCount(),
    });
  } catch {
    res.status(503).json({
      status: 'degraded',
      error: 'Database unavailable',
    });
  }
});

export default router;
