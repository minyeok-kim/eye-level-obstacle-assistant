# da3_metric — 캘리브레이션 기반 Metric Depth (Depth Anything V3)

Meta 글래스 카메라의 캘리브레이션 결과(초점거리)로 **Depth Anything V3 Metric** 모델 출력을
미터 단위 깊이로 바꿉니다.

```
글래스 이미지 + calib/intrinsics.json → DA3METRIC-LARGE → metric depth [m] (.npy) + 컬러맵 (.png)
```

## 폴더 구성

| 경로 | 내용 |
|---|---|
| `run_metric_depth.py` | 이미지 폴더 → metric depth `.npy` + 컬러맵 `.png` |
| `da3_utils.py` | 모델 로드, intrinsics 로드, metric 변환, 컬러맵 |
| `calib/` | Meta 글래스 캘리브레이션 결과 |

## 캘리브레이션 결과 (`calib/`)

체커보드(8×6, 한 칸 3 cm) 영상으로 캘리브레이션한 Meta 글래스 카메라 내부 파라미터입니다.
**글래스 LOW 스트림 해상도(360×640) 전용**입니다. 다른 해상도 이미지에는 그대로 쓰면 안 됩니다.

| 항목 | 값 |
|---|---|
| 해상도 | 360 × 640 |
| fx / fy | 416.2 / 418.5 px |
| cx / cy | 175.5 / 319.7 px |
| 재투영 오차 (RMS) | 0.118 px (23장 사용) |

- `intrinsics.json`: 내부 파라미터 (`run_metric_depth.py` 기본 입력)

## Metric 변환 원리

`DA3METRIC-LARGE` 출력은 정규화된 깊이라서 초점거리로 미터 단위로 바꿔야 합니다 → **intrinsics 필수**.

```
metric_depth[m] = focal_px * net_output / 300,   focal_px = (fx + fy) / 2
```

- DA3는 긴 변을 504(`process_res`)로 줄이고 각 변을 14의 배수로 맞추므로, fx와 fy를 가로/세로 배율로 따로 환산
  (DA3 공식 `input_processor.py::_resize_ixt`, `utils/alignment.py::apply_metric_scaling`과 동일)
- 결과 depth는 원본 해상도로 되돌려 저장
- 이미지는 **한 장씩** 추론 (`inference()`에 여러 장을 넣으면 같은 장면의 멀티뷰로 처리됨)

## 설치 (conda, Ubuntu 기준)

```bash
conda create -n da3_model python=3.11 -y
conda activate da3_model
pip install torch torchvision --index-url https://download.pytorch.org/whl/cu128

# Depth Anything V3 (공식 저장소를 검증한 커밋으로 고정해서 설치, clone 불필요)
pip install --no-deps "git+https://github.com/ByteDance-Seed/Depth-Anything-3.git@3d835ec1a5802d64a8b8b15f817a1ab54809bfe4"
pip install "numpy<2" trimesh einops huggingface_hub imageio opencv-python open3d fastapi uvicorn requests "typer>=0.9.0" pillow omegaconf evo e3nn "moviepy==1.0.3" plyfile pillow_heif safetensors pycolmap addict tqdm matplotlib pyyaml

python -c "import torch; print('GPU', torch.cuda.is_available()); from depth_anything_3.api import DepthAnything3; print('DA3 OK')"
```

- `cu128`은 CUDA 12.8용 PyTorch. GPU 드라이버에 맞는 버전은 [PyTorch 설치 페이지](https://pytorch.org/get-started/locally/)에서 확인
- `--no-deps`: DA3 의존성 중 `xformers`가 torch 버전을 바꿔버릴 수 있어서, 의존성은 다음 줄에서 직접 설치
- `xformers`, `gsplat`은 설치하지 않아도 됨 (없으면 순수 PyTorch 구현 사용 / 3DGS 전용)
- DA3 소스를 직접 보거나 고치려면 clone 후 편집 모드로 설치해도 됨 (`Depth-Anything-3/`는 `.gitignore`로 제외)
  ```bash
  git clone https://github.com/ByteDance-Seed/Depth-Anything-3
  pip install --no-deps -e ./Depth-Anything-3
  ```
- 첫 실행 시 `DA3METRIC-LARGE` 가중치(약 1.4GB)를 Hugging Face에서 자동 다운로드

## 실행

```bash
conda activate da3_model
cd depth/da3_metric

python run_metric_depth.py --images <글래스 프레임 폴더> --out output/meta
```

| 옵션 | 기본값 | 설명 |
|---|---|---|
| `--images` | (필수) | 입력 이미지 폴더 (`.png`, `.jpg`) |
| `--intrinsics` | `calib/intrinsics.json` | 카메라 내부 파라미터 |
| `--model` | `depth-anything/DA3METRIC-LARGE` | DA3 모델 |
| `--out` | `output/run` | 결과 폴더 |
| `--process_res` | 504 | 모델 입력 긴 변 길이 |

결과 :
- `<out>/depth/<이름>.npy`: float32, 미터 단위, 원본 해상도
- `<out>/vis/<이름>.png`: 원본 | 깊이 컬러맵
