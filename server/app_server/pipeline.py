"""프레임 한 장을 처리하는 파이프라인: 탐지 + 추적(YOLO + BoT-SORT) + 거리(Depth Anything V3 Metric).

모드
  real  : 실제 모델 (기본)
  stub  : 모델 없이 가짜 탐지 1개를 돌려준다. 앱/프로토콜 점검용.

설정은 환경 변수로 바꾼다. (README 참고)
"""
import io
import logging
import os
import sys
import time
from dataclasses import dataclass, field

import numpy as np
from PIL import Image

log = logging.getLogger("pipeline")

# 탐지·추적은 들어온 해상도와 관계없이 항상 이 크기로 줄여서 돌린다 (가로, 세로).
# 스트림 도중 안경이 해상도를 바꿔도(High → Medium 등) 추적기에는 같은 크기가 들어가서 ID가 끊기지 않는다.
# 결과 박스는 원래 프레임 좌표로 되돌려서 응답한다.
TRACK_SIZE = tuple(int(v) for v in os.environ.get("YOLO_TRACK_SIZE", "360x640").lower().split("x"))


def _env_int(name, default):
    return int(os.environ.get(name, default))


def _env_float(name, default):
    return float(os.environ.get(name, default))


def _env_bool(name, default):
    return os.environ.get(name, "1" if default else "0").strip().lower() in ("1", "true", "yes", "on")


def _env_int_list(name, default):
    raw = os.environ.get(name)
    if raw is None:
        return default
    return [int(x) for x in raw.split(",") if x.strip()]


@dataclass
class FrameResult:
    width: int
    height: int
    detections: list = field(default_factory=list)  # dict: track_id, class_id, class_name, conf, bbox, depth_median
    decode_ms: float = 0.0
    detect_track_ms: float = 0.0
    depth_ms: float | None = None  # 이번 프레임에서 거리를 계산하지 않았으면 None


def _decode(jpeg: bytes):
    t0 = time.perf_counter()
    img = Image.open(io.BytesIO(jpeg))
    img.load()
    rgb = np.asarray(img.convert("RGB"))
    return rgb, (time.perf_counter() - t0) * 1000


# ---------------------------------------------------------------- 탐지 + 추적

class YoloTracker:
    def __init__(self):
        from ultralytics import YOLO

        self.weights = os.environ.get("YOLO_WEIGHTS", "yolo26n.pt")
        self.conf = _env_float("YOLO_CONF", 0.25)
        self.imgsz = _env_int("YOLO_IMGSZ", 640)
        self.classes = _env_int_list("YOLO_CLASSES", [0, 1, 3])  # person, bicycle, motorcycle
        self.tracker = os.environ.get("YOLO_TRACKER", "botsort.yaml")
        self.model = YOLO(self.weights)
        self._fresh = True

    def reset(self):
        """다음 프레임부터 추적기를 새로 시작한다 (새 연결마다 호출)."""
        self._fresh = True

    def run(self, bgr: np.ndarray) -> list:
        """탐지 + 추적. 입력은 TRACK_SIZE로 줄여서 넣고, 박스는 입력 프레임 좌표로 되돌린다."""
        import cv2

        h, w = bgr.shape[:2]
        tw, th = TRACK_SIZE
        small = bgr if (w, h) == (tw, th) else cv2.resize(bgr, (tw, th), interpolation=cv2.INTER_AREA)
        sx, sy = w / tw, h / th
        results = self.model.track(
            small,
            persist=not self._fresh,
            tracker=self.tracker,
            imgsz=self.imgsz,
            conf=self.conf,
            classes=self.classes,
            verbose=False,
        )
        self._fresh = False
        r = results[0]
        boxes = r.boxes
        if boxes is None or len(boxes) == 0:
            return []
        xyxy = boxes.xyxy.cpu().numpy() * np.array([sx, sy, sx, sy], dtype=np.float32)
        conf = boxes.conf.cpu().numpy()
        cls = boxes.cls.cpu().numpy().astype(int)
        ids = boxes.id.cpu().numpy().astype(int) if boxes.id is not None else None
        out = []
        for i in range(len(xyxy)):
            out.append(
                {
                    "track_id": int(ids[i]) if ids is not None else None,
                    "class_id": int(cls[i]),
                    "class_name": r.names.get(int(cls[i]), str(cls[i])),
                    "conf": float(conf[i]),
                    "bbox": [float(v) for v in xyxy[i]],
                    "depth_median": None,
                }
            )
        return out


# ---------------------------------------------------------------- 거리

class DepthBackend:
    """Depth Anything V3 Metric. 레포의 depth/da3_metric/da3_utils.py 를 그대로 가져다 쓴다."""

    def __init__(self):
        here = os.path.dirname(os.path.abspath(__file__))
        self.da3_dir = os.environ.get("DA3_DIR", os.path.join(here, "..", "depth", "da3_metric"))
        sys.path.insert(0, self.da3_dir)
        import da3_utils  # noqa: E402

        self.u = da3_utils
        self.model_id = os.environ.get("DA3_MODEL", "depth-anything/DA3METRIC-LARGE")
        self.process_res = _env_int("DA3_PROCESS_RES", 504)
        # 스트림 모드별 캘리브레이션 (calib/intrinsics*.json, Low/Medium/High).
        # 스트림 도중 안경이 해상도를 바꾸면 그 프레임 크기에 맞는 파일로 바꿔 쓴다.
        self.intr_set = self.u.load_intrinsics_set(os.path.join(self.da3_dir, "calib"))
        if not self.intr_set:
            raise FileNotFoundError(f"캘리브레이션 파일이 없습니다: {self.da3_dir}/calib/intrinsics*.json")
        log.info("캘리브레이션: %s", ", ".join(f"{w}x{h} ({d['_file']})" for (w, h), d in self.intr_set.items()))
        self._intr_seen = set()  # 해상도마다 처음 한 번만 로그를 남긴다
        self.model, self.device = self.u.load_model(self.model_id)
        self._use_path = False

    def intrinsics(self, w, h):
        intr = self.u.intrinsics_for(self.intr_set, w, h)
        if (w, h) not in self._intr_seen:
            self._intr_seen.add((w, h))
            if intr is not None:
                log.info("%dx%d 프레임: 캘리브레이션 %s 사용", w, h, intr["_file"])
            else:
                log.warning("%dx%d 프레임: 이 해상도 캘리브레이션이 없어 거리를 계산하지 않습니다.", w, h)
        return intr

    def _infer(self, rgb):
        if not self._use_path:
            try:
                return self.model.inference([rgb], process_res=self.process_res)
            except Exception as e:  # 배열 입력을 받지 못하는 버전이면 파일 경로 방식으로 전환
                log.warning("DA3가 배열 입력을 받지 못해 파일 경로 방식으로 전환합니다: %s", e)
                self._use_path = True
        import tempfile

        with tempfile.NamedTemporaryFile(suffix=".png") as f:
            Image.fromarray(rgb).save(f.name)
            return self.model.inference([f.name], process_res=self.process_res)

    def run(self, rgb: np.ndarray):
        """미터 단위 깊이 맵 (모델 출력 해상도). 이 해상도에 맞는 캘리브레이션이 없으면 None."""
        import torch

        intr = self.intrinsics(rgb.shape[1], rgb.shape[0])
        if intr is None:
            return None
        with torch.inference_mode():
            pred = self._infer(rgb)
            d = np.asarray(pred.depth[0], dtype=np.float32)
        # DA3는 입력을 줄여서 처리하므로, 입력 해상도의 초점거리를 출력 해상도에 맞춰 환산한다 (to_metric 내부)
        d = self.u.to_metric(d, intr)
        if self.device == "cuda":
            torch.cuda.synchronize()
        return d


def _median_depth(depth_map: np.ndarray, bbox, frame_w, frame_h, shrink):
    """bbox 중앙 영역(shrink 비율)의 깊이 중앙값. 배경이 섞이는 가장자리를 피한다."""
    dh, dw = depth_map.shape[:2]
    sx, sy = dw / frame_w, dh / frame_h
    cx, cy = (bbox[0] + bbox[2]) / 2, (bbox[1] + bbox[3]) / 2
    hw, hh = (bbox[2] - bbox[0]) * shrink / 2, (bbox[3] - bbox[1]) * shrink / 2
    xa, xb = int(max(0, (cx - hw) * sx)), int(min(dw, (cx + hw) * sx + 1))
    ya, yb = int(max(0, (cy - hh) * sy)), int(min(dh, (cy + hh) * sy + 1))
    if xb <= xa or yb <= ya:
        return None
    patch = depth_map[ya:yb, xa:xb]
    valid = patch[np.isfinite(patch) & (patch > 0)]
    return float(np.median(valid)) if valid.size else None


# ---------------------------------------------------------------- 파이프라인

class RealPipeline:
    mode = "real"

    def __init__(self):
        self.yolo = YoloTracker()
        self.depth = None
        self.depth_error = None
        self.depth_every_n = max(1, _env_int("DEPTH_EVERY_N", 1))
        self.depth_roi = _env_float("DEPTH_ROI", 0.5)
        if _env_bool("DEPTH_ENABLED", True):
            try:
                self.depth = DepthBackend()
            except Exception as e:
                self.depth_error = f"{type(e).__name__}: {e}"
                log.error("거리 추정을 켜지 못했습니다. 탐지·추적만 동작합니다: %s", self.depth_error)
        self._frame_no = 0
        self._depth_cache = {}
        self._warmup()

    def _warmup(self):
        blank = np.zeros((TRACK_SIZE[1], TRACK_SIZE[0], 3), dtype=np.uint8)
        t0 = time.perf_counter()
        self.yolo.run(blank)
        if self.depth:
            self.depth.run(blank)
        self.yolo.reset()
        log.info("워밍업 완료 (%.0f ms)", (time.perf_counter() - t0) * 1000)

    def reset(self):
        self.yolo.reset()
        self._frame_no = 0
        self._depth_cache.clear()

    def info(self):
        depth = {"enabled": self.depth is not None, "every_n": self.depth_every_n, "error": self.depth_error}
        if self.depth is not None:
            depth["calibrated"] = {f"{w}x{h}": d["_file"] for (w, h), d in self.depth.intr_set.items()}
            depth["seen"] = [f"{w}x{h}" for (w, h) in sorted(self.depth._intr_seen)]
        return {
            "mode": self.mode,
            "yolo": {"weights": self.yolo.weights, "classes": self.yolo.classes, "tracker": self.yolo.tracker,
                     "track_size": f"{TRACK_SIZE[0]}x{TRACK_SIZE[1]}"},
            "depth": depth,
        }

    def process(self, jpeg: bytes) -> FrameResult:
        rgb, decode_ms = _decode(jpeg)
        h, w = rgb.shape[:2]
        res = FrameResult(width=w, height=h, decode_ms=decode_ms)

        t0 = time.perf_counter()
        res.detections = self.yolo.run(np.ascontiguousarray(rgb[:, :, ::-1]))  # ultralytics 배열 입력은 BGR
        res.detect_track_ms = (time.perf_counter() - t0) * 1000

        # 거리는 프레임마다 그 해상도의 캘리브레이션으로 계산한다 (DepthBackend.intrinsics).
        # High로 시작했다가 안경이 Medium/Low로 내리면 그 프레임부터 Medium/Low 파일을 쓴다.
        # 캐시 값은 미터 단위라 해상도가 바뀌어도 그대로 쓸 수 있고, 추적 ID도 TRACK_SIZE 덕분에 유지된다.
        if self.depth is not None:
            due = self._frame_no % self.depth_every_n == 0
            self._frame_no += 1
            depth_map = None
            if due:
                t1 = time.perf_counter()
                depth_map = self.depth.run(rgb)
            if depth_map is not None:
                for d in res.detections:
                    d["depth_median"] = _median_depth(depth_map, d["bbox"], w, h, self.depth_roi)
                res.depth_ms = (time.perf_counter() - t1) * 1000
                self._depth_cache = {
                    d["track_id"]: d["depth_median"]
                    for d in res.detections
                    if d["track_id"] is not None and d["depth_median"] is not None
                }
            else:
                # 거리를 계산하지 않은 프레임: 같은 ID의 직전 값을 쓴다
                for d in res.detections:
                    d["depth_median"] = self._depth_cache.get(d["track_id"])
                    d["depth_fresh"] = False
        return res


class StubPipeline:
    """모델 없이 가짜 탐지 1개(좌우로 움직이는 사람)를 돌려준다."""

    mode = "stub"

    def __init__(self):
        self.delay_ms = _env_float("STUB_DELAY_MS", 0.0)
        self._t0 = time.perf_counter()

    def reset(self):
        self._t0 = time.perf_counter()

    def info(self):
        return {"mode": self.mode, "stub_delay_ms": self.delay_ms}

    def process(self, jpeg: bytes) -> FrameResult:
        rgb, decode_ms = _decode(jpeg)
        h, w = rgb.shape[:2]
        t0 = time.perf_counter()
        if self.delay_ms > 0:
            time.sleep(self.delay_ms / 1000)
        t = time.perf_counter() - self._t0
        cx = w / 2 + (w * 0.3) * np.sin(t)
        x1, x2 = max(0.0, cx - w * 0.15), min(float(w), cx + w * 0.15)
        det = {
            "track_id": 1,
            "class_id": 0,
            "class_name": "person",
            "conf": 0.9,
            "bbox": [float(x1), h * 0.25, float(x2), h * 0.85],
            "depth_median": float(3.0 + 1.5 * np.sin(t * 0.5)),
        }
        return FrameResult(
            width=w,
            height=h,
            detections=[det],
            decode_ms=decode_ms,
            detect_track_ms=(time.perf_counter() - t0) * 1000,
            depth_ms=0.0,
        )


def build_pipeline():
    mode = os.environ.get("PIPELINE_MODE", "real").strip().lower()
    if mode == "stub":
        return StubPipeline()
    return RealPipeline()
