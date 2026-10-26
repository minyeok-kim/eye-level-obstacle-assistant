"""Depth Anything V3 metric depth 추론.

출력:
    <out>/depth/<name>.npy   # float32, meter, 원본 해상도
    <out>/vis/<name>.png     # RGB | depth 컬러맵
"""
import argparse
from pathlib import Path

import cv2
import numpy as np
import torch
from tqdm import tqdm

from da3_utils import colorize, load_intrinsics, load_model, resize_depth, to_metric

IMAGE_EXT = {".png", ".jpg", ".jpeg"}
DEFAULT_INTRINSICS = Path(__file__).parent / "calib" / "intrinsics.json"  # Meta 글래스 360x640


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--images", required=True, help="입력 이미지 폴더")
    parser.add_argument("--intrinsics", default=str(DEFAULT_INTRINSICS),
                        help="카메라 intrinsics.json (기본: calib/intrinsics.json, Meta 글래스 캘리브레이션 결과)")
    parser.add_argument("--model", default="depth-anything/DA3METRIC-LARGE")
    parser.add_argument("--out", default="output/run")
    parser.add_argument("--process_res", type=int, default=504, help="모델 입력 긴 변 길이 (DA3 기본 504)")
    parser.add_argument("--allow_scaled_intrinsics", action="store_true",
                        help="이미지와 intrinsics 해상도가 달라도 비율 환산으로 진행 (crop 이 섞이면 틀림)")
    args = parser.parse_args()

    is_metric_head = "METRIC" in args.model.upper()
    if is_metric_head and args.intrinsics is None:
        raise SystemExit("[ERROR] DA3METRIC 모델은 focal 변환을 위해 --intrinsics 가 필요합니다.")
    intr = load_intrinsics(args.intrinsics) if args.intrinsics else None

    files = sorted(p for p in Path(args.images).iterdir() if p.suffix.lower() in IMAGE_EXT)
    out = Path(args.out)
    (out / "depth").mkdir(parents=True, exist_ok=True)
    (out / "vis").mkdir(parents=True, exist_ok=True)

    model, device = load_model(args.model)
    print(f"[INFO] model={args.model} device={device} images={len(files)}")

    # 한 장씩 추론: inference() 에 여러 장을 넣으면 같은 장면의 멀티뷰로 취급됨
    for p in tqdm(files):
        img = cv2.imread(str(p))
        h, w = img.shape[:2]
        if intr and (intr["width"], intr["height"]) != (w, h):
            msg = f"{p.name}: 이미지 {w}x{h} ≠ intrinsics {intr['width']}x{intr['height']}"
            if not args.allow_scaled_intrinsics:
                raise SystemExit(f"[ERROR] {msg} — 같은 해상도의 intrinsics 를 쓰거나 --allow_scaled_intrinsics")
            print(f"[WARN] {msg} (비율 환산 적용)")

        with torch.inference_mode():
            pred = model.inference([str(p)], process_res=args.process_res)

        d = np.asarray(pred.depth[0], dtype=np.float32)
        if is_metric_head:
            d = to_metric(d, intr)  # DA3METRIC: focal * out / 300 (NESTED 는 이미 meter)
        d = resize_depth(d, w, h)

        np.save(out / "depth" / f"{p.stem}.npy", d)
        cv2.imwrite(str(out / "vis" / f"{p.stem}.png"), np.hstack([img, colorize(d)]))

    print(f"[DONE] {out}")


if __name__ == "__main__":
    main()
