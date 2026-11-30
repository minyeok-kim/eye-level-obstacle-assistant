//
// GlassesStreamManager.swift
//
// [2단계] 안경과 세션을 열고  →  [3단계] 카메라 스트림을 켜서 프레임을 받는다.
//
//   DeviceSession : 안경과의 "연결". 먼저 시작해서 .started 상태가 돼야 카메라를 붙일 수 있다.
//   Camera/Stream : 세션에 붙이는 카메라 기능. stream.start() 하면 프레임이 계속 들어온다.
//   VideoFrame    : 프레임 한 장. makeUIImage()로 이미지로 바꿀 수 있다.
//
// 프레임은 SDK 내부 스레드(메인 스레드 아님)에서 들어온다.
// 연산은 FrameProcessor에서 그 스레드 그대로 하고, 화면 갱신만 메인으로 넘긴다.
//

import MWDATCamera
import MWDATCore
import Observation
import UIKit

/// 스트림 해상도 (SDK의 StreamingResolution을 화면용으로 감싼 것)
enum StreamQuality: String, CaseIterable, Identifiable {
  case low = "Low 360×640"
  case medium = "Medium 504×896"
  case high = "High 720×1280"

  var id: String { rawValue }

  var sdkValue: StreamingResolution {
    switch self {
    case .low: return .low
    case .medium: return .medium
    case .high: return .high
    }
  }
}

/// 서버 위험 판단을 지금 믿어도 되는 상태인지.
/// STALE(끊김)은 "안전함"이 아니라 "판단 불가"다. 마지막 판단은 나이 표시와 함께 계속 보여 준다.
enum DecisionState: Sendable {
  /// 아직 받은 결과가 없음 (스트림 시작 전·직후)
  case noData
  /// 최근 결과가 있음
  case ok
  /// 결과가 끊김 (마지막 결과가 staleSeconds보다 오래됨)
  case stale
}

@Observable
@MainActor
final class GlassesStreamManager {
  // MARK: 화면에 보여줄 상태

  /// 연결 가능한 안경이 있는지
  private(set) var hasActiveDevice = false
  private(set) var sessionState: DeviceSessionState = .idle
  private(set) var streamState: StreamState = .stopped
  /// 가장 최근 프레임 (미리보기용)
  private(set) var latestFrame: UIImage?
  private(set) var stats = FrameProcessor.Stats()
  /// 서버 전송 지표 (왕복 지연, 처리 시간, 전송 FPS 등)
  private(set) var upload = FrameUploader.Metrics()
  /// 가장 최근의 유효한 서버 결과 (박스, ID, 거리, 해당 프레임)
  private(set) var latestResult: DetectionResult?
  /// 서버 위험 판단 (가장 최근 결과의 decision). 서버에서 판단이 꺼져 있으면 nil
  private(set) var decision: Decision?
  private(set) var decisionState: DecisionState = .noData
  /// 서버 판단 기준선 (/health). 못 받으면 decision_logic 기본값
  private(set) var decisionGeometry = DecisionGeometry.default
  /// 마지막 결과를 받은 지 얼마나 지났는지 (초). 결과가 없으면 nil. 끊김 표시용.
  private(set) var decisionAgeSeconds: Double?
  /// 조끼 연결 상태 (찾는 중 / 연결 중 / 준비됨 / 오류)
  private(set) var vestStatus: VestStatus = .idle
  var errorMessage: String?
  /// 카메라 권한이 없을 때 "Meta AI 앱으로 이동할까요?" 확인창을 띄우기 위한 플래그
  var showCameraPermissionPrompt = false

  // MARK: 스트림 설정 (스트림 시작 전에 바꿀 수 있음)

  /// 낮을수록 블루투스 압축이 덜 돼서 프레임당 화질은 오히려 좋아진다
  var quality: StreamQuality = .low
  /// 허용값: 2, 7, 15, 24, 30
  var frameRate: UInt = 15
  static let allowedFrameRates: [UInt] = [2, 7, 15, 24, 30]

  /// 이 시간(초) 넘게 결과가 없으면 끊김(STALE)으로 본다
  static let decisionStaleSeconds: TimeInterval = 1.0

  // MARK: 파생 상태

  var hasSession: Bool {
    switch sessionState {
    case .starting, .started, .paused, .stopping: return true
    case .idle, .stopped: return false
    }
  }
  var isSessionStarted: Bool { sessionState == .started }
  var hasStream: Bool { streamState != .stopped }

  var streamStateText: String {
    switch streamState {
    case .streaming: return "streaming"
    case .starting: return "starting"
    case .waitingForDevice: return "waiting for device"
    case .stopping: return "stopping"
    case .stopped: return "stopped"
    case .paused: return "paused (안경 옆면을 탭하면 재개)"
    }
  }

  // MARK: 내부

  /// 안경 영상의 프레임 처리와 서버 전송을 맡는다.
  @ObservationIgnored let frameProcessor = FrameProcessor()
  @ObservationIgnored private let vestHaptics = VestHaptics()

  @ObservationIgnored private let wearables: WearablesInterface
  @ObservationIgnored private let deviceSelector: AutoDeviceSelector
  @ObservationIgnored private var deviceSession: DeviceSession?
  @ObservationIgnored private var camera: MWDATCamera.Camera?
  @ObservationIgnored private let sessionTokens = ListenerTokenBag()
  @ObservationIgnored private let streamTokens = ListenerTokenBag()
  @ObservationIgnored private var deviceMonitorTask: Task<Void, Never>?
  @ObservationIgnored private var staleCheckTask: Task<Void, Never>?
  @ObservationIgnored private var lastResultUptime: TimeInterval?

  init(wearables: WearablesInterface) {
    self.wearables = wearables
    // 연결된 안경 중 사용 가능한 것을 자동으로 고르는 선택기
    self.deviceSelector = AutoDeviceSelector(wearables: wearables)

    deviceMonitorTask = Task { [weak self] in
      guard let self else { return }
      for await deviceId in self.deviceSelector.activeDeviceStream() {
        self.hasActiveDevice = deviceId != nil
      }
    }

    vestHaptics.onStatusChange = { [weak self] status in
      self?.vestStatus = status
    }

    let uploader = frameProcessor.uploader
    Task {
      await uploader.setHandlers(
        onMetrics: { [weak self] metrics in
          Task { @MainActor in self?.upload = metrics }
        },
        onResult: { [weak self] result in
          Task { @MainActor in self?.apply(result) }
        },
        onDecisionGeometry: { [weak self] geometry in
          Task { @MainActor in self?.decisionGeometry = geometry ?? .default }
        }
      )
    }
  }

  /// 서버 결과를 화면 상태에 반영하고, 화면까지 넘어온 시간을 지연 통계에 더한다.
  private func apply(_ result: DetectionResult) {
    guard streamState == .streaming,
      latestResult.map({ $0.frameId < result.frameId }) ?? true
    else { return }
    latestResult = result
    decision = result.decision
    decisionState = .ok
    decisionAgeSeconds = 0
    lastResultUptime = ProcessInfo.processInfo.systemUptime
    vestHaptics.submit(result.decision, receivedAt: result.receivedUptime)
    let uiMs = (ProcessInfo.processInfo.systemUptime - result.receivedUptime) * 1000
    let uploader = frameProcessor.uploader
    let total = result.totalBeforeUiMs
    Task { await uploader.recordUI(uiMs: uiMs, totalBeforeUiMs: total) }
  }

  /// 0.1초마다 마지막 결과의 나이를 보고, 오래되면 끊김(STALE)으로 바꾼다.
  private func startStaleCheck() {
    staleCheckTask?.cancel()
    staleCheckTask = Task { [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(for: .milliseconds(100))
        guard let self, let last = self.lastResultUptime else { continue }
        let age = ProcessInfo.processInfo.systemUptime - last
        self.decisionAgeSeconds = age
        if age > Self.decisionStaleSeconds, self.decisionState == .ok {
          self.decisionState = .stale
        }
      }
    }
  }

  private func resetDecision() {
    staleCheckTask?.cancel()
    staleCheckTask = nil
    lastResultUptime = nil
    decision = nil
    decisionState = .noData
    decisionAgeSeconds = nil
    decisionGeometry = .default
  }

  // MARK: - 2단계: 세션

  func startSession() {
    guard !hasSession else { return }
    do throws(DeviceSessionError) {
      let session = try wearables.createSession(deviceSelector: deviceSelector)
      deviceSession = session
      // start() 전에 구독해야 초기 상태 변화를 놓치지 않는다
      observeSession(session)
      sessionState = .starting
      try session.start()
    } catch {
      errorMessage = error.localizedDescription
      sessionState = .idle
      cleanupSession()
    }
  }

  func endSession() {
    guard let session = deviceSession else { return }
    sessionState = .stopping
    // 세션을 끄면 붙어 있던 카메라/스트림도 같이 꺼진다
    session.stop()
  }

  private func observeSession(_ session: DeviceSession) {
    session.statePublisher.listen { [weak self] state in
      Task { @MainActor in
        guard let self else { return }
        self.sessionState = state
        if state == .stopped { self.cleanupSession() }
      }
    }.store(in: sessionTokens)

    session.errorPublisher.listen { [weak self] error in
      Task { @MainActor in self?.errorMessage = error.localizedDescription }
    }.store(in: sessionTokens)
  }

  private func cleanupSession() {
    vestHaptics.stop()
    sessionTokens.clear()
    deviceSession = nil
  }

  // MARK: - 3단계: 카메라 스트림

  /// 카메라 권한부터 확인하고, 있으면 바로 스트림 시작. 없으면 확인창을 띄운다.
  func startStream() async {
    guard let session = deviceSession, session.state == .started else {
      errorMessage = "먼저 세션을 시작하세요."
      return
    }
    guard camera == nil else { return }

    do {
      if try await wearables.checkPermissionStatus(.camera) == .granted {
        beginStream(on: session)
      } else {
        showCameraPermissionPrompt = true
      }
    } catch {
      errorMessage = error.localizedDescription
    }
  }

  /// 확인창에서 "허용하러 가기"를 누른 경우: Meta AI 앱으로 이동해 카메라 권한 요청
  func requestCameraPermissionAndStart() async {
    showCameraPermissionPrompt = false
    guard let session = deviceSession, session.state == .started, camera == nil else { return }
    do {
      guard try await wearables.requestPermission(.camera) == .granted else {
        errorMessage = "카메라 권한이 거부되었습니다."
        return
      }
    } catch {
      errorMessage = error.localizedDescription
      return
    }
    beginStream(on: session)
  }

  private func beginStream(on session: DeviceSession) {
    // .raw = SDK가 디코딩까지 해준 프레임 → makeUIImage()로 바로 이미지 변환 가능
    let config = StreamConfiguration(
      videoCodec: .raw,
      resolution: quality.sdkValue,
      frameRate: frameRate
    )

    do {
      guard let newCamera = try session.addCamera(config: config) else {
        errorMessage = "카메라를 만들지 못했습니다. 다시 시도하세요."
        return
      }
      camera = newCamera
      frameProcessor.reset()
      resetDecision()
      startStaleCheck()
      let uploader = frameProcessor.uploader
      Task { await uploader.start() }
      observeStream(newCamera.stream)
      streamState = .starting
      newCamera.stream.start()
    } catch {
      camera = nil
      errorMessage = error.localizedDescription
    }
  }

  /// 스트림만 끄고 세션은 유지 (다시 startStream 가능)
  func stopStream() {
    guard let activeCamera = camera else { return }
    streamState = .stopping
    vestHaptics.stop()
    activeCamera.stop()
  }

  /// 스트리밍 중 사진 한 장 캡처 (결과는 photoDataPublisher로 들어옴)
  func capturePhoto() {
    guard streamState == .streaming else { return }
    if camera?.stream.capturePhoto(format: .jpeg) != true {
      errorMessage = "사진 캡처를 시작하지 못했습니다."
    }
  }

  private func observeStream(_ stream: MWDATCamera.Stream) {
    stream.statePublisher.listen { [weak self] state in
      Task { @MainActor in
        guard let self else { return }
        self.streamState = state
        if state == .streaming { self.vestHaptics.start() }
        else { self.vestHaptics.stop() }
        if state == .stopped { self.clearStreamResources() }
      }
    }.store(in: streamTokens)

    // ★ 핵심: 프레임이 들어올 때마다 호출됨 (SDK 스레드)
    let processor = frameProcessor
    stream.videoFramePublisher.listen { [weak self] frame in
      guard let image = frame.makeUIImage() else { return }

      // 연산은 여기(백그라운드)에서. 메인 스레드를 막으면 화면이 멈춘다.
      let stats = processor.process(image)

      Task { @MainActor in
        self?.latestFrame = image
        self?.stats = stats
      }
    }.store(in: streamTokens)

    stream.photoDataPublisher.listen { photo in
      // TODO: 필요하면 고화질 사진(photo.data, JPEG)을 저장하거나 PC로 전송
      NSLog("[GlassFrame] 사진 수신: \(photo.data.count) bytes")
    }.store(in: streamTokens)

    stream.errorPublisher.listen { [weak self] error in
      Task { @MainActor in self?.errorMessage = error.localizedDescription }
    }.store(in: streamTokens)
  }

  private func clearStreamResources() {
    streamTokens.clear()
    // 스트림이 스스로 멈춘 경우에도 카메라를 세션에서 떼어내야 다음 addCamera가 된다
    camera?.stop()
    camera = nil
    streamState = .stopped
    latestFrame = nil
    latestResult = nil
    resetDecision()
    let uploader = frameProcessor.uploader
    Task { await uploader.stop() }
    upload = FrameUploader.Metrics()
  }
}
