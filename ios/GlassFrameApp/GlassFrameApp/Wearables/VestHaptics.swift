import CoreBluetooth
import Foundation

struct ServerHapticDecision: Decodable, Sendable {
  let status: String
  let command: ServerHapticCommand?

  var currentCommand: ServerHapticCommand? {
    status == "ok" || status == "held_missing" ? command : nil
  }
}

struct ServerHapticCommand: Decodable, Sendable {
  let direction: String?
  let motorDirection: String?
  let level: String
  let validForMs: Int

  var vestAction: String? {
    if level == "stop" {
      switch motorDirection {
      case "left": return "LS"
      case "right": return "RS"
      default: return "CS"
      }
    }
    let stage: String
    switch level {
    case "preview": stage = "P"
    case "normal": stage = "N"
    case "urgent": stage = "U"
    default: return nil
    }
    guard let direction else { return nil }
    switch direction {
    case "left": return "L" + stage
    case "center": return "C" + stage
    case "right": return "R" + stage
    default: return nil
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

  func start() {
    guard !active else { return }
    active = true
    if let central {
      centralManagerDidUpdateState(central)
    } else {
      central = CBCentralManager(delegate: self, queue: .main)
    }
  }

  func stop() {
    guard active else { return }
    active = false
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

  func submit(_ decision: ServerHapticDecision?, receivedAt: TimeInterval) {
    guard active, ready else { return }
    // The server chooses the stage. The app sends that stage with its remaining validity.
    if let command = decision?.currentCommand, let action = command.vestAction, command.validForMs > 0 {
      let duration = Double(min(command.validForMs, Self.maxValidMs)) / 1000
      pending = Write(action: action, deadline: receivedAt + duration)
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
  }

  func centralManagerDidUpdateState(_ central: CBCentralManager) {
    guard active else { return }
    switch central.state {
    case .poweredOn:
      scan(central)
    default:
      clearWrites()
      vest = nil
    }
  }

  func centralManager(
    _ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
    advertisementData: [String: Any], rssi RSSI: NSNumber
  ) {
    guard active, vest == nil else { return }
    vest = peripheral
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
    scan(central)
  }

  func centralManager(
    _ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?
  ) {
    guard vest === peripheral else { return }
    vest = nil
    clearWrites()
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
      fail("조끼 준비 오류")
      return
    }
    ready = true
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

