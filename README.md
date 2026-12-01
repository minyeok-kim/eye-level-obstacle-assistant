# eye-level-obstacle-assistant

Meta 스마트 안경의 카메라로 장애물을 감지해 진동으로 알려주는 프로젝트입니다.

아이폰 앱이 안경 영상을 랩실 서버로 보내면 서버가 장애물의 거리·방향·경고 단계를 계산해 앱으로 돌려줍니다. 앱은 경고를 BLE로 조끼의 ESP32에 전달합니다.

## 프로젝트 구성

| 구성 | 설명 |
|---|---|
| `ios/GlassFrameApp/` | 안경 카메라 영상을 받아오는 iPhone 앱 |
| `depth/da3_metric/` | 글래스 캘리브레이션 결과 기반 metric depth 추정 (Depth Anything V3) |
| `decision_logic/` | 객체별 거리·위치로 진행 경로 겹침, 경고 단계·방향, 진동 명령을 결정하는 Python 모듈 |

팀의 랩실 서버 사본에는 다음 실행 파일이 있습니다.

| 서버 경로 | 역할 |
|---|---|
| `server/app_server/server.py` | FastAPI 실행 파일. WebSocket `/ws`에서 아이폰이 보낸 JPEG 프레임을 받고, 탐지 결과와 `decision`을 JSON으로 돌려줍니다. `/health`에서 구동 설정을 확인할 수 있습니다. |
| `server/app_server/pipeline.py` | YOLO 탐지, BoT-SORT 추적, Depth Anything V3 거리 추정을 수행합니다. |
| `server/app_server/decision.py` | 카메라 해상도에 맞는 보정값과 서버의 거리 설정을 읽고, `server/decision_logic/engine.py`를 호출합니다. |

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

### 의사결정 (`decision_logic`)

탐지·추적 및 거리 추정 결과를 받아 **진행 경로 겹침 → 장애물 위치 → 경고 단계 → 진동 명령**을 결정합니다. 대상 종류는 사람·자전거·오토바이이며, 갱신되는 거리로 판단합니다.

Python 3.10 이상에서 동작하며 추가 패키지 설치 없이 실행할 수 있습니다. `decision_logic` 모듈을 불러올 수 있는 환경에서 다음 명령을 실행합니다.

```bash
python -m decision_logic.demo
python -m unittest discover -s decision_logic/tests -v
```

이 체크아웃의 데모는 기존 2단계 설정인 **4.0m 일반과 2.5m 긴급**으로 가상 입력을 처리합니다. 아래 4단계 시연 설정은 별도 폴더 `조끼_거리단계_BLE_작업물`에 준비돼 있습니다. [기존 의사결정 모듈 설명](decision_logic/README.md)

#### 입력

프레임별 `frame_id`, `detections`와 해당 원본 영상의 가로·세로 크기를 받습니다. 객체별로 다음 값을 사용합니다.

| 항목 | 내용 |
|---|---|
| `class_id` / `class_name` | 사람 `0/person`, 자전거 `1/bicycle`, 오토바이 `3/motorcycle` |
| `conf` | 탐지 신뢰도. 현재 시험 기준 0.4 이상 |
| `bbox` | 원본 영상 픽셀 좌표 `[x1, y1, x2, y2]` |
| `depth_median` | 객체별 m 단위 대표 거리. `distance_m` 이름으로도 입력 가능 |
| `track_id` | 같은 장애물의 경고 유지·해제 여유·대상 유지에 사용. 없어도 프레임별 경고는 가능 |

영상 크기는 해당 이미지에서 추출해 `image_size=(width, height)`로 전달하거나 `image_width`, `image_height`로 제공합니다. JSON 파일을 매번 저장하지 않고 Python 딕셔너리를 함수에 바로 전달할 수 있습니다.

별도의 설정으로 카메라 보정값과 거리 정의가 필요합니다. 거리값이 전방 깊이(`z`)인지 박스 중심 광선의 직선거리(`range`)인지 맞춰야 하며, 보정 해상도와 입력 영상이 일치해야 합니다.

#### 진행 경로와 장애물 위치 판단

카메라 보정값·박스·거리로 장애물 좌우 범위를 근사합니다. 정면 응시·직진을 초기 조건으로 두며, 화면을 단순히 3등분하지 않습니다.

- **진행 경로:** 사용자 기본 폭 0.8m와 한쪽 여유 0.1m를 적용해 몸 중심 기준 `-0.5~+0.5m`로 설정합니다. 장애물 가장자리라도 겹치면 후보에 포함합니다.
- **방향 구분:** 중앙 구간을 별도로 `-0.1~+0.1m`로 설정합니다. 후보가 이 구간을 가로막으면 중앙, 그 왼쪽에만 있으면 좌측, 오른쪽에만 있으면 우측으로 알립니다.
- **다중 객체:** 경고 단계가 높은 객체를 우선하고, 단계가 같으면 가까운 객체를 선택합니다. 거리 차이가 작으면 기존 대상을 유지합니다.

예고·일반·긴급 단계에서 진동 위치는 **장애물이 있는 방향**을 나타냅니다.

## 조끼 시연용 4단계 경고

4단계 시연 버전에서 서버가 다음 기준으로 단계를 결정합니다. 모터 세기는 DA7280 설정값입니다.

| 접근 거리 | 서버 단계 | 진동 모터 | 세기 | 진동 패턴 |
|---|---|---|---:|---|
| 3.0m 초과~4.0m 이하 | 예고 `preview` | 해당 방향 2개 | 50 | 0.30초 울림, 0.50초 쉼 |
| 2.0m 초과~3.0m 이하 | 일반 `normal` | 해당 방향 2개 | 60 | 0.30초 울림, 0.30초 쉼 |
| 1.2m 초과~2.0m 이하 | 긴급 `urgent` | 해당 방향 2개 | 90 | 0.10초 울림, 0.10초 쉼, 0.10초 울림, 0.20초 쉼 |
| 1.2m 이하 | 정지 `stop` | 정면 2개 | 120 | 연속 진동 |
| 4.0m 초과 또는 경고 해제 | 해제 `off` | 모두 꺼짐 | 0 | 무진동 |

왼쪽은 채널 4·5, 정면은 2·3, 오른쪽은 0·1입니다. 같은 추적 대상이 멀어지면 정지·긴급·일반은 각 경계를 0.10m 초과할 때 약한 단계로 내려갑니다. 예고는 4.0m를 넘으면 해제합니다. 추적이 잠깐 끊기면 마지막 유효 관측으로부터 최대 0.3초 동안 경고를 유지할 수 있습니다.

### 서버·앱·조끼 순서로 적용하기

1. 작업물의 `decision_logic/`에 있는 `engine.py`, `camera.py`, `__init__.py`를 랩실 서버의 `server/decision_logic/`에 적용하고, `server/app_server/decision.py`도 같은 경로에 적용합니다. 서버에 `DECISION_LOGIC_DIR`가 설정되어 있으면 그 경로 아래의 `decision_logic/`을 사용합니다.
2. 서버 환경 변수에서 거리를 별도로 지정하는 경우 `DECISION_PREVIEW_M=4.0`, `DECISION_NORMAL_M=3.0`, `DECISION_URGENT_M=2.0`, `DECISION_STOP_M=1.2`로 맞춥니다. 서버를 다시 시작한 뒤 `GET /health`의 `decision`에서 `enabled`와 `preview_m`·`normal_m`·`urgent_m`·`stop_m`을 확인합니다.
3. 기존 BLE 연동 아이폰 앱의 `ios/GlassFrameApp/GlassFrameApp/Wearables/VestHaptics.swift`를 작업물의 동명 파일로 교체합니다. 앱은 서버의 `decision.command`를 읽어 예고 `LP/CP/RP`, 일반 `LN/CN/RN`, 긴급 `LU/CU/RU`, 정지 `CS`, 해제 `OFF`로 전달합니다.
4. 작업물의 `haptics/haptic_distance_controller/haptic_distance_controller.ino`를 Arduino IDE에서 **SparkFun ESP32 Thing Plus C**에 업로드합니다. ESP32 코어 4.0.0과 **SparkFun Qwiic Haptic Driver DA7280 Library 1.1.4**를 사용합니다.

BLE 해제 명령, 연결 종료, 명령 유효 시간 만료 시 모든 모터를 끕니다.

### 시험

조끼 단독으로 확인할 때는 BLE를 끊고 시리얼 모니터를 **115200 baud**, **Newline**으로 설정합니다. `DEMO L`, `DEMO C`, `DEMO R`은 해당 방향의 예고·일반·긴급을 재생한 뒤 정면 정지와 해제를 확인합니다.

서버 프레임 처리 함수에 모의 탐지를 넣어 네 단계와 해제가 응답 JSON에 들어가는 것을 확인했고, ESP32 펌웨어 이미지도 생성했습니다. 랩실 배포와 아이폰·조끼 실연동은 시연 환경에서 확인합니다.
