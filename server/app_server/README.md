# app_server — 탐지 + 추적 + 거리 + 위험 판단 서버

태블릿 앱(AI Glass)이 보낸 프레임(JPEG)을 받아 **YOLO 탐지 → BoT-SORT 추적 → Depth Anything V3 거리 → 위험 판단(decision_logic)**을 계산하고,
결과와 단계별 시간(`server_ms`)을 JSON으로 돌려줍니다. 앱은 판단하지 않고 서버 판단을 보여 주기만 합니다.

| 파일 | 내용 |
|---|---|
| `server.py` | WebSocket(`/ws`), `/health`, 응답 JSON 구성, 단계별 시간 측정 |
| `pipeline.py` | 모델 파이프라인(`real`)과 모델 없는 점검용(`stub`) |
| `decision.py` | 레포의 `decision_logic`(DecisionEngine)을 그대로 불러 프레임마다 위험 판단 |
| `yolo26n.pt` | YOLO 가중치 |
| `requirements.txt` | 서버 패키지 (setup_env.sh가 설치) |
| `setup_env.sh` | conda 환경 `glass_server` 만들기 (한 번) |
| `install_service.sh` | 부팅할 때 자동 실행 등록 (한 번) |

거리 계산에는 `../depth/da3_metric/`(`da3_utils.py`, `calib/`)이 같이 있어야 합니다.
위험 판단에는 `../decision_logic/`(`engine.py`, `camera.py`)이 같이 있어야 합니다. 레포 최상위 `decision_logic`(팀원 원본)에서 서버가 쓰는 파일만 그대로 복사한 것입니다.
없으면 서버는 판단 없이(`decision`은 `null`) 탐지·거리만 보내고 이유를 로그에 남깁니다.
서버 이전 설정에 `DECISION_NORMAL_M=4.0` 또는 `DECISION_URGENT_M=2.5`를 지정했다면 제거하거나 새 값으로 갱신합니다. 재시작 후 `/health`에서 `decision.enabled`와 네 거리값을 확인합니다.

## 설치와 실행 (서버 PC, 한 번만)

```bash
cd ~/Desktop/SA_teamproject_CSH/app_server
bash setup_env.sh          # 새 conda 환경 glass_server에 PyTorch(cu128)·DA3·서버 패키지 설치 (10분 이상)
bash install_service.sh    # 부팅할 때마다 서버 자동 실행 (sudo 비밀번호를 물어봄)
```

- 상태 `systemctl status glass-server` · 로그 `journalctl -u glass-server -f` · 해제 `bash install_service.sh --remove`
- 잠시 끄기 `sudo systemctl stop glass-server` · 다시 켜기 `sudo systemctl start glass-server`
- 실험용 `../depth/test/record_server.py`(시연 기록 서버)는 8001번 포트를 쓰므로 이 서비스와 같이 켜 둘 수 있다.
- 첫 실행 때 DA3 가중치(약 1.4GB)를 자동으로 받습니다. 모델을 올리고 워밍업하느라 준비까지 수십 초 걸립니다.
- 상태 확인: `curl http://100.95.70.55:8000/health`
- 거리 모델을 못 불러오면 서버는 **탐지·추적만 켠 채로 시작**하고(`depth_median`은 `null`), 이유를 로그와 `/health`에 남깁니다.

### 모델 없이 앱만 점검하기

```bash
sudo systemctl stop glass-server
conda activate glass_server
PIPELINE_MODE=stub uvicorn server:app --host 0.0.0.0 --port 8000
```

좌우로 움직이는 가짜 사람 1명(`track_id` 1, 거리 1.5~4.5m)을 돌려줍니다. `STUB_DELAY_MS=40` 처럼 주면 처리 지연을 흉내 냅니다.

## 응답 형식

```json
{
  "protocol_version": 1,
  "frame_id": 1234,
  "timestamp_ms": 1730076000000,
  "width": 360, "height": 640,
  "processing_ms": 52.3,
  "server_ms": {"queue": 0.4, "decode": 2.1, "detect_track": 18.0, "depth": 30.5, "post": 0.1, "decision": 0.3, "total": 52.3},
  "detections": [
    {"track_id": 3, "class_id": 0, "class_name": "person", "conf": 0.91,
     "bbox": [x1, y1, x2, y2], "bbox_area": 18240, "depth_median": 2.4}
  ],
  "decision": {
    "status": "ok", "reason": "distance_threshold",
    "target": {"track_id": 3, "class_id": 0, "distance_m": 1.8, "level": "urgent", "direction": "center", ...},
    "objects": [{"index": 0, "status": "candidate", "level": "urgent", "direction": "center", "path_overlap": true, ...}],
    "command": {"direction": "center", "level": "urgent", "motors": ["C1", "C2"], "changed": true, "valid_for_ms": 300, ...}
  }
}
```

- `timestamp_ms`: 폰이 프레임을 받은 시각을 그대로 돌려줌 (폰 시계 기준)
- `bbox`: 앱이 보낸 프레임(`width`×`height`) 기준 픽셀 좌표 `[x1, y1, x2, y2]`
- `depth_median`: 미터. bbox 중앙 영역(기본 50%)의 깊이 중앙값. 거리를 계산하지 않았거나 값이 없으면 `null`
- `server_ms`: 서버가 잰 구간 길이(ms). `total`은 수신부터 응답 직전까지(대기 포함), `depth`는 이번 프레임에 거리를 계산하지 않았으면 `null`
- `decision`: `decision_logic`의 `DecisionEngine.update()` 결과 그대로. 규칙은 `decision_logic/README.md` 참고
  - 판단 설정(경고 거리, 진행 경로 반폭 `path_half_width_m`, 정면 구간 `center_half_width_m`)은 `/health`의 `decision`에 나온다. 앱 [회피 판단] 창은 연결할 때 이 값을 받아 그림 기준선으로 쓴다
  - `objects[i]`는 `detections[i]`에 대한 판단 (`candidate` 경고 후보 / `watch` 경로 안·경고 거리 밖 / `excluded` 경로 밖 등 / `unknown` 판단 불가)
  - `command.level`: `off`(해제) / `preview`(예고) / `normal`(일반) / `urgent`(긴급) / `stop`(정지), `command.direction`: 장애물이 있는 위치(`left`/`center`/`right`), 피할 방향이 아님
  - 프레임 해상도(Low/Medium/High)에 맞는 캘리브레이션을 골라 엔진에 넘긴다. 새 연결마다 엔진을 초기화한다
  - 판단 엔진이 꺼져 있으면 `null`

## 설정 (환경 변수)

| 변수 | 기본값 | 설명 |
|---|---|---|
| `PIPELINE_MODE` | `real` | `stub`이면 모델 없이 가짜 결과 |
| `YOLO_WEIGHTS` | `yolo26n.pt` | 가중치 파일 |
| `YOLO_CONF` | `0.25` | 서버 쪽 신뢰도 기준 |
| `YOLO_IMGSZ` | `640` | 추론 입력 크기 |
| `YOLO_CLASSES` | `0,1,3` | person, bicycle, motorcycle |
| `YOLO_TRACKER` | `botsort.yaml` | 추적기 설정 |
| `YOLO_TRACK_SIZE` | `360x640` | 탐지·추적에 넣기 전에 맞추는 크기 (가로x세로) |
| `DEPTH_ENABLED` | `1` | `0`이면 거리 계산 끔 |
| `DEPTH_EVERY_N` | `1` | N프레임마다 거리 계산 (사이 프레임은 같은 ID의 직전 값 사용) |
| `DEPTH_ROI` | `0.5` | bbox 중앙 몇 %를 거리 계산에 쓸지 |
| `DA3_DIR` | `../depth/da3_metric` | `da3_utils.py`와 `calib/`가 있는 폴더 |
| `DA3_MODEL` | `depth-anything/DA3METRIC-LARGE` | 거리 모델 |
| `DECISION_ENABLED` | `1` | `0`이면 위험 판단 끔 |
| `DECISION_PREVIEW_M` | `4.0` | 사람의 예고 거리 및 자전거·오토바이의 즉시 정지 거리(m) |
| `DECISION_NORMAL_M` | `3.0` | 일반 경고 거리(m) |
| `DECISION_URGENT_M` | `2.0` | 긴급 경고 거리(m) |
| `DECISION_STOP_M` | `1.2` | 사람의 중앙 연속 진동 및 2초간 상대 위치가 안정된 자전거·오토바이의 방향별 연속 진동 거리(m) |
| `DECISION_DISTANCE_KIND` | `z` | `depth_median`의 거리 정의. DA3 깊이 맵은 카메라 정면 방향 거리(Z)라서 `z` |
| `DECISION_LOGIC_DIR` | `..` (server) | `decision_logic` 폴더가 들어 있는 상위 폴더 |
| `DA3_PROCESS_RES` | `504` | 거리 모델 입력 긴 변 |

## 알아둘 점

- 한 번에 **폰 1대**만 쓴다고 가정합니다. 새 연결이 들어오면 추적기를 새로 시작합니다.
- **탐지·추적은 항상 360×640으로 줄여서** 돌립니다 (`YOLO_TRACK_SIZE`). 스트림 도중 안경이 해상도를 바꿔도(High → Medium 등)
  추적기에는 같은 크기가 들어가서 ID가 끊기지 않습니다. 응답의 `bbox`는 앱이 보낸 원래 프레임 좌표입니다.
- **거리는 프레임마다 그 해상도의 캘리브레이션으로** 계산합니다 (`../depth/da3_metric/calib/intrinsics_{low,medium,high}_*.json`).
  High로 시작했다가 안경이 Medium·Low로 내리면 그 프레임부터 Medium·Low 파일을 씁니다. 맞는 파일이 없는 해상도는 `depth_median`이 `null`.
  등록된 파일과 지금까지 들어온 해상도는 `/health`의 `depth.calibrated`, `depth.seen`에 나옵니다.
- 처리가 밀려 대기 프레임이 4장을 넘으면 오래된 것부터 버립니다.
