#!/usr/bin/env bash
# Install (or update) the watch sync service on the laptop, as a systemd user service.
#   ./install.sh          write ~/.config/systemd/user/cmfwatch.service, enable and (re)start it
#   ./install.sh remove   stop and remove the service (the outbox and auth key stay)
# Pair the watch first: uv run cmfwatch.py pair
# The phone's addresses come from EXO_PHONES in ~/.srv/http/.env (the start page's
# folder; CMF_ENV=<file> to use another), read on every push: no reinstall needed.
set -euo pipefail
DIR=$(cd "$(dirname "$0")" && pwd)
UNIT=$HOME/.config/systemd/user/cmfwatch.service
UV=$(command -v uv) || { echo "needs uv (https://docs.astral.sh/uv/)" >&2; exit 1; }

if [[ ${1:-} == remove ]]; then
  systemctl --user disable --now cmfwatch.service 2>/dev/null || true
  rm -f "$UNIT" && systemctl --user daemon-reload
  echo "cmfwatch service removed; ~/.local/share/cmfwatch and ~/.config/cmfwatch are kept."
  exit 0
fi

[[ -f $HOME/.config/cmfwatch/authkey ]] || echo "note: not paired yet; run: uv run $DIR/cmfwatch.py pair" >&2

mkdir -p "$(dirname "$UNIT")"
cat > "$UNIT" <<EOF
# Written by $DIR/install.sh
[Unit]
Description=CMF watch sync for Exocortex (on connect, hourly, and the start page's button)
After=network-online.target

[Service]
ExecStart=$UV run --quiet $DIR/cmfwatch.py serve
Environment=PYTHONUNBUFFERED=1
${CMF_PHONE:+Environment=CMF_PHONE=$CMF_PHONE
}${CMF_ENV:+Environment=CMF_ENV=$CMF_ENV
}Restart=on-failure
RestartSec=15
SuccessExitStatus=143

[Install]
WantedBy=default.target
EOF
systemctl --user daemon-reload
systemctl --user enable cmfwatch.service >/dev/null
systemctl --user restart cmfwatch.service

for _ in $(seq 1 30); do
  curl -sf -m 2 http://127.0.0.1:8787/status >/dev/null && break
  sleep 1
done
curl -sf -m 2 http://127.0.0.1:8787/status >/dev/null || {
  echo "service isn't answering; see: journalctl --user -u cmfwatch -n 50" >&2; exit 1; }
echo "cmfwatch: http://127.0.0.1:8787/status  (logs: journalctl --user -u cmfwatch -f)"
