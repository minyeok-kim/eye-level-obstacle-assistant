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
constexpr uint32_t kPreviewCm = 400;
constexpr uint32_t kNormalCm = 300;
constexpr uint32_t kUrgentCm = 200;
constexpr uint32_t kStopCm = 120;
constexpr uint32_t kReleaseMarginCm = 10;
// Initial vest test settings, in DA7280 driver units and milliseconds.
constexpr uint8_t kPreviewStrength = 50;
constexpr uint8_t kNormalStrength = 60;
constexpr uint8_t kUrgentStrength = 90;
constexpr uint8_t kStopStrength = 120;
constexpr uint32_t kSinglePulseMs = 300;
constexpr uint32_t kPreviewGapMs = 500;
constexpr uint32_t kNormalGapMs = 300;
constexpr uint32_t kUrgentPulseMs = 100;
constexpr uint32_t kUrgentInnerGapMs = 100;
constexpr uint32_t kUrgentBetweenPairsMs = 200;
constexpr uint32_t kUrgentSecondPulseMs = kUrgentPulseMs + kUrgentInnerGapMs;
constexpr uint32_t kUrgentPairMs = kUrgentSecondPulseMs + kUrgentPulseMs;
constexpr uint32_t kMaxLeaseMs = 750;
constexpr uint32_t kSerialTestMs = 2200;
constexpr uint32_t kDemoStepMs = 1600;
constexpr uint32_t kDemoDistancesCm[] = {410, 400, 300, 200, 120, 0};

enum class Stage : uint8_t { Off, Preview, Normal, Urgent, Stop };
enum class Direction : uint8_t { None, Left, Center, Right };

struct Cue {
  Stage stage = Stage::Off;
  uint8_t mask = 0;
  uint8_t strength = 0;
  uint32_t periodMs = 0;
};

struct Command {
  Direction direction = Direction::None;
  uint32_t distanceCm = 0;
  bool useReleaseMargin = false;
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

Cue activeCue;
Direction activeDirection = Direction::None;
uint32_t cycleStartMs = 0;
uint32_t leaseStartMs = 0;
uint32_t leaseMs = 0;

Direction demoDirection = Direction::None;
uint32_t demoStartedMs = 0;
uint32_t demoStep = 0;

constexpr uint8_t pairMask(uint8_t first, uint8_t second) {
  return (1u << first) | (1u << second);
}

constexpr uint8_t kCenterMask = pairMask(kCenter1, kCenter2);

constexpr uint8_t directionMask(Direction direction) {
  switch (direction) {
    case Direction::Left: return pairMask(kLeft1, kLeft2);
    case Direction::Center: return kCenterMask;
    case Direction::Right: return pairMask(kRight1, kRight2);
    case Direction::None: return 0;
  }
  return 0;
}

constexpr bool insideStage(uint32_t distanceCm, uint32_t entryCm, Stage stage, Stage previousStage) {
  const uint32_t releaseMargin = previousStage >= stage ? kReleaseMarginCm : 0;
  return distanceCm <= entryCm + releaseMargin;
}

constexpr Cue cueAt(Direction direction, uint32_t distanceCm, Stage previousStage,
                    bool explicitStage = false) {
  const uint8_t mask = directionMask(direction);
  if (!mask || distanceCm == 0 || distanceCm > kPreviewCm) {
    return {};
  }
  if (insideStage(distanceCm, kStopCm, Stage::Stop, previousStage)) {
    return {Stage::Stop, explicitStage ? mask : kCenterMask, kStopStrength, 0};
  }
  if (insideStage(distanceCm, kUrgentCm, Stage::Urgent, previousStage)) {
    return {Stage::Urgent, mask, kUrgentStrength, kUrgentPairMs + kUrgentBetweenPairsMs};
  }
  if (insideStage(distanceCm, kNormalCm, Stage::Normal, previousStage)) {
    return {Stage::Normal, mask, kNormalStrength, kSinglePulseMs + kNormalGapMs};
  }
  return {Stage::Preview, mask, kPreviewStrength, kSinglePulseMs + kPreviewGapMs};
}

constexpr uint8_t pulseMask(Cue cue, uint32_t elapsedMs) {
  if (cue.stage == Stage::Stop) {
    return cue.mask;
  }
  if (cue.stage == Stage::Preview || cue.stage == Stage::Normal) {
    return elapsedMs < kSinglePulseMs ? cue.mask : 0;
  }
  const bool urgentPulse = elapsedMs < kUrgentPulseMs ||
                           (elapsedMs >= kUrgentSecondPulseMs && elapsedMs < kUrgentPairMs);
  return cue.stage == Stage::Urgent && urgentPulse ? cue.mask : 0;
}

static_assert(cueAt(Direction::Left, 401, Stage::Stop).stage == Stage::Off);
static_assert(cueAt(Direction::Left, 400, Stage::Off).stage == Stage::Preview);
static_assert(cueAt(Direction::Left, 301, Stage::Off).stage == Stage::Preview);
static_assert(cueAt(Direction::Left, 300, Stage::Preview).stage == Stage::Normal);
static_assert(cueAt(Direction::Left, 201, Stage::Normal).stage == Stage::Normal);
static_assert(cueAt(Direction::Left, 200, Stage::Normal).stage == Stage::Urgent);
static_assert(cueAt(Direction::Left, 210, Stage::Urgent).stage == Stage::Urgent);
static_assert(cueAt(Direction::Left, 211, Stage::Urgent).stage == Stage::Normal);
static_assert(cueAt(Direction::Left, 121, Stage::Urgent).stage == Stage::Urgent);
static_assert(cueAt(Direction::Left, 120, Stage::Urgent).stage == Stage::Stop);
static_assert(cueAt(Direction::Left, 120, Stage::Off).mask == 0x0C);
static_assert(cueAt(Direction::Center, 120, Stage::Off).mask == 0x0C);
static_assert(cueAt(Direction::Right, 120, Stage::Off).mask == 0x0C);
static_assert(pulseMask(cueAt(Direction::Left, 200, Stage::Off), 100) == 0);
static_assert(pulseMask(cueAt(Direction::Left, 200, Stage::Off), 200) == 0x30);
static_assert(pulseMask(cueAt(Direction::Left, 120, Stage::Off), 10000) == 0x0C);
static_assert(pulseMask(cueAt(Direction::Left, 120, Stage::Off, true), 10000) == 0x30);
static_assert(pulseMask(cueAt(Direction::Center, 120, Stage::Off, true), 10000) == 0x0C);
static_assert(pulseMask(cueAt(Direction::Right, 120, Stage::Off, true), 10000) == 0x03);

Direction parseDirection(char letter) {
  switch (letter) {
    case 'L': return Direction::Left;
    case 'C': return Direction::Center;
    case 'R': return Direction::Right;
    default: return Direction::None;
  }
}

bool parseNumber(std::string_view text, uint32_t& value) {
  if (text.empty()) {
    return false;
  }
  const auto parsed = std::from_chars(text.data(), text.data() + text.size(), value);
  return parsed.ec == std::errc{} && parsed.ptr == text.data() + text.size();
}

std::string_view takeWord(std::string_view& text) {
  const size_t space = text.find(' ');
  const auto word = text.substr(0, space);
  text = space == std::string_view::npos ? std::string_view{} : text.substr(space + 1);
  return word;
}

// App report: "LP 42 300" = left preview, sequence, validity (ms).
// A distance report such as "L 42 300 350" uses the controller's release margin.
bool parseCommand(std::string_view text, Command& command) {
  if (!text.empty() && text.back() == '\n') {
    text.remove_suffix(1);
  }
  if (!text.empty() && text.back() == '\r') {
    text.remove_suffix(1);
  }
  const auto action = takeWord(text);
  if (action == "OFF") {
    return parseNumber(text, command.sequence) && command.sequence > 0;
  }
  if (action.empty() || action.size() > 2) {
    return false;
  }
  const Direction direction = parseDirection(action.front());
  if (direction == Direction::None ||
      !parseNumber(takeWord(text), command.sequence) || command.sequence == 0) {
    return false;
  }
  uint32_t distanceCm = 0;
  if (action.size() == 1) {
    if (!parseNumber(takeWord(text), command.validMs) ||
        !parseNumber(text, distanceCm) || distanceCm == 0 || distanceCm > 999) {
      return false;
    }
    command.useReleaseMargin = true;
  } else {
    if (!parseNumber(text, command.validMs)) {
      return false;
    }
    switch (action[1]) {
      case 'P': distanceCm = kPreviewCm; break;
      case 'N': distanceCm = kNormalCm; break;
      case 'U': distanceCm = kUrgentCm; break;
      case 'S': distanceCm = kStopCm; break;
      default: return false;
    }
  }
  if (command.validMs == 0 || command.validMs > kMaxLeaseMs) {
    return false;
  }
  command.direction = direction;
  command.distanceCm = distanceCm;
  return true;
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
  activeCue = {};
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

void acceptDistance(Direction direction, uint32_t distanceCm, uint32_t receivedMs,
                    uint32_t validMs, bool useReleaseMargin) {
  const bool expired = receivedMs - leaseStartMs >= leaseMs;
  const Stage previousStage = useReleaseMargin && direction == activeDirection && !expired
                                  ? activeCue.stage : Stage::Off;
  const Cue cue = cueAt(direction, distanceCm, previousStage, !useReleaseMargin);
  if (cue.stage != activeCue.stage || cue.mask != activeCue.mask || expired) {
    cycleStartMs = receivedMs;
  }
  activeCue = cue;
  activeDirection = direction;
  leaseStartMs = receivedMs;
  leaseMs = validMs;
}

void updateMotors(uint32_t now) {
  if (activeCue.stage == Stage::Off || now - leaseStartMs >= leaseMs) {
    activeCue = {};
    applyMotors(0, 0);
    return;
  }
  uint32_t phaseMs = now - cycleStartMs;
  if (activeCue.periodMs > 0) {
    phaseMs %= activeCue.periodMs;
  }
  applyMotors(pulseMask(activeCue, phaseMs), activeCue.strength);
}

void showTestCue(Direction direction, uint32_t distanceCm, uint32_t now, uint32_t holdMs) {
  acceptDistance(direction, distanceCm, now, holdMs, true);
  const Cue cue = activeCue;
  const char* stage = "OFF";
  switch (cue.stage) {
    case Stage::Preview: stage = "PREVIEW"; break;
    case Stage::Normal: stage = "NORMAL"; break;
    case Stage::Urgent: stage = "URGENT"; break;
    case Stage::Stop: stage = "STOP"; break;
    case Stage::Off: break;
  }
  Serial.printf("%lu cm: %s, strength %u, cycle %lu ms, channel mask 0x%02X\n",
                static_cast<unsigned long>(distanceCm), stage,
                static_cast<unsigned>(cue.strength), static_cast<unsigned long>(cue.periodMs),
                static_cast<unsigned>(cue.mask));
}

void handleSerialLine(std::string_view line) {
  const auto command = takeWord(line);
  const uint32_t now = millis();
  if (command == "OFF" && line.empty()) {
    demoDirection = Direction::None;
    showTestCue(Direction::None, 0, now, 0);
    return;
  }
  if (command == "DEMO" && line.size() == 1) {
    const Direction direction = parseDirection(line.front());
    if (direction != Direction::None) {
      demoDirection = direction;
      demoStartedMs = now;
      demoStep = 0;
      return;
    }
  }
  uint32_t distanceCm = 0;
  const Direction direction = command.size() == 1 ? parseDirection(command.front()) : Direction::None;
  if (direction != Direction::None && parseNumber(line, distanceCm) && distanceCm <= 999) {
    demoDirection = Direction::None;
    showTestCue(direction, distanceCm, now, kSerialTestMs);
    return;
  }
  Serial.println("Use: DEMO L / DEMO C / DEMO R, L 300, or OFF.");
}

void checkSerialTest(bool connected) {
  static char line[24];
  static size_t length = 0;
  static bool overflow = false;
  while (Serial.available()) {
    const char input = static_cast<char>(Serial.read());
    if (connected || !motorsReady || input == '\r' || input == '\n') {
      if (!connected && motorsReady && length && !overflow) {
        handleSerialLine(std::string_view(line, length));
      }
      length = 0;
      overflow = false;
    } else if (length < sizeof(line)) {
      line[length++] = input;
    } else {
      overflow = true;
    }
  }
}

void advanceDemo(uint32_t now) {
  if (demoDirection == Direction::None || !motorsReady ||
      now - demoStartedMs < demoStep * kDemoStepMs) {
    return;
  }
  const uint32_t distanceCm = kDemoDistancesCm[demoStep++];
  showTestCue(demoDirection, distanceCm, now, kDemoStepMs + 100);
  if (distanceCm == 0) {
    demoDirection = Direction::None;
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
    Serial.println("Ready. USB 115200, Newline (BLE disconnected): DEMO L/C/R, L 300, OFF.");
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
    demoDirection = Direction::None;
    activeCue = {};
    activeDirection = Direction::None;
    applyMotors(0, 0);
  }
  if (connected && pending && motorsReady) {
    acceptDistance(command.direction, command.distanceCm, command.receivedMs,
                   command.validMs, command.useReleaseMargin);
  }
  checkSerialTest(connected);
  const uint32_t now = millis();
  advanceDemo(now);
  updateMotors(now);
  delay(5);
}
