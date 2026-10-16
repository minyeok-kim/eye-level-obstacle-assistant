//
// MockGlasses.swift
//
// 실제 안경 없이 테스트하기 위한 "가짜 안경" (DEBUG 빌드에서만 포함).
// 가짜 안경의 카메라 영상으로 iPhone 뒷면 카메라를 사용한다.
// 등록/권한도 이미 허용된 상태로 시작하므로 Meta AI 앱 없이도 흐름을 확인할 수 있다.
//

#if DEBUG

import AVFoundation
import MWDATMockDevice

@MainActor
enum MockGlassesHelper {
  static var isEnabled: Bool { MockDeviceKit.shared.isEnabled }

  static func connect() async throws {
    let kit = MockDeviceKit.shared
    kit.enable()

    let glasses: MWDATMockDevice.MockGlasses
    if let existing = kit.pairedDevices.compactMap({ $0 as? MWDATMockDevice.MockGlasses }).first {
      glasses = existing
    } else {
      glasses = try kit.pairGlasses(model: .rayBanMeta)
    }

    // 전원 켜기 → 안경 펼치기 → 착용
    glasses.powerOn()
    glasses.unfold()
    glasses.don()

    if await AVCaptureDevice.requestAccess(for: .video) {
      glasses.services.camera.setCameraFeed(cameraFacing: .back)
    }
  }

  static func disconnect() {
    MockDeviceKit.shared.disable()
  }
}

#endif
