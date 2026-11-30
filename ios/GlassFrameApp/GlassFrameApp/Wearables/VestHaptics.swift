import CoreBluetooth
import Foundation

extension Decision {
  /// 이 거리(m) 이하의 긴급 경고는 "보행 정지"로 보낸다
  fileprivate static let vestStopDistanceM = 1.2

  /// 조끼로 보낼 동작과 유효 시간(ms). 경고가 없거나 판단이 유효하지 않으면 nil.
  /// 동작: 방향(L·C·R) + 단계(N 일반, U 긴급, S 보행 정지)
  fileprivate var vestCommand: (action: String, validForMs: Int)? {
    guard status == "ok" || status == "held_missing",
      let command, let level = command.level, level == "normal" || level == "urgent",
      let direction = command.direction, let validForMs = command.validForMs
    else { return nil }
    let side: String
    switch direction {
    case "left": side = "L"
    case "center": side = "C"
    case "right": side = "R"
    default: return nil
    }
    let distance = target?.distanceM ?? .infinity
    let shouldStop = level == "urgent" && distance > 0 && distance <= Self.vestStopDistanceM
    if shouldStop { return (side + "S", validForMs) }
    return (side + (level == "urgent" ? "U" : "N"), validForMs)
  }
}

/// 조끼 연결 상태 (화면 표시용)
enum VestStatus: Equatable, Sendable {
  /// 스트림을 시작하기 전. 아직 연결하지 않는다
  case idle
  /// 조끼를 찾는 중 (재연결 포함)
  case searching
  /// 조끼를 찾아 연결·확인하는 중
  case connecting
  /// 명령을 보낼 수 있음
  case ready
  case bluetoothOff
  case unauthorized
  case error(String)

  var text: String {
    switch self {
    case .idle: "대기 (스트림 시작 시 연결)"
    case .searching: "찾는 중"
    case .connecting: "연결 중"
    case .ready: "준비됨"
    case .bluetoothOff: "오류: 블루투스가 꺼져 있음"
    case .unauthorized: "오류: 블루투스 권한 없음"
    case .error(let message): "오류: \(message)"
    }
  }
}

@MainActor
final class VestHaptics: NSObject, @preconcurrency CBCentralManagerDelegate,
  @preconcurrency CBPeripheralDelegate
{
  private static let serviceID = CBUUID(string: "6eaca701-a2cb-4d00-bb47-57b827ab6900")
  private static let commandID = CBUUID(string: "6eaca702-a2cb-4d00-bb47-57b827ab6900")
  private static let statusID = CBUUID(string: "6eaca703-a2cb-4d00-bb47-57b827ab6900")
  private static let maxValidMs = 750

  private struct Write {
    let action: String
    let deadline: TimeInterval?
  }

  private var central: CBCentralManager?
  private var vest: CBPeripheral?
  private var commandCharacteristic: CBCharacteristic?
  private var active = false
  private var ready = false
  private var waitingForWrite = false
  private var writeTimeout: Task<Void, Never>?
  private var sentVibration = false
  private var sequence: UInt32 = 0
  private var pending: Write?

  /// 연결 상태가 바뀔 때마다 호출된다 (메인 스레드)
  var onStatusChange: (@MainActor (VestStatus) -> Void)?
  private(set) var status: VestStatus = .idle {
    didSet { if status != oldValue { onStatusChange?(status) } }
  }

  func start() {
    guard !active else { return }
    active = true
    status = .searching
    if let central {
      centralManagerDidUpdateState(central)
    } else {
      central = CBCentralManager(delegate: self, queue: .main)
    }
  }

  func stop() {
    guard active else { return }
    active = false
    status = .idle
    clearWrites()
    if let central, central.state == .poweredOn {
      central.stopScan()
      if let vest, vest.state != .disconnected {
        // The ESP32 clears its output when the BLE connection closes.
        central.cancelPeripheralConnection(vest)
      } else {
        vest = nil
      }
    } else {
      vest = nil
    }
  }

  func submit(_ decision: Decision?, receivedAt: TimeInterval) {
    guard active, ready else { return }
    if let haptic = decision?.vestCommand, haptic.validForMs > 0 {
      let duration = Double(min(haptic.validForMs, Self.maxValidMs)) / 1000
      pending = Write(action: haptic.action, deadline: receivedAt + duration)
    } else {
      pending = Write(action: "OFF", deadline: nil)
    }
    flush()
  }

  private func clearWrites() {
    ready = false
    commandCharacteristic = nil
    waitingForWrite = false
    writeTimeout?.cancel()
    writeTimeout = nil
    sentVibration = false
    sequence = 0
    pending = nil
  }

  private func flush() {
    guard active, ready, !waitingForWrite, let vest,
      let characteristic = commandCharacteristic, let pending
    else { return }
    self.pending = nil

    // Leave only the latest server result queued and send only its remaining validity.
    let remaining = pending.deadline.map {
      Int(max(0, ($0 - ProcessInfo.processInfo.systemUptime) * 1000))
    } ?? 0
    let action = remaining > 0 ? pending.action : "OFF"
    guard action != "OFF" || sentVibration else { return }
    guard sequence < UInt32.max else {
      fail("조끼 명령 번호 한도")
      return
    }

    sequence += 1
    let message = action == "OFF" ? "OFF \(sequence)" : "\(action) \(sequence) \(remaining)"
    waitingForWrite = true
    sentVibration = action != "OFF"
    writeTimeout = Task { [weak self] in
      try? await Task.sleep(for: .seconds(1))
      guard !Task.isCancelled, let self else { return }
      self.reconnectAfterWriteFailure("조끼 명령 응답 시간 초과")
    }
    vest.writeValue(Data(message.utf8), for: characteristic, type: .withResponse)
  }

  private func reconnectAfterWriteFailure(_ message: String) {
    NSLog("[VestHaptics] %@. 다시 연결합니다.", message)
    status = .searching
    clearWrites()
    guard let central, central.state == .poweredOn else {
      vest = nil
      return
    }
    if let vest, vest.state != .disconnected {
      central.cancelPeripheralConnection(vest)
    } else {
      vest = nil
      scan(central)
    }
  }

  private func scan(_ central: CBCentralManager) {
    guard active, central.state == .poweredOn, vest == nil, !central.isScanning else { return }
    central.scanForPeripherals(withServices: [Self.serviceID], options: nil)
  }

  private func fail(_ message: String) {
    NSLog("[VestHaptics] %@", message)
    stop()
    status = .error(message)
  }

  func centralManagerDidUpdateState(_ central: CBCentralManager) {
    guard active else { return }
    switch central.state {
    case .poweredOn:
      status = .searching
      scan(central)
    case .unauthorized:
      clearWrites()
      vest = nil
      status = .unauthorized
    default:
      clearWrites()
      vest = nil
      status = .bluetoothOff
    }
  }

  func centralManager(
    _ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
    advertisementData: [String: Any], rssi RSSI: NSNumber
  ) {
    guard active, vest == nil else { return }
    vest = peripheral
    status = .connecting
    central.stopScan()
    central.connect(peripheral, options: nil)
  }

  func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
    guard active, vest === peripheral else {
      central.cancelPeripheralConnection(peripheral)
      return
    }
    clearWrites()
    peripheral.delegate = self
    peripheral.discoverServices([Self.serviceID])
  }

  func centralManager(
    _ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?
  ) {
    guard vest === peripheral else { return }
    vest = nil
    clearWrites()
    if active { status = .searching }
    scan(central)
  }

  func centralManager(
    _ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?
  ) {
    guard vest === peripheral else { return }
    vest = nil
    clearWrites()
    if active { status = .searching }
    scan(central)
  }

  func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
    guard active, vest === peripheral else { return }
    guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == Self.serviceID }) else {
      fail("조끼 BLE 서비스 확인 필요")
      return
    }
    peripheral.discoverCharacteristics([Self.commandID, Self.statusID], for: service)
  }

  func peripheral(
    _ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?
  ) {
    guard active, vest === peripheral, service.uuid == Self.serviceID else { return }
    guard error == nil,
      let command = service.characteristics?.first(where: { $0.uuid == Self.commandID }),
      let status = service.characteristics?.first(where: { $0.uuid == Self.statusID }),
      command.properties.contains(.write), status.properties.contains(.read)
    else {
      fail("조끼 BLE 명령 및 상태 확인 필요")
      return
    }
    commandCharacteristic = command
    peripheral.readValue(for: status)
  }

  func peripheral(
    _ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?
  ) {
    guard active, vest === peripheral, characteristic.uuid == Self.statusID else { return }
    guard error == nil, characteristic.value == Data("READY".utf8) else {
      // 원인을 화면에서 바로 볼 수 있게 읽은 값과 오류를 함께 남긴다
      let value = characteristic.value.map { String(decoding: $0, as: UTF8.self) } ?? "없음"
      let reason = error.map { " / 오류: \($0.localizedDescription)" } ?? ""
      fail("조끼 준비 오류 (읽은 값: \(value)\(reason))")
      return
    }
    ready = true
    status = .ready
    NSLog("[VestHaptics] Capstone-Haptic READY")
  }

  func peripheral(
    _ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?
  ) {
    guard active, vest === peripheral, characteristic.uuid == Self.commandID, waitingForWrite else { return }
    waitingForWrite = false
    writeTimeout?.cancel()
    writeTimeout = nil
    guard error == nil else {
      reconnectAfterWriteFailure("조끼 명령 전송 오류")
      return
    }
    flush()
  }
}

