"""박스와 대표 깊이로 좌우 범위를 근사한다. 정면 응시·직진 조건용."""

from dataclasses import dataclass
import json
import math
from pathlib import Path


@dataclass(frozen=True)
class CameraCalibration:
    width: int
    height: int
    fx: float
    fy: float
    cx: float
    cy: float
    # OpenCV 순서: k1, k2, p1, p2, k3. 이 버전은 5계수 pinhole만 지원.
    dist: tuple[float, ...] = ()
    mirrored: bool = False
    camera_x_in_body_m: float = 0.0

    def __post_init__(self):
        values = (self.fx, self.fy, self.cx, self.cy, self.camera_x_in_body_m, *self.dist)
        if not all(math.isfinite(v) for v in values):
            raise ValueError("카메라 보정값은 유한한 수여야 합니다.")
        if self.width <= 0 or self.height <= 0 or self.fx <= 0 or self.fy <= 0:
            raise ValueError("영상 크기와 초점거리는 양수여야 합니다.")
        if len(self.dist) not in (0, 5):
            raise ValueError("왜곡 계수는 없거나 k1,k2,p1,p2,k3의 5개여야 합니다.")

    @classmethod
    def from_json(cls, path, *, mirrored=False, camera_x_in_body_m=0.0):
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        if data.get("model", "pinhole") != "pinhole":
            raise ValueError("이 버전은 pinhole 카메라만 지원합니다.")
        return cls(
            **{k: data[k] for k in ("width", "height", "fx", "fy", "cx", "cy")},
            dist=tuple(data.get("dist", ())), mirrored=mirrored,
            camera_x_in_body_m=camera_x_in_body_m,
        )

    def _distort(self, x, y):
        if not self.dist:
            return x, y
        k1, k2, p1, p2, k3 = self.dist
        r2 = x*x + y*y
        radial = 1 + k1*r2 + k2*r2*r2 + k3*r2*r2*r2
        return (
            x*radial + 2*p1*x*y + p2*(r2 + 2*x*x),
            y*radial + p1*(r2 + 2*y*y) + 2*p2*x*y,
        )

    def normalized_ray(self, u, v):
        """왜곡된 픽셀 → 정규화 광선 (x,y,1). Newton 반복, 실패 시 미판정."""
        if self.mirrored:
            u = self.width - u
        xd, yd = (u-self.cx)/self.fx, (v-self.cy)/self.fy
        if not self.dist or not any(self.dist):
            return xd, yd
        x, y = xd, yd
        step = 1e-6
        for _ in range(25):
            px, py = self._distort(x, y)
            ex, ey = px-xd, py-yd
            if max(abs(ex), abs(ey)) < 1e-10:
                return x, y
            ax, ay = self._distort(x+step, y)
            bx, by = self._distort(x, y+step)
            a, b = (ax-px)/step, (bx-px)/step
            c, d = (ay-py)/step, (by-py)/step
            det = a*d-b*c
            if not math.isfinite(det) or abs(det) < 1e-12:
                break
            x -= (d*ex-b*ey)/det
            y -= (-c*ex+a*ey)/det
            if not math.isfinite(x+y) or max(abs(x), abs(y)) > 10:
                break
        raise ValueError("왜곡 보정이 수렴하지 않아 좌우 위치를 판단할 수 없습니다.")

    def lateral_span(self, bbox, distance_m, *, distance_kind):
        """박스 9점과 대표 깊이의 평면 근사. 실제 윤곽·개별 점 깊이 측정이 아님."""
        x1, y1, x2, y2 = bbox
        mx, my = (x1+x2)/2, (y1+y2)/2
        if distance_kind == "z":
            z = distance_m
        elif distance_kind == "range":
            # 대표 거리가 박스 중심 광선의 직선거리라는 추가 가정.
            rx, ry = self.normalized_ray(mx, my)
            z = distance_m / math.sqrt(1+rx*rx+ry*ry)
        else:
            raise ValueError("distance_kind는 'z' 또는 'range'로 명시해야 합니다.")
        xs = [
            self.normalized_ray(u, v)[0]*z + self.camera_x_in_body_m
            for u in (x1, mx, x2) for v in (y1, my, y2)
        ]
        return min(xs), max(xs)
