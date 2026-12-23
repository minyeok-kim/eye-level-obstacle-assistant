"""위험(회피) 판단: 레포의 decision_logic 모듈(DecisionEngine)을 그대로 불러 프레임마다 실행한다.

decision_logic 코드는 수정하지 않는다. 여기서는 서버 결과를 엔진 입력 형식에 맞춰 넘기고,
프레임 해상도에 맞는 안경 캘리브레이션(Low/Medium/High)을 골라 엔진에 끼워 주기만 한다.

decision_logic 위치: app_server와 같은 폴더 안 (server/decision_logic)
  server/decision_logic은 레포 최상위 decision_logic(팀원 원본)에서 서버가 쓰는 파일만
  (__init__.py, engine.py, camera.py, README.md) 내용 그대로 복사한 것이다. 원본이 바뀌면 다시 복사한다.
  다른 곳에 두려면 환경 변수 DECISION_LOGIC_DIR에 decision_logic 폴더가 들어 있는 상위 폴더를 지정한다.

설정 (환경 변수, 기본값은 DecisionConfig의 조끼 시험 설정)
  DECISION_ENABLED=1        0이면 판단하지 않는다 (응답에 decision 없음)
  DECISION_PREVIEW_M=4.0    예고 거리
  DECISION_NORMAL_M=3.0     일반 경고 거리
  DECISION_URGENT_M=2.0     긴급 경고 거리
  DECISION_STOP_M=1.2       정지 신호 거리
  DECISION_DISTANCE_KIND=z  depth_median은 DA3 깊이 맵(카메라 정면 방향 거리 Z)의 중앙값이므로 z
"""
import logging
import os
import sys
import time

log = logging.getLogger("decision")

HERE = os.path.dirname(os.path.abspath(__file__))


def _env_float(name, default):
    return float(os.environ.get(name, default))


def _import_decision_logic():
    candidates = [os.environ.get("DECISION_LOGIC_DIR"), os.path.join(HERE, "..")]
    for base in candidates:
        if base and os.path.isfile(os.path.join(base, "decision_logic", "engine.py")):
            base = os.path.abspath(base)
            if base not in sys.path:
                sys.path.insert(0, base)
            import decision_logic  # noqa: E402

            return decision_logic, os.path.join(base, "decision_logic")
    raise FileNotFoundError(
        f"decision_logic 폴더를 찾지 못했습니다: {os.path.abspath(os.path.join(HERE, '..', 'decision_logic'))} "
        "(app_server와 같은 폴더 안에 있어야 합니다)")


class Decider:
    """서버 한 연결(스트림)에 엔진 하나. 새 연결마다 reset()."""

    def __init__(self, calib_dir):
        dl, self.source = _import_decision_logic()
        defaults = dl.DecisionConfig()
        self.config = dl.DecisionConfig(
            preview_distance_m=_env_float("DECISION_PREVIEW_M", defaults.preview_distance_m),
            normal_distance_m=_env_float("DECISION_NORMAL_M", defaults.normal_distance_m),
            urgent_distance_m=_env_float("DECISION_URGENT_M", defaults.urgent_distance_m),
            stop_distance_m=_env_float("DECISION_STOP_M", defaults.stop_distance_m),
            distance_kind=os.environ.get("DECISION_DISTANCE_KIND", defaults.distance_kind),
        )
        # 해상도별 카메라 보정 (DA3 거리 계산과 같은 파일)
        self.cameras = {}
        if os.path.isdir(calib_dir):
            for name in sorted(os.listdir(calib_dir)):
                if name.startswith("intrinsics") and name.endswith(".json"):
                    cam = dl.CameraCalibration.from_json(os.path.join(calib_dir, name))
                    self.cameras[(cam.width, cam.height)] = cam
        if not self.cameras:
            log.warning("판단용 캘리브레이션이 없습니다 (%s). 모든 물체가 '판단 불가'로 나옵니다.", calib_dir)
        self.engine = dl.DecisionEngine(self.config, None)
        self._session = 0
        log.info("판단 엔진: %s (예고 %.1fm, 일반 %.1fm, 긴급 %.1fm, 정지 %.1fm, 거리=%s, 보정 %s)", self.source,
                 self.config.preview_distance_m, self.config.normal_distance_m,
                 self.config.urgent_distance_m, self.config.stop_distance_m, self.config.distance_kind,
                 ", ".join(f"{w}x{h}" for w, h in self.cameras) or "없음")

    def reset(self):
        """새 연결(스트림)마다: 이전 대상·해제 여유·프레임 번호를 지운다."""
        self._session += 1
        self.engine.reset(f"conn{self._session}")

    def decide(self, frame_id, width, height, detections, captured_at_ms=None):
        """(판단 결과 dict, 걸린 시간 ms). 해상도에 맞는 보정을 엔진에 끼운 뒤 그대로 실행한다."""
        t0 = time.perf_counter()
        self.engine.camera = self.cameras.get((width, height))  # 없으면 엔진이 '보정 필요'로 처리
        frame = {"frame_id": frame_id, "detections": detections}
        if captured_at_ms is not None:
            frame["timestamp_ms"] = captured_at_ms
        result = self.engine.update(frame, image_size=(width, height), now=time.monotonic())
        return result, (time.perf_counter() - t0) * 1000

    def info(self):
        """/health와 시연 meta.json에 나가는 판단 설정. 앱의 [회피 판단] 창과 시연 영상의 그림이 이 값으로 그려진다."""
        c = self.config
        return {"enabled": True, "source": self.source,
                "preview_m": c.preview_distance_m, "normal_m": c.normal_distance_m,
                "urgent_m": c.urgent_distance_m, "stop_m": c.stop_distance_m,
                "distance_kind": c.distance_kind,
                # 진행 경로 반폭 = 몸 폭/2 + 좌우 여유 (이 범위와 겹치는 물체만 경고 후보)
                "path_half_width_m": c.user_width_m / 2 + c.side_margin_m,
                "center_half_width_m": c.center_half_width_m,
                "release_distance_margin_m": c.release_distance_margin_m,
                "release_path_margin_m": c.release_path_margin_m,
                "calibrated": [f"{w}x{h}" for w, h in self.cameras]}


def build_decider():
    """DECISION_ENABLED=0이면 None. 불러오지 못해도 서버는 탐지·거리만으로 계속 동작한다."""
    if os.environ.get("DECISION_ENABLED", "1").strip().lower() in ("0", "false", "no", "off"):
        return None
    calib_dir = os.path.join(os.environ.get("DA3_DIR", os.path.join(HERE, "..", "depth", "da3_metric")), "calib")
    try:
        return Decider(calib_dir)
    except Exception as e:
        log.error("판단 엔진을 켜지 못했습니다. 탐지·거리만 보냅니다: %s: %s", type(e).__name__, e)
        return None
