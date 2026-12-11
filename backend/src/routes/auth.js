import crypto from 'crypto';
import argon2 from 'argon2';
import { Router } from 'express';
import { col } from '../db/mongo.js';
import { authLimiter } from '../middleware/rateLimit.js';
import { requireAuth } from '../middleware/auth.js';
import { logAudit } from '../utils/audit.js';
import { decryptSecret, encryptSecret } from '../utils/cryptoBox.js';
import { buildOtpAuthUri, generateTotpSecret, verifyTotp } from '../utils/totp.js';
import { createClientTicket } from '../ws/clientHub.js';

const router = Router();
const MAX_FAILED_ATTEMPTS = 5;
const LOCKOUT_MS = 15 * 60 * 1000; // 15 minutes

router.post('/ws-ticket', requireAuth, async (req, res) => {
  try {
    const ticket = await createClientTicket(req.session.userId);
    return res.json({ ticket, expiresIn: 60 });
  } catch (err) {
    console.error('[Auth] WebSocket ticket creation error:', err);
    return res.status(503).json({ error: 'Unable to create WebSocket ticket' });
  }
});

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
      totp_enabled: false,
      totp_secret_enc: null,
      failed_login_attempts: 0,
      locked_until: null,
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
      user: { id: userId, email: normalizedEmail, displayName: safeName, role, totpEnabled: false },
    });
  } catch (err) {
    console.error('[Auth] register error:', err);
    return res.status(500).json({ error: 'Registration failed' });
  }
});

router.post('/login', authLimiter, async (req, res) => {
  try {
    const { email, password, totpCode } = req.body || {};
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

    if (user.locked_until && new Date(user.locked_until).getTime() > Date.now()) {
      const minsLeft = Math.ceil((new Date(user.locked_until).getTime() - Date.now()) / 60000);
      return res.status(423).json({
        error: `Account temporarily locked due to repeated failed attempts. Try again in ${minsLeft} minute(s).`,
      });
    }

    const valid = await argon2.verify(user.password_hash, password);
    if (!valid) {
      const nextAttempts = (user.failed_login_attempts || 0) + 1;
      const shouldLock = nextAttempts >= MAX_FAILED_ATTEMPTS;
      await users.updateOne(
        { id: user.id },
        {
          $set: {
            failed_login_attempts: shouldLock ? 0 : nextAttempts,
            locked_until: shouldLock ? new Date(Date.now() + LOCKOUT_MS) : null,
          },
        }
      );
      await logAudit({
        userId: user.id,
        eventType: shouldLock ? 'ACCOUNT_LOCKED' : 'LOGIN_FAILED',
        ipAddress: req.ip,
        details: { email: normalizedEmail, attempts: nextAttempts },
      });
      return res.status(shouldLock ? 423 : 401).json({
        error: shouldLock
          ? 'Too many failed logins. Account locked for 15 minutes.'
          : 'Invalid email or password',
      });
    }

    // Layer 3: Verify TOTP 2FA if enabled
    if (user.totp_enabled && user.totp_secret_enc) {
      if (!totpCode) {
        return res.status(401).json({
          requires2fa: true,
          error: 'Two-factor authentication code required',
        });
      }
      let secret;
      try {
        secret = decryptSecret(user.totp_secret_enc);
      } catch {
        await logAudit({
          userId: user.id,
          eventType: 'LOGIN_2FA_SECRET_UNREADABLE',
          ipAddress: req.ip,
        });
        return res.status(409).json({
          error:
            'Stored 2FA secret cannot be decrypted because SESSION_SECRET changed. Restore the original SESSION_SECRET or set PREVIOUS_SESSION_SECRET in .env.',
        });
      }
      if (!verifyTotp(secret, totpCode)) {
        await logAudit({
          userId: user.id,
          eventType: 'LOGIN_2FA_FAILED',
          ipAddress: req.ip,
        });
        return res.status(401).json({
          requires2fa: true,
          error: 'Invalid 2FA authenticator code',
        });
      }
    }

    // Reset failed attempts on successful login
    if (user.failed_login_attempts > 0 || user.locked_until) {
      await users.updateOne(
        { id: user.id },
        { $set: { failed_login_attempts: 0, locked_until: null } }
      );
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
        details: { totpUsed: Boolean(user.totp_enabled) },
      });

      return res.json({
        user: {
          id: user.id,
          email: user.email,
          displayName: user.display_name,
          role: user.role,
          totpEnabled: Boolean(user.totp_enabled),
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

// Invalidate all active sessions for this user across all browsers/devices
router.post('/logout-all', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const sessionsCol = await col('sessions');
    await sessionsCol.deleteMany({ session: { $regex: userId } }).catch(() => {});
    await logAudit({ userId, eventType: 'ALL_SESSIONS_REVOKED', ipAddress: req.ip });
    req.session.destroy(() => {
      res.clearCookie('cloudora.sid');
      res.json({ ok: true });
    });
  } catch {
    res.status(500).json({ error: 'Failed to revoke sessions' });
  }
});

router.get('/me', async (req, res) => {
  if (!req.session || !req.session.userId) {
    return res.status(401).json({ error: 'Not authenticated' });
  }
  const users = await col('users');
  const user = await users.findOne({ id: req.session.userId });
  return res.json({
    user: {
      id: req.session.userId,
      email: req.session.userEmail,
      displayName: req.session.displayName,
      role: req.session.userRole,
      totpEnabled: Boolean(user?.totp_enabled),
    },
  });
});

// 2FA Setup
router.post('/2fa/setup', requireAuth, async (req, res) => {
  try {
    const secret = generateTotpSecret();
    const users = await col('users');
    await users.updateOne(
      { id: req.session.userId },
      { $set: { totp_pending_secret_enc: encryptSecret(secret) } }
    );
    const otpauthUri = buildOtpAuthUri(req.session.userEmail, secret, 'Cloudora');
    return res.json({ secret, otpauthUri });
  } catch {
    return res.status(500).json({ error: 'Failed to initialize 2FA setup' });
  }
});

router.post('/2fa/verify', requireAuth, async (req, res) => {
  try {
    const { code } = req.body || {};
    const users = await col('users');
    const user = await users.findOne({ id: req.session.userId });
    if (!user?.totp_pending_secret_enc) {
      return res.status(400).json({ error: 'No pending 2FA setup found' });
    }
    const secret = decryptSecret(user.totp_pending_secret_enc);
    if (!verifyTotp(secret, code)) {
      return res.status(400).json({ error: 'Invalid 6-digit authenticator code' });
    }
    await users.updateOne(
      { id: req.session.userId },
      {
        $set: {
          totp_enabled: true,
          totp_secret_enc: user.totp_pending_secret_enc,
          totp_pending_secret_enc: null,
        },
      }
    );
    await logAudit({ userId: req.session.userId, eventType: '2FA_ENABLED', ipAddress: req.ip });
    return res.json({ ok: true, totpEnabled: true });
  } catch {
    return res.status(500).json({ error: 'Failed to enable 2FA' });
  }
});

router.post('/2fa/disable', requireAuth, async (req, res) => {
  try {
    const { password, code } = req.body || {};
    const users = await col('users');
    const user = await users.findOne({ id: req.session.userId });
    if (!user) return res.status(404).json({ error: 'User not found' });

    const passOk = await argon2.verify(user.password_hash, String(password || ''));
    if (!passOk) return res.status(401).json({ error: 'Invalid password' });

    if (user.totp_enabled && user.totp_secret_enc) {
      let secret;
      try {
        secret = decryptSecret(user.totp_secret_enc);
      } catch {
        await logAudit({
          userId: user.id,
          eventType: 'LOGIN_2FA_SECRET_UNREADABLE',
          ipAddress: req.ip,
        });
        return res.status(409).json({
          error:
            'Stored 2FA secret cannot be decrypted because SESSION_SECRET changed. Restore the original SESSION_SECRET or set PREVIOUS_SESSION_SECRET in .env.',
        });
      }
      if (!verifyTotp(secret, code)) {
        return res.status(401).json({ error: 'Invalid 2FA code' });
      }
    }

    await users.updateOne(
      { id: req.session.userId },
      { $set: { totp_enabled: false, totp_secret_enc: null } }
    );
    await logAudit({ userId: req.session.userId, eventType: '2FA_DISABLED', ipAddress: req.ip });
    return res.json({ ok: true, totpEnabled: false });
  } catch {
    return res.status(500).json({ error: 'Failed to disable 2FA' });
  }
});

// Recent security audit logs for the authenticated owner
router.get('/audit-logs', requireAuth, async (req, res) => {
  try {
    const auditCol = await col('audit_logs');
    const logs = await auditCol
      .find({ user_id: req.session.userId })
      .sort({ created_at: -1 })
      .limit(25)
      .toArray();
    return res.json({ logs });
  } catch {
    return res.status(500).json({ error: 'Failed to load audit logs' });
  }
});

export default router;
