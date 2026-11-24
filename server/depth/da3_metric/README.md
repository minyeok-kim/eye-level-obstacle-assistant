# da3_metric — Depth Anything V3 Metric 유틸 + 안경 캘리브레이션

`app_server/pipeline.py`가 가져다 쓰는 폴더입니다. 설치는 `app_server/setup_env.sh`가 합니다.

| 경로 | 내용 |
|---|---|
| `da3_utils.py` | 모델 로드, 모드별 캘리브레이션 선택, 미터 변환 |
| `calib/` | Meta 글래스 스트림 모드별 카메라 내부 파라미터 |

## 캘리브레이션 (`calib/`)

체커보드 영상으로 **글래스 스트림 모드별로** 캘리브레이션한 값입니다.
서버(`app_server`)와 실험 스크립트(`depth/test`)가 프레임 크기(`width`, `height`)를 보고 맞는 파일을 자동으로 고릅니다.

| 모드 | 파일 | fx / fy (px) | cx / cy (px) | 재투영 오차 (RMS) |
|---|---|---|---|---|
| Low 360×640 | `intrinsics_low_360x640.json` | 416.2 / 418.5 | 175.5 / 319.7 | 0.118 px |
| Medium 504×896 | `intrinsics_medium_504x896.json` | 595.0 / 594.1 | 257.2 / 452.4 | 0.182 px |
| High 720×1280 | `intrinsics_high_720x1280.json` | 839.6 / 840.1 | 375.0 / 636.8 | 0.219 px |

- **모드마다 따로 캘리브레이션해야 합니다.** 안경은 모드마다 센서를 잘라 쓰는 영역이 달라서, Low 값을 비율로 늘리면 틀립니다
  (High: fx 839.6 vs Low×2 = 832.4, cx 375.0 vs Low×2 = 350.9).
- 맞는 파일이 없는 해상도는 거리를 계산하지 않습니다 (서버는 `depth_median`을 `null`로 보내고 로그에 경고).

## Metric 변환

`DA3METRIC-LARGE` 출력은 정규화된 깊이라서 초점거리로 미터 단위로 바꿉니다.

```
metric_depth[m] = focal_px * net_output / 300,   focal_px = (fx + fy) / 2
```

- DA3는 긴 변을 504(`process_res`)로 줄이고 각 변을 14의 배수로 맞추므로, fx와 fy를 출력 해상도의 가로/세로 배율로 따로 환산합니다
  (DA3 공식 `input_processor.py::_resize_ixt`, `utils/alignment.py::apply_metric_scaling`과 동일).
- 이미지는 한 장씩 추론합니다 (`inference()`에 여러 장을 넣으면 같은 장면의 멀티뷰로 처리됨).
