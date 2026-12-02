import { WebSocketServer } from 'ws';

// Map<userId, Set<WebSocket>>
const userClients = new Map();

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
