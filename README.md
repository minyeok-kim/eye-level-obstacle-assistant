# eye-level-obstacle-assistant

Meta 스마트 안경의 카메라로 장애물을 감지해 진동으로 알려주는 프로젝트입니다.

## 폴더 구성

| 폴더 | 설명 |
|---|---|
| `ios/GlassFrameApp/` | 안경 카메라 영상을 받아오는 iPhone 앱 |
| `depth/da3_metric/` | 글래스 캘리브레이션 결과 기반 metric depth 추정 (Depth Anything V3) |

## 시작하기

### iPhone 앱 (`ios/GlassFrameApp/`)

Mac + Xcode 26.4 이상에서 빌드합니다.

```bash
brew install xcodegen
cd ios/GlassFrameApp
xcodegen generate
open GlassFrameApp.xcodeproj
```

자세한 내용은 [ios/GlassFrameApp/README.md](ios/GlassFrameApp/README.md)를 보세요.

### 깊이 추정 (`depth/da3_metric/`)

글래스 이미지(360×640)를 Depth Anything V3에 넣고, 글래스 캘리브레이션 결과로 미터 단위 깊이를 구합니다.

```bash
conda activate da3_model
cd depth/da3_metric
python run_metric_depth.py --images <글래스 프레임 폴더> --out output/meta
```

설치 방법과 변환 원리는 [depth/da3_metric/README.md](depth/da3_metric/README.md)를 보세요.
