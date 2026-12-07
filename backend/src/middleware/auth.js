import argon2 from 'argon2';
import { col } from '../db/mongo.js';

export function requireAuth(req, res, next) {
  if (!req.session || !req.session.userId) {
    return res.status(401).json({ error: 'Authentication required' });
  }
  return next();
}

export async function requireAuthOrAgentDevice(req, res, next) {
  if (req.session && req.session.userId) {
    req.authUserId = req.session.userId;
    return next();
  }
  const deviceId = String(req.headers['x-device-id'] || '').trim();
  const deviceToken = String(req.headers['x-device-token'] || '').trim();
  if (!deviceId || !deviceToken) {
    return res.status(401).json({ error: 'Authentication required' });
  }
  try {
    const devicesCol = await col('devices');
    const device = await devicesCol.findOne({ id: deviceId });
    if (!device || !device.token_hash) {
      return res.status(401).json({ error: 'Invalid device credentials' });
    }
    const valid = await argon2.verify(device.token_hash, deviceToken);
    if (!valid) {
      return res.status(401).json({ error: 'Invalid device credentials' });
    }
    req.authUserId = String(device.user_id);
    req.authDeviceId = String(device.id);
    req.agentDevice = { id: String(device.id), userId: String(device.user_id) };
    return next();
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Device auth failed' });
  }
}

export function requireRole(...roles) {
  return (req, res, next) => {
    if (!req.session || !req.session.userId) {
      return res.status(401).json({ error: 'Authentication required' });
    }
    if (!roles.includes(req.session.userRole)) {
      return res.status(403).json({ error: 'Insufficient permissions' });
    }
    return next();
  };
}
