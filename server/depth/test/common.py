"""거리 평가 실험 공통 모듈: 설정값, 카메라 파라미터, ArUco 마커 검출과 거리(PnP) 계산.

다른 스크립트(make_marker_pdf, evaluate, selftest)가 모두 이 파일의 값을 쓴다.
마커를 새로 출력했다면 자로 잰 실제 한 변 길이를 MARKER_SIDE_M에 넣거나 --marker-side로 넘긴다.
"""
import json
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

HERE = Path(__file__).resolve().parent
CALIB_DIR = HERE.parent / "da3_metric" / "calib"
INTRINSICS_PATH = CALIB_DIR / "intrinsics_low_360x640.json"  # Low 360x640 (그림·자체 점검 기본값)

# ---------------------------------------------------------------- 실험 설정

ARUCO_DICT = cv2.aruco.DICT_4X4_50  # 칸 수가 가장 적어 멀리서 가장 잘 인식된다
MARKER_ID = 0
MARKER_SIDE_M = 0.40  # 검은 테두리 바깥쪽 한 변 (8m까지 측정용). 출력 후 실측값으로 바꿀 것
MAX_RANGE_M = 8.0  # 정답으로 쓸 측정 범위. 이보다 먼 프레임은 보고서에 "참고"로 따로 낸다

# 비교 영역: 마커 중앙 (한 변의 이 비율만큼). 정답 Z와 DA3 Z를 이 영역의 같은 점들에서 잰다.
# 가장자리는 DA3 깊이 맵에서 배경과 섞이므로 뺀다.
MARKER_ROI = 0.6
ROI_GRID = 15  # 영역 안 샘플 점 (가로 x 세로)
MIN_DA3_SAMPLES = 5  # 깊이 맵에서 유효한 점이 이보다 적으면 비교하지 않는다

PERSON_CLASS_ID = 0

# 마커 검출 품질 기준: 이보다 나쁘면 정답(GT)으로 쓰지 않는다
MIN_MARKER_SIDE_PX = 12.0
MAX_REPROJ_ERR_PX = 1.5

DIST_BINS_M = [0, 1, 2, 3, 4, 6, 8, 10, 15]


def imread(path, flags=cv2.IMREAD_COLOR):
    """cv2.imread는 Windows에서 한글 경로를 못 연다. 바이트로 읽어서 디코딩한다. 실패하면 None."""
    try:
        return cv2.imdecode(np.fromfile(str(path), dtype=np.uint8), flags)
    except (OSError, ValueError):
        return None


def imwrite(path, img, ext=".jpg"):
    ok, buf = cv2.imencode(ext, img)
    if ok:
        buf.tofile(str(path))
    return ok


def setup_korean_font():
    """matplotlib에 한글 글꼴을 등록한다 (Windows 맑은 고딕, 없으면 나눔고딕/기본)."""
    import matplotlib
    from matplotlib import font_manager

    candidates = {"Malgun Gothic": ["C:/Windows/Fonts/malgun.ttf", "C:/Windows/Fonts/malgunbd.ttf"],
                  "NanumGothic": ["/usr/share/fonts/truetype/nanum/NanumGothic.ttf",
                                  "/usr/share/fonts/truetype/nanum/NanumGothicBold.ttf"]}
    family = None
    for name, paths in candidates.items():
        found = [p for p in paths if Path(p).exists()]
        for p in found:
            font_manager.fontManager.addfont(p)
        if found and family is None:
            family = name
    matplotlib.rcParams["font.family"] = [family, "DejaVu Sans"] if family else ["DejaVu Sans"]
    matplotlib.rcParams["axes.unicode_minus"] = False
    matplotlib.rcParams["pdf.fonttype"] = 42


# ---------------------------------------------------------------- 카메라

@dataclass
class Camera:
    width: int
    height: int
    K: np.ndarray  # 3x3
    dist: np.ndarray  # (5,)

    @property
    def fx(self):
        return float(self.K[0, 0])

    @property
    def fy(self):
        return float(self.K[1, 1])


def load_camera(path=INTRINSICS_PATH) -> Camera:
    d = json.loads(Path(path).read_text(encoding="utf-8"))
    K = np.array([[d["fx"], 0, d["cx"]], [0, d["fy"], d["cy"]], [0, 0, 1]], dtype=np.float64)
    return Camera(int(d["width"]), int(d["height"]), K, np.array(d["dist"], dtype=np.float64))


_CAMERAS = None


def camera_for(width, height):
    """(width, height) 프레임용 카메라. 서버(da3_utils.intrinsics_for)와 같은 규칙: calib/intrinsics*.json 중
    해상도(width, height)가 같은 파일. 없으면 None (안경은 모드마다 잘라 쓰는 영역이 달라 비율 환산하지 않는다).
    """
    global _CAMERAS
    if _CAMERAS is None:
        _CAMERAS = {(c.width, c.height): c for c in map(load_camera, sorted(CALIB_DIR.glob("intrinsics*.json")))}
    return _CAMERAS.get((int(width), int(height)))


# ---------------------------------------------------------------- 마커

def marker_object_points(side_m: float) -> np.ndarray:
    """마커 좌표계의 네 모서리 (OpenCV 검출 순서: 좌상, 우상, 우하, 좌하)."""
    h = side_m / 2
    return np.array([[-h, h, 0], [h, h, 0], [h, -h, 0], [-h, -h, 0]], dtype=np.float64)


def make_detector():
    params = cv2.aruco.DetectorParameters()
    params.cornerRefinementMethod = cv2.aruco.CORNER_REFINE_SUBPIX
    params.cornerRefinementWinSize = 3  # 작은 마커에서 모서리가 옆 칸으로 끌려가지 않게
    params.minMarkerPerimeterRate = 0.01  # 멀리 있는 작은 마커도 후보로 받는다
    return cv2.aruco.ArucoDetector(cv2.aruco.getPredefinedDictionary(ARUCO_DICT), params)


@dataclass
class MarkerPose:
    marker_id: int
    corners: np.ndarray  # (4,2) 픽셀
    tvec: np.ndarray  # (3,) 카메라 좌표계, m
    rvec: np.ndarray
    side_px: float  # 화면에서 보이는 평균 한 변 길이
    reproj_err_px: float
    tilt_deg: float  # 마커 면이 카메라를 정면으로 보는 상태에서 기울어진 각도

    @property
    def z(self) -> float:
        """마커 중심의 카메라 정면 방향 거리. DA3 depth(평면 깊이)와 같은 종류의 값."""
        return float(self.tvec[2])

    @property
    def center_px(self) -> np.ndarray:
        return self.corners.mean(axis=0)

    @property
    def ok(self) -> bool:
        return self.side_px >= MIN_MARKER_SIDE_PX and self.reproj_err_px <= MAX_REPROJ_ERR_PX and self.z > 0


def detect_marker(img_bgr, cam: Camera, detector, side_m=MARKER_SIDE_M, marker_id=MARKER_ID):
    """지정한 ID의 마커를 찾아 자세(거리)를 계산한다. 없으면 None."""
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY) if img_bgr.ndim == 3 else img_bgr
    corners, ids, _ = detector.detectMarkers(gray)
    if ids is None:
        return None
    for c, i in zip(corners, ids.ravel()):
        if int(i) != marker_id:
            continue
        img_pts = c.reshape(4, 2).astype(np.float64)
        obj = marker_object_points(side_m)
        ok, rvec, tvec = cv2.solvePnP(obj, img_pts, cam.K, cam.dist, flags=cv2.SOLVEPNP_IPPE_SQUARE)
        if not ok:
            return None
        proj, _ = cv2.projectPoints(obj, rvec, tvec, cam.K, cam.dist)
        err = float(np.sqrt(np.mean(np.sum((proj.reshape(4, 2) - img_pts) ** 2, axis=1))))
        sides = np.linalg.norm(img_pts - np.roll(img_pts, -1, axis=0), axis=1)
        R, _ = cv2.Rodrigues(rvec)
        tilt = float(np.degrees(np.arccos(np.clip(abs(R[2, 2]), 0, 1))))
        return MarkerPose(int(i), img_pts, tvec.ravel(), rvec.ravel(), float(sides.mean()), err, tilt)
    return None


# ---------------------------------------------------------------- 정답과 추정을 같은 점에서

def marker_roi_points(m: MarkerPose, cam: Camera, side_m=MARKER_SIDE_M, roi=MARKER_ROI, grid=ROI_GRID):
    """마커 중앙 영역의 같은 점들에 대해 (화면 픽셀 좌표, 정답 Z)를 돌려준다.

    점은 마커 면 위의 격자(한 변의 roi 비율). 마커 자세(solvePnP)로
      - 화면 위치: 렌즈 왜곡까지 넣어 투영 → DA3 깊이 맵에서 읽을 픽셀
      - 정답 Z:   그 점의 카메라 정면 방향 거리
    를 계산한다. 보드가 기울어 있어도 점마다 정답이 따로 나오므로 DA3와 정확히 같은 지점끼리 비교된다.
    """
    h = side_m * roi / 2
    g = np.linspace(-h, h, grid)
    xx, yy = np.meshgrid(g, g)
    obj = np.stack([xx.ravel(), yy.ravel(), np.zeros(xx.size)], 1)
    R, _ = cv2.Rodrigues(m.rvec)
    z = (obj @ R.T + m.tvec)[:, 2]
    px, _ = cv2.projectPoints(obj, m.rvec, m.tvec, cam.K, cam.dist)
    return px.reshape(-1, 2), z


def roi_polygon(m: MarkerPose, cam: Camera, side_m=MARKER_SIDE_M, roi=MARKER_ROI):
    """비교 영역의 네 모서리 (확인용 그림)."""
    obj = marker_object_points(side_m * roi)
    px, _ = cv2.projectPoints(obj, m.rvec, m.tvec, cam.K, cam.dist)
    return px.reshape(4, 2)


def sample_depth(depth_map: np.ndarray, px: np.ndarray, frame_w: int, frame_h: int) -> np.ndarray:
    """프레임 픽셀 좌표의 깊이를 DA3 깊이 맵(모델 출력 해상도)에서 읽는다 (선형 보간, 픽셀 중심 기준).
    맵 밖이거나 값이 없으면 nan."""
    dh, dw = depth_map.shape[:2]
    mx = ((px[:, 0] + 0.5) * dw / frame_w - 0.5).astype(np.float32).reshape(-1, 1)
    my = ((px[:, 1] + 0.5) * dh / frame_h - 0.5).astype(np.float32).reshape(-1, 1)
    v = cv2.remap(depth_map.astype(np.float32), mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT,
                  borderValue=float("nan")).ravel()
    v[~(np.isfinite(v) & (v > 0))] = np.nan
    return v


# ---------------------------------------------------------------- 사람 매칭 (참고용)

def pick_person(detections, marker: MarkerPose):
    """마커를 든 사람의 박스를 고른다. (평가 지표에는 쓰지 않고, 서버 depth_median을 참고로 남길 때만 쓴다)

    마커는 몸 옆에 들기 때문에 박스 밖에 있을 수 있다. 그래서
    (1) 마커 중심 높이가 박스 세로 범위 안에 있고
    (2) 가로로 박스에서 가장 가까운 (안에 있으면 0) 사람을 고른다.
    가로 간격이 박스 너비보다 멀면 다른 사람으로 보고 버린다.
    """
    cx, cy = marker.center_px
    best, best_gap = None, None
    for d in detections:
        if d.get("class_id") != PERSON_CLASS_ID:
            continue
        x1, y1, x2, y2 = d["bbox"]
        if not (y1 <= cy <= y2):
            continue
        gap = 0.0 if x1 <= cx <= x2 else min(abs(cx - x1), abs(cx - x2))
        if gap > (x2 - x1):
            continue
        if best is None or gap < best_gap:
            best, best_gap = d, gap
    return best
