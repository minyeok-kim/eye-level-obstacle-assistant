#!/usr/bin/env bash
# AI Glass 서버 전용 conda 환경(glass_server)을 만든다. 한 번만 실행.
#
#   bash setup_env.sh
#
# 다른 환경에 기대지 않고 새로 만든다: Python 3.11 → PyTorch(cu128) → DA3 → 서버 패키지.
# 이미 glass_server가 있으면 만들기는 건너뛰고 패키지만 맞춘다 (다시 실행해도 안전).
set -euo pipefail

ENV_NAME=glass_server
DA3_COMMIT=3d835ec1a5802d64a8b8b15f817a1ab54809bfe4
HERE="$(cd "$(dirname "$0")" && pwd)"

source "$(conda info --base)/etc/profile.d/conda.sh"

if conda env list | awk '{print $1}' | grep -qx "$ENV_NAME"; then
  echo "[1/4] '$ENV_NAME' 환경이 이미 있음 → 패키지만 확인"
else
  echo "[1/4] 새 환경 생성 → $ENV_NAME"
  conda create -y -n "$ENV_NAME" python=3.11
fi
conda activate "$ENV_NAME"

# PyTorch를 먼저 넣어야 뒤 패키지(ultralytics 등)가 CPU판 torch로 덮어쓰지 않는다
echo "[2/4] PyTorch (CUDA 12.8, RTX 5070용)"
pip install torch torchvision --index-url https://download.pytorch.org/whl/cu128

echo "[3/4] Depth Anything 3 + 의존 패키지"
pip install --no-deps "git+https://github.com/ByteDance-Seed/Depth-Anything-3.git@${DA3_COMMIT}"
pip install "numpy<2" trimesh einops huggingface_hub imageio opencv-python open3d requests \
  "typer>=0.9.0" omegaconf evo e3nn "moviepy==1.0.3" plyfile pillow_heif safetensors \
  pycolmap addict tqdm matplotlib pyyaml

echo "[4/4] 서버 패키지 (fastapi, uvicorn, ultralytics 등)"
pip install -r "$HERE/requirements.txt"

echo "점검"
python - <<'EOF'
import torch, fastapi, uvicorn, ultralytics
print("torch", torch.__version__, "| GPU:", torch.cuda.is_available())
try:
    from depth_anything_3.api import DepthAnything3  # noqa: F401
    print("DA3 OK")
except Exception as e:
    print("DA3 없음 → 서버는 탐지·추적만 켜고 시작합니다:", e)
print("완료. 자동 실행 등록: bash install_service.sh")
EOF
