//
// FrameUploader.swift
//
// 안경 프레임을 JPEG으로 압축해서 GPU 서버(WebSocket)로 보내고, 응답(탐지 결과)을 받는다.
//
// 동작 요약
//   - submit(image)는 SDK 스레드에서 프레임마다 호출된다. 여기서는 "보낼 수 있는지"만 먼저 검사한다.
//       · 서버에 연결돼 있고 처리 중인 프레임이 maxInFlight 미만이면 → 바로 전송 (이때만 JPEG 인코딩)
//       · 아니면 → 대기 슬롯 1개에 최신 프레임을 덮어쓴다 (이전 대기 프레임은 버림)
//   - 응답이 오거나 타임아웃 되면 슬롯이 비고, 대기 중인 최신 프레임이 있으면 바로 이어서 보낸다.
//   - 응답이 계속 안 오면 연결을 끊고 재연결한다 (지수 백오프).
//   - 너무 늦게 도착했거나 순서가 뒤바뀐 응답은 결과로 쓰지 않고 버린다.
//
// 전송 형식 (이진 메시지 = 22바이트 헤더(빅엔디안) + JPEG 바이트)
//   [0]      protocolVersion  UInt8
//   [1]      orientation      UInt8   (0 = 정방향)
//   [2..5]   frameId          UInt32
//   [6..13]  capturedAtMs     UInt64  (폰이 프레임을 받은 시각, 폰 시계 기준 epoch ms)
//   [14..15] width            UInt16
//   [16..17] height           UInt16
//   [18..21] imageLength      UInt32
//
// 응답 (텍스트 JSON)
//   protocol_version, frame_id, processing_ms, server_ms{...}, detections[ {track_id, class_id, class_name, conf, bbox, depth_median} ],
//   decision{status, reason, target, objects[], command}   (서버 decision_logic이 꺼져 있으면 없음)
//

import Foundation
import os
import UIKit

// MARK: - 설정 (값은 여기서만 바꾼다)

enum UploaderConfig {
  /// Tailscale 주소. 평문(ws://) 연결이라 Info.plist의 NSAppTransportSecurity 예외 도메인에
  /// 같은 주소가 들어 있어야 한다. 서버 주소를 바꾸면 두 곳을 같이 바꿀 것.
  static let serverURL = URL(string: "ws://100.95.70.55:8000/ws")!
  /// 판단 설정(/health)을 받는 주소. serverURL과 같은 서버의 http 주소다.
  static let healthURL = URL(string: "http://100.95.70.55:8000/health")!
  static let protocolVersion: UInt8 = 1
  static let headerSize = 22

  /// JPEG 시작 품질. maxJPEGBytes를 넘으면 품질을 낮춰서 다시 압축한다.
  static let jpegQuality: CGFloat = 0.7
  static let maxJPEGBytes = 60_000
  /// 응답을 기다리는 프레임을 동시에 몇 장까지 둘지
  static let maxInFlight = 2
  /// 이 시간 안에 응답이 없으면 유실로 처리 (초)
  static let responseTimeout: TimeInterval = 1.0
  /// 이 시간보다 늦게 도착한 응답은 결과로 쓰지 않음 (초)
  static let resultTTL: TimeInterval = 0.5
  static let maxConsecutiveTimeouts = 3
  static let reconnectBaseDelay: TimeInterval = 0.5
  static let reconnectMaxDelay: TimeInterval = 5.0
  /// 안경 → 폰 지연 (ms). 프레임마다는 잴 수 없어서 따로 측정한 중앙값을 상수로 더한다.
  /// (30 FPS, 지연 측정 화면 10회 중앙값). 다시 측정하면 여기만 바꾼다.
  static let glassesToPhoneMs: Double = 168
}

// MARK: - 응답 모델

struct Detection: Decodable, Sendable {
  let trackId: Int?
  let classId: Int?
  let className: String?
  let conf: Double?
  /// [x1, y1, x2, y2], 보낸 프레임 기준 픽셀 좌표
  let bbox: [Double]?
  let bboxArea: Double?
  /// 미터. 거리를 계산하지 않았거나 값이 없으면 nil
  let depthMedian: Double?
  /// 예전 서버 응답용. 지금 서버는 보내지 않는다 (판단은 decision에 있다).
  let direction: String?
}

/// 서버가 단계별로 잰 시간 (ms). 서버 시계로 잰 "구간 길이"라서 폰 시계와 섞어도 된다.
struct ServerTiming: Decodable, Sendable {
  let queue: Double?
  let decode: Double?
  let detectTrack: Double?
  let depth: Double?
  let post: Double?
  /// 서버 위험 판단(decision_logic) 시간. 판단이 꺼져 있으면 nil
  let decision: Double?
  let total: Double?
}

// MARK: - 서버 위험 판단 (decision_logic)

/// 판단 대상 (가장 먼저 경고해야 할 물체). 좌우 범위는 몸 중심 기준 미터, 오른쪽이 +.
struct DecisionTarget: Decodable, Sendable {
  let trackId: Int?
  let classId: Int?
  let distanceM: Double?
  let level: String?
  /// 장애물이 있는 위치(left / center / right). 피할 방향이 아니다.
  let direction: String?
  let lateralMinM: Double?
  let lateralMaxM: Double?
}

/// detections[index] 하나에 대한 판단.
/// status: candidate(경고 후보) / watch(경로 안이지만 경고 거리 밖) / excluded(경로 밖 등) / unknown(판단 불가)
struct DecisionObject: Decodable, Sendable {
  let index: Int?
  let status: String?
  let reason: String?
  let level: String?
  let direction: String?
  let distanceM: Double?
  let pathOverlap: Bool?
  let trackId: Int?
  let classId: Int?
  let lateralMinM: Double?
  let lateralMaxM: Double?
}

/// 진동 명령 (논리 명령. 실제 BLE 전송은 아직 없음). 모터는 L1 L2 C1 C2 R1 R2.
struct DecisionCommand: Decodable, Sendable {
  let commandSeq: Int?
  let direction: String?
  let level: String?
  let motors: [String]?
  let changed: Bool?
  let validForMs: Int?
  let targetTrackId: Int?
}

struct Decision: Decodable, Sendable {
  /// ok / held_missing / target_lost / degraded / ignored / error 등
  let status: String?
  let reason: String?
  let target: DecisionTarget?
  let objects: [DecisionObject]?
  let command: DecisionCommand?

  /// 지금 경고 단계 (명령 기준): off / normal / urgent
  var level: String { command?.level ?? target?.level ?? "off" }

  var objectList: [DecisionObject] { objects ?? [] }

  func object(at index: Int) -> DecisionObject? {
    objectList.first { $0.index == index }
  }

  /// 판단 대상에 해당하는 detections 인덱스 (추적 ID, 없으면 후보 물체의 거리로 찾는다)
  func targetIndex(in detections: [Detection]) -> Int? {
    guard let t = target else { return nil }
    if let id = t.trackId,
      let i = detections.firstIndex(where: { $0.trackId == id && $0.classId == t.classId })
    {
      return i
    }
    return objectList.first { $0.status == "candidate" && $0.distanceM == t.distanceM }?.index
  }
}

/// 서버 판단 설정 (/health의 decision 항목). [회피 판단] 창의 그림 기준선이다.
/// 서버에서 못 받으면 decision_logic 기본값(DEFAULT)으로 그린다.
struct DecisionGeometry: Sendable, Equatable {
  var previewM: Double = 4.0
  var normalM: Double = 3.0
  var urgentM: Double = 2.0
  var stopM: Double = 1.2
  /// 진행 경로 반폭 = 몸 폭/2 + 좌우 여유
  var pathHalfWidthM: Double = 0.5
  /// 이 띠를 가로막으면 정면(center)
  var centerHalfWidthM: Double = 0.1
  /// 경고 중인 대상은 이만큼 더 멀어져야 해제
  var releaseDistanceM: Double = 0.1
  var fromServer = false

  static let `default` = DecisionGeometry()

  /// /health 응답에서 판단 설정을 읽는다. 판단이 꺼져 있거나 형식이 다르면 nil. 빠진 값은 기본값.
  static func parseHealth(_ data: Data) -> DecisionGeometry? {
    guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let d = root["decision"] as? [String: Any],
      (d["enabled"] as? Bool) == true
    else { return nil }
    func number(_ key: String) -> Double? { (d[key] as? NSNumber)?.doubleValue }
    let def = DecisionGeometry.default
    return DecisionGeometry(
      previewM: number("preview_m") ?? def.previewM,
      normalM: number("normal_m") ?? def.normalM,
      urgentM: number("urgent_m") ?? def.urgentM,
      stopM: number("stop_m") ?? def.stopM,
      pathHalfWidthM: number("path_half_width_m") ?? def.pathHalfWidthM,
      centerHalfWidthM: number("center_half_width_m") ?? def.centerHalfWidthM,
      releaseDistanceM: number("release_distance_margin_m") ?? def.releaseDistanceM,
      fromServer: true)
  }
}

/// 지연 분석에 쓰는 단계
enum LatencyStage: String, CaseIterable, Sendable {
  case wait         // 폰: 프레임 도착 ~ 인코딩 시작 (대기 슬롯 포함)
  case encode       // 폰: JPEG 인코딩
  case network      // 업로드 + 다운로드 합산 (왕복 - 서버 합계)
  case serverQueue  // 서버: 수신 ~ 처리 시작
  case decode       // 서버: JPEG 디코딩
  case detectTrack  // 서버: 탐지 + 추적
  case depth        // 서버: 거리 추정 (계산한 프레임만)
  case post         // 서버: 결과 정리
  case decision     // 서버: 위험 판단 (decision_logic)
  case serverTotal  // 서버 합계
  case ui           // 폰: 응답 수신 ~ 화면 반영 시작
  case total        // 안경 → 화면 반영까지 합계 (진동 출력 제외)
}

struct StageStat: Sendable {
  var avg: Double = 0
  var p95: Double = 0
  var last: Double = 0
  var count = 0
}

/// 유효하다고 판단된(너무 늦지 않고 순서가 맞는) 서버 결과
struct DetectionResult: @unchecked Sendable {
  let frameId: UInt32
  /// 프레임을 보낸 뒤 이 결과가 도착할 때까지 걸린 시간 (ms, 폰 시계 기준)
  let ageMs: Double
  let processingMs: Double?
  let detections: [Detection]
  /// 서버 위험 판단. 서버에서 판단 엔진이 꺼져 있으면 nil
  let decision: Decision?
  let server: ServerTiming?
  /// 이 결과가 나온 프레임. 미리보기에서 박스를 정확히 맞춰 그리려고 보관한다.
  let image: UIImage?
  let receivedUptime: TimeInterval
  /// 안경→폰 상수부터 응답 수신까지의 합 (화면 반영 시간 제외)
  let totalBeforeUiMs: Double
}

private struct WireResponse: Decodable {
  let frameId: UInt32
  let processingMs: Double?
  let serverMs: ServerTiming?
  let detections: [Detection]?
  /// 판단 부분의 형식이 달라도 탐지 결과까지 버리지 않도록, 읽지 못하면 nil로 둔다.
  let decision: Decision?

  private enum CodingKeys: String, CodingKey {
    case frameId, processingMs, serverMs, detections, decision
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    frameId = try c.decode(UInt32.self, forKey: .frameId)
    processingMs = try? c.decodeIfPresent(Double.self, forKey: .processingMs)
    serverMs = try? c.decodeIfPresent(ServerTiming.self, forKey: .serverMs)
    detections = try? c.decodeIfPresent([Detection].self, forKey: .detections)
    decision = try? c.decodeIfPresent(Decision.self, forKey: .decision)
  }
}

// MARK: - 업로더

actor FrameUploader {
  struct Metrics: Sendable {
    var isConnected = false
    /// 최근 왕복 지연 / 이동 평균 (보낸 시점 ~ 응답 도착, ms)
    var rttMs: Double = 0
    var rttAvgMs: Double = 0
    /// 서버가 보고한 처리 시간 (ms)
    var processingMs: Double = 0
    var sendFPS: Double = 0
    var responseFPS: Double = 0
    /// 대기 슬롯에서 덮어써져 보내지 못한 프레임 수
    var skipped = 0
    var timeouts = 0
    /// 늦게 왔거나 순서가 뒤바뀌어 버린 응답 수
    var discarded = 0
    var jpegBytes = 0
    var detectionCount = 0
    /// 연결 진단용: 접속 시도 횟수와 마지막 실패 사유
    var connectAttempts = 0
    var lastError = ""
    /// 최근 120개 응답 기준 단계별 지연 (평균, p95, 최근값)
    var stages: [LatencyStage: StageStat] = [:]
  }

  private struct QueuedFrame: @unchecked Sendable {
    let id: UInt32
    let image: UIImage
    let capturedAtMs: UInt64
    /// 폰이 프레임을 받은 시점 (단조 시계, 지연 계산용)
    let arrivedUptime: TimeInterval
  }

  /// SDK 스레드(submit)와 actor가 함께 쓰는 상태. 락으로 보호한다.
  private struct Gate: @unchecked Sendable {
    var active = false
    var connected = false
    var inFlight = 0
    var waiting: QueuedFrame?
    var nextId: UInt32 = 0
    var skipped = 0
  }

  private struct Pending {
    let sentAt: TimeInterval
    let image: UIImage
    let waitMs: Double
    let encodeMs: Double
  }

  private let gate = OSAllocatedUnfairLock(initialState: Gate())
  private let session: URLSession
  private let decoder: JSONDecoder

  private var socket: URLSessionWebSocketTask?
  private var connectionTask: Task<Void, Never>?
  private var housekeepingTask: Task<Void, Never>?
  private var pending: [UInt32: Pending] = [:]
  private var consecutiveTimeouts = 0
  private var lastAppliedId: UInt32?
  private var metrics = Metrics()
  private var rttInitialized = false
  private var samples: [LatencyStage: [Double]] = [:]
  private static let maxSamples = 120

  private var sentCount = 0
  private var responseCount = 0
  private var timeoutCount = 0
  private var discardedCount = 0
  private var lastSentSnapshot = 0
  private var lastResponseSnapshot = 0
  private var lastTick: TimeInterval = 0

  private var onMetrics: (@Sendable (Metrics) -> Void)?
  private var onResult: (@Sendable (DetectionResult) -> Void)?
  private var onDecisionGeometry: (@Sendable (DecisionGeometry?) -> Void)?

  init() {
    let config = URLSessionConfiguration.default
    config.timeoutIntervalForRequest = 5
    config.waitsForConnectivity = false
    session = URLSession(configuration: config)

    let jsonDecoder = JSONDecoder()
    jsonDecoder.keyDecodingStrategy = .convertFromSnakeCase
    decoder = jsonDecoder
  }

  func setHandlers(
    onMetrics: @escaping @Sendable (Metrics) -> Void,
    onResult: @escaping @Sendable (DetectionResult) -> Void,
    onDecisionGeometry: (@Sendable (DecisionGeometry?) -> Void)? = nil
  ) {
    self.onMetrics = onMetrics
    self.onResult = onResult
    self.onDecisionGeometry = onDecisionGeometry
  }

  // MARK: 시작 / 종료

  func start() {
    guard connectionTask == nil else { return }
    gate.withLockUnchecked { g in
      g = Gate()
      g.active = true
    }
    pending.removeAll()
    resetCounters()
    connectionTask = Task { [weak self] in await self?.connectLoop() }
    housekeepingTask = Task { [weak self] in await self?.housekeepingLoop() }
  }

  func stop() {
    connectionTask?.cancel()
    connectionTask = nil
    housekeepingTask?.cancel()
    housekeepingTask = nil
    gate.withLockUnchecked { g in g = Gate() }
    socket?.cancel(with: .goingAway, reason: nil)
    socket = nil
    pending.removeAll()
    metrics.isConnected = false
    publish()
  }

  // MARK: 프레임 제출 (SDK 스레드에서 호출)

  /// 프레임마다 호출된다. 가볍게 끝나야 한다 (인코딩은 보낼 수 있을 때만, 다른 곳에서).
  nonisolated func submit(_ image: UIImage) {
    let nowMs = UInt64(Date().timeIntervalSince1970 * 1000)
    let arrived = ProcessInfo.processInfo.systemUptime
    let toSend: QueuedFrame? = gate.withLockUnchecked { g -> QueuedFrame? in
      guard g.active else { return nil }
      let frame = QueuedFrame(
        id: g.nextId, image: image, capturedAtMs: nowMs, arrivedUptime: arrived)
      g.nextId &+= 1
      if g.connected, g.inFlight < UploaderConfig.maxInFlight {
        g.inFlight += 1
        return frame
      }
      // 보낼 수 없으면 최신 프레임 1장만 대기시킨다 (이전 대기 프레임은 버림)
      if g.waiting != nil { g.skipped += 1 }
      g.waiting = frame
      return nil
    }
    if let frame = toSend {
      Task { await self.transmit(frame) }
    }
  }

  // MARK: 전송

  private func transmit(_ frame: QueuedFrame) async {
    guard let socket else {
      releaseSlot()
      return
    }
    let encodeStart = ProcessInfo.processInfo.systemUptime
    guard let jpeg = encodeJPEG(frame.image) else {
      releaseSlot()
      return
    }
    let width = frame.image.cgImage?.width ?? Int(frame.image.size.width)
    let height = frame.image.cgImage?.height ?? Int(frame.image.size.height)
    let packet = Self.makePacket(frame: frame, jpeg: jpeg, width: width, height: height)

    let preparedAt = ProcessInfo.processInfo.systemUptime
    pending[frame.id] = Pending(
      sentAt: preparedAt,
      image: frame.image,
      waitMs: (encodeStart - frame.arrivedUptime) * 1000,
      encodeMs: (preparedAt - encodeStart) * 1000)
    metrics.jpegBytes = jpeg.count
    do {
      try await socket.send(.data(packet))
      sentCount += 1
    } catch {
      pending[frame.id] = nil
      releaseSlot()
      // 수신 루프가 끝나면서 재연결이 시작된다
      socket.cancel(with: .goingAway, reason: nil)
    }
  }

  /// 처리 중이던 슬롯을 비우고, 대기 중인 최신 프레임이 있으면 이어서 보낸다.
  private func releaseSlot() {
    let next: QueuedFrame? = gate.withLockUnchecked { g -> QueuedFrame? in
      g.inFlight = max(0, g.inFlight - 1)
      guard g.active, g.connected, g.inFlight < UploaderConfig.maxInFlight,
        let waiting = g.waiting
      else { return nil }
      g.waiting = nil
      g.inFlight += 1
      return waiting
    }
    if let next {
      Task { await self.transmit(next) }
    }
  }

  private func encodeJPEG(_ image: UIImage) -> Data? {
    var quality = UploaderConfig.jpegQuality
    var data = image.jpegData(compressionQuality: quality)
    var retries = 0
    while let current = data, current.count > UploaderConfig.maxJPEGBytes, retries < 3, quality > 0.3 {
      quality *= 0.75
      data = image.jpegData(compressionQuality: quality)
      retries += 1
    }
    return data
  }

  private static func makePacket(frame: QueuedFrame, jpeg: Data, width: Int, height: Int) -> Data {
    var data = Data(capacity: UploaderConfig.headerSize + jpeg.count)
    data.append(UploaderConfig.protocolVersion)
    data.append(0)  // orientation
    data.append(bigEndianBytes(frame.id))
    data.append(bigEndianBytes(frame.capturedAtMs))
    data.append(bigEndianBytes(UInt16(clamping: width)))
    data.append(bigEndianBytes(UInt16(clamping: height)))
    data.append(bigEndianBytes(UInt32(clamping: jpeg.count)))
    data.append(jpeg)
    return data
  }

  private static func bigEndianBytes<T: FixedWidthInteger>(_ value: T) -> Data {
    withUnsafeBytes(of: value.bigEndian) { Data($0) }
  }

  // MARK: 연결 / 재연결

  private func connectLoop() async {
    var attempt = 0
    while !Task.isCancelled {
      let ws = session.webSocketTask(with: UploaderConfig.serverURL)
      ws.maximumMessageSize = 1 << 20
      ws.resume()
      metrics.connectAttempts += 1
      publish()

      let pingError = await ping(ws)
      if pingError == nil {
        attempt = 0
        socket = ws
        gate.withLockUnchecked { g in
          g.connected = true
          g.inFlight = 0
        }
        consecutiveTimeouts = 0
        metrics.isConnected = true
        publish()
        Task { await self.fetchDecisionGeometry() }

        await receiveLoop(ws)  // 연결이 끊기면 돌아온다

        gate.withLockUnchecked { g in
          g.connected = false
          g.inFlight = 0
        }
        pending.removeAll()
        socket = nil
        metrics.isConnected = false
        publish()
      } else if let pingError {
        let ns = pingError as NSError
        metrics.lastError = "\(ns.domain) \(ns.code): \(ns.localizedDescription)"
        publish()
      }
      ws.cancel(with: .goingAway, reason: nil)

      if Task.isCancelled { return }
      let delay = min(
        UploaderConfig.reconnectBaseDelay * pow(2.0, Double(attempt)),
        UploaderConfig.reconnectMaxDelay)
      attempt += 1
      try? await Task.sleep(for: .seconds(delay))
    }
  }

  /// 연결된 서버의 /health에서 판단 설정을 받는다. 실패하면 nil (화면은 기본값으로 그린다).
  private func fetchDecisionGeometry() async {
    var request = URLRequest(url: UploaderConfig.healthURL)
    request.timeoutInterval = 3
    let geometry: DecisionGeometry?
    if let (data, response) = try? await session.data(for: request),
      (response as? HTTPURLResponse)?.statusCode == 200
    {
      geometry = DecisionGeometry.parseHealth(data)
    } else {
      geometry = nil
    }
    onDecisionGeometry?(geometry)
  }

  /// 연결 확인용 ping. 성공하면 nil, 실패하면 오류를 돌려준다.
  private func ping(_ ws: URLSessionWebSocketTask) async -> Error? {
    await withCheckedContinuation { (continuation: CheckedContinuation<Error?, Never>) in
      ws.sendPing { error in
        continuation.resume(returning: error)
      }
    }
  }

  // MARK: 수신

  private func receiveLoop(_ ws: URLSessionWebSocketTask) async {
    while !Task.isCancelled {
      do {
        let message = try await ws.receive()
        handle(message)
      } catch {
        return
      }
    }
  }

  private func handle(_ message: URLSessionWebSocketTask.Message) {
    let data: Data
    switch message {
    case .string(let text): data = Data(text.utf8)
    case .data(let bytes): data = bytes
    @unknown default: return
    }
    guard let response = try? decoder.decode(WireResponse.self, from: data) else { return }

    let now = ProcessInfo.processInfo.systemUptime
    guard let entry = pending.removeValue(forKey: response.frameId) else {
      discardedCount += 1  // 이미 타임아웃 처리한 프레임의 늦은 응답
      return
    }

    consecutiveTimeouts = 0
    responseCount += 1
    let rttMs = (now - entry.sentAt) * 1000
    metrics.rttMs = rttMs
    metrics.rttAvgMs = rttInitialized ? metrics.rttAvgMs * 0.8 + rttMs * 0.2 : rttMs
    rttInitialized = true
    if let processing = response.processingMs { metrics.processingMs = processing }

    // 단계별 지연 기록 (폰에서 잰 것 + 서버가 보고한 것)
    let serverTotal = response.serverMs?.total ?? response.processingMs ?? 0
    record(.wait, entry.waitMs)
    record(.encode, entry.encodeMs)
    record(.network, max(0, rttMs - serverTotal))
    record(.serverQueue, response.serverMs?.queue)
    record(.decode, response.serverMs?.decode)
    record(.detectTrack, response.serverMs?.detectTrack)
    record(.depth, response.serverMs?.depth)
    record(.post, response.serverMs?.post)
    record(.decision, response.serverMs?.decision)
    record(.serverTotal, serverTotal)
    releaseSlot()

    // 순서가 뒤바뀌었거나 너무 늦은 응답은 결과로 쓰지 않는다
    let outOfOrder = lastAppliedId.map { response.frameId <= $0 } ?? false
    if outOfOrder || rttMs > UploaderConfig.resultTTL * 1000 {
      discardedCount += 1
      return
    }
    lastAppliedId = response.frameId

    let detections = response.detections ?? []
    metrics.detectionCount = detections.count
    onResult?(
      DetectionResult(
        frameId: response.frameId,
        ageMs: rttMs,
        processingMs: response.processingMs,
        detections: detections,
        decision: response.decision,
        server: response.serverMs,
        image: entry.image,
        receivedUptime: now,
        totalBeforeUiMs: UploaderConfig.glassesToPhoneMs + entry.waitMs + entry.encodeMs + rttMs))
  }

  /// 결과가 화면 쪽(메인)에 넘어간 시간과, 그걸 더한 총 지연을 기록한다.
  func recordUI(uiMs: Double, totalBeforeUiMs: Double) {
    record(.ui, uiMs)
    record(.total, totalBeforeUiMs + uiMs)
  }

  private func record(_ stage: LatencyStage, _ value: Double?) {
    guard let value, value.isFinite else { return }
    var list = samples[stage] ?? []
    list.append(value)
    if list.count > Self.maxSamples { list.removeFirst(list.count - Self.maxSamples) }
    samples[stage] = list
  }

  private func computeStages() -> [LatencyStage: StageStat] {
    var out: [LatencyStage: StageStat] = [:]
    for (stage, list) in samples where !list.isEmpty {
      let sorted = list.sorted()
      let idx = min(sorted.count - 1, Int((Double(sorted.count) * 0.95).rounded(.up)) - 1)
      out[stage] = StageStat(
        avg: list.reduce(0, +) / Double(list.count),
        p95: sorted[max(0, idx)],
        last: list[list.count - 1],
        count: list.count)
    }
    return out
  }

  // MARK: 타임아웃 / 지표

  private func housekeepingLoop() async {
    lastTick = ProcessInfo.processInfo.systemUptime
    var tick = 0
    while !Task.isCancelled {
      try? await Task.sleep(for: .milliseconds(100))
      sweepTimeouts()
      tick += 1
      if tick % 10 == 0 { publishWithRates() }  // 1초마다
    }
  }

  private func sweepTimeouts() {
    let now = ProcessInfo.processInfo.systemUptime
    let expired = pending
      .filter { now - $0.value.sentAt > UploaderConfig.responseTimeout }
      .map { $0.key }
    guard !expired.isEmpty else { return }

    for id in expired {
      pending[id] = nil
      timeoutCount += 1
      consecutiveTimeouts += 1
      releaseSlot()
    }
    if consecutiveTimeouts >= UploaderConfig.maxConsecutiveTimeouts {
      consecutiveTimeouts = 0
      // 연결을 끊으면 수신 루프가 끝나면서 재연결이 시작된다
      socket?.cancel(with: .goingAway, reason: nil)
    }
  }

  private func resetCounters() {
    metrics = Metrics()
    rttInitialized = false
    sentCount = 0
    responseCount = 0
    timeoutCount = 0
    discardedCount = 0
    lastSentSnapshot = 0
    lastResponseSnapshot = 0
    consecutiveTimeouts = 0
    lastAppliedId = nil
    samples.removeAll()
  }

  private func publishWithRates() {
    let now = ProcessInfo.processInfo.systemUptime
    let elapsed = max(now - lastTick, 0.001)
    metrics.sendFPS = Double(sentCount - lastSentSnapshot) / elapsed
    metrics.responseFPS = Double(responseCount - lastResponseSnapshot) / elapsed
    lastSentSnapshot = sentCount
    lastResponseSnapshot = responseCount
    lastTick = now
    metrics.stages = computeStages()
    publish()
  }

  private func publish() {
    metrics.timeouts = timeoutCount
    metrics.discarded = discardedCount
    metrics.skipped = gate.withLockUnchecked { $0.skipped }
    onMetrics?(metrics)
  }
}
