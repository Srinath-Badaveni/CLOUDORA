import { WebSocketServer } from 'ws';
import crypto from 'crypto';
import { col } from '../db/mongo.js';

// Map<userId, Set<WebSocket>>
const userClients = new Map();
const CLIENT_TICKET_TTL_MS = 60_000;

export async function createClientTicket(userId) {
  const ticket = crypto.randomBytes(32).toString('base64url');
  const tickets = await col('client_ws_tickets');
  await tickets.insertOne({
    _id: crypto.createHash('sha256').update(ticket).digest('hex'),
    user_id: String(userId),
    expires_at: new Date(Date.now() + CLIENT_TICKET_TTL_MS),
  });
  return ticket;
}

export async function consumeClientTicket(ticket) {
  if (!ticket) return null;
  const tickets = await col('client_ws_tickets');
  const entry = await tickets.findOneAndDelete({
    _id: crypto.createHash('sha256').update(String(ticket)).digest('hex'),
    expires_at: { $gt: new Date() },
  });
  return entry?.user_id || null;
}

export function createClientWss() {
  const wss = new WebSocketServer({ noServer: true });

  wss.on('connection', (ws, req, userId) => {
    if (!userClients.has(userId)) {
      userClients.set(userId, new Set());
    }
    userClients.get(userId).add(ws);

    ws.isAlive = true;
    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('close', () => {
      const set = userClients.get(userId);
      if (set) {
        set.delete(ws);
        if (set.size === 0) userClients.delete(userId);
      }
    });

    ws.on('error', () => {
      ws.terminate();
    });
  });

  const pingInterval = setInterval(() => {
    for (const set of userClients.values()) {
      for (const ws of set) {
        if (ws.isAlive === false) {
          ws.terminate();
          continue;
        }
        ws.isAlive = false;
        ws.ping();
      }
    }
  }, 30000);

  wss.on('close', () => clearInterval(pingInterval));
  return wss;
}

export function broadcastToUser(userId, payload) {
  const set = userClients.get(userId);
  if (!set || set.size === 0) return;
  const serialized = JSON.stringify(payload);
  for (const ws of set) {
    if (ws.readyState === 1) {
      ws.send(serialized);
    }
  }
}

export function closeAllClients() {
  for (const set of userClients.values()) {
    for (const ws of set) {
      ws.close(1001, 'Server shutting down');
    }
  }
  userClients.clear();
}
