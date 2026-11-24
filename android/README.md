# GlassFrameApp (Android)

Meta 스마트 안경의 카메라 프레임을 받아 GPU 서버로 보내고, 탐지 결과를 표시하는 Android 앱입니다.
[iOS 앱](../ios/GlassFrameApp/)과 같은 기능과 화면 구성이며, 같은 서버 프로토콜을 사용합니다.

## 전체 흐름

```
① 등록           Meta AI 앱에 우리 앱 등록 (Meta AI 앱이 열렸다가 돌아옴)
② 세션 시작      안경과 연결 (DeviceSession)
③ 스트림 시작    카메라 켜기 → 프레임이 계속 들어옴 (처음엔 카메라 권한 요청)
   └ 프레임마다  JPEG으로 압축해 서버 전송 → 탐지 결과 수신 → 미리보기에 박스 표시
```

## 파일 구조

`app/src/main/java/com/example/glassframe/` 아래에 있습니다.

| 파일 | 역할 | iOS 대응 파일 |
|---|---|---|
| `MainActivity.kt` | 앱 시작점. 권한 요청, SDK 초기화 | `GlassFrameApp.swift` |
| `wearables/WearablesManager.kt` | ① 등록 / 연결된 안경 목록 | 같은 이름 |
| `wearables/GlassesStreamManager.kt` | ② 세션, ③ 카메라 스트림, 프레임 수신 | 같은 이름 |
| `processing/FrameProcessor.kt` | 프레임 통계, 서버로 넘기기 | 같은 이름 |
| `processing/FrameUploader.kt` | JPEG 전송, 재연결, 타임아웃, 단계별 지연 측정 | 같은 이름 |
| `processing/WireProtocol.kt` | 전송 패킷과 응답 JSON 형식 | `FrameUploader.swift`의 일부 |
| `processing/YuvConverter.kt` | YUV 프레임 변환 | 없음 (Android 전용) |
| `processing/StreamingService.kt` | 화면이 꺼져도 스트림 유지 | 없음 (Android 전용) |
| `views/ContentView.kt`, `views/DetectionOverlayView.kt` | 화면, 탐지 박스 | 같은 이름 |
| `views/RiskVisuals.kt` | 서버 위험 판단 표시 (배너, 경고 색·문구). 판단은 서버의 `decision_logic`이 하고 앱은 보여 주기만 함 | 없음 |
| `views/DecisionMapView.kt` | [회피 판단] 창: 판단을 위에서 본 그림 (진행 경로·경고 거리·물체 좌우 범위·진동 모터) + 물체별 판단 이유. 기준선은 서버 `/health` 설정 | 없음 |
| `debug/MockGlasses.kt` | 안경 없이 테스트하는 가짜 안경 | 같은 이름 |
| `debug/LatencyClockView.kt` | 안경→폰 지연 측정 화면 | 같은 이름 |

## 빌드 방법

**준비물:** Android Studio, Android 12(API 31) 이상 폰

1. Android Studio에서 **File > Open** → 이 `android` 폴더 선택 → Gradle Sync
2. 폰에서 개발자 옵션과 USB 디버깅을 켜고 USB로 연결
3. **Run > Run 'app'**

명령줄에서 빌드할 때는 JDK 21이 필요합니다. (Java 25에서는 이 Gradle 버전이 동작하지 않습니다)

```bat
set JAVA_HOME=%USERPROFILE%\.jdks\jbr-21.0.11
gradlew.bat :app:installDebug
gradlew.bat :app:testDebugUnitTest
```

`local.properties`는 PC마다 다른 파일이라 git에 올리지 않습니다. Android Studio가 처음 열 때 만들어 줍니다.

## 실행 방법

1. Meta AI 앱: 안경 페어링 → **Settings > App Info > App version 5번 탭** → Developer Mode 켜기
2. 서버 PC에서 서버 실행, 폰에서 Tailscale 켜기
3. 앱 실행 → **① 등록하기** → Meta AI 앱에서 승인 → 앱으로 돌아옴
4. **② 세션 시작** → 상태가 `started`가 될 때까지 대기
5. **③ 스트림 시작** → (처음엔 카메라 권한 요청 → Meta AI 앱에서 허용)
6. 미리보기에 영상이 나오고 ④ 서버 전송에 `연결됨`이 표시되면 성공

**안경 없이 테스트:** 맨 아래 "가짜 안경 연결" → ② → ③ (폰 뒷면 카메라 영상이 나옴)

## 설정을 바꿀 때

- **서버 주소:** `UploaderConfig.SERVER_URL`과 `res/xml/network_security_config.xml`을 같이 바꿉니다.
- **안경→폰 지연 상수:** `UploaderConfig.GLASSES_TO_PHONE_MS`의 168ms는 iPhone에서 잰 값입니다.
  Android 폰의 지연 측정 화면으로 다시 재서 바꿔야 총 지연 값이 맞습니다.
