#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKUP_DIR="${1:-$HOME/MotoSync}"
PORT="${2:-8765}"
API_KEY="${3:-}"

mkdir -p "$BACKUP_DIR"

SERVICE_FILE="/etc/systemd/system/motosync.service"
EXEC_CMD="/usr/bin/python3 ${SCRIPT_DIR}/motosync_server.py --host 0.0.0.0 --port ${PORT} --dir ${BACKUP_DIR}"
if [[ -n "$API_KEY" ]]; then
  EXEC_CMD="${EXEC_CMD} --key ${API_KEY}"
fi

sudo tee "$SERVICE_FILE" > /dev/null <<EOF
[Unit]
Description=MotoSync Local Backup Server
After=network-online.target tailscaled.service
Wants=network-online.target

[Service]
Type=simple
User=${USER}
WorkingDirectory=${SCRIPT_DIR}
ExecStart=${EXEC_CMD}
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl enable --now motosync.service
sudo systemctl status motosync.service --no-pager
echo "MotoSync instalado y corriendo en puerto ${PORT} -> ${BACKUP_DIR}"
