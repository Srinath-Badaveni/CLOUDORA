import crypto from 'crypto';
import argon2 from 'argon2';
import { Router } from 'express';
import { col } from '../db/mongo.js';
import { authLimiter } from '../middleware/rateLimit.js';
import { requireAuth } from '../middleware/auth.js';
import { logAudit } from '../utils/audit.js';

const router = Router();

router.get('/setup-status', async (_req, res) => {
  try {
    const users = await col('users');
    const count = await users.countDocuments({});
    res.json({ initialized: count > 0 });
  } catch (err) {
    console.error('[Auth] setup-status error:', err);
    res.status(500).json({ error: 'Internal server error' });
  }
});

router.post('/register', authLimiter, async (req, res) => {
  try {
    const { email, password, displayName } = req.body || {};
    if (!email || typeof email !== 'string' || !email.includes('@')) {
      return res.status(400).json({ error: 'Valid email is required' });
    }
    if (!password || typeof password !== 'string' || password.length < 10) {
      return res.status(400).json({ error: 'Password must be at least 10 characters' });
    }

    const users = await col('users');
    const existingCount = await users.countDocuments({});
    const isFirstUser = existingCount === 0;

    if (!isFirstUser && req.session?.userRole !== 'owner') {
      return res.status(403).json({ error: 'Registration is closed. Contact the Cloudora owner.' });
    }

    const normalizedEmail = email.trim().toLowerCase();
    const dup = await users.findOne({ email: normalizedEmail });
    if (dup) {
      return res.status(409).json({ error: 'An account with this email already exists' });
    }

    const passwordHash = await argon2.hash(password, {
      type: argon2.argon2id,
      memoryCost: 19456,
      timeCost: 2,
      parallelism: 1,
    });

    const userId = crypto.randomUUID();
    const role = isFirstUser ? 'owner' : 'user';
    const safeName = (displayName && typeof displayName === 'string' ? displayName.trim() : '') || normalizedEmail.split('@')[0];

    await users.insertOne({
      id: userId,
      email: normalizedEmail,
      display_name: safeName,
      password_hash: passwordHash,
      role,
      created_at: new Date(),
    });

    req.session.userId = userId;
    req.session.userRole = role;
    req.session.userEmail = normalizedEmail;
    req.session.displayName = safeName;

    await logAudit({
      userId,
      eventType: 'USER_REGISTERED',
      ipAddress: req.ip,
      details: { email: normalizedEmail, role },
    });

    return res.status(201).json({
      user: { id: userId, email: normalizedEmail, displayName: safeName, role },
    });
  } catch (err) {
    console.error('[Auth] register error:', err);
    return res.status(500).json({ error: 'Registration failed' });
  }
});

router.post('/login', authLimiter, async (req, res) => {
  try {
    const { email, password } = req.body || {};
    if (!email || !password || typeof email !== 'string' || typeof password !== 'string') {
      return res.status(400).json({ error: 'Email and password are required' });
    }

    const normalizedEmail = email.trim().toLowerCase();
    const users = await col('users');
    const user = await users.findOne({ email: normalizedEmail });

    if (!user) {
      await logAudit({
        eventType: 'LOGIN_FAILED',
        ipAddress: req.ip,
        details: { email: normalizedEmail, reason: 'user_not_found' },
      });
      return res.status(401).json({ error: 'Invalid email or password' });
    }

    const valid = await argon2.verify(user.password_hash, password);
    if (!valid) {
      await logAudit({
        userId: user.id,
        eventType: 'LOGIN_FAILED',
        ipAddress: req.ip,
        details: { email: normalizedEmail, reason: 'invalid_password' },
      });
      return res.status(401).json({ error: 'Invalid email or password' });
    }

    req.session.regenerate((err) => {
      if (err) {
        console.error('[Auth] session regenerate error:', err);
        return res.status(500).json({ error: 'Session error' });
      }
      req.session.userId = user.id;
      req.session.userRole = user.role;
      req.session.userEmail = user.email;
      req.session.displayName = user.display_name;

      logAudit({
        userId: user.id,
        eventType: 'USER_LOGIN',
        ipAddress: req.ip,
      });

      return res.json({
        user: {
          id: user.id,
          email: user.email,
          displayName: user.display_name,
          role: user.role,
        },
      });
    });
  } catch (err) {
    console.error('[Auth] login error:', err);
    return res.status(500).json({ error: 'Login failed' });
  }
});

router.post('/logout', requireAuth, (req, res) => {
  const userId = req.session.userId;
  req.session.destroy((err) => {
    if (err) {
      return res.status(500).json({ error: 'Logout failed' });
    }
    res.clearCookie('cloudora.sid');
    logAudit({ userId, eventType: 'USER_LOGOUT', ipAddress: req.ip });
    return res.json({ ok: true });
  });
});

router.get('/me', (req, res) => {
  if (!req.session || !req.session.userId) {
    return res.status(401).json({ error: 'Not authenticated' });
  }
  return res.json({
    user: {
      id: req.session.userId,
      email: req.session.userEmail,
      displayName: req.session.displayName,
      role: req.session.userRole,
    },
  });
});

export default router;
