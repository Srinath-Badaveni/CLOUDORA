#!/data/data/com.termux/files/usr/bin/bash
# Termux:Boot auto-start script for PocketCloud Redmi Storage Agent
# Copy to ~/.termux/boot/pocketcloud-agent.sh and chmod +x

termux-wake-lock 2>/dev/null || true

AGENT_DIR="${HOME}/pocketcloud/android-storage-agent"
[ -d "$AGENT_DIR" ] || AGENT_DIR="$(cd "$(dirname "$0")/.." && pwd)"

LOG_FILE="${AGENT_DIR}/agent.log"
PID_FILE="${AGENT_DIR}/.agent.pid"

# Wait briefly for Wi-Fi after phone reboot
sleep 10

if [ -f "$PID_FILE" ]; then
  OLD_PID=$(cat "$PID_FILE" 2>/dev/null || true)
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    exit 0
  fi
  rm -f "$PID_FILE"
fi

cd "$AGENT_DIR"
nohup node src/index.js >> "$LOG_FILE" 2>&1 &
