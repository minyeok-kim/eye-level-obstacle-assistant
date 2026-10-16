# eye-level-obstacle-assistant

Meta 스마트 안경의 카메라로 눈높이 장애물을 감지해 진동으로 알려주는 프로젝트입니다.

```
안경 카메라 → iPhone 앱 → (PC 연산) → 진동 신호 → 햅틱 기기
```

## 폴더 구성

| 폴더 | 설명 |
|---|---|
| `ios/GlassFrameApp/` | 안경 카메라 영상을 받아오는 iPhone 앱 |

## 시작하기

iPhone 앱은 Mac + Xcode 26.4 이상에서 빌드합니다.

```bash
brew install xcodegen
cd ios/GlassFrameApp
xcodegen generate
open GlassFrameApp.xcodeproj
```

자세한 내용은 [ios/GlassFrameApp/README.md](ios/GlassFrameApp/README.md)를 보세요.

## 진행 상황

- [x] iPhone 앱 뼈대 (안경 연결 + 카메라 프레임 수신)
- [ ] Mac에서 첫 빌드 / 실기기 테스트
- [ ] 프레임을 PC(Python)로 전송
- [ ] PC에서 장애물 감지 → 진동 신호
- [ ] 햅틱 기기 연동
