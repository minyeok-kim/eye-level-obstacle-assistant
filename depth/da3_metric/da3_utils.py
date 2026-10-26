"""Depth Anything V3 공통 유틸."""
import json
from pathlib import Path

import cv2
import numpy as np
import torch

METRIC_SCALE = 300.0  # DA3METRIC: metric_depth = focal_px * net_output / 300


def load_model(model_id, device=None):
    from depth_anything_3.api import DepthAnything3

    device = device or ("cuda" if torch.cuda.is_available() else "cpu")
    model = DepthAnything3.from_pretrained(model_id).to(device=device).eval()
    return model, device


def load_intrinsics(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def focal_at_resolution(intr, w, h):
    """원본 intrinsics 의 focal 을 (w, h) 해상도 기준으로 스케일링."""
    fx = intr["fx"] * w / intr["width"]
    fy = intr["fy"] * h / intr["height"]
    return 0.5 * (fx + fy)


def to_metric(net_depth, intr):
    """DA3METRIC 출력(processed 해상도) → 미터 단위 depth."""
    h, w = net_depth.shape[:2]
    return focal_at_resolution(intr, w, h) * net_depth / METRIC_SCALE


def resize_depth(depth, w, h):
    return cv2.resize(depth, (w, h), interpolation=cv2.INTER_LINEAR)


def colorize(depth, vmin=None, vmax=None):
    valid = np.isfinite(depth) & (depth > 0)
    vmin = np.percentile(depth[valid], 2) if vmin is None else vmin
    vmax = np.percentile(depth[valid], 98) if vmax is None else vmax
    norm = np.clip((depth - vmin) / (vmax - vmin + 1e-8), 0, 1)
    color = cv2.applyColorMap((255 * (1 - norm)).astype(np.uint8), cv2.COLORMAP_TURBO)
    color[~valid] = 0
    return color
