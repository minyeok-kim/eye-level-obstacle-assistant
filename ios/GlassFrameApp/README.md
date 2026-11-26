# GlassFrameApp

Meta 스마트 안경의 영상을 팀 서버로 보내고, 서버의 장애물 판단 결과를 받아 **iPhone에서 조끼의 ESP32로 진동 명령을 직접 보내는 앱**입니다.
Meta 공식 샘플([CameraAccess](https://github.com/facebook/meta-wearables-dat-ios/tree/main/samples/CameraAccess))을 단순화해서 만들었습니다.

> 현재 작업본은 서버 응답 형식과 ESP32 명령의 일치 여부를 코드로 확인했습니다. 이 작업본의 Xcode 빌드와 실제 iPhone·조끼 연결 시험은 아직 진행하지 않았습니다.

## 전체 흐름

```
Meta 안경 → iPhone 앱 → 팀 서버  (영상 프레임 전송)
            iPhone 앱 ← 팀 서버  (장애물 방향, 경고 등급, 거리 수신)
            iPhone 앱 → 조끼 ESP32  (BLE로 진동 명령 전송)
                       조끼 ESP32 → 진동 모듈
```

영상과 판단 결과는 네트워크(WebSocket)로 오갑니다. 스트리밍을 시작하면 iPhone이 저전력 블루투스(BLE)로 조끼를 찾고, 조끼가 준비됐다고 응답하면 명령 전송을 시작합니다. 노트북은 USB 시리얼로 진동을 시험할 때 사용합니다.

## 진동 신호

팀 서버가 장애물의 방향과 경고 등급을 판단합니다. 서버 코드의 기본 거리는 일반 경고 4m, 긴급 경고 2.5m입니다. iPhone은 긴급 경고 중 보고된 거리가 **0m 초과 1.2m 이하**일 때 정지 신호를 보냅니다.

| 경고 | 왼쪽 | 정면 | 오른쪽 | 조끼에서 느껴지는 패턴 |
|---|---|---|---|---|
| 일반 | `LN` | `CN` | `RN` | 해당 방향 모듈 1개가 300ms 울리고 300ms 쉽니다. |
| 긴급 | `LU` | `CU` | `RU` | 해당 방향 모듈 2개가 계속 울립니다. |
| 정지 | `LS` | `CS` | `RS` | 정면 2·3번이 짧게 두 번씩 울립니다. 좌·우 정지는 해당 방향 모듈 2개도 계속 울립니다. |

정지 패턴은 100ms 진동 → 80ms 쉼 → 100ms 진동 → 320ms 쉼을 반복합니다. `OFF`는 진동을 끄는 명령입니다. 새 명령이 없으면 ESP32는 마지막 명령의 유효 시간이 끝날 때 진동을 끕니다. 팀 서버 코드의 기본 유효 시간은 300ms이고, iPhone과 ESP32가 허용하는 상한은 750ms입니다.

진동 정보의 형식이 잘못된 서버 응답도 장애물 표시에 사용합니다. 이미 진동 중이면 앱은 끄기 명령을 보냅니다. BLE 전송에서 오류가 발생하거나 조끼가 1초 동안 쓰기 응답을 보내지 않으면 앱이 재연결을 시도합니다.

## 파일 구조

| 파일 | 역할 |
|---|---|
| `GlassFrameApp/GlassFrameApp.swift` | 앱 시작점. SDK 초기화, Meta AI 콜백 URL 처리 |
| `GlassFrameApp/Wearables/WearablesManager.swift` | ① 등록 / 연결된 안경 목록 |
| `GlassFrameApp/Wearables/GlassesStreamManager.swift` | 안경 세션과 카메라 스트림을 관리하고, 서버 결과를 화면과 진동 처리에 전달 |
| `GlassFrameApp/Wearables/VestHaptics.swift` | 판단 결과를 진동 명령으로 바꾸고, BLE 연결·전송·재연결을 관리 |
| `GlassFrameApp/Processing/FrameProcessor.swift` | FPS 계산과 서버 업로더로 프레임 전달 |
| `GlassFrameApp/Processing/FrameUploader.swift` | 서버(WebSocket) 전송·응답 수신, 서버 위험 판단(decision) 모델, /health 판단 기준 수신 |
| `GlassFrameApp/Views/ContentView.swift` | 버튼 + 미리보기 한 화면 UI (위험 판단 배너·섹션 포함) |
| `GlassFrameApp/Views/DetectionOverlayView.swift` | 미리보기 위 박스·거리·판단 표시 |
| `GlassFrameApp/Views/RiskVisuals.swift` | 경고 단계 색·문구, 위험 판단 배너 |
| `GlassFrameApp/Views/DecisionMapView.swift` | 회피 판단 창 (위에서 본 판단 그림, 진동 모터, 물체별 판단표) |
| `GlassFrameApp/Debug/MockGlasses.swift` | 안경 없이 테스트하는 가짜 안경 (DEBUG 빌드만) |
| `GlassFrameApp/Info.plist` | 앱 설정, DAT SDK 설정 및 블루투스 권한 설명 |
| `project.yml` | Xcode 프로젝트 정의 (XcodeGen용) |

## 빌드 방법 (Mac 기준)

Mac, Xcode 26.4 이상, iPhone이 필요합니다. 아래 명령은 전체 프로젝트를 기준으로 합니다. 별도 작업물의 `ios` 폴더를 받은 경우, 먼저 기존 프로젝트의 같은 경로에 수정 파일을 복사하세요.

```bash
brew install xcodegen
cd ios/GlassFrameApp
xcodegen generate
open GlassFrameApp.xcodeproj
```

1. Xcode → **Signing & Capabilities** → Team에서 내 Apple ID 선택
   - 매번 고르기 귀찮으면 `project.yml`의 `DEVELOPMENT_TEAM`에 팀 ID 입력
   - 서명 오류가 나면 Bundle ID를 `com.본인이름.glassframe`처럼 바꾸기
2. iPhone을 USB로 연결 → 상단에서 iPhone 선택 → ▶ Run
3. 처음이면 iPhone에서 `설정 > 개인정보 보호 및 보안 > 개발자 모드` 켜기,
   `설정 > 일반 > VPN 및 기기 관리`에서 내 Apple ID 신뢰

> 첫 빌드 때 SDK(MWDAT)를 받아오느라 시간이 걸립니다.
> `project.yml`을 고쳤거나 `VestHaptics.swift`를 추가했다면 `xcodegen generate`를 다시 실행하세요.

## 실행 방법

1. Meta AI 앱 → 설정 → 내 안경 → **Developer Mode 켜기**
2. 앱 실행 → **① 등록하기** → Meta AI 앱에서 승인 → 앱으로 돌아옴
3. **② 세션 시작** → 상태가 `started`가 될 때까지 대기
4. **③ 스트림 시작** → (처음엔 카메라 권한 요청 → Meta AI 앱에서 허용)
5. 미리보기와 FPS를 확인하고, **④ 서버 전송**의 서버 연결 상태가 **연결됨**인지 확인합니다. 팀 서버에 Tailscale로 접속하는 구성이라면 iPhone에서도 Tailscale을 연결합니다.
6. 조끼 전원을 켜고, iPhone에서 블루투스 접근 요청이 나오면 허용합니다.

DEBUG 빌드에서는 맨 아래 **가짜 안경 연결 (폰 카메라 사용)**을 누른 뒤 ②와 ③을 진행하면 iPhone 후면 카메라로 실행할 수 있습니다.

## 조끼 연결과 진동 확인

1. Xcode 실행 로그에서 `[VestHaptics] Capstone-Haptic READY`가 뜨는지 봅니다. 실사용 펌웨어는 분배보드의 0~5번 모듈 6개가 모두 초기화되어야 `READY`를 보냅니다. 지연 분석 화면의 **진동 출력 (ble)** 항목은 현재 **미구현**으로 고정 표시됩니다. BLE 준비 상태는 Xcode 로그에서 확인합니다.
2. 정면 장애물을 가까이 옮기면서, **서버가 보고한 거리**가 1.2m를 넘는 긴급 구간에서는 2·3번이 계속 울리고, 1.2m 이하에서는 같은 두 모듈이 두 번씩 끊어 울리는지 확인합니다.
3. 스트리밍 중 조끼 전원을 껐다가 켭니다. 로그에 `READY`가 다시 뜨고 새 장애물 결과에 진동이 재개되는지 확인합니다.

## 서버 위험 판단 표시

위험 판단은 서버(`decision_logic`)가 하고, 앱은 응답의 `decision`을 그대로 보여 줍니다.

- 미리보기 위 **배너**: 경고 단계(경고 없음 / 일반 / 긴급) · 장애물 위치(왼쪽·정면·오른쪽) · 대상 · 진동 모터
- 박스: 경고 후보는 단계 색, 판단 불가는 회색, 판단 대상은 굵은 테두리 + 라벨에 판단 표시
- **위험 판단 (서버 decision_logic)** 섹션: 상태, 사유, 진동 명령, 물체별 판단 개수, 서버 판단 시간
- **회피 판단** 화면 (스트림 섹션 → 회피 판단): 위에서 본 그림. 기준선은 서버 `/health`의 `decision` 값을 쓰고, 못 받으면 기본값(일반 4.0m · 긴급 2.5m)으로 그립니다.
- 서버 결과가 1초 넘게 끊기면 `끊김 (판단 불가)`로 표시합니다. 끊김은 안전하다는 뜻이 아니며, 마지막 판단은 몇 초 전 결과인지와 함께 남깁니다.
- 방향은 장애물이 있는 위치이며 피할 방향이 아닙니다.

> 새 파일이 추가됐으므로 받은 뒤 `xcodegen generate`를 다시 실행하세요.
