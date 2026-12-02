//
// RiskVisuals.swift
//
// 서버 위험 판단(decision_logic 결과)을 화면에 보여 주는 공통 요소: 단계 색, 문구, 미리보기 위 배너.
// 판단은 서버가 하고, 앱은 받은 값을 그대로 보여 주기만 한다.
//   level     : off(경고 없음) / preview(예고) / normal(일반 경고) / urgent(긴급 경고) / stop(정지)
//   direction : left / center / right = 장애물이 있는 위치 (피할 방향이 아님)
//

import SwiftUI

extension Color {
  /// 0xRRGGBB
  init(hex: UInt32) {
    self.init(
      red: Double((hex >> 16) & 0xFF) / 255,
      green: Double((hex >> 8) & 0xFF) / 255,
      blue: Double(hex & 0xFF) / 255)
  }
}

enum RiskVisuals {
  /// 판단할 수 없는 상태(결과 없음·끊김·판단 불가)의 색
  static let unknownColor = Color(hex: 0x6B7280)
  static let stopColor = Color(hex: 0x7F1D1D)
  static let urgentColor = Color(hex: 0xDC2626)
  static let normalColor = Color(hex: 0xF97316)
  static let previewColor = Color(hex: 0xEAB308)
  static let offColor = Color(hex: 0x16A34A)
  static let watchColor = Color(hex: 0x2563EB)
  static let excludedColor = Color(hex: 0xA1A1AA)

  static func levelColor(_ level: String?) -> Color {
    switch level {
    case "stop": stopColor
    case "urgent": urgentColor
    case "normal": normalColor
    case "preview": previewColor
    default: offColor
    }
  }

  static func levelText(_ level: String?) -> String {
    switch level {
    case "stop": "정지"
    case "urgent": "긴급 경고"
    case "normal": "일반 경고"
    case "preview": "예고"
    default: "경고 없음"
    }
  }

  static func directionText(_ direction: String?) -> String {
    switch direction {
    case "left": "왼쪽"
    case "center": "정면"
    case "right": "오른쪽"
    default: "-"
    }
  }

  static func directionArrow(_ direction: String?) -> String {
    switch direction {
    case "left": "←"
    case "right": "→"
    default: "↑"
    }
  }

  static func classText(_ classId: Int?) -> String {
    switch classId {
    case 0: "사람"
    case 1: "자전거"
    case 3: "오토바이"
    default: "물체"
    }
  }

  /// "사람 #3 · 2.1m"
  static func targetText(_ t: DecisionTarget) -> String {
    let id = t.trackId.map { " #\($0)" } ?? ""
    let dist = t.distanceM.map { String(format: " · %.1fm", $0) } ?? ""
    return classText(t.classId) + id + dist
  }

  /// 서버 판단 사유(reason) → 화면 문구. 모르는 값은 그대로 보여 준다.
  static func reasonText(_ reason: String?) -> String {
    switch reason {
    case nil: "-"
    case "distance_threshold": "경고 거리 안"
    case "no_warning_candidate": "진행 경로 안에 경고할 물체 없음"
    case "target_unavailable_hold": "대상이 잠깐 안 보여 경고 유지 중"
    case "loss_timeout": "대상을 놓쳐 경고 해제"
    case "insufficient_object_data": "거리·위치를 판단할 수 없는 물체 있음"
    case "input_timeout": "서버 입력 끊김"
    case "tick": "새 프레임 없음"
    case "duplicate_or_out_of_order": "순서가 어긋난 프레임 (무시)"
    case "outside_path": "진행 경로 밖"
    case "beyond_warning_distance": "경로 안, 경고 거리 밖"
    case "unsupported_class": "대상 종류 아님"
    case "low_confidence": "탐지 신뢰도 낮음"
    case "invalid_distance": "거리 없음"
    case "invalid_bbox", "bbox_out_of_bounds": "박스 좌표 오류"
    case "invalid_confidence": "신뢰도 값 오류"
    case "invalid_or_duplicate_track_id": "추적 ID 중복"
    case "camera_calibration_required": "캘리브레이션 없음"
    case "calibration_resolution_mismatch": "이 해상도의 캘리브레이션 없음"
    case "geometry_unavailable": "좌우 위치 계산 실패"
    case "outside_eye_level": "눈높이 밖"
    case "image_size_required", "detections_required", "invalid_frame_id", "frame_processing_error":
      "입력 오류 (\(reason ?? ""))"
    default: reason ?? "-"
    }
  }

  /// 박스 옆에 붙일 짧은 판단 표시 ("긴급", "관찰", "경로 밖", "판단 불가")
  static func objectTag(_ o: DecisionObject?) -> String {
    guard let o else { return "" }
    switch o.status {
    case "candidate":
      switch o.level {
      case "stop": return "정지"
      case "urgent": return "긴급"
      case "preview": return "예고"
      default: return "일반"
      }
    case "watch": return "관찰"
    case "excluded": return o.reason == "outside_path" ? "경로 밖" : ""
    default: return "판단 불가"
    }
  }

  /// 박스 색: 경고 후보면 단계 색, 판단 불가면 회색, 나머지는 nil (종류 색 그대로)
  static func objectColor(_ o: DecisionObject?) -> Color? {
    switch o?.status {
    case "candidate": levelColor(o?.level)
    case "unknown": unknownColor
    default: nil
    }
  }

  /// 끊겼을 때 배너에 덧붙이는 마지막 판단 (예: "긴급 경고 · 정면", "경고 없음")
  fileprivate static func lastDecisionText(_ d: Decision) -> String {
    let level = d.level
    if level == "off" { return "경고 없음" }
    return "\(levelText(level)) · \(directionText(d.command?.direction ?? d.target?.direction))"
  }
}

/// 미리보기 위에 붙는 위험 판단 배너. 두 미리보기(실시간·서버 결과)와 동시에 보인다.
struct RiskBanner: View {
  let decision: Decision?
  let state: DecisionState

  private var level: String { decision?.level ?? "off" }
  private var judging: Bool { state == .ok && decision != nil }
  private var active: Bool { judging && level != "off" }
  private var degraded: Bool {
    judging && !active && (decision?.status == "degraded" || decision?.status == "error")
  }
  private var direction: String? { decision?.command?.direction ?? decision?.target?.direction }

  private var color: Color {
    judging && !degraded ? RiskVisuals.levelColor(level) : RiskVisuals.unknownColor
  }

  private var title: String {
    if state == .noData { return "위험 판단 대기" }
    if state == .stale { return "판단 불가 · 서버 결과 끊김" }
    guard decision != nil else { return "서버 위험 판단 없음" }
    if degraded { return "경고 없음 · 일부 판단 불가" }
    if !active { return "경고 없음" }
    return "\(RiskVisuals.levelText(level)) · \(RiskVisuals.directionText(direction))"
  }

  private var detail: String {
    if state == .noData { return "스트림을 시작하면 서버가 판단한 결과를 보여 줍니다" }
    if state == .stale {
      let last = decision.map { " · 마지막 판단: " + RiskVisuals.lastDecisionText($0) } ?? ""
      return "1초 넘게 결과가 없습니다. 안전하다는 뜻이 아닙니다" + last
    }
    guard let decision else { return "서버에서 decision_logic이 꺼져 있거나 불러오지 못했습니다" }
    if !active { return RiskVisuals.reasonText(decision.reason) }
    let motors = decision.command?.motors ?? []
    let hold = decision.status == "held_missing" ? " · 잠깐 안 보여 유지 중" : ""
    let target = decision.target.map(RiskVisuals.targetText) ?? "-"
    let vib = motors.isEmpty ? "" : " · 진동 " + motors.joined(separator: " ")
    return target + vib + hold
  }

  private var symbol: String {
    if active { return RiskVisuals.directionArrow(direction) }
    return judging && !degraded ? "✓" : "…"
  }

  var body: some View {
    HStack(spacing: 14) {
      Text(symbol)
        .font(.system(size: 30, weight: .bold))
        .foregroundStyle(.white)
        .frame(width: 36)
      VStack(alignment: .leading, spacing: 2) {
        Text(title).font(.headline).foregroundStyle(.white)
        Text(detail).font(.caption).foregroundStyle(.white)
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      if active {
        // 왼쪽·정면·오른쪽 세 칸 중 장애물이 있는 칸을 채운다 (진동 모터 위치)
        HStack(spacing: 4) {
          ForEach(["left", "center", "right"], id: \.self) { d in
            RoundedRectangle(cornerRadius: 4)
              .fill(d == direction ? Color.white : Color.white.opacity(0.3))
              .frame(width: 18, height: 28)
          }
        }
      }
    }
    .padding(.horizontal, 16)
    .padding(.vertical, 10)
    .background(color, in: RoundedRectangle(cornerRadius: 12))
  }
}
