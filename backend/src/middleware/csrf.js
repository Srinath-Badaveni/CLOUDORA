import { config } from '../config.js';

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

export function isAllowedFrontendOrigin(origin) {
  const norm = String(origin || '').trim().replace(/\/+$/, '');
  const corsNorm = String(config.corsOrigin || '').trim().replace(/\/+$/, '');
  return config.frontendOrigins.some((o) => o.replace(/\/+$/, '') === norm) || (Boolean(corsNorm) && norm === corsNorm);
}

export function csrfOriginGuard(req, res, next) {
  if (SAFE_METHODS.has(req.method)) return next();

  // Pairing completion is called by the Redmi agent (non-browser HTTP client) with a one-time code
  if (req.path === '/devices/complete-pairing') return next();

  const origin = req.headers.origin;
  const host = req.headers.host;

  // Non-browser API clients without Origin header are allowed only if not cross-site;
  // browsers always send Origin on cross-origin POST/DELETE/PATCH.
  if (origin && host) {
    try {
      const originHost = new URL(origin).host;
      if (
        originHost !== host &&
        process.env.NODE_ENV === 'production' &&
        !isAllowedFrontendOrigin(origin)
      ) {
        return res.status(403).json({ error: 'Cross-site request blocked (CSRF protection)' });
      }
    } catch {
      return res.status(403).json({ error: 'Invalid Origin header' });
    }
  }
  return next();
}
