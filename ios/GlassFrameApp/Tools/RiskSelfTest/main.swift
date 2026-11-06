// 위험 등급 판단 로직 자체 점검.
// 실행 (ios/GlassFrameApp 폴더에서, Mac 터미널):
//   swiftc GlassFrameApp/Risk/RiskAssessor.swift Tools/RiskSelfTest/main.swift -o /tmp/risk_selftest && /tmp/risk_selftest
// 앱 빌드에는 포함되지 않는다. (project.yml의 sources는 GlassFrameApp 폴더만)

import Foundation

struct Checker {
  var passed = 0
  var failed = 0
  mutating func check(_ ok: Bool, _ name: String) {
    if ok { passed += 1; print("  ok   \(name)") }
    else { failed += 1; print("  FAIL \(name)") }
  }
}

var t = Checker()

func person(_ d: Double?, conf: Double = 0.9, x: (Double, Double) = (140, 220)) -> ObstacleObservation {
  ObstacleObservation(classId: 0, confidence: conf, bbox: [x.0, 100, x.1, 500], distanceM: d, directionHint: nil)
}

print("1. 위험 거리의 사람 (중앙): 1프레임은 보류, 2프레임째 danger")
do {
  var a = RiskAssessor()
  let r1 = a.update([person(0.8)], now: 0.0)
  t.check(r1.level == .none, "1프레임째 none")
  let r2 = a.update([person(0.8)], now: 0.1)
  t.check(r2.level == .danger, "2프레임째 danger")
  t.check(r2.direction == .center, "방향 center")
  t.check(r2.classId == 0, "classId 0")
}

print("2. 거리 구간")
do {
  func level(_ d: Double) -> RiskLevel {
    var a = RiskAssessor()
    a.update([person(d)], now: 0)
    return a.update([person(d)], now: 0.1).level
  }
  t.check(level(2.5) == .notice, "2.5m 사람 = notice")
  t.check(level(1.8) == .warning, "1.8m 사람 = warning")
  t.check(level(0.9) == .danger, "0.9m 사람 = danger")
  t.check(level(3.5) == .none, "3.5m 사람 = none")
}

print("3. 좌측 자전거 1.2m: danger에서 한 단계 낮아져 warning")
do {
  var a = RiskAssessor()
  let o = ObstacleObservation(classId: 1, confidence: 0.9, bbox: [20, 100, 80, 500], distanceM: 1.2, directionHint: nil)
  a.update([o], now: 0)
  let r = a.update([o], now: 0.1)
  t.check(r.level == .warning, "level warning")
  t.check(r.direction == .left, "방향 left")
}

print("4. 무시되는 입력")
do {
  func level(_ o: ObstacleObservation) -> RiskLevel {
    var a = RiskAssessor()
    a.update([o], now: 0)
    return a.update([o], now: 0.1).level
  }
  t.check(level(person(0.8, conf: 0.2)) == .none, "낮은 신뢰도")
  t.check(level(ObstacleObservation(classId: 25, confidence: 0.9, bbox: [140, 0, 220, 500], distanceM: 0.8, directionHint: nil)) == .none, "umbrella(25)")
  t.check(level(ObstacleObservation(classId: 58, confidence: 0.9, bbox: [140, 0, 220, 500], distanceM: 0.8, directionHint: nil)) == .none, "potted plant(58)")
  t.check(level(person(nil)) == .none, "거리 없음")
  t.check(level(person(-1)) == .none, "음수 거리")
  t.check(level(person(Double.nan)) == .none, "NaN 거리")
  t.check(level(person(Double.infinity)) == .none, "무한대 거리")
}

print("5. 순간 오탐(1프레임)은 무시")
do {
  var a = RiskAssessor()
  a.update([person(0.8)], now: 0.0)
  let r = a.update([], now: 0.1)
  t.check(r.level == .none, "1프레임 스파이크 후 none")
}

print("6. 내릴 때는 0.6초 유지")
do {
  var a = RiskAssessor()
  a.update([person(0.8)], now: 0.0)
  a.update([person(0.8)], now: 0.1)
  t.check(a.update([], now: 0.2).level == .danger, "0.2s: 아직 danger")
  t.check(a.update([], now: 0.5).level == .danger, "0.5s: 아직 danger")
  t.check(a.update([], now: 0.8).level == .none, "0.8s: none")
}

print("7. 올릴 때는 연속 구간의 최솟값까지만")
do {
  var a = RiskAssessor()
  a.update([person(0.8)], now: 0.0)    // raw danger
  let r = a.update([person(1.8)], now: 0.1)  // raw warning
  t.check(r.level == .warning, "danger→warning 연속이면 warning")
}

print("8. 여러 물체 중 선택")
do {
  var a = RiskAssessor()
  let near = person(0.9, x: (20, 80))   // 왼쪽 0.9m: danger→warning
  let far = person(1.5)                 // 중앙 1.5m: warning
  a.update([far, near], now: 0)
  let r = a.update([far, near], now: 0.1)
  t.check(r.level == .warning, "level warning")
  t.check(r.distanceM == 0.9, "같은 등급이면 더 가까운 쪽")
  t.check(r.direction == .left, "방향 left")
}

print("9. 결과 끊김")
do {
  var a = RiskAssessor()
  t.check(a.tick(now: 5).status == .noData, "첫 결과 전에는 noData")
  a.update([person(0.8)], now: 0.0)
  a.update([person(0.8)], now: 0.1)
  t.check(a.tick(now: 0.6).status == .ok, "0.6s: ok")
  let s = a.tick(now: 1.5)
  t.check(s.status == .stale, "1.5s: stale")
  t.check(s.level == .none, "stale일 때 level none")
  // 복구 후에는 다시 2프레임 확인
  t.check(a.update([person(0.8)], now: 2.0).level == .none, "복구 첫 프레임은 보류")
  t.check(a.update([person(0.8)], now: 2.1).level == .danger, "복구 둘째 프레임 danger")
}

print("10. bbox 없을 때 방향 힌트 사용")
do {
  var a = RiskAssessor()
  let o = ObstacleObservation(classId: 0, confidence: 0.9, bbox: nil, distanceM: 0.8, directionHint: .right)
  a.update([o], now: 0)
  let r = a.update([o], now: 0.1)
  t.check(r.direction == .right, "힌트 right")
  t.check(r.level == .warning, "측면이라 한 단계 낮음")
  let n = ObstacleObservation(classId: 0, confidence: 0.9, bbox: nil, distanceM: 0.8, directionHint: nil)
  var b = RiskAssessor()
  b.update([n], now: 0)
  t.check(b.update([n], now: 0.1).direction == .center, "힌트도 없으면 center(보수적)")
}

print("\n통과 \(t.passed), 실패 \(t.failed)")
exit(t.failed == 0 ? 0 : 1)
