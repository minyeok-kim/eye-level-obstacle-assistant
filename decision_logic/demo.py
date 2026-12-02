"""가상 입력 → 논리 명령 데모. 실제 카메라·서버·BLE 연결 없음."""

import argparse
import json
from pathlib import Path

from . import CameraCalibration, DecisionConfig, DecisionEngine


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, help="입력 프레임 JSON 배열 파일")
    parser.add_argument("--intrinsics", type=Path, help="입력 영상에 대응하는 보정 파일")
    parser.add_argument("--distance-kind", choices=("z", "range"), default="z",
                        help="데모 가정. 실제 승호 거리 정의와 맞춰 설정할 것")
    args = parser.parse_args()
    camera = CameraCalibration.from_json(args.intrinsics) if args.intrinsics else CameraCalibration(
        width=360, height=640, fx=400, fy=400, cx=180, cy=320)
    config = DecisionConfig(distance_kind=args.distance_kind)
    engine = DecisionEngine(config, camera)
    if args.input:
        frames = json.loads(args.input.read_text(encoding="utf-8"))
        if not isinstance(frames, list):
            parser.error("입력 파일은 프레임 객체의 JSON 배열이어야 합니다.")
    else:
        def frame(fid, distance, box):
            return {"frame_id": fid, "image_width": 360, "image_height": 640,
                    "detections": [{"track_id": 17, "class_id": 0, "class_name": "person",
                                    "conf": 0.91, "bbox": box, "depth_median": distance}]}
        frames = [
            frame(0, 4.5, [150, 240, 210, 400]),
            frame(1, 3.5, [150, 240, 210, 400]),
            frame(2, 3.0, [150, 240, 210, 400]),
            frame(3, 2.0, [220, 240, 260, 400]),
            frame(4, 1.2, [220, 240, 260, 400]),
            frame(5, 4.5, [220, 240, 260, 400]),
        ]
    print(json.dumps({"demo_only": True, "config": {
        "preview_distance_m": config.preview_distance_m,
        "normal_distance_m": config.normal_distance_m,
        "urgent_distance_m": config.urgent_distance_m,
        "stop_distance_m": config.stop_distance_m,
        "user_width_m": config.user_width_m,
        "side_margin_m": config.side_margin_m,
        "center_half_width_m": config.center_half_width_m,
        "distance_kind": config.distance_kind,
    }}, ensure_ascii=False))
    for index, frame in enumerate(frames):
        # 결정론적 재생 시계. 촬영 시각이나 실제 지연 측정값이 아니다.
        result = engine.update(frame, now=index*0.1)
        print(json.dumps(result, ensure_ascii=False, allow_nan=False))
    print(json.dumps(engine.tick(now=len(frames)*0.1+config.stale_after_s),
                     ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
