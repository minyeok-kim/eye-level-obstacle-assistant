"""거리 추정 성능 평가: 마커 영역의 정답 거리 vs 같은 영역의 DA3 거리.

입력: record_server.py가 서버에 저장한 시연 기록 (recordings/<날짜>/<번호>_<이름>_<시각>/: frames/, depth/, results.jsonl)
  - 정답(GT): 마커 중앙 영역(한 변의 60%) 격자 점들의 카메라 정면 방향 거리 Z (solvePnP 자세로 점마다 계산) → 중앙값
  - 추정:     같은 점들을 DA3 깊이 맵(서버가 그 프레임에서 계산한 것)에서 읽은 값 → 중앙값
  정답과 추정이 화면의 같은 점, 같은 종류의 값(정면 방향 거리 Z)이다. 사람 박스는 쓰지 않는다.
  (서버가 앱에 보낸 사람의 depth_median은 frames.csv에 참고 열로만 남긴다)

시연은 <날짜>/<번호>로 고른다 (폴더 이름 전체를 써도 된다). 번호·이름은 날짜 폴더의 시연목록.csv 참고.
정지 실험은 뒤에 줄자 거리(카메라 → 보드)를 붙인다 (2026-11-08/03:4.0).
  → 보드 거리를 줄자와 비교해 "보드로 구한 거리를 정답으로 믿어도 되는지" 먼저 확인하고,
    DA3(마커 영역)도 줄자 거리와 비교한다.

    python evaluate.py 2026-11-08/01:2 2026-11-08/02:4 2026-11-08/03:6 2026-11-08/04:8 2026-11-08/05 --out reports/day1
    python evaluate.py 2026-11-08/05 --overlay-every 15

결과: <out>/frames.csv, summary.md, summary.json, scatter.png, error_by_bin.png, timeseries_*.png, overlay/
"""
import argparse
import csv
import json
from pathlib import Path

import cv2
import numpy as np

import common as C


# ---------------------------------------------------------------- 읽기

def parse_session_arg(arg):
    name, _, true_m = arg.partition(":")
    return name, (float(true_m) if true_m else None)


def resolve_session(root: Path, name: str) -> Path:
    """'날짜/번호' 또는 '날짜/폴더 이름' → 시연 폴더"""
    d = root / name
    if (d / "results.jsonl").exists():
        return d
    parent, key = d.parent, d.name
    if parent.is_dir():
        hits = [p for p in parent.iterdir() if p.is_dir() and (p.name == key or p.name.startswith(f"{int(key):02d}_" if key.isdigit() else key + "_"))]
        if len(hits) == 1 and (hits[0] / "results.jsonl").exists():
            return hits[0]
        if len(hits) > 1:
            raise SystemExit(f"[중지] '{name}'에 맞는 시연이 여러 개입니다: {', '.join(h.name for h in hits)}")
    listing = parent / "시연목록.csv"
    hint = f"  ({listing} 참고)" if listing.exists() else ""
    raise SystemExit(f"[중지] 시연 기록을 찾지 못했습니다: {d}{hint}")


def load_session(root: Path, name: str):
    d = resolve_session(root, name)
    rows = [json.loads(line) for line in (d / "results.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    rows.sort(key=lambda r: r["frame_id"])
    return d, rows


# ---------------------------------------------------------------- 프레임 단위 분석

def analyze_frame(session_dir, row, detector, side_m, true_m):
    resp = row.get("response", {})
    rec = {"frame_id": row["frame_id"], "t_ms": row["captured_at_ms"], "width": row.get("width"),
           "height_px": row.get("height"), "server_error": resp.get("error"), "note": None}

    img = C.imread(session_dir / "frames" / f"{row['frame_id']:06d}.jpg")
    if img is not None:  # 기록된 값보다 실제 JPEG 크기를 믿는다
        rec["width"], rec["height_px"] = img.shape[1], img.shape[0]
    rec["resolution"] = f"{rec['width']}x{rec['height_px']}"
    # 프레임 해상도에 맞는 캘리브레이션 (Low/Medium/High 모드별 파일)
    cam = C.camera_for(rec["width"], rec["height_px"]) if rec["width"] and rec["height_px"] else None
    rec["intrinsics"] = rec["resolution"] if cam else None
    m = C.detect_marker(img, cam, detector, side_m) if img is not None and cam is not None else None
    ok = bool(m and m.ok)
    rec.update({"marker_found": m is not None, "marker_ok": ok,
                "marker_side_px": m.side_px if m else None,
                "marker_reproj_px": m.reproj_err_px if m else None,
                "marker_tilt_deg": m.tilt_deg if m else None})
    if cam is None:
        rec["note"] = f"{rec['resolution']}에 맞는 캘리브레이션 없음 → 보드 거리 계산 안 함"

    # 이 프레임의 DA3 깊이 맵 (record_server가 저장)
    depth = None
    rel = row.get("depth_map")
    if rel and (session_dir / rel).exists():
        depth = np.load(session_dir / rel).astype(np.float32)
    rec["depth_map"] = depth is not None
    rec["depth_shape"] = f"{depth.shape[1]}x{depth.shape[0]}" if depth is not None else None

    # 정답과 추정: 마커 중앙 영역의 같은 점들
    rec.update({"board_z": None, "da3": None, "da3_n": 0, "da3_iqr": None})
    if ok:
        px, z = C.marker_roi_points(m, cam, side_m)
        rec["board_z"] = float(np.median(z))
        if depth is not None:
            v = C.sample_depth(depth, px, rec["width"], rec["height_px"])
            good = np.isfinite(v)
            rec["da3_n"] = int(good.sum())
            if rec["da3_n"] >= C.MIN_DA3_SAMPLES:
                rec["da3"] = float(np.median(v[good]))
                q1, q3 = np.percentile(v[good], [25, 75])
                rec["da3_iqr"] = float(q3 - q1)  # 영역 안 DA3 값의 퍼짐 (평평한 보드면 작아야 함)
            else:
                rec["note"] = f"깊이 맵에서 마커 영역 유효 점 {rec['da3_n']}개 → 비교 안 함"
        elif rec["note"] is None:
            rec["note"] = "깊이 맵 없음 (DEPTH_EVERY_N>1 또는 거리 추정 꺼짐)"

    # 정답: 정지 실험은 줄자(카메라 → 보드), 이동 실험은 보드
    rec["gt"], rec["gt_source"] = (true_m, "tape") if true_m is not None else (rec["board_z"], "board" if rec["board_z"] else None)

    # 참고: 서버가 앱에 보낸 사람의 depth_median (평가 지표에는 쓰지 않음)
    dets = resp.get("detections", []) or []
    person = C.pick_person(dets, m) if m is not None else None
    rec.update({"n_people": sum(1 for d in dets if d.get("class_id") == C.PERSON_CLASS_ID),
                "track_id": person.get("track_id") if person else None,
                "bbox": person.get("bbox") if person else None,
                "person_depth_median": person.get("depth_median") if person else None})
    return rec, img, m, cam


def fmt(v, nd=2):
    return "-" if v is None else f"{v:.{nd}f}"


def draw_overlay(img, m, cam, rec, side_m, path):
    """초록: 마커, 주황: 비교 영역 (정답과 DA3를 이 안의 같은 점에서 잼)"""
    vis = img.copy()
    if m is not None:
        cv2.polylines(vis, [m.corners.astype(np.int32)], True, (0, 255, 0) if m.ok else (0, 0, 255), 2)
        if m.ok:
            cv2.polylines(vis, [C.roi_polygon(m, cam, side_m).astype(np.int32)], True, (0, 160, 255), 1)
    for i, s in enumerate([f"#{rec['frame_id']}  GT {fmt(rec['gt'])}m ({rec['gt_source']})",
                           f"board {fmt(rec['board_z'])}m  DA3 {fmt(rec['da3'])}m (n={rec['da3_n']})"]):
        cv2.putText(vis, s, (6, 18 + 18 * i), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 0, 0), 3)
        cv2.putText(vis, s, (6, 18 + 18 * i), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 1)
    C.imwrite(path, vis)


# ---------------------------------------------------------------- 지표

def metrics(gt, est):
    gt, est = np.asarray(gt, float), np.asarray(est, float)
    if gt.size == 0:
        return {"n": 0}
    err = est - gt
    ratio = np.maximum(est / gt, gt / est)
    return {
        "n": int(gt.size),
        "mae_m": float(np.mean(np.abs(err))),            # 평균 절대 오차
        "rmse_m": float(np.sqrt(np.mean(err ** 2))),
        "bias_m": float(np.mean(err)),                   # +: 실제보다 멀게, -: 가깝게 추정
        "std_m": float(np.std(err)),                     # 오차의 흔들림
        "median_abs_m": float(np.median(np.abs(err))),
        "absrel": float(np.mean(np.abs(err) / gt)),      # 평균 상대 오차
        "delta1": float(np.mean(ratio < 1.25)),          # 25% 안에 든 비율 (depth 분야 표준 지표)
    }


def by_bins(gt, est):
    out = []
    for lo, hi in zip(C.DIST_BINS_M[:-1], C.DIST_BINS_M[1:]):
        sel = [(g, e) for g, e in zip(gt, est) if lo <= g < hi]
        if sel:
            m = metrics(*zip(*sel))
            m["bin"] = f"{lo}–{hi}m"
            out.append(m)
    return out


def pairs_of(recs, cond=lambda r: True):
    p = [(r["gt"], r["da3"]) for r in recs if r["gt"] is not None and r["da3"] is not None and cond(r)]
    return list(zip(*p)) if p else ([], [])


# ---------------------------------------------------------------- 그래프

def setup_mpl():
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    C.setup_korean_font()
    return plt


BLUE, BLACK, GREEN = "#2563eb", "#111827", "#16a34a"


def plot_scatter(plt, recs, out):
    gt, est = pairs_of(recs)
    fig, ax = plt.subplots(figsize=(6, 6))
    mx = max([1.0, *gt, *est]) * 1.05
    ax.fill_between([0, mx], [0, mx / 1.25], [0, mx * 1.25], color="k", alpha=0.06, label="±25% 범위")
    ax.plot([0, mx], [0, mx], color="k", lw=1, label="정확히 일치")
    ax.scatter(gt, est, s=8, alpha=0.5, color=BLUE, label="프레임")
    if mx > C.MAX_RANGE_M:
        ax.axvspan(C.MAX_RANGE_M, mx, color="#f59e0b", alpha=0.07)
        ax.text(C.MAX_RANGE_M, mx * 0.03, f" {C.MAX_RANGE_M:g}m 초과: 참고", fontsize=8, color="#b45309")
    ax.set(xlim=(0, mx), ylim=(0, mx), xlabel="정답 거리: 보드 / 줄자 (m)", ylabel="DA3 거리, 같은 마커 영역 (m)",
           title="마커 영역: 정답 거리 vs DA3 거리")
    ax.legend(loc="upper left", fontsize=8)
    ax.grid(alpha=0.3)
    fig.tight_layout()
    fig.savefig(out, dpi=150)
    plt.close(fig)


def plot_bins(plt, bins, out):
    fig, ax = plt.subplots(figsize=(8, 4))
    x = np.arange(len(bins))
    bias = [b["bias_m"] for b in bins]
    mae = [b["mae_m"] for b in bins]
    ax.bar(x - 0.2, mae, 0.4, color=BLUE, label="평균 절대 오차 (m)")
    ax.bar(x + 0.2, bias, 0.4, color="#93c5fd", label="편향 (m, +는 멀게 추정)")
    for i, b in enumerate(bins):
        ax.text(i - 0.2, b["mae_m"], f"{b['absrel']*100:.0f}%\nn={b['n']}", ha="center", va="bottom", fontsize=7)
    ax.axhline(0, color="k", lw=0.6)
    ax.set_xticks(x, [b["bin"] for b in bins])
    ax.set(ylabel="m", title="거리 구간별 DA3 오차 (막대 위: 상대 오차, 프레임 수)")
    ax.legend(fontsize=8)
    ax.grid(axis="y", alpha=0.3)
    fig.tight_layout()
    fig.savefig(out, dpi=150)
    plt.close(fig)


def plot_timeseries(plt, name, recs, out):
    t0 = recs[0]["t_ms"]
    fig, ax = plt.subplots(figsize=(10, 4))
    for key, label, color, style in (("board_z", "보드 거리 (정답)", BLACK, "-"), ("da3", "DA3 (같은 마커 영역)", BLUE, ".")):
        pts = [((r["t_ms"] - t0) / 1000, r[key]) for r in recs if r[key] is not None]
        if pts:
            ax.plot(*zip(*pts), style, color=color, label=label, ms=3, lw=1.5)
    ax.set(xlabel="시간 (s)", ylabel="거리 (m)", title=f"{name}: 시간에 따른 거리")
    ax.legend(fontsize=8)
    ax.grid(alpha=0.3)
    fig.tight_layout()
    fig.savefig(out, dpi=150)
    plt.close(fig)


# ---------------------------------------------------------------- 보고서

def pct(v):
    return "-" if v is None else f"{v * 100:.1f}%"


def write_markdown(path, s):
    L = ["# 거리 추정 평가: 마커 영역의 정답 거리 vs DA3 거리", "",
         f"정답과 DA3 모두 **마커 중앙 영역(한 변의 {C.MARKER_ROI*100:.0f}%)의 같은 점들**에서 잰 카메라 정면 방향 거리(Z)의 중앙값이다.", ""]
    L += ["## 세션", "", "| 세션 | 종류 | 프레임 | 보드 인식 | 깊이 맵 있음 | 비교 가능 |", "|---|---|---|---|---|---|"]
    for x in s["sessions"]:
        L.append(f"| {x['name']} | {x['kind']} | {x['frames']} | {pct(x['board_rate'])} | {pct(x['depth_rate'])} | {x['pairs']} |")
    if s["board_check"]:
        L += ["", "## 1. 보드 검증: 보드 거리 vs 줄자", "",
              "보드로 잰 거리가 줄자와 맞아야 이동 실험에서 보드 거리를 정답으로 쓸 수 있다.", "",
              "| 세션 | 줄자 | 보드 평균 | 오차 | 표준편차 | n |", "|---|---|---|---|---|---|"]
        for b in s["board_check"]:
            L.append(f"| {b['name']} | {b['true_m']:.2f}m | {b['board_mean_m']:.3f}m | {b['err_m']:+.3f}m ({b['err_rel']*100:+.1f}%) | "
                     f"{b['board_std_m']:.3f}m | {b['n']} |")
    L += ["", "## 2. DA3 거리 정확도", "",
          f"측정 범위는 {C.MAX_RANGE_M:g}m까지. 그보다 먼 프레임은 보드 거리 오차가 커지므로 '참고'로 따로 낸다.", "",
          "| 구분 | n | MAE | RMSE | 편향 | 표준편차 | 상대오차 | δ<1.25 |", "|---|---|---|---|---|---|---|---|"]
    for label, m in s["overall"].items():
        if m["n"]:
            L.append(f"| {label} | {m['n']} | {m['mae_m']:.2f}m | {m['rmse_m']:.2f}m | {m['bias_m']:+.2f}m | {m['std_m']:.2f}m | "
                     f"{m['absrel']*100:.1f}% | {m['delta1']*100:.1f}% |")
    L += ["", "## 3. 거리 구간별 DA3 오차", "", "| 구간 | n | MAE | 편향 | 상대오차 | δ<1.25 |", "|---|---|---|---|---|---|"]
    for b in s["bins"]:
        L.append(f"| {b['bin']} | {b['n']} | {b['mae_m']:.2f}m | {b['bias_m']:+.2f}m | {b['absrel']*100:.1f}% | {b['delta1']*100:.1f}% |")
    if s.get("by_resolution"):
        L += ["", "## 참고: 해상도별 DA3 정확도", "",
              "스트림 도중 안경이 해상도를 바꾼 경우. 보드 거리와 DA3 거리 모두 프레임마다 그 해상도의 캘리브레이션으로 계산했다.", "",
              "| 해상도 | 프레임 | 캘리브레이션 | n | MAE | 편향 | 상대오차 | δ<1.25 |", "|---|---|---|---|---|---|---|---|"]
        for res, m in s["by_resolution"].items():
            row = (f"{m['mae_m']:.2f}m | {m['bias_m']:+.2f}m | {m['absrel']*100:.1f}% | {m['delta1']*100:.1f}%"
                   if m["n"] else "- | - | - | -")
            L.append(f"| {res} | {m['frames']} | {m['intrinsics']} | {m['n']} | {row} |")
    if s.get("no_depth_frames"):
        L += ["", f"> 깊이 맵이 없는 프레임 {s['no_depth_frames']}장은 비교에서 뺐다 (DEPTH_EVERY_N>1로 기록했거나 거리 추정이 꺼짐)."]
    L += ["", "## 지표 설명", "",
          "- **정답**: 마커 영역 격자 점마다 solvePnP 자세로 계산한 정면 방향 거리의 중앙값 (정지 실험은 줄자)",
          "- **DA3**: 같은 점들을 서버가 그 프레임에서 계산한 DA3 깊이 맵에서 읽은 값의 중앙값",
          "- **MAE**: 평균 절대 오차. |DA3 − 정답|의 평균",
          "- **편향**: (DA3 − 정답)의 평균. +면 실제보다 멀게, −면 가깝게 추정하는 경향",
          "- **상대오차(AbsRel)**: |DA3 − 정답| ÷ 정답 의 평균",
          "- **δ<1.25**: DA3가 정답의 ±25% 안에 든 프레임 비율 (depth 분야 표준 지표)",
          "", "## 그래프", "", "![보드 vs DA3](scatter.png)", "", "![구간별 오차](error_by_bin.png)", ""]
    for x in s["sessions"]:
        if x["kind"] == "이동" and x["pairs"]:
            L.append(f"![{x['name']}](timeseries_{x['name']}.png)")
    L += ["", f"> 보드 인식 기준: 마커 한 변 ≥ {C.MIN_MARKER_SIDE_PX:.0f}px, 재투영 오차 ≤ {C.MAX_REPROJ_ERR_PX}px. "
              f"마커 한 변 {s['marker_side_m']:.3f}m. 거리는 모두 카메라 정면 방향 거리(Z)."]
    path.write_text("\n".join(L) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("sessions", nargs="+", help="시연. 날짜/번호, 정지 실험은 날짜/번호:줄자거리 (예: 2026-11-08/03:4.0)")
    ap.add_argument("--root", default=str(C.HERE / "recordings"))
    ap.add_argument("--out", default=str(C.HERE / "reports" / "latest"))
    ap.add_argument("--marker-side", type=float, default=C.MARKER_SIDE_M, help="자로 실측한 마커 한 변 (m)")
    ap.add_argument("--overlay-every", type=int, default=0, help="N프레임마다 확인용 이미지 저장 (0 = 안 함)")
    args = ap.parse_args()

    det = C.make_detector()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    if args.overlay_every:
        (out / "overlay").mkdir(exist_ok=True)

    all_recs, sessions, board = [], [], []
    for arg in args.sessions:
        name, true_m = parse_session_arg(arg)
        sdir, rows = load_session(Path(args.root), name)
        name = sdir.name  # 보고서에는 시연 폴더 이름 (번호_이름_시각)
        print(f"  {name}: {len(rows)}장" + (f", 줄자 {true_m}m" if true_m is not None else ""), flush=True)
        recs = []
        for i, row in enumerate(rows):
            rec, img, m, cam = analyze_frame(sdir, row, det, args.marker_side, true_m)
            rec["session"] = name
            recs.append(rec)
            if args.overlay_every and img is not None and i % args.overlay_every == 0:
                draw_overlay(img, m, cam, rec, args.marker_side, out / "overlay" / f"{name}_{row['frame_id']:06d}.jpg")
        n = len(recs) or 1
        sessions.append({"name": name, "kind": "정지" if true_m is not None else "이동", "true_m": true_m,
                         "frames": len(recs),
                         "board_rate": sum(r["board_z"] is not None for r in recs) / n,
                         "depth_rate": sum(r["depth_map"] for r in recs) / n,
                         "da3_rate": sum(r["da3"] is not None for r in recs) / n,
                         "pairs": len(pairs_of(recs)[0])})
        if true_m is not None:
            bz = [r["board_z"] for r in recs if r["board_z"] is not None]
            if bz:
                board.append({"name": name, "true_m": true_m, "n": len(bz), "board_mean_m": float(np.mean(bz)),
                              "board_std_m": float(np.std(bz)), "err_m": float(np.mean(bz) - true_m),
                              "err_rel": float((np.mean(bz) - true_m) / true_m)})
        all_recs += recs

    summary = {"marker_side_m": args.marker_side, "sessions": sessions, "board_check": board, "overall": {}}
    R = C.MAX_RANGE_M
    groups = {"전체": lambda r: r["gt"] <= R,
              "정지 (정답=줄자)": lambda r: r["gt_source"] == "tape" and r["gt"] <= R,
              "이동 (정답=보드)": lambda r: r["gt_source"] == "board" and r["gt"] <= R,
              f"{R:g}m 초과 (참고)": lambda r: r["gt"] > R}
    for label, cond in groups.items():
        g, e = pairs_of(all_recs, cond)
        summary["overall"][label] = metrics(g, e)
    summary["bins"] = by_bins(*pairs_of(all_recs))
    # 해상도별 (스트림 도중 안경이 해상도를 바꾼 경우 나눠서 본다)
    res_list = sorted({r["resolution"] for r in all_recs}, key=lambda s: [int(v) for v in s.split("x")] if "None" not in s else [0])
    if len(res_list) > 1:
        summary["by_resolution"] = {}
        for res in res_list:
            rr = [r for r in all_recs if r["resolution"] == res]
            src = {r["intrinsics"] for r in rr} - {None}
            summary["by_resolution"][res] = dict(metrics(*pairs_of(rr, lambda r: r["gt"] <= R)), frames=len(rr),
                                                 intrinsics=",".join(sorted(src)) or "없음")
    summary["no_depth_frames"] = sum(1 for r in all_recs if r["board_z"] is not None and not r["depth_map"])

    keys = ["session", "frame_id", "t_ms", "width", "height_px", "resolution", "intrinsics", "gt", "gt_source", "board_z",
            "da3", "da3_n", "da3_iqr", "depth_map", "depth_shape",
            "marker_found", "marker_ok", "marker_side_px", "marker_reproj_px", "marker_tilt_deg",
            "n_people", "track_id", "bbox", "person_depth_median", "server_error", "note"]
    with open(out / "frames.csv", "w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=keys, extrasaction="ignore")
        w.writeheader()
        for r in all_recs:
            w.writerow({k: (json.dumps(r[k]) if k == "bbox" and r.get(k) else r.get(k)) for k in keys})
    (out / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")

    plt = setup_mpl()
    plot_scatter(plt, all_recs, out / "scatter.png")
    if summary["bins"]:
        plot_bins(plt, summary["bins"], out / "error_by_bin.png")
    for x in sessions:
        if x["kind"] == "이동" and x["pairs"]:
            plot_timeseries(plt, x["name"], [r for r in all_recs if r["session"] == x["name"]], out / f"timeseries_{x['name']}.png")
    write_markdown(out / "summary.md", summary)

    m = summary["overall"]["전체"]
    print(f"[완료] {out}")
    if m["n"]:
        print(f"  DA3: n={m['n']}  MAE {m['mae_m']:.2f}m  편향 {m['bias_m']:+.2f}m  상대오차 {m['absrel']*100:.1f}%  δ<1.25 {m['delta1']*100:.1f}%")
    else:
        print("  비교할 프레임이 없습니다 (보드 인식 / depth/ 깊이 맵 저장 여부 확인)")


if __name__ == "__main__":
    main()
