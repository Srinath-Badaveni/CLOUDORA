import fs from 'fs';
import path from 'path';
import { AGENT_ROOT, CREDENTIALS_PATH } from '../src/config.js';

function parseArgs(argv) {
  const args = {};
  for (let i = 2; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg.startsWith('--')) {
      const key = arg.slice(2);
      const val = argv[i + 1] && !argv[i + 1].startsWith('--') ? argv[++i] : 'true';
      args[key] = val;
    }
  }
  return args;
}

async function main() {
  const args = parseArgs(process.argv);
  const serverUrl = (args.server || process.env.SERVER_URL || '').replace(/\/+$/, '');
  const code = (args.code || '').trim().toUpperCase();
  const deviceName = args.name || process.env.DEVICE_NAME || 'Redmi 9 Power';

  if (!serverUrl || !code) {
    console.error('Usage: node scripts/pair-device.js --server <https://your-app.onrender.com> --code <PC-XXXX-YYYY> [--name "Redmi 9 Power"]');
    process.exit(1);
  }

  console.log(`[Pair] Pairing with ${serverUrl} using code ${code}...`);
  const res = await fetch(`${serverUrl}/api/devices/complete-pairing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, deviceName }),
  });

  const data = await res.json();
  if (!res.ok) {
    console.error(`[Pair] Failed (${res.status}): ${data.error || 'Unknown error'}`);
    process.exit(1);
  }

  const creds = {
    serverUrl,
    deviceId: data.deviceId,
    deviceToken: data.deviceToken,
    deviceName: data.deviceName,
    pairedAt: new Date().toISOString(),
  };

  fs.writeFileSync(CREDENTIALS_PATH, JSON.stringify(creds, null, 2), { mode: 0o600 });

  const envPath = path.join(AGENT_ROOT, '.env');
  if (!fs.existsSync(envPath)) {
    fs.writeFileSync(envPath, `SERVER_URL=${serverUrl}\nDEVICE_NAME=${data.deviceName}\n`, { mode: 0o600 });
  }

  console.log(`[Pair] Success! Device ID: ${data.deviceId}`);
  console.log(`[Pair] Credentials saved to ${CREDENTIALS_PATH}`);
  console.log('[Pair] Start the agent with: npm start');
}

main().catch((err) => {
  console.error('[Pair] Error:', err.message);
  process.exit(1);
});
