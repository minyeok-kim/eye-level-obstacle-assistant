//
// WearablesManager.swift
//
// [1단계] 우리 앱을 Meta AI 앱에 "등록"하고, 연결된 안경 목록을 지켜본다.
//
// 등록(registration)이란?
//   우리 앱이 안경을 써도 되는지 Meta AI 앱에게 허락받는 과정.
//   connect()를 부르면 Meta AI 앱이 열리고, 사용자가 승인하면 우리 앱으로 돌아온다.
//   (안경의 Developer Mode가 켜져 있어야 함: Meta AI 앱 > 설정 > 내 안경 > Developer Mode)
//

import MWDATCore
import Observation
import SwiftUI

@Observable
@MainActor
final class WearablesManager {
  /// 등록 상태: .available(등록 가능) / .registering(진행 중) / .registered(완료) / .unavailable
  var registrationState: RegistrationState
  /// 현재 보이는 안경 ID 목록
  var devices: [DeviceIdentifier]
  var errorMessage: String?

  var isRegistered: Bool { registrationState == .registered }

  @ObservationIgnored private let wearables: WearablesInterface
  @ObservationIgnored private var registrationTask: Task<Void, Never>?
  @ObservationIgnored private var devicesTask: Task<Void, Never>?

  init(wearables: WearablesInterface) {
    self.wearables = wearables
    self.registrationState = wearables.registrationState
    self.devices = wearables.devices

    // SDK가 알려주는 상태 변화를 계속 받아서 화면에 반영
    registrationTask = Task { [weak self] in
      for await state in wearables.registrationStateStream() {
        self?.registrationState = state
      }
    }
    devicesTask = Task { [weak self] in
      for await deviceIds in wearables.devicesStream() {
        self?.devices = deviceIds
      }
    }
  }

  /// 안경 이름 (화면 표시용)
  func deviceName(_ id: DeviceIdentifier) -> String {
    wearables.deviceForIdentifier(id)?.nameOrId() ?? id
  }

  /// Meta AI 앱으로 이동해서 우리 앱 등록을 요청
  func connect() {
    guard registrationState != .registering else { return }
    Task {
      do {
        try await wearables.startRegistration()
      } catch let error as RegistrationError {
        errorMessage = error.description
      } catch {
        errorMessage = error.localizedDescription
      }
    }
  }

  /// 등록 해제
  func disconnect() {
    Task {
      do {
        try await wearables.startUnregistration()
      } catch let error as UnregistrationError {
        errorMessage = error.description
      } catch {
        errorMessage = error.localizedDescription
      }
    }
  }

  /// Meta AI 앱이 우리 앱을 다시 열 때 들어오는 URL을 SDK에 전달.
  /// DAT 관련 URL은 "metaWearablesAction" 파라미터를 갖고 있으니 그것만 넘긴다.
  func handleCallbackURL(_ url: URL) {
    guard
      let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
      components.queryItems?.contains(where: { $0.name == "metaWearablesAction" }) == true
    else {
      return
    }
    Task {
      do {
        _ = try await wearables.handleUrl(url)
      } catch {
        errorMessage = error.localizedDescription
      }
    }
  }
}
