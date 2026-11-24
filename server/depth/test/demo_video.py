"""시연 영상: record_server.py가 저장한 시연 폴더의 프레임과 서버 결과로 영상 두 개를 만든다.

    stream.mp4   시연 중 앱이 서버로 보낸 안경 스트리밍 영상 그대로
    review.mp4   정성 평가용. 위: 경고 단계·장애물 방향·진동 모터·시각·프레임 번호
                 왼쪽: 같은 영상 + 탐지 박스(판단 색)·추적 ID·거리
                 오른쪽: 회피 판단을 위에서 본 그림 (앱 [회피 판단] 창과 같은 그림)

시간은 폰이 프레임을 받은 시각(captured_at_ms) 기준 실제 시간 그대로다 (VIDEO_FPS로 다시 맞춘다).
앱이 서버로 보내지 않고 건너뛴 프레임 자리에는 앞 프레임이 이어서 보인다.
즉 영상 속 프레임 = 서버가 실제로 처리하고 판단한 프레임이다.

record_server.py가 시연 연결이 끝나면 자동으로 만든다. 이미 기록한 시연이나 다시 만들 때는 직접:

    python demo_video.py 2026-11-11/01 2026-11-11/02          (날짜/번호, 번호는 시연목록.csv 참고)
    python demo_video.py recordings/2026-11-11/01_test_092006  (폴더 경로도 된다)

영상은 H.264(yuv420p)로 저장해 PowerPoint에 바로 넣을 수 있다. ffmpeg가 필요하다 (시스템 ffmpeg 또는 pip install imageio-ffmpeg).
ffmpeg가 없으면 OpenCV mp4v로 저장하는데, 이 영상은 PowerPoint에서 멈추거나 꺼질 수 있다.

영상 글자는 영문이다 (서버에 한글 글꼴이 없어도 깨지지 않게).
  URGENT 긴급 경고, NORMAL 일반 경고, OFF 경고 없음, WATCH 경로 안·경고 거리 밖, OUT 경로 밖, ? 판단 불가
"""
import argparse
import json
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

import cv2
import numpy as np

HERE = Path(__file__).resolve().parent

VIDEO_FPS = 15
PANE_W, PANE_H = 540, 960  # 영상 칸, 위에서 본 그림 칸 (둘 다 9:16)
HEADER_H = 110
X_RANGE_M = 2.0  # 위에서 본 그림: 몸 중심 기준 좌우 ±2m
BODY_HALF_M = 0.4  # 사용자 표시 (decision_logic 기본 몸 폭 0.8m의 절반, 그림용)

# 판단 설정을 meta.json에서 못 읽으면 decision_logic 기본값
DEFAULT_GEOMETRY = {"normal_m": 4.0, "urgent_m": 2.5, "path_half_width_m": 0.5, "center_half_width_m": 0.1}

# 색 (BGR). 앱과 같은 색
URGENT = (38, 38, 220)
NORMAL = (22, 115, 249)
OK = (74, 163, 22)
UNKNOWN = (128, 114, 107)
WATCH = (235, 99, 37)
EXCLUDED = (160, 160, 160)
BG = (27, 24, 24)
WHITE = (255, 255, 255)
CLASS_COLOR = {0: (0, 255, 0), 1: (0, 255, 255), 3: (0, 149, 255)}
CLASS_NAME = {0: "person", 1: "bicycle", 3: "motorcycle"}
MOTORS = ["L1", "L2", "C1", "C2", "R1", "R2"]
FONT = cv2.FONT_HERSHEY_SIMPLEX


def level_color(level):
    return URGENT if level == "urgent" else NORMAL if level == "normal" else OK


def object_color(o):
    """박스·막대 색: 경고 후보 = 단계 색, 관찰 = 파랑, 경로 밖 등 = 회색, 판단 불가 = 짙은 회색"""
    s = (o or {}).get("status")
    return {"candidate": level_color(o.get("level")), "watch": WATCH, "excluded": EXCLUDED}.get(s, UNKNOWN)


def object_tag(o):
    s = (o or {}).get("status")
    if s == "candidate":
        return "URG" if o.get("level") == "urgent" else "NORM"
    if s == "watch":
        return "WATCH"
    if s == "excluded":
        return "OUT" if o.get("reason") == "outside_path" else ""
    return "?" if s else ""


def text(img, s, org, scale=0.55, color=WHITE, thick=1, outline=True):
    if outline:
        cv2.putText(img, s, org, FONT, scale, (0, 0, 0), thick + 2, cv2.LINE_AA)
    cv2.putText(img, s, org, FONT, scale, color, thick, cv2.LINE_AA)


def imread(path):
    """한글 경로도 읽히게"""
    try:
        return cv2.imdecode(np.fromfile(str(path), np.uint8), cv2.IMREAD_COLOR)
    except Exception:
        return None


def fit(img, w, h):
    """비율을 지켜 w×h 칸 가운데에 넣는다. (배율, x 여백, y 여백, 결과)"""
    out = np.zeros((h, w, 3), np.uint8)
    if img is None:
        text(out, "no frame", (w // 2 - 50, h // 2), 0.7)
        return 1.0, 0, 0, out
    s = min(w / img.shape[1], h / img.shape[0])
    nw, nh = int(round(img.shape[1] * s)), int(round(img.shape[0] * s))
    ox, oy = (w - nw) // 2, (h - nh) // 2
    out[oy:oy + nh, ox:ox + nw] = cv2.resize(img, (nw, nh), interpolation=cv2.INTER_AREA)
    return s, ox, oy, out


# ---------------------------------------------------------------- 그리기

def draw_header(w, row, t_s, decision):
    img = np.zeros((HEADER_H, w, 3), np.uint8)
    cmd = (decision or {}).get("command") or {}
    level = cmd.get("level", "off")
    if decision is None or decision.get("status") == "error":
        color, title = UNKNOWN, "NO DECISION"
    else:
        color = level_color(level) if decision.get("status") not in ("degraded",) or level != "off" else UNKNOWN
        title = "OFF" if level == "off" else f"{level.upper()}  {str(cmd.get('direction') or '-').upper()}"
    img[:] = color
    text(img, title, (20, 50), 1.3, WHITE, 3)
    motors = " ".join(cmd.get("motors") or []) or "-"
    status = (decision or {}).get("status", "-")
    reason = (decision or {}).get("reason", "-")
    text(img, f"motors {motors}   status {status} / {reason}", (20, 92), 0.6)
    tgt = (decision or {}).get("target")
    right = f"t {t_s:6.2f}s   frame #{row['frame_id']}"
    text(img, right, (w - 330, 40), 0.65)
    if tgt:
        d = tgt.get("distance_m")
        text(img, f"target {CLASS_NAME.get(tgt.get('class_id'), '?')} #{tgt.get('track_id')} "
                  f"{d:.2f}m" if d is not None else "target", (w - 330, 80), 0.6)
    return img


def draw_frame(img, response):
    """영상 + 탐지 박스. 박스 색 = 그 물체의 판단, 굵은 박스 = 판단 대상."""
    s, ox, oy, out = fit(img, PANE_W, PANE_H)
    dets = response.get("detections") or []
    decision = response.get("decision") or {}
    objs = {o.get("index"): o for o in decision.get("objects") or []}
    tgt = decision.get("target") or {}
    level = (decision.get("command") or {}).get("level", "off")
    for i, d in enumerate(dets):
        b = d.get("bbox")
        if not b or len(b) != 4:
            continue
        o = objs.get(i)
        color = object_color(o) if o and o.get("status") in ("candidate", "unknown") else CLASS_COLOR.get(d.get("class_id"), (255, 255, 0))
        is_target = (level != "off" and tgt.get("track_id") is not None
                     and d.get("track_id") == tgt.get("track_id") and d.get("class_id") == tgt.get("class_id"))
        p1 = (int(b[0] * s + ox), int(b[1] * s + oy))
        p2 = (int(b[2] * s + ox), int(b[3] * s + oy))
        cv2.rectangle(out, p1, p2, color, 5 if is_target else 2)
        dist = d.get("depth_median")
        label = f"{d.get('class_name', '?')} #{d.get('track_id', '-')} " + (f"{dist:.1f}m" if dist is not None else "-")
        tag = object_tag(o)
        label += f" {tag}" if tag else ""
        (tw, th), _ = cv2.getTextSize(label, FONT, 0.5, 1)
        top = p1[1] - th - 8 if p1[1] - th - 8 >= oy else p1[1]
        cv2.rectangle(out, (p1[0], top), (p1[0] + tw + 6, top + th + 8), color, -1)
        cv2.putText(out, label, (p1[0] + 3, top + th + 3), FONT, 0.5, (0, 0, 0), 1, cv2.LINE_AA)
    return out


def draw_topview(response, geo):
    """회피 판단을 위에서 본 그림. 아래 가운데가 사용자, 위쪽이 앞.
    가로 = 몸 중심 기준 좌우 위치(m, 오른쪽 +), 세로 = 앞쪽 거리(m).
    가운데 띠 = 진행 경로(몸 폭 + 여유), 점선 = 정면 구간, 가로선 = 긴급·일반 경고 거리.
    막대 하나 = 물체 하나의 좌우 범위(서버 decision_logic이 계산한 lateral_min~max)."""
    img = np.full((PANE_H, PANE_W, 3), BG, np.uint8)
    normal, urgent = geo["normal_m"], geo["urgent_m"]
    half, center = geo["path_half_width_m"], geo["center_half_width_m"]
    y_max = max(6.0, normal + 2.0)
    left, right, top, bottom = 50, PANE_W - 20, 40, PANE_H - 150

    def px(x):
        return int(left + (x + X_RANGE_M) / (2 * X_RANGE_M) * (right - left))

    def py(z):
        return int(bottom - z / y_max * (bottom - top))

    # 진행 경로 구역 (긴급·일반·그 너머)
    overlay = img.copy()
    cv2.rectangle(overlay, (px(-half), py(urgent)), (px(half), py(0)), URGENT, -1)
    cv2.rectangle(overlay, (px(-half), py(normal)), (px(half), py(urgent)), NORMAL, -1)
    cv2.rectangle(overlay, (px(-half), py(y_max)), (px(half), py(normal)), (90, 90, 90), -1)
    cv2.addWeighted(overlay, 0.25, img, 0.75, 0, img)
    # 1m 격자
    for z in range(0, int(y_max) + 1):
        cv2.line(img, (left, py(z)), (right, py(z)), (60, 60, 60), 1)
        text(img, f"{z}m", (6, py(z) + 5), 0.45, (190, 190, 190), outline=False)
    for x in (-2, -1, 0, 1, 2):
        cv2.line(img, (px(x), top), (px(x), bottom), (50, 50, 50), 1)
    # 진행 경로 경계, 정면 구간(점선)
    for x in (-half, half):
        cv2.line(img, (px(x), top), (px(x), bottom), (220, 220, 220), 2)
    for x in (-center, center):
        for y in range(top, bottom, 14):
            cv2.line(img, (px(x), y), (px(x), min(y + 7, bottom)), (220, 220, 220), 1)
    # 경고 거리
    cv2.line(img, (left, py(urgent)), (right, py(urgent)), URGENT, 2)
    text(img, f"URGENT {urgent:.1f}m", (px(half) + 6, py(urgent) - 6), 0.5, URGENT)
    cv2.line(img, (left, py(normal)), (right, py(normal)), NORMAL, 2)
    text(img, f"NORMAL {normal:.1f}m", (px(half) + 6, py(normal) - 6), 0.5, NORMAL)
    text(img, "LEFT", (left + 4, top - 12), 0.5, (190, 190, 190), outline=False)
    text(img, "RIGHT", (right - 52, top - 12), 0.5, (190, 190, 190), outline=False)

    decision = response.get("decision") or {}
    dets = response.get("detections") or []
    tgt = decision.get("target") or {}
    cmd = decision.get("command") or {}
    unknown = 0
    for o in decision.get("objects") or []:
        lo, hi, z = o.get("lateral_min_m"), o.get("lateral_max_m"), o.get("distance_m")
        if lo is None or hi is None or z is None:
            unknown += o.get("status") == "unknown"
            continue
        color = object_color(o)
        zc = min(z, y_max)
        x1, x2 = px(max(lo, -X_RANGE_M)), px(min(hi, X_RANGE_M))
        if x2 - x1 < 4:
            x2 = x1 + 4
        y1, y2 = py(zc) - 7, py(zc) + 7
        cv2.rectangle(img, (x1, y1), (x2, y2), color, -1)
        if lo < -X_RANGE_M:
            text(img, "<", (left - 14, py(zc) + 5), 0.5, color)
        if hi > X_RANGE_M:
            text(img, ">", (right + 2, py(zc) + 5), 0.5, color)
        i = o.get("index")
        d = dets[i] if isinstance(i, int) and 0 <= i < len(dets) else {}
        is_target = (cmd.get("level", "off") != "off" and tgt.get("track_id") is not None
                     and o.get("track_id", d.get("track_id")) == tgt.get("track_id"))
        if is_target:
            cv2.rectangle(img, (x1 - 4, y1 - 4), (x2 + 4, y2 + 4), WHITE, 3)
        text(img, f"#{o.get('track_id', d.get('track_id', '-'))} {z:.1f}m", (min(x2 + 6, right - 80), y1 - 4), 0.45)

    # 사용자 (몸 폭 0.8m) + 진동 모터
    cv2.rectangle(img, (px(-BODY_HALF_M), bottom + 6), (px(BODY_HALF_M), bottom + 26), (230, 230, 230), -1)
    text(img, "USER", (px(0) - 22, bottom + 44), 0.5, (230, 230, 230), outline=False)
    lit = set(cmd.get("motors") or [])
    mcol = level_color(cmd.get("level"))
    mw, gap = 60, 12
    x0 = PANE_W // 2 - (6 * mw + 5 * gap) // 2
    for k, m in enumerate(MOTORS):
        x = x0 + k * (mw + gap)
        on = m in lit
        cv2.rectangle(img, (x, bottom + 64), (x + mw, bottom + 104), mcol if on else (70, 70, 70), -1 if on else 2)
        text(img, m, (x + 16, bottom + 92), 0.6, WHITE if on else (150, 150, 150), outline=False)
    if unknown:
        text(img, f"{unknown} object(s) not drawable (no distance/calibration)", (10, PANE_H - 16), 0.45, (190, 190, 190))
    return img


# ---------------------------------------------------------------- 영상

def load_demo(demo_dir: Path):
    rows = []
    for line in (demo_dir / "results.jsonl").read_text(encoding="utf-8").splitlines():
        if line.strip():
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError:  # 기록 중 끊겨 마지막 줄이 잘린 경우
                continue
    rows.sort(key=lambda r: r["frame_id"])
    geo = dict(DEFAULT_GEOMETRY)
    try:
        dec = json.loads((demo_dir / "meta.json").read_text(encoding="utf-8")).get("decision") or {}
        geo.update({k: dec[k] for k in DEFAULT_GEOMETRY if k in dec})
    except Exception:
        pass
    return rows, geo


def find_ffmpeg():
    """H.264로 저장할 ffmpeg 실행 파일. 시스템 ffmpeg → imageio-ffmpeg(pip) 순서로 찾고, 없으면 None"""
    exe = shutil.which("ffmpeg")
    if exe:
        return exe
    try:
        import imageio_ffmpeg

        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


class FfmpegWriter:
    """프레임(BGR)을 ffmpeg에 넘겨 H.264(yuv420p) mp4로 저장한다. PowerPoint·브라우저·휴대폰에서 바로 재생된다."""

    def __init__(self, exe, path, size):
        w, h = size
        cmd = [exe, "-y", "-loglevel", "error",
               "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", str(VIDEO_FPS), "-i", "-",
               "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
               "-movflags", "+faststart", str(path)]
        self.path = path
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stderr=subprocess.PIPE)

    def write(self, img):
        self.proc.stdin.write(np.ascontiguousarray(img).tobytes())

    def release(self):
        self.proc.stdin.close()
        err = self.proc.stderr.read().decode("utf-8", "replace").strip()
        if self.proc.wait() != 0:
            raise RuntimeError(f"ffmpeg로 영상을 만들지 못했습니다: {self.path}\n{err}")


def open_writer(path_tmp, size, ffmpeg):
    if ffmpeg:
        return FfmpegWriter(ffmpeg, path_tmp, size)
    # ffmpeg가 없으면 OpenCV mp4v로 저장 (일반 플레이어는 되지만 PowerPoint에서는 멈추거나 꺼질 수 있다)
    w = cv2.VideoWriter(str(path_tmp), cv2.VideoWriter_fourcc(*"mp4v"), VIDEO_FPS, size)
    if not w.isOpened():
        raise RuntimeError(f"영상 파일을 만들 수 없습니다 (OpenCV mp4v): {path_tmp}")
    return w


def make_videos(demo_dir, log=print):
    """시연 폴더에 stream.mp4, review.mp4를 (다시) 만든다. 프레임이 없으면 아무것도 하지 않는다."""
    demo_dir = Path(demo_dir)
    rows, geo = load_demo(demo_dir)
    rows = [r for r in rows if (demo_dir / "frames" / f"{r['frame_id']:06d}.jpg").exists()]
    if not rows:
        log(f"  [영상] 프레임이 없어 건너뜀: {demo_dir.name}")
        return None

    times = np.maximum.accumulate(np.array([r["captured_at_ms"] for r in rows], float))
    t0 = times[0]
    n_out = int((times[-1] - t0) / 1000 * VIDEO_FPS) + 1

    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        log("  [영상] ffmpeg가 없어 mp4v로 저장합니다 (PowerPoint에서 재생 안 될 수 있음). "
            "H.264로 저장하려면: pip install imageio-ffmpeg 또는 sudo apt install ffmpeg")
    # 한글 경로에 못 쓰는 경우가 있어 임시 폴더에 쓴 뒤 옮긴다
    tmp = Path(tempfile.mkdtemp(prefix="demo_video_"))
    try:
        stream_w = open_writer(tmp / "stream.mp4", (PANE_W, PANE_H), ffmpeg)
        review_w = open_writer(tmp / "review.mp4", (2 * PANE_W, HEADER_H + PANE_H), ffmpeg)
        k, cur = -1, None
        for j in range(n_out):
            t = t0 + j * 1000 / VIDEO_FPS
            nk = k
            while nk + 1 < len(rows) and times[nk + 1] <= t:
                nk += 1
            nk = max(nk, 0)
            if nk != k or cur is None:  # 새 프레임일 때만 다시 그린다
                k = nk
                row = rows[k]
                img = imread(demo_dir / "frames" / f"{row['frame_id']:06d}.jpg")
                resp = row.get("response") or {}
                stream_img = fit(img, PANE_W, PANE_H)[3]
                review = np.vstack([
                    draw_header(2 * PANE_W, row, (times[k] - t0) / 1000, resp.get("decision")),
                    np.hstack([draw_frame(img, resp), draw_topview(resp, geo)]),
                ])
                cur = (stream_img, review)
            stream_w.write(cur[0])
            review_w.write(cur[1])
        stream_w.release()
        review_w.release()
        for name in ("stream.mp4", "review.mp4"):
            shutil.move(str(tmp / name), str(demo_dir / name))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    sec = n_out / VIDEO_FPS
    codec = "H.264" if ffmpeg else "mp4v"
    log(f"  [영상] {demo_dir.name}: stream.mp4, review.mp4 ({sec:.1f}초, 서버 처리 프레임 {len(rows)}장, {codec})")
    return {"seconds": round(sec, 1), "frames": len(rows), "fps": VIDEO_FPS, "codec": codec}


def main():
    ap = argparse.ArgumentParser(description="시연 폴더로 stream.mp4(안경 영상)와 review.mp4(판단 시각화)를 만든다")
    ap.add_argument("demos", nargs="+", help="날짜/번호 (예: 2026-11-11/01) 또는 시연 폴더 경로")
    ap.add_argument("--root", default=str(HERE / "recordings"))
    args = ap.parse_args()
    for name in args.demos:
        p = Path(name)
        if not (p / "results.jsonl").exists():
            from evaluate import resolve_session  # 날짜/번호 → 폴더 (evaluate.py와 같은 규칙)

            p = resolve_session(Path(args.root), name)
        make_videos(p)


if __name__ == "__main__":
    os.environ.setdefault("OPENCV_LOG_LEVEL", "ERROR")
    main()
