import rateLimit from 'express-rate-limit';

export const authLimiter = rateLimit({
  windowMs: 15 * 60 * 1000,
  max: 30,
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Too many authentication attempts, please try again later.' },
});

export const apiLimiter = rateLimit({
  windowMs: 1 * 60 * 1000,
  max: 120,
  skip: (req) => Boolean(req.headers['x-device-id'] && req.headers['x-device-token']),
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Rate limit exceeded, please slow down.' },
});

export const agentSyncLimiter = rateLimit({
  windowMs: 1 * 60 * 1000,
  max: 600,
  keyGenerator: (req) => String(req.headers['x-device-id'] || req.ip || 'agent'),
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Agent sync rate limit exceeded, please slow down.' },
});

export const pairingLimiter = rateLimit({
  windowMs: 10 * 60 * 1000,
  max: 20,
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Too many pairing requests, please wait a few minutes.' },
});
