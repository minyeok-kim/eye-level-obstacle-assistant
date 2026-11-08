# 거리 기반 의사결정 초기 코드

작성일: 2026-11-08 / 시간대: KST (UTC+09:00)

최종 수정: 2026-11-08 20:38 KST

매 프레임의 객체별 거리와 박스로 **진행 경로와의 겹침 → 장애물 방향 → 일반·긴급 경고 → 논리 진동 명령**을 계산한다. 접근 속도와 TTC는 이 버전에서 계산하지 않는다.

이 폴더는 팀원이 전달한 `eye-level-obstacle-assistant-main`과 분리되어 있다. 팀원 코드를 수정하거나 그 서버를 실행하지 않는다. Python 표준 라이브러리만 사용하며, 실제 영상 추론·iOS 앱·BLE·ESP32 펌웨어는 포함하지 않는다.

## 1. 무엇을 기준으로 판단하는가

`X`는 몸 중심에서 본 좌우 위치다. 오른쪽이 양수다. 초기에는 카메라가 몸의 정면을 보고 사용자가 직진한다고 가정한다.

1. 진행 경로 반폭 `H = 사용자 기본 폭 / 2 + 좌우 여유`를 정한다.
2. 장애물의 좌우 범위가 `[-H, H]`와 겹치면 경고 후보로 본다. 객체 중심이 바깥이어도 가장자리가 걸치면 포함한다.
3. 중앙 방향 구간 `[-C, C]`를 별도로 둔다. 후보가 이 구간을 가로막으면 중앙, 그 왼쪽에만 있으면 좌측, 오른쪽에만 있으면 우측이다.
4. 후보의 현재 거리가 긴급 거리 이하이면 긴급, 일반 거리 이하이면 일반이다. 첫 프레임부터 가까우면 속도 기록 없이 긴급으로 판단한다.
5. 위험 단계가 같으면 거리가 가까운 대상을 고른다. 차이가 설정 여유 이내라면 기존 추적 ID를 유지한다.

현재 시험 설정은 **일반 4.0m 이하, 긴급 2.5m 이하**다. 두 단계의 거리 차이 1.5m는 보행 속도 1.2m/s에서 약 1.25초에 해당한다. 이는 5G 지연 측정을 참고해 정한 초기 실험 설정이며 안전성이 검증된 기준은 아니다. 같은 대상이 멀어질 때 적용하는 해제 여유 0.2m는 유지한다.

**진동 방향은 장애물 위치다. 그쪽 또는 반대쪽으로 피하라는 이동 지시가 아니다.** 빈 공간·이동 가능 경로를 판단하지 않는다.

박스 안 대표 거리를 하나의 평면 깊이로 간주해 좌우 범위를 근사한다. raw 영상용 5계수 pinhole 왜곡 보정도 포함하지만, 실제 물체 윤곽·점별 깊이나 카메라 자세를 복원하는 시스템은 아니다. 미터 단위 값의 정확도와 몸 기준 정렬은 별도 검증이 필요하다.

## 2. 실행

작업 폴더 `산데 캡스톤`에서 실행한다.

```powershell
python -m decision_logic.demo
python -m unittest discover -s decision_logic/tests -v
```

가상 입력 데모는 관찰 → 중앙 일반 → 중앙 긴급 → 우측 일반 → 경로 이탈 정지 → 입력 중단 상태 순으로 출력한다. 첫 줄에 데모 설정을 표시하며 각 줄은 결과 JSON이다. 출력 파일을 저장해야 하는 구조는 아니다.

가상 데모 카메라는 팀원의 실제 보정값이 아닌 설명용 pinhole 카메라다. 경고 거리와 폭·시간 값도 기능 확인용이다.

입력 프레임 배열 JSON을 재생하려면 다음처럼 실행한다.

```powershell
python -m decision_logic.demo --input frames.json --intrinsics "eye-level-obstacle-assistant-main/depth/da3_metric/calib/intrinsics.json" --distance-kind z
```

이 명령은 파일을 읽기만 한다. `z`는 예시이므로 승호의 출력이 전방 깊이인지 먼저 확인한다. 이 명령으로 실행했다는 사실만으로 실시간 연동이나 실제 거리 정확도가 검증되는 것은 아니다. 데모의 시간은 0.1초 간격 재생 시계이며 실제 지연 측정값이 아니다.

## 3. 실제 데이터 연결 형태

```python
from decision_logic import CameraCalibration, DecisionConfig, DecisionEngine

camera = CameraCalibration.from_json(
    "eye-level-obstacle-assistant-main/depth/da3_metric/calib/intrinsics.json"
)
engine = DecisionEngine(
    DecisionConfig(
        normal_distance_m=4.0,   # 합의한 초기 실험 설정
        urgent_distance_m=2.5,   # 실제 회피 효과는 별도 검증
        distance_kind="z",      # 전방 깊이 가정. 승호 파트와 정의 확인 필요
        user_width_m=0.8,        # 검토값
        side_margin_m=0.1,       # 시험용 좌우 여유, 한쪽 기준
        center_half_width_m=0.1, # 시험용 중앙 구간, 한쪽 기준
    ),
    camera,
)

# 서버가 만든 기존 dict에 맞춰 호출. 별도 JSON 파일 저장은 필요하지 않음.
result = engine.update(
    {
        "frame_id": 1234,
        "detections": [
            {"track_id": 17, "class_id": 0, "class_name": "person",
             "conf": 0.91, "bbox": [120, 100, 240, 500], "depth_median": 2.4}
        ],
    },
    image_size=(360, 640),  # 반드시 해당 결과의 원본 이미지 픽셀 크기
)

command = result["command"]
print(command)
# BLE 전송 코드가 준비되면 이 command를 수신 펌웨어 규격으로 변환해 전송.

# 영상 입력이 끊겨도 주기적으로 호출해야 중단 명령을 만들 수 있음.
timeout_check = engine.tick()
```

Python 코드에서는 `image.shape`가 보통 `(height, width, ...)` 순서이므로 `image_size=(image.shape[1], image.shape[0])`로 전달한다. iOS의 UIImage는 Swift 객체이므로 Python으로 바로 넘길 수 없다. 네 Python 함수가 실행되는 곳에서 영상 크기 숫자를 추출하거나 메시지로 받아야 한다.

`distance_kind="range"`도 지원한다. 이 경우 대표 거리가 박스 중심 광선의 직선거리라는 가정으로 전방 깊이를 근사한다. 박스 중앙과 무관한 최단거리·다른 대표점 거리라면 해당 가정에 맞지 않으므로 어댑터를 추가해야 한다.

## 4. 입력 규칙

| 항목 | 이 버전의 처리 |
|---|---|
| `frame_id` | 필수. 세션 안에서 증가해야 함 |
| `detections` | 필수 배열. 정상 무검출은 `[]`, 필드 누락·null은 입력 오류 |
| 영상 크기 | `image_size=(width,height)` 또는 `image_width`·`image_height` |
| `class_id` 또는 `class_name` | 사람 0, 자전거 1, 오토바이 3. 둘 다 있으면 일치해야 함 |
| `conf` | 필수, 0~1. 설정 기준 미만은 판단 불가로 처리 |
| `bbox` | 필수 `[x1,y1,x2,y2]`, 보정 영상에 대응하는 원본 픽셀 좌표 |
| `depth_median` | 현재 팀원 수신 규격의 거리 필드. 양수·유한한 m 단위 값 필요 |
| `distance_m` | 공통 형식 어댑터용 별칭. 존재하면 `depth_median`보다 우선 |
| `distance_valid` | 선택. false이면 거리 사용 불가. 필드가 없으면 수치 검사만 하며 정확도를 보증하지 않음 |
| `track_id` | 선택. 없어도 프레임별 경고 가능. 제공되어야 같은 대상의 해제 여유·우선순위 유지를 적용 가능 |
| `session_id` | 선택. 기본 local. 스트림 재시작 시 새 ID를 넣거나 `engine.reset()` 호출 |
| `frame_status` | 선택, 기본 ok. error 등 다른 값이면 정상 무검출과 구분 |
| `frame_age_ms` | 선택. 제공하면 오래된 입력을 거부. 실제 프레임 나이여야 하며 서버 처리 시간·RTT로 대체하지 않음 |
| `observed` | 선택. false이면 예측 박스로 보고 새 실측값으로 처리하지 않음 |
| `eye_level` | 선택. false이면 범위 밖으로 제외. 없으면 눈높이 선별이 완료됐다고 표시하지 않음 |
| `timestamp_ms` | 이 초기 버전의 필수값이 아님. 속도를 계산하지 않음 |

ID 없는 프레임은 객체별 시계열·동일 대상이라는 근거가 없으므로 대상 유지가 제한적이다. 단순 거리 기준 경고를 시작하는 데 추적 ID·촬영 시각을 새로 요구하지 않는다.

## 5. 상태 유지와 출력

- 일반→긴급 상향은 유효한 현재 관측으로 즉시 적용한다.
- 같은 추적 대상이 멀어질 때는 해제 거리 여유를 적용한다. 경로 경계에도 별도 해제 여유가 있다.
- 기존 경고 대상이 미검출·거리 불가이면 설정 시간까지만 유지한다. 다른 새 긴급 후보가 있으면 우선순위로 선택한다.
- 같은 ID에서 유효한 경로 이탈이나 거리 초과가 확인되면 해제할 수 있다.
- 입력이 끊기면 `tick()`에서 stale 상태와 off 명령을 생성한다. 호출 자체가 멈추는 경우에는 보드 수신 펌웨어의 watchdog이 필요하다.
- 보정값·해상도가 맞지 않으면 metric 경로 겹침을 미판정으로 남긴다. 화면 중앙을 임의로 0.8m로 취급하지 않는다.

출력은 `status`, `reason`, 객체별 `objects`, 선택된 `target`, 논리 `command`다. `off`는 진동 중단 요청이며 사용자 주변이 안전하다는 뜻이 아니다. 유실·입력 오류 상태를 함께 표시한다.

```json
{
  "session_id": "local",
  "command_seq": 3,
  "source_frame_id": 2,
  "target_track_id": 17,
  "direction": "center",
  "level": "urgent",
  "motors": ["C1", "C2"],
  "changed": true,
  "valid_for_ms": 300
}
```

`changed=false`인 반복 명령은 같은 패턴을 처음부터 재시작하라는 뜻이 아니다. 전송 담당은 상태 변경과 주기적 유지 신호를 구분해 구현해야 한다. 명령 순서·유효 시간 정보는 있지만 보드 쪽의 과거 명령 무시·만료 정지 기능은 아직 이 폴더에 없다.

## 6. 아직 검증하지 않은 것

- 실제 서버의 지속 ID·객체별 최신 거리, 거리 단위·정의·정확도
- 눈높이 대상 선별, 움직이는 객체의 미래 경로, 고개 회전·몸 진행 방향 보정
- 실제 BLE 지연, ESP32 명령 해석·모터 작동, 전원·착용 조건
- 실제 회피 효과와 사용자가 신호를 구분하는 정도

테스트는 논리와 수학적 변환·예외 처리를 검증한다. 카메라 보정값을 사용한 역투영 시험도 그 값으로 계산이 일관되는지 확인하는 것이며 실제 장애물 거리·폭 정확도를 검증한 시험이 아니다.
