"""Depth Anything V3 Metric 유틸: 모델 로드, 모드별 캘리브레이션 선택, 미터 변환 (app_server/pipeline.py가 사용)."""
import json
from pathlib import Path

import torch

METRIC_SCALE = 300.0  # DA3METRIC: metric_depth = focal_px * net_output / 300


def load_model(model_id, device=None):
    from depth_anything_3.api import DepthAnything3

    device = device or ("cuda" if torch.cuda.is_available() else "cpu")
    model = DepthAnything3.from_pretrained(model_id).to(device=device).eval()
    return model, device


def load_intrinsics(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def load_intrinsics_set(calib_dir):
    """calib/ 의 intrinsics*.json 을 모두 읽어 {(width, height): intr} 로 돌려준다.

    스트림 모드별 파일: intrinsics_low_360x640.json, intrinsics_medium_504x896.json, intrinsics_high_720x1280.json
    (이름은 자유, 해상도는 파일 안의 width/height 로 구분한다)
    """
    out = {}
    for p in sorted(Path(calib_dir).glob("intrinsics*.json")):
        d = load_intrinsics(p)
        d["_file"] = p.name
        out[(int(d["width"]), int(d["height"]))] = d
    return out


def intrinsics_for(intr_set, w, h):
    """(w, h) 프레임용 intrinsics. 그 해상도로 캘리브레이션한 파일이 없으면 None.

    다른 해상도 값을 비율로 환산하지 않는다. 안경은 모드마다 센서를 잘라 쓰는 영역이 달라서
    (예: High cx 375.0 vs Low cx×2 = 350.9) 비율 환산값은 틀린다.
    """
    return intr_set.get((w, h))


def focal_at_resolution(intr, w, h):
    """원본 intrinsics 의 focal 을 (w, h) 해상도 기준으로 스케일링."""
    fx = intr["fx"] * w / intr["width"]
    fy = intr["fy"] * h / intr["height"]
    return 0.5 * (fx + fy)


def to_metric(net_depth, intr):
    """DA3METRIC 출력(processed 해상도) → 미터 단위 depth."""
    h, w = net_depth.shape[:2]
    return focal_at_resolution(intr, w, h) * net_depth / METRIC_SCALE

