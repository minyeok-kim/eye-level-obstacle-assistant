#include <Arduino.h>
#include <BLE.h>
#include <Wire.h>
#include <charconv>
#include <string_view>
#include "Haptic_Driver.h"

constexpr char kDeviceName[] = "Capstone-Haptic";
const BLEUUID kServiceUuid("6eaca701-a2cb-4d00-bb47-57b827ab6900");
const BLEUUID kCommandUuid("6eaca702-a2cb-4d00-bb47-57b827ab6900");
const BLEUUID kStatusUuid("6eaca703-a2cb-4d00-bb47-57b827ab6900");

constexpr uint8_t kQwiicPowerPin = 0;

constexpr uint8_t kMuxAddress = 0x70;
constexpr uint8_t kRight1 = 0;
constexpr uint8_t kRight2 = 1;
constexpr uint8_t kCenter1 = 2;
constexpr uint8_t kCenter2 = 3;
constexpr uint8_t kLeft1 = 4;
constexpr uint8_t kLeft2 = 5;
constexpr uint8_t kMotorChannels[] = {kRight1, kRight2, kCenter1, kCenter2, kLeft1, kLeft2};
constexpr uint8_t kNormalStrength = 60;
constexpr uint8_t kUrgentStrength = 120;  // Try up to 127 in a separate battery test.
constexpr uint32_t kOnMs = 300;
constexpr uint32_t kOffMs = 300;
constexpr uint32_t kStopPulseMs = 100;
constexpr uint32_t kStopGapMs = 80;
constexpr uint32_t kStopCycleMs = 600;
constexpr uint32_t kMaxLeaseMs = 750;
constexpr uint32_t kSerialTestMs = 1800;

enum class Pattern : uint8_t {
  Off, LeftNormal, LeftUrgent, LeftStop, CenterNormal, CenterUrgent, CenterStop,
  RightNormal, RightUrgent, RightStop
};

struct Command {
  Pattern pattern = Pattern::Off;
  uint32_t sequence = 0;
  uint32_t validMs = 0;
  uint32_t receivedMs = 0;
};

// BLE callbacks publish only the newest valid command. The Arduino loop owns the motors.
struct BleInbox {
  bool connected = false;
  uint16_t handle = 0;
  uint32_t generation = 0;
  uint32_t lastSequence = 0;
  bool pending = false;
  Command command;
};

portMUX_TYPE inboxLock = portMUX_INITIALIZER_UNLOCKED;
BleInbox inbox;
BLECharacteristic statusCharacteristic;
Haptic_Driver haptic;
bool motorsReady = false;
uint8_t motorStrength[6] = {};

Pattern activePattern = Pattern::Off;
uint32_t phaseStartMs = 0;
uint32_t leaseStartMs = 0;
uint32_t leaseMs = 0;

bool parseNumber(std::string_view text, uint32_t& value) {
  if (text.empty()) {
    return false;
  }
  const auto parsed = std::from_chars(text.data(), text.data() + text.size(), value);
  return parsed.ec == std::errc{} && parsed.ptr == text.data() + text.size();
}

// One ASCII GATT write: "LN 42 750", "LU 43 750", "LS 44 750", or "OFF 45".
bool parseCommand(std::string_view text, Command& command) {
  if (!text.empty() && text.back() == '\n') {
    text.remove_suffix(1);
  }
  if (!text.empty() && text.back() == '\r') {
    text.remove_suffix(1);
  }
  const size_t firstSpace = text.find(' ');
  if (firstSpace == std::string_view::npos) {
    return false;
  }
  const auto action = text.substr(0, firstSpace);
  text.remove_prefix(firstSpace + 1);
  if (action == "OFF") {
    return parseNumber(text, command.sequence) && command.sequence > 0;
  }
  if (action == "LN") {
    command.pattern = Pattern::LeftNormal;
  } else if (action == "LU") {
    command.pattern = Pattern::LeftUrgent;
  } else if (action == "LS") {
    command.pattern = Pattern::LeftStop;
  } else if (action == "CN") {
    command.pattern = Pattern::CenterNormal;
  } else if (action == "CU") {
    command.pattern = Pattern::CenterUrgent;
  } else if (action == "CS") {
    command.pattern = Pattern::CenterStop;
  } else if (action == "RN") {
    command.pattern = Pattern::RightNormal;
  } else if (action == "RU") {
    command.pattern = Pattern::RightUrgent;
  } else if (action == "RS") {
    command.pattern = Pattern::RightStop;
  } else {
    return false;
  }
  const size_t secondSpace = text.find(' ');
  return secondSpace != std::string_view::npos &&
         parseNumber(text.substr(0, secondSpace), command.sequence) && command.sequence > 0 &&
         parseNumber(text.substr(secondSpace + 1), command.validMs) &&
         command.validMs > 0 && command.validMs <= kMaxLeaseMs;
}

void onConnect(BLEServer&, const BLEConnInfo& connection) {
  portENTER_CRITICAL(&inboxLock);
  if (!inbox.connected) {
    inbox.connected = true;
    inbox.handle = connection.getHandle();
    ++inbox.generation;
    inbox.lastSequence = 0;
    inbox.pending = false;
  }
  portEXIT_CRITICAL(&inboxLock);
}

void onDisconnect(BLEServer&, const BLEConnInfo& connection, uint8_t) {
  portENTER_CRITICAL(&inboxLock);
  if (inbox.connected && inbox.handle == connection.getHandle()) {
    inbox.connected = false;
    ++inbox.generation;
    inbox.pending = false;
  }
  portEXIT_CRITICAL(&inboxLock);
}

void onCommand(BLECharacteristic& characteristic, const BLEConnInfo& connection) {
  size_t length = 0;
  const uint8_t* data = characteristic.getValue(&length);
  Command command;
  if (data == nullptr || length == 0 || length > 24 ||
      !parseCommand(std::string_view(reinterpret_cast<const char*>(data), length), command)) {
    return;
  }
  command.receivedMs = millis();
  portENTER_CRITICAL(&inboxLock);
  if (inbox.connected && inbox.handle == connection.getHandle() && command.sequence > inbox.lastSequence) {
    inbox.lastSequence = command.sequence;
    inbox.command = command;
    inbox.pending = true;
  }
  portEXIT_CRITICAL(&inboxLock);
}

bool selectChannel(uint8_t channel) {
  Wire.beginTransmission(kMuxAddress);
  Wire.write(static_cast<uint8_t>(1u << channel));
  return Wire.endTransmission() == 0;
}

void motorFault(uint8_t channel) {
  // All drivers get power from the ESP32's Qwiic connector during this prototype.
  digitalWrite(kQwiicPowerPin, LOW);
  motorsReady = false;
  activePattern = Pattern::Off;
  if (statusCharacteristic) {
    statusCharacteristic.setValue(String("FAULT"));
  }
  Serial.printf("CH%u failed. Qwiic power off. Check wiring and reset.\n", static_cast<unsigned>(channel));
}

bool setMotor(uint8_t channel, uint8_t strength) {
  if (!selectChannel(channel) || !haptic.setVibrate(strength)) {
    motorFault(channel);
    return false;
  }
  motorStrength[channel] = strength;
  return true;
}

void applyMotors(uint8_t mask, uint8_t strength) {
  if (!motorsReady) {
    return;
  }
  for (const auto channel : kMotorChannels) {
    if (motorStrength[channel] && !(mask & (1u << channel)) && !setMotor(channel, 0)) {
      return;
    }
  }
  for (const auto channel : kMotorChannels) {
    if ((mask & (1u << channel)) && motorStrength[channel] != strength && !setMotor(channel, strength)) {
      return;
    }
  }
}

bool isStopPattern(Pattern pattern) {
  return pattern == Pattern::LeftStop || pattern == Pattern::CenterStop || pattern == Pattern::RightStop;
}

void acceptPattern(Pattern pattern, uint32_t receivedMs, uint32_t validMs) {
  const bool continuingStop = isStopPattern(pattern) && isStopPattern(activePattern);
  if ((pattern != activePattern && !continuingStop) || receivedMs - leaseStartMs >= leaseMs) {
    phaseStartMs = receivedMs;
  }
  activePattern = pattern;
  leaseStartMs = receivedMs;
  leaseMs = validMs;
}

void updateMotors(uint32_t now) {
  if (activePattern == Pattern::Off || now - leaseStartMs >= leaseMs) {
    activePattern = Pattern::Off;
    applyMotors(0, 0);
    return;
  }
  const bool stop = isStopPattern(activePattern);
  const bool urgent = stop || activePattern == Pattern::LeftUrgent ||
                      activePattern == Pattern::CenterUrgent ||
                      activePattern == Pattern::RightUrgent;
  if (!urgent && (now - phaseStartMs) % (kOnMs + kOffMs) >= kOnMs) {
    applyMotors(0, 0);
    return;
  }
  uint8_t mask;
  switch (activePattern) {
    case Pattern::LeftNormal: mask = 1u << kLeft1; break;
    case Pattern::LeftStop:
    case Pattern::LeftUrgent: mask = (1u << kLeft1) | (1u << kLeft2); break;
    case Pattern::CenterNormal: mask = 1u << kCenter1; break;
    case Pattern::CenterUrgent: mask = (1u << kCenter1) | (1u << kCenter2); break;
    case Pattern::CenterStop: mask = 0; break;
    case Pattern::RightNormal: mask = 1u << kRight1; break;
    case Pattern::RightStop:
    case Pattern::RightUrgent: mask = (1u << kRight1) | (1u << kRight2); break;
    case Pattern::Off: return;
  }
  if (stop) {
    const uint32_t phase = (now - phaseStartMs) % kStopCycleMs;
    const uint32_t secondPulse = kStopPulseMs + kStopGapMs;
    if (phase < kStopPulseMs || (phase >= secondPulse && phase < secondPulse + kStopPulseMs)) {
      mask |= (1u << kCenter1) | (1u << kCenter2);
    }
  }
  applyMotors(mask, urgent ? kUrgentStrength : kNormalStrength);
}

void checkSerialTest(bool connected) {
  while (Serial.available()) {
    const int input = Serial.read();
    if (connected || !motorsReady) {
      continue;
    }
    switch (input) {
      case 'l': acceptPattern(Pattern::LeftNormal, millis(), kSerialTestMs); break;
      case 'L': acceptPattern(Pattern::LeftUrgent, millis(), kSerialTestMs); break;
      case 'c': acceptPattern(Pattern::CenterNormal, millis(), kSerialTestMs); break;
      case 'C': acceptPattern(Pattern::CenterUrgent, millis(), kSerialTestMs); break;
      case 'r': acceptPattern(Pattern::RightNormal, millis(), kSerialTestMs); break;
      case 'R': acceptPattern(Pattern::RightUrgent, millis(), kSerialTestMs); break;
      case '1': acceptPattern(Pattern::LeftStop, millis(), kSerialTestMs); break;
      case '2': acceptPattern(Pattern::CenterStop, millis(), kSerialTestMs); break;
      case '3': acceptPattern(Pattern::RightStop, millis(), kSerialTestMs); break;
      case 'x': activePattern = Pattern::Off; break;
    }
  }
}

void startBle() {
  if (!BLE.begin(kDeviceName)) {
    Serial.println("BLE init failed.");
    return;
  }
  BLEServer server = BLE.createServer();
  if (!server) {
    Serial.println("BLE server creation failed.");
    return;
  }
  BLEService service = server.createService(kServiceUuid);
  if (!service) {
    Serial.println("BLE service creation failed.");
    return;
  }
  BLECharacteristic receiver = service.createCharacteristic(kCommandUuid, BLEProperty::Write, BLEPermission::WriteOpen);
  statusCharacteristic = service.createCharacteristic(kStatusUuid, BLEProperty::Read, BLEPermission::ReadOpen);
  if (!receiver || !statusCharacteristic) {
    Serial.println("BLE characteristic creation failed.");
    return;
  }
  statusCharacteristic.setValue(String(motorsReady ? "READY" : "FAULT"));
  receiver.onWrite(onCommand);
  server.onConnect(onConnect);
  server.onDisconnect(onDisconnect);
  server.advertiseOnDisconnect(true);
  if (!server.start()) {
    Serial.println("BLE server start failed.");
    return;
  }
  auto advertising = BLE.getAdvertising();
  advertising.setName(kDeviceName);
  advertising.addServiceUUID(kServiceUuid);
  Serial.println(advertising.start() ? "BLE ready: Capstone-Haptic" : "BLE advertising failed.");
}

void setup() {
  Serial.begin(115200);
  pinMode(kQwiicPowerPin, OUTPUT);
  digitalWrite(kQwiicPowerPin, HIGH);
  delay(100);
  motorsReady = Wire.begin(21, 22);
  Wire.setTimeOut(20);
  if (!motorsReady) {
    digitalWrite(kQwiicPowerPin, LOW);
    Serial.println("I2C init failed.");
  }
  for (const auto channel : kMotorChannels) {
    if (!motorsReady) {
      break;
    }
    if (!selectChannel(channel) || !haptic.begin(Wire) ||
        !haptic.setOperationMode(INACTIVE) || !haptic.setVibrate(0) ||
        !haptic.defaultMotor() || !haptic.enableFreqTrack(false) ||
        !haptic.setOperationMode(DRO_MODE)) {
      motorFault(channel);
    }
  }
  if (motorsReady) {
    Serial.println("Ready. USB test at 115200 (BLE disconnected): l/L c/C r/R, 1/2/3 = stop cues, x = off.");
  }
  startBle();
}

void loop() {
  static uint32_t observedGeneration = 0;
  Command command;
  portENTER_CRITICAL(&inboxLock);
  const bool connected = inbox.connected;
  const uint32_t generation = inbox.generation;
  const bool pending = inbox.pending;
  if (pending) {
    command = inbox.command;
    inbox.pending = false;
  }
  portEXIT_CRITICAL(&inboxLock);

  if (observedGeneration != generation) {
    observedGeneration = generation;
    activePattern = Pattern::Off;
    applyMotors(0, 0);
  }
  if (connected && pending && motorsReady) {
    acceptPattern(command.pattern, command.receivedMs, command.validMs);
  }
  checkSerialTest(connected);
  updateMotors(millis());
  delay(5);
}
