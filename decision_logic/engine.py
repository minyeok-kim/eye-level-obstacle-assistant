"""현재 거리 + 진행 경로 겹침으로 논리 진동 명령 생성. 속도/TTC/실제 BLE 없음."""

from collections import deque
from dataclasses import dataclass, asdict, replace
import math
import time

from .camera import CameraCalibration

CLASSES = {0: "person", 1: "bicycle", 3: "motorcycle"}
TWO_WHEELERS = {1, 3}
STABLE_MS = 2000
MAX_SAMPLE_GAP_MS = 500
STABLE_SPAN_M = 0.20
RANK = {"off": 0, "preview": 1, "normal": 2, "urgent": 3, "stop": 4}
MOTORS = {"left": ("L1", "L2"), "center": ("C1", "C2"), "right": ("R1", "R2")}


def number(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def integer(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


@dataclass(frozen=True)
class DecisionConfig:
    # 조끼 시연용 기본 거리. 서버에서 사용하는 거리 정의가 다르면 distance_kind를 지정한다.
    normal_distance_m: float = 3.0
    urgent_distance_m: float = 2.0
    distance_kind: str = "z"
    user_width_m: float = 0.8
    side_margin_m: float = 0.1
    # 충돌 후보 폭과 별개: 이 중앙 띠를 가로막으면 center 신호.
    center_half_width_m: float = 0.1
    release_distance_margin_m: float = 0.1
    release_path_margin_m: float = 0.05
    direction_hysteresis_m: float = 0.03
    missing_hold_s: float = 0.3
    stale_after_s: float = 1.0
    command_valid_for_ms: int = 300
    max_source_age_ms: float = 500.0
    min_confidence: float = 0.4
    max_valid_distance_m: float = 30.0
    preview_distance_m: float = 4.0
    stop_distance_m: float = 1.2

    def __post_init__(self):
        vals = asdict(self)
        numeric = [v for k, v in vals.items() if k != "distance_kind"]
        if not all(number(v) for v in numeric):
            raise ValueError("설정값은 유한한 수여야 합니다.")
        if not (0 < self.stop_distance_m < self.urgent_distance_m < self.normal_distance_m
                < self.preview_distance_m <= self.max_valid_distance_m):
            raise ValueError("0 < 정지 < 긴급 < 일반 < 예고 <= 유효 최대 거리 순서가 필요합니다.")
        if self.distance_kind not in ("z", "range"):
            raise ValueError("거리 정의를 'z' 또는 'range'로 명시하세요.")
        if self.user_width_m <= 0 or self.center_half_width_m <= 0:
            raise ValueError("사용자 폭과 중앙 구간은 양수여야 합니다.")
        nonnegative = (self.side_margin_m, self.release_distance_margin_m,
                       self.release_path_margin_m, self.direction_hysteresis_m,
                       self.missing_hold_s)
        if min(nonnegative) < 0 or self.stale_after_s <= 0 or self.command_valid_for_ms <= 0:
            raise ValueError("폭·여유·시간 설정을 확인하세요.")
        if not integer(self.command_valid_for_ms):
            raise ValueError("명령 유효 시간은 양의 정수 ms여야 합니다.")
        if not 0 <= self.min_confidence <= 1 or self.max_source_age_ms <= 0:
            raise ValueError("신뢰도와 입력 나이 설정을 확인하세요.")
        if self.center_half_width_m > self.user_width_m/2 + self.side_margin_m:
            raise ValueError("중앙 방향 구간이 진행 경로보다 넓을 수 없습니다.")


@dataclass(frozen=True)
class Candidate:
    track_id: int | None
    class_id: int
    distance_m: float
    lateral_min_m: float
    lateral_max_m: float
    level: str
    direction: str
    frame_id: int
    reason: str
    stationary_estimated: bool = False


class DecisionEngine:
    def __init__(self, config: DecisionConfig, camera: CameraCalibration | None = None):
        self.config = config
        self.camera = camera
        self.session_id = "local"
        self.last_frame_id = None
        self._last_good_at = None
        self._last_seen_at = None
        self._active = None
        self._holding_missing = False
        self._last_now = None
        self._command_seq = 0
        self._last_pattern = (None, "off")
        self._samples = deque()
        self._objects = []

    def reset(self, session_id="local"):
        """새 촬영 세션에서 호출. 명령 번호는 프로세스 안에서 계속 증가."""
        if not isinstance(session_id, str) or not session_id:
            raise ValueError("session_id는 빈 문자열이 아니어야 합니다.")
        self.session_id = session_id
        self.last_frame_id = None
        self._last_good_at = self._last_seen_at = None
        self._samples.clear()
        self._active = None
        self._holding_missing = False
        self._objects = []

    def _now(self, now):
        now = time.monotonic() if now is None else now
        if not number(now) or (self._last_now is not None and now < self._last_now):
            raise ValueError("now에는 감소하지 않는 단조 시각(초)을 넣으세요.")
        self._last_now = now
        return now

    def update(self, frame, *, image_size=None, now=None):
        """서버 dict를 전달. image_size=(원본 가로px,세로px)로 이미지 크기 사용 가능."""
        now = self._now(now)
        self._expire(now)
        self._objects = []
        if not isinstance(frame, dict):
            return self._error(now, "frame_not_dict")
        session = frame.get("session_id", self.session_id)
        if not isinstance(session, str) or not session:
            return self._error(now, "invalid_session")
        if session != self.session_id:
            self.reset(session)
        fid = frame.get("frame_id")
        if not integer(fid):
            return self._error(now, "invalid_frame_id")
        if self.last_frame_id is not None and fid <= self.last_frame_id:
            return self._emit(now, "ignored", "duplicate_or_out_of_order")
        if frame.get("frame_status", "ok") != "ok":
            return self._error(now, "frame_processing_error")
        # 실제 나이가 제공된 경우에만 검사. RTT나 서버 처리 시간을 대신 넣지 않는다.
        age = frame.get("frame_age_ms")
        if age is not None and (not number(age) or age < 0 or age > self.config.max_source_age_ms):
            return self._error(now, "stale_or_invalid_source_age")
        size = image_size if image_size is not None else (frame.get("image_width"), frame.get("image_height"))
        if not isinstance(size, (list, tuple)) or len(size) != 2 or not all(integer(v) and v > 0 for v in size):
            return self._error(now, "image_size_required")
        width, height = size
        detections = frame.get("detections")
        if not isinstance(detections, list):
            return self._error(now, "detections_required")
        self.last_frame_id = fid
        self._last_good_at = now

        ids = [d.get("track_id") for d in detections if isinstance(d, dict) and integer(d.get("track_id"))]
        duplicates = {tid for tid in ids if ids.count(tid) > 1}
        candidates = []
        details = {}
        resolved_active = False
        for index, detection in enumerate(detections):
            detail, candidate, resolved = self._assess(detection, fid, width, height, duplicates)
            detail["index"] = index
            self._objects.append(detail)
            resolved_active = resolved_active or resolved
            if candidate is not None:
                candidates.append(candidate)
                details[candidate] = detail

        # 유효한 관측에 의한 해제와 미검출·거리 불명을 구분한다.
        previous = self._active
        fresh_previous = previous is not None and any(self._same(c, previous) for c in candidates)
        retained = None
        if previous and not fresh_previous and not resolved_active:
            if self._last_seen_at is not None and now-self._last_seen_at < self.config.missing_hold_s:
                retained = previous
                candidates.append(previous)
        if candidates:
            # 자전거·오토바이를 한 그룹으로 우선하고, 같은 그룹에서는 최단 거리만 선택한다.
            best = min(candidates, key=lambda c: (
                c.class_id not in TWO_WHEELERS,
                c.distance_m,
                c is retained,
                previous is None or not self._same(c, previous),
                c.track_id if c.track_id is not None else -1,
            ))
            self._holding_missing = best is retained
            if best.class_id in TWO_WHEELERS and best is not retained:
                detail = details[best]
                fresh = detections[detail["index"]].get("depth_fresh", True)
                best = self._observe(best, frame.get("timestamp_ms", round(now*1000)), fresh)
                detail.update(level=best.level, reason=best.reason, stationary_estimated=best.stationary_estimated)
            else:
                self._samples.clear()
                if best.class_id in TWO_WHEELERS:
                    best = replace(best, level="stop", stationary_estimated=False, reason="observation_lost")
            self._active = best
            if not self._holding_missing:
                self._last_seen_at = now
            return self._emit(now, "held_missing" if self._holding_missing else "ok",
                              "target_unavailable_hold" if self._holding_missing else best.reason)

        had_active = previous is not None
        self._samples.clear()
        self._active = None
        self._holding_missing = False
        invalid = any(d["status"] == "unknown" for d in self._objects)
        status = "degraded" if invalid else ("target_lost" if had_active and not resolved_active else "ok")
        reason = "insufficient_object_data" if invalid else ("loss_timeout" if status == "target_lost" else "no_warning_candidate")
        return self._emit(now, status, reason)

    @staticmethod
    def _same(a, b):
        return a.track_id is not None and a.track_id == b.track_id and a.class_id == b.class_id

    def _assess(self, d, fid, width, height, duplicates):
        detail = {"status": "unknown", "reason": "invalid_detection"}
        if not isinstance(d, dict):
            return detail, None, False
        tid = d.get("track_id")
        cid = d.get("class_id")
        if cid is None:
            cid = {v: k for k, v in CLASSES.items()}.get(d.get("class_name"))
        detail.update(track_id=tid, class_id=cid)
        def reject(reason, *, excluded=False, resolved=False):
            detail.update(status="excluded" if excluded else "unknown", reason=reason)
            return detail, None, resolved
        is_previous = self._active is not None and integer(tid) and tid == self._active.track_id and cid == self._active.class_id
        if not integer(cid) or cid not in CLASSES:
            return reject("unsupported_class", excluded=True)
        if tid is not None and (not integer(tid) or tid in duplicates):
            return reject("invalid_or_duplicate_track_id")
        if d.get("class_name") is not None and d["class_name"] != CLASSES[cid]:
            return reject("class_label_mismatch")
        conf = d.get("conf")
        if not number(conf) or not 0 <= conf <= 1:
            return reject("invalid_confidence")
        if conf < self.config.min_confidence:
            return reject("low_confidence")
        if d.get("observed", True) is not True:
            return reject("prediction_not_observation")
        if d.get("eye_level") is False:
            return reject("outside_eye_level", excluded=True, resolved=is_previous)
        bbox = d.get("bbox")
        if not isinstance(bbox, (list, tuple)) or len(bbox) != 4 or not all(number(v) for v in bbox):
            return reject("invalid_bbox")
        x1, y1, x2, y2 = bbox
        if not 0 <= x1 < x2 <= width or not 0 <= y1 < y2 <= height:
            return reject("bbox_out_of_bounds")
        distance = d.get("distance_m") if "distance_m" in d else d.get("depth_median")
        if d.get("distance_valid", True) is not True or not number(distance) or not 0 < distance <= self.config.max_valid_distance_m:
            return reject("invalid_distance")
        detail["distance_m"] = distance
        if self.camera is None:
            return reject("camera_calibration_required")
        if (self.camera.width, self.camera.height) != (width, height):
            return reject("calibration_resolution_mismatch")
        try:
            lo, hi = self.camera.lateral_span(bbox, distance, distance_kind=self.config.distance_kind)
        except ValueError:
            return reject("geometry_unavailable")
        half = self.config.user_width_m/2+self.config.side_margin_m
        # 이전 대상에만 해제용 경로 여유를 추가한다. 새 대상에는 적용하지 않는다.
        limit = half + (self.config.release_path_margin_m if is_previous else 0)
        overlap = hi >= -limit-1e-9 and lo <= limit+1e-9
        detail.update(lateral_min_m=lo, lateral_max_m=hi, path_overlap=overlap)
        if not overlap:
            return reject("outside_path", excluded=True, resolved=is_previous)

        previous_level = self._active.level if is_previous else "off"
        level = self._warning_level(cid, distance, previous_level)
        if level == "off":
            detail.update(status="watch", reason="beyond_warning_distance", level=level)
            return detail, None, is_previous
        center = self.config.center_half_width_m
        # direction은 장애물 위치다. 사용자에게 이동 가능한 방향을 지시하지 않는다.
        if is_previous and self._active.direction == "center":
            center += self.config.direction_hysteresis_m
        direction = "left" if hi < -center else "right" if lo > center else "center"
        candidate = Candidate(tid, cid, float(distance), lo, hi, level, direction, fid, "distance_threshold")
        detail.update(status="candidate", reason=candidate.reason, level=level, direction=direction,
                      eye_level_confirmed=d.get("eye_level") is True)
        return detail, candidate, False

    def _observe(self, target, ms, fresh):
        # 선택된 동일 객체의 실측값만 누적한다. 사용자 기준 상대 위치의 안정성이다.
        samples = self._samples
        old = self._active
        if old is None or not self._same(old, target):
            samples.clear()
            old = None
        if target.track_id is None or not integer(ms):
            samples.clear()
            return target
        if samples and not 0 < ms - samples[-1][0] <= MAX_SAMPLE_GAP_MS:
            samples.clear()
        if fresh is True:
            x = (target.lateral_min_m + target.lateral_max_m) / 2
            samples.append((ms, target.distance_m, x))
        # 시작 경계를 포함하는 가장 짧은 2초 이상 구간을 사용한다.
        while len(samples) > 1 and samples[-1][0] - samples[1][0] >= STABLE_MS:
            samples.popleft()
        if not samples or samples[-1][0] - samples[0][0] < STABLE_MS:
            return target
        for axis in (1, 2):
            values = [s[axis] for s in samples]
            if max(values) - min(values) > STABLE_SPAN_M + 1e-9:
                return target
        previous = old.level if old and old.stationary_estimated else "off"
        return replace(target, stationary_estimated=True, reason="relative_position_stable",
                       level=self._distance_level(target.distance_m, previous))

    def _warning_level(self, class_id, distance, previous_level):
        if distance > self.config.preview_distance_m:
            return "off"
        if class_id in TWO_WHEELERS:
            return "stop"
        return self._distance_level(distance, previous_level)

    def _distance_level(self, distance, previous_level):
        previous_rank = RANK[previous_level]
        for level, entry in (
            ("stop", self.config.stop_distance_m),
            ("urgent", self.config.urgent_distance_m),
            ("normal", self.config.normal_distance_m),
        ):
            # 같은 대상이 멀어질 때만 더 낮은 단계로 내려가기 위한 여유를 적용한다.
            margin = self.config.release_distance_margin_m if previous_rank >= RANK[level] else 0
            if distance <= entry + margin:
                return level
        return "preview"

    def _expire(self, now):
        if self._last_good_at is not None and now-self._last_good_at >= self.config.stale_after_s:
            self._active = None
            self._holding_missing = False
            return "stale"
        if self._holding_missing and self._last_seen_at is not None and now-self._last_seen_at >= self.config.missing_hold_s:
            self._active = None
            self._holding_missing = False
            return "target_lost"
        return None

    def _error(self, now, reason):
        self._samples.clear()
        if self._active is not None:
            self._holding_missing = True
        self._expire(now)
        return self._emit(now, "degraded", reason)

    def tick(self, *, now=None):
        """새 프레임이 없어도 주기적으로 호출: 입력 중단·대상 유실 시 경고 해제."""
        now = self._now(now)
        status = self._expire(now)
        if status is None:
            status = "no_data" if self._last_good_at is None else "held_missing" if self._holding_missing else "ok"
        self._objects = []
        return self._emit(now, status, "input_timeout" if status == "stale" else "loss_timeout" if status == "target_lost" else "tick")

    def _emit(self, now, status, reason):
        target = self._active
        direction, level = (target.direction, target.level) if target else (None, "off")
        motor_direction = "center" if level == "stop" and not target.stationary_estimated else direction
        pattern = (motor_direction, level)
        changed = pattern != self._last_pattern
        self._last_pattern = pattern
        self._command_seq += 1
        lease = self.config.command_valid_for_ms
        if target and self._last_good_at is not None:
            lease = min(lease, max(0, int((self.config.stale_after_s-(now-self._last_good_at))*1000)))
        if target and self._holding_missing and self._last_seen_at is not None:
            lease = min(lease, max(0, int((self.config.missing_hold_s-(now-self._last_seen_at))*1000)))
        motors = list(MOTORS[motor_direction]) if target else []
        return {
            "session_id": self.session_id,
            "frame_id": self.last_frame_id,
            "status": status,
            "reason": reason,
            "target": asdict(target) if target else None,
            "objects": self._objects,
            "command": {
                "session_id": self.session_id, "command_seq": self._command_seq,
                "source_frame_id": target.frame_id if target else self.last_frame_id,
                "target_track_id": target.track_id if target else None,
                "direction": direction, "level": level, "motors": motors,
                "motor_direction": motor_direction,
                "changed": changed, "valid_for_ms": lease,
            },
        }
