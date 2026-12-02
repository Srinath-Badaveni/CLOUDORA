#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

echo "=== PocketCloud Redmi Storage Agent — Termux Setup ==="

pkg update -y
pkg install -y nodejs-lts termux-api

if [ ! -d "$HOME/storage/shared" ]; then
  echo "[*] Requesting Android shared storage permission..."
  termux-setup-storage || true
  sleep 2
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
AGENT_DIR="$(dirname "$SCRIPT_DIR")"

cd "$AGENT_DIR"
npm install --omit=dev

if [ ! -f "$AGENT_DIR/.env" ]; then
  cp "$AGENT_DIR/.env.example" "$AGENT_DIR/.env"
  echo "[*] Created .env from .env.example"
fi

mkdir -p "$HOME/.termux/boot"
cp "$SCRIPT_DIR/termux-boot-start.sh" "$HOME/.termux/boot/pocketcloud-agent.sh"
chmod +x "$HOME/.termux/boot/pocketcloud-agent.sh"

echo ""
echo "[✓] Installation complete!"
echo "Next steps:"
echo "  1. Create a pairing code in your PocketCloud web dashboard."
echo "  2. Run: npm run pair -- --server https://YOUR-RENDER-URL --code PC-XXXX-YYYY"
echo "  3. Start agent: npm start"
