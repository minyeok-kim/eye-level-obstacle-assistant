//
// GlassFrameApp.swift
//
// 앱 시작점.
// 1) 앱이 켜질 때 DAT SDK를 초기화(Wearables.configure)하고
// 2) Meta AI 앱이 등록/권한 처리 후 우리 앱으로 되돌아올 때 오는 URL을 SDK에 넘겨준다.
//

import MWDATCore
import SwiftUI

@main
struct GlassFrameApp: App {
  @State private var wearablesManager: WearablesManager
  @State private var streamManager: GlassesStreamManager

  init() {
    // SDK 초기화는 앱 실행 시 딱 한 번. 다른 SDK 호출보다 반드시 먼저 해야 한다.
    do {
      try Wearables.configure()
    } catch {
      NSLog("[GlassFrame] Wearables SDK 초기화 실패: \(error)")
    }

    let wearables = Wearables.shared
    _wearablesManager = State(wrappedValue: WearablesManager(wearables: wearables))
    _streamManager = State(wrappedValue: GlassesStreamManager(wearables: wearables))
  }

  var body: some Scene {
    WindowGroup {
      ContentView(wearables: wearablesManager, stream: streamManager)
        // Meta AI 앱 → 우리 앱으로 돌아오는 콜백 (Info.plist의 URL scheme "glassframe://")
        .onOpenURL { url in
          wearablesManager.handleCallbackURL(url)
        }
    }
  }
}
