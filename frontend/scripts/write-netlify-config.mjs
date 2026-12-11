import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const apiUrl = new URL(
  process.env.VITE_API_BASE_URL ||
    process.env.API_BASE_URL ||
    process.env.RENDER_API_URL ||
    'https://cloudora.onrender.com'
);
if (apiUrl.protocol !== 'https:' || apiUrl.pathname !== '/' || apiUrl.search || apiUrl.hash) {
  throw new Error('API_BASE_URL must be an HTTPS origin without a path, query, or fragment');
}

const distDir = resolve('dist');
await mkdir(distDir, { recursive: true });
await writeFile(
  resolve(distDir, '_redirects'),
  `/api/* ${apiUrl.origin}/api/:splat 200\n/* /index.html 200\n`,
  'utf8'
);
await writeFile(
  resolve(distDir, '_headers'),
  '/*.html\n  Cache-Control: no-cache\n/assets/*\n  Cache-Control: public, max-age=31536000, immutable\n',
  'utf8'
);
