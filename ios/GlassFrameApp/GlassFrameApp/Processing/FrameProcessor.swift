//
// FrameProcessor.swift
//
// 안경에서 들어온 프레임을 "처리"하는 곳.
// 지금은 프레임 수 / FPS / 해상도만 센다.
//
// 다음 단계에서 여기에 붙일 것:
//   - 프레임을 JPEG로 압축해서 PC(Python)로 전송  (WebSocket/UDP 등)
//   - 또는 폰에서 직접 연산 → 진동 신호 생성 → 햅틱 기기(BLE)로 전송
//
// process()는 SDK 스레드에서 호출되므로 메인 스레드를 신경 쓰지 않고 무거운 일을 해도 된다.
// (단, 프레임 간격보다 오래 걸리면 밀리니 주의: 15fps면 약 66ms)
//

import Foundation
import os
import UIKit

final class FrameProcessor: Sendable {
  struct Stats: Sendable {
    var totalFrames = 0
    var fps: Double = 0
    var frameSize: CGSize = .zero
  }

  private struct State: Sendable {
    var stats = Stats()
    var windowStart = Date()
    var windowCount = 0
  }

  private let state = OSAllocatedUnfairLock(initialState: State())

  /// 프레임 한 장 처리. 처리 후 통계를 돌려준다.
  func process(_ image: UIImage) -> Stats {
    let now = Date()
    let stats = state.withLock { (s: inout State) -> Stats in
      s.stats.totalFrames += 1
      s.stats.frameSize = image.size
      s.windowCount += 1
      // 1초마다 FPS 갱신
      let elapsed = now.timeIntervalSince(s.windowStart)
      if elapsed >= 1.0 {
        s.stats.fps = Double(s.windowCount) / elapsed
        s.windowCount = 0
        s.windowStart = now
      }
      return s.stats
    }

    // TODO(다음 단계): PC로 전송
    //   if let jpeg = image.jpegData(compressionQuality: 0.7) { sender.send(jpeg) }

    return stats
  }

  func reset() {
    state.withLock { $0 = State() }
  }
}
