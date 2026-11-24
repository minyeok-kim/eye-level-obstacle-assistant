#!/usr/bin/env bash
# 서버 PC가 켜질 때마다 AI Glass 서버가 자동으로 실행되게 등록한다. 한 번만 실행.
# (setup_env.sh로 glass_server 환경을 먼저 만들어 둘 것)
#
#   bash install_service.sh            # 등록 + 지금 바로 시작 (sudo 비밀번호를 물어봄)
#   bash install_service.sh --remove   # 자동 실행 해제
#
# 등록 후:
#   systemctl status glass-server      # 켜져 있는지
#   journalctl -u glass-server -f      # 실시간 로그 (Ctrl+C로 보기만 종료, 서버는 계속 돎)
#   sudo systemctl stop glass-server   # 잠시 끄기 (실험용 record_server.py를 켜기 전에)
#   sudo systemctl start glass-server  # 다시 켜기
set -euo pipefail

SERVICE=glass-server
UNIT=/etc/systemd/system/$SERVICE.service

if [[ "${1:-}" == "--remove" ]]; then
  sudo systemctl disable --now "$SERVICE" || true
  sudo rm -f "$UNIT"
  sudo systemctl daemon-reload
  echo "자동 실행 해제 완료"
  exit 0
fi

HERE="$(cd "$(dirname "$0")" && pwd)"
CONDA_BASE="$(conda info --base)"
ENV_BIN="$CONDA_BASE/envs/glass_server/bin"

if [[ ! -x "$ENV_BIN/uvicorn" ]]; then
  echo "glass_server 환경에 uvicorn이 없습니다. 먼저 bash setup_env.sh 를 실행하세요."
  exit 1
fi

sudo tee "$UNIT" >/dev/null <<EOF
[Unit]
Description=AI Glass server (YOLO + BoT-SORT + DA3)
After=network-online.target tailscaled.service
Wants=network-online.target

[Service]
User=$USER
WorkingDirectory=$HERE
Environment=PATH=$ENV_BIN:/usr/local/bin:/usr/bin:/bin
ExecStart=$ENV_BIN/uvicorn server:app --host 0.0.0.0 --port 8000
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl enable --now "$SERVICE"
echo "등록 완료. 부팅할 때마다 자동 실행됩니다."
echo "모델 로딩에 수십 초 걸립니다. 로그: journalctl -u $SERVICE -f"
