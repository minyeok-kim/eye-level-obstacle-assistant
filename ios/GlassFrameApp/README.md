# GlassFrameApp

Meta 스마트 안경에 연결해서 **카메라 영상 프레임을 받아오는** 최소 기능 iPhone 앱입니다.
Meta 공식 샘플([CameraAccess](https://github.com/facebook/meta-wearables-dat-ios/tree/main/samples/CameraAccess))을 단순화해서 만들었습니다.

> ⚠️ 아직 한 번도 빌드해보지 않은 뼈대 코드입니다. 첫 빌드에서 컴파일 오류가 날 수 있습니다.

## 전체 흐름

```
① 등록           Meta AI 앱에 우리 앱 등록 (Meta AI 앱이 열렸다가 돌아옴)
② 세션 시작      안경과 연결 (DeviceSession)
③ 스트림 시작    카메라 켜기 → 프레임이 계속 들어옴 (처음엔 카메라 권한 요청)
   └ 프레임마다  FrameProcessor.process(image) 호출  ← 여기에 연산/PC 전송을 붙이면 됨
```

## 파일 구조

| 파일 | 역할 |
|---|---|
| `GlassFrameApp/GlassFrameApp.swift` | 앱 시작점. SDK 초기화, Meta AI 콜백 URL 처리 |
| `GlassFrameApp/Wearables/WearablesManager.swift` | ① 등록 / 연결된 안경 목록 |
| `GlassFrameApp/Wearables/GlassesStreamManager.swift` | ② 세션, ③ 카메라 스트림, 프레임 수신 |
| `GlassFrameApp/Processing/FrameProcessor.swift` | 프레임 처리 (지금은 FPS 계산만, **다음 단계 작업 위치**) |
| `GlassFrameApp/Views/ContentView.swift` | 버튼 + 미리보기 한 화면 UI |
| `GlassFrameApp/Debug/MockGlasses.swift` | 안경 없이 테스트하는 가짜 안경 (DEBUG 빌드만) |
| `GlassFrameApp/Info.plist` | 앱 설정 (DAT SDK 필수 항목 포함) |
| `project.yml` | Xcode 프로젝트 정의 (XcodeGen용) |

## 빌드 방법 (Mac 기준)

**준비물:** Mac, Xcode 26.4 이상, iPhone (시뮬레이터에서는 안 됨)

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
> `project.yml`을 고쳤다면 `xcodegen generate`를 다시 실행하세요.

## 실행 방법

1. Meta AI 앱 → 설정 → 내 안경 → **Developer Mode 켜기**
2. 앱 실행 → **① 등록하기** → Meta AI 앱에서 승인 → 앱으로 돌아옴
3. **② 세션 시작** → 상태가 `started`가 될 때까지 대기
4. **③ 스트림 시작** → (처음엔 카메라 권한 요청 → Meta AI 앱에서 허용)
5. 미리보기에 안경 영상이 나오고 FPS/프레임 수가 올라가면 성공

**안경 없이 테스트:** 맨 아래 "가짜 안경 연결" → ② → ③ (폰 뒷면 카메라 영상이 나옴)
