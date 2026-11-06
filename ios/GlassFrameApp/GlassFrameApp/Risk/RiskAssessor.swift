//
// RiskAssessor.swift
//
// 탐지 결과(클래스, 위치, 거리)를 "위험 등급 + 방향"으로 바꾸는 판단 로직.
//
// - 진동 기기, BLE, 서버 응답 형식과 무관하다. (Foundation만 사용)
// - 출력(RiskAlert)은 기기 중립적이다. 진동 패턴으로 바꾸는 일은 나중에 어댑터가 한다.
// - 아래 거리 기준과 프레임 수 등은 모두 "임시 값"이다. RiskConfig에서 바꾼다.
//

import Foundation

// MARK: - 출력

enum RiskLevel: Int, Comparable, Sendable, CustomStringConvertible {
  case none = 0      // 경고 없음
  case notice = 1    // 주의
  case warning = 2   // 경고
  case danger = 3    // 위험

  static func < (a: RiskLevel, b: RiskLevel) -> Bool { a.rawValue < b.rawValue }

  var description: String {
    switch self {
    case .none: "none"
    case .notice: "notice"
    case .warning: "warning"
    case .danger: "danger"
    }
  }
}

enum RiskDirection: String, Sendable {
  case left, center, right
}

struct RiskAlert: Sendable, Equatable {
  enum Status: Sendable {
    /// 아직 서버 결과를 한 번도 받지 못함
    case noData
    /// 정상적으로 판단 중
    case ok
    /// 결과가 끊김 (연결 끊김, 서버 지연 등). 이때 level은 .none이지만 "안전"이라는 뜻이 아니다.
    case stale
  }

  var status: Status
  var level: RiskLevel
  var direction: RiskDirection?
  var classId: Int?
  var distanceM: Double?
}

// MARK: - 입력

/// 서버 응답 형식과 분리된 입력. 서버 응답 → 이 구조로 바꾸는 일은 RiskAdapter.swift에서 한다.
struct ObstacleObservation: Sendable {
  var classId: Int
  var confidence: Double
  /// [x1, y1, x2, y2], 프레임 픽셀 좌표. 형식이 확정되면 확인할 것.
  var bbox: [Double]?
  /// 미터. 없거나 비정상이면 거리 판단에서 제외한다.
  var distanceM: Double?
  /// bbox가 없을 때 쓰는 서버 제공 방향
  var directionHint: RiskDirection?
}

// MARK: - 설정 (모두 임시 값)

struct RiskConfig: Sendable {
  struct Thresholds: Sendable {
    var notice: Double
    var warning: Double
    var danger: Double
  }

  /// 판단 대상 클래스(COCO id)별 거리 기준(m). 이 목록에 없는 클래스는 무시한다.
  /// 이 거리 "이하"이면 해당 등급.
  var thresholds: [Int: Thresholds] = [
    0: Thresholds(notice: 3.0, warning: 2.0, danger: 1.0),  // person
    1: Thresholds(notice: 5.0, warning: 3.0, danger: 1.5),  // bicycle
    3: Thresholds(notice: 6.0, warning: 4.0, danger: 2.0),  // motorcycle
  ]

  var minConfidence = 0.4
  /// 거리값이 이 범위를 벗어나면 무효 처리
  var maxValidDistanceM = 30.0

  /// bbox 좌표 기준 프레임 가로 길이(px). 안경 스트림 360×640 기준.
  var frameWidth = 360.0
  /// 가로 위치 비율이 leftEdge 미만이면 left, rightEdge 초과면 right, 그 사이는 center
  var leftEdge = 1.0 / 3.0
  var rightEdge = 2.0 / 3.0
  /// 좌/우 물체는 진행 경로에서 벗어나 있으므로 등급을 이만큼 낮춘다.
  var sideDowngrade = 1

  /// 등급을 올리려면 같은(또는 더 높은) 등급이 연속으로 이 프레임 수만큼 필요 (순간 오탐 방지)
  var riseFrames = 2
  /// 등급을 내리기 전에 낮은 상태가 이 시간(초) 이상 이어져야 함 (깜빡임 방지)
  var holdSeconds = 0.6
  /// 이 시간(초) 동안 결과가 없으면 stale
  var staleSeconds = 1.0

  static let standard = RiskConfig()
}

// MARK: - 판단기

/// 상태를 가진 판단기. 서버 결과가 올 때마다 update, 결과가 없을 때도 주기적으로 tick을 부른다.
/// 시간(now)은 호출하는 쪽이 넣는다. (테스트하기 쉽게 하려는 것. 단조 시계 사용 권장)
struct RiskAssessor: Sendable {
  private struct Candidate {
    var level: RiskLevel
    var direction: RiskDirection
    var classId: Int
    var distanceM: Double
  }

  var config: RiskConfig
  private(set) var current = RiskAlert(status: .noData, level: .none)

  private var level: RiskLevel = .none
  private var riseStreak = 0
  private var riseMin: RiskLevel = .none
  private var lastAtOrAbove: TimeInterval = 0
  private var lastResultAt: TimeInterval?
  private var held: Candidate?

  init(config: RiskConfig = .standard) {
    self.config = config
  }

  mutating func reset() {
    level = .none
    riseStreak = 0
    riseMin = .none
    lastAtOrAbove = 0
    lastResultAt = nil
    held = nil
    current = RiskAlert(status: .noData, level: .none)
  }

  /// 새 서버 결과 한 장을 반영한다. 탐지가 하나도 없어도 호출해야 한다. (빈 배열 = "아무것도 안 보임")
  @discardableResult
  mutating func update(_ observations: [ObstacleObservation], now: TimeInterval) -> RiskAlert {
    lastResultAt = now
    let raw = rawAssessment(observations)
    let rawLevel: RiskLevel = raw?.level ?? RiskLevel.none

    if rawLevel > level {
      // 올릴 때: 연속 확인. 연속 구간 중 가장 낮은 값까지만 올린다.
      riseMin = (riseStreak == 0) ? rawLevel : min(riseMin, rawLevel)
      riseStreak += 1
      if riseStreak >= config.riseFrames {
        level = riseMin
        riseStreak = 0
        lastAtOrAbove = now
      }
    } else {
      riseStreak = 0
      if rawLevel == level {
        lastAtOrAbove = now
      } else if now - lastAtOrAbove >= config.holdSeconds {
        // 내릴 때: 낮은 상태가 일정 시간 이어졌을 때만
        level = rawLevel
        lastAtOrAbove = now
      }
    }

    if level == .none {
      held = nil
    } else if let r = raw, r.level >= level {
      held = r
    }

    current = makeAlert(status: .ok)
    return current
  }

  /// 시간이 흐르는 동안 결과가 끊겼는지 확인한다. 서버 결과가 없어도 주기적으로(예: 0.1초마다) 부른다.
  @discardableResult
  mutating func tick(now: TimeInterval) -> RiskAlert {
    guard let last = lastResultAt else { return current }  // noData 유지
    if now - last > config.staleSeconds {
      // 끊김. 이전 등급을 계속 내보내지 않고, 복구 후에는 다시 연속 확인을 거친다.
      level = .none
      riseStreak = 0
      riseMin = .none
      held = nil
      current = RiskAlert(status: .stale, level: .none)
    }
    return current
  }

  // MARK: 내부

  private func makeAlert(status: RiskAlert.Status) -> RiskAlert {
    RiskAlert(
      status: status,
      level: level,
      direction: held?.direction,
      classId: held?.classId,
      distanceM: held?.distanceM
    )
  }

  /// 이번 프레임만 보고 가장 위험한 물체 하나를 고른다. 판단 가능한 물체가 없으면 nil.
  private func rawAssessment(_ observations: [ObstacleObservation]) -> Candidate? {
    var best: Candidate?
    for o in observations {
      guard let th = config.thresholds[o.classId],
            o.confidence >= config.minConfidence,
            let d = o.distanceM, d.isFinite, d > 0, d <= config.maxValidDistanceM
      else { continue }

      var lvl: RiskLevel
      if d <= th.danger { lvl = .danger }
      else if d <= th.warning { lvl = .warning }
      else if d <= th.notice { lvl = .notice }
      else { lvl = .none }

      let dir = direction(of: o)
      if dir != .center {
        lvl = RiskLevel(rawValue: max(0, lvl.rawValue - config.sideDowngrade)) ?? .none
      }

      let c = Candidate(level: lvl, direction: dir, classId: o.classId, distanceM: d)
      if let b = best {
        if c.level > b.level || (c.level == b.level && c.distanceM < b.distanceM) { best = c }
      } else {
        best = c
      }
    }
    return best
  }

  /// bbox 가로 중심으로 방향을 정한다. bbox가 없으면 서버 힌트, 그것도 없으면 center(보수적).
  private func direction(of o: ObstacleObservation) -> RiskDirection {
    if let b = o.bbox, b.count == 4, b[0].isFinite, b[2].isFinite, config.frameWidth > 0 {
      let cx = (b[0] + b[2]) / 2 / config.frameWidth
      if cx < config.leftEdge { return .left }
      if cx > config.rightEdge { return .right }
      return .center
    }
    return o.directionHint ?? .center
  }
}
