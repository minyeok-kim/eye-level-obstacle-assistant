//
// DecisionMapView.swift
//
// [회피 판단] 창: 서버 decision_logic이 어떻게 판단했는지 위에서 본 그림으로 보여 준다.
//   아래 가운데 = 사용자, 위쪽 = 앞. 가로 = 몸 중심 기준 좌우 위치(m, 오른쪽 +), 세로 = 앞쪽 거리(m)
//   가운데 띠   = 진행 경로 (몸 폭 + 좌우 여유). 이 띠와 겹치는 물체만 경고 후보가 된다.
//   점선        = 정면 구간. 물체가 이 띠를 가로막으면 방향 "정면"
//   가로선      = 정지·긴급·일반·예고 거리
//   막대        = 물체 하나의 좌우 범위 (서버가 박스·거리·캘리브레이션으로 계산한 lateral_min~max)
//   아래 6칸    = 진동 모터 (L1 L2 / C1 C2 / R1 R2). 예고·일반·긴급은 해당 방향 모터 2개, 정지는 정면 모터 2개
// 기준선 값은 서버 /health의 판단 설정을 쓴다 (못 받으면 decision_logic 기본값).
//

import SwiftUI

/// 그림의 좌우 범위: 몸 중심 기준 ±2m
private let xRangeM = 2.0
/// 사용자 표시 폭의 절반 (decision_logic 기본 몸 폭 0.8m)
private let bodyHalfM = 0.4

private let mapBackground = Color(hex: 0x18181B)
private let gridColor = Color(hex: 0x3F3F46)
private let guideColor = Color(hex: 0xE4E4E7)
private let mutedText = Color(hex: 0xA1A1AA)
private let motorNames = ["L1", "L2", "C1", "C2", "R1", "R2"]

/// 위에서 본 그림의 물체 색: 경고 후보 = 단계 색, 관찰 = 파랑, 경로 밖 등 = 회색, 판단 불가 = 짙은 회색
private func mapColor(_ o: DecisionObject) -> Color {
  switch o.status {
  case "candidate": RiskVisuals.levelColor(o.level)
  case "watch": RiskVisuals.watchColor
  case "excluded": RiskVisuals.excludedColor
  default: RiskVisuals.unknownColor
  }
}

private func statusText(_ o: DecisionObject?) -> String {
  guard let o else { return "-" }
  switch o.status {
  case "candidate": return RiskVisuals.levelText(o.level) + " 후보"
  case "watch": return "관찰"
  case "excluded": return "제외"
  default: return "판단 불가"
  }
}

private func fmt(_ v: Double) -> String { String(format: "%.1f", v) }

struct DecisionMapView: View {
  let stream: GlassesStreamManager

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 10) {
        let state = stream.decisionState
        // 결과가 끊겨도(끊김) 마지막 판단을 지우지 않고 그대로 그린다. 대신 몇 초 전 결과인지 위에 표시한다.
        let decision = state == .noData ? nil : stream.decision
        let detections = state == .noData ? [] : (stream.latestResult?.detections ?? [])
        let geo = stream.decisionGeometry

        RiskBanner(decision: stream.decision, state: state)

        ZStack {
          DecisionMap(decision: decision, detections: detections, geo: geo)
          if state == .stale {
            VStack {
              Text(String(format: "⚠ %.1f초 전 결과 · 서버 결과 끊김", stream.decisionAgeSeconds ?? GlassesStreamManager.decisionStaleSeconds))
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(Color(hex: 0xB71C1C).opacity(0.9), in: RoundedRectangle(cornerRadius: 6))
                .padding(8)
              Spacer()
            }
          }
          if let overlay = overlayText(state) {
            Text(overlay)
              .foregroundStyle(.white)
              .padding(.horizontal, 14)
              .padding(.vertical, 8)
              .background(Color.black.opacity(0.7), in: RoundedRectangle(cornerRadius: 8))
          }
        }
        .frame(height: 440)

        MotorRow(decision: decision)
        ObjectTable(decision: decision, detections: detections)

        Text(
          "기준: 예고 \(fmt(geo.previewM))m · 일반 \(fmt(geo.normalM))m · 긴급 \(fmt(geo.urgentM))m · 정지 \(fmt(geo.stopM))m 이하, 진행 경로 ±\(fmt(geo.pathHalfWidthM))m, 정면 구간 ±\(fmt(geo.centerHalfWidthM))m "
            + (geo.fromServer ? "(서버 설정)" : "(기본값 · 서버 설정을 아직 못 받음)")
        )
        .font(.caption)
        .foregroundStyle(.secondary)
        Text(
          "막대 = 물체의 좌우 범위(몸 기준). 가운데 띠와 겹치고 경고 거리 안이면 경고 후보, 가장 위험한 하나(흰 테두리)가 진동 대상입니다. 경고 중인 대상은 \(fmt(geo.releaseDistanceM))m 더 멀어져야 해제됩니다(깜빡임 방지). 방향은 장애물이 있는 위치이며 피할 방향이 아닙니다."
        )
        .font(.caption)
        .foregroundStyle(.secondary)
      }
      .padding(16)
    }
    .navigationTitle("회피 판단")
    .navigationBarTitleDisplayMode(.inline)
  }

  private func overlayText(_ state: DecisionState) -> String? {
    if state == .noData { return "결과 대기 (스트림을 시작하세요)" }
    if state == .ok && stream.decision == nil { return "서버 판단 없음 (decision_logic 꺼짐)" }
    return nil
  }
}

// MARK: - 위에서 본 그림

private struct DecisionMap: View {
  let decision: Decision?
  let detections: [Detection]
  let geo: DecisionGeometry

  var body: some View {
    Canvas { ctx, size in
      let yMax = max(6.0, geo.previewM + 2.0)
      let left: CGFloat = 40
      let right = size.width - 16
      let top: CGFloat = 28
      let bottom = size.height - 36

      func px(_ x: Double) -> CGFloat {
        left + CGFloat((x + xRangeM) / (2 * xRangeM)) * (right - left)
      }
      func py(_ z: Double) -> CGFloat {
        bottom - CGFloat(z / yMax) * (bottom - top)
      }
      func line(
        _ a: CGPoint, _ b: CGPoint, _ color: Color, _ width: CGFloat, dash: [CGFloat] = []
      ) {
        var path = Path()
        path.move(to: a)
        path.addLine(to: b)
        ctx.stroke(path, with: .color(color), style: StrokeStyle(lineWidth: width, dash: dash))
      }
      func zone(_ x1: CGFloat, _ y1: CGFloat, _ x2: CGFloat, _ y2: CGFloat, _ color: Color) {
        ctx.fill(Path(CGRect(x: x1, y: y1, width: x2 - x1, height: y2 - y1)), with: .color(color))
      }
      func label(_ s: String, _ at: CGPoint, size fontSize: CGFloat, _ color: Color, bold: Bool = false) {
        ctx.draw(
          Text(s).font(.system(size: fontSize, weight: bold ? .bold : .regular)).foregroundStyle(color),
          at: at, anchor: .topLeading)
      }

      // 진행 경로 구역: 정지(진한 빨강) · 긴급(빨강) · 일반(주황) · 예고(노랑) · 그 너머(회색)
      let half = geo.pathHalfWidthM
      zone(px(-half), py(geo.stopM), px(half), py(0), RiskVisuals.stopColor.opacity(0.35))
      zone(px(-half), py(geo.urgentM), px(half), py(geo.stopM), RiskVisuals.urgentColor.opacity(0.25))
      zone(px(-half), py(geo.normalM), px(half), py(geo.urgentM), RiskVisuals.normalColor.opacity(0.25))
      zone(px(-half), py(geo.previewM), px(half), py(geo.normalM), RiskVisuals.previewColor.opacity(0.2))
      zone(px(-half), py(yMax), px(half), py(geo.previewM), Color.white.opacity(0.06))

      // 1m 격자
      for z in 0...Int(yMax) {
        let y = py(Double(z))
        line(CGPoint(x: left, y: y), CGPoint(x: right, y: y), gridColor, 1)
        label("\(z)m", CGPoint(x: 4, y: y - 8), size: 11, mutedText)
      }
      for x in -2...2 {
        line(CGPoint(x: px(Double(x)), y: top), CGPoint(x: px(Double(x)), y: bottom), gridColor, 1)
      }
      label("왼쪽", CGPoint(x: left, y: 6), size: 11, mutedText)
      label("오른쪽", CGPoint(x: right - 36, y: 6), size: 11, mutedText)

      // 진행 경로 경계, 정면 구간(점선)
      for x in [-half, half] {
        line(CGPoint(x: px(x), y: top), CGPoint(x: px(x), y: bottom), guideColor, 2)
      }
      for x in [-geo.centerHalfWidthM, geo.centerHalfWidthM] {
        line(CGPoint(x: px(x), y: top), CGPoint(x: px(x), y: bottom), guideColor, 1, dash: [6, 5])
      }

      // 경고 거리
      let thresholds: [(Double, String)] = [
        (geo.stopM, "stop"), (geo.urgentM, "urgent"), (geo.normalM, "normal"),
        (geo.previewM, "preview"),
      ]
      for (z, lvl) in thresholds {
        let c = RiskVisuals.levelColor(lvl)
        line(CGPoint(x: left, y: py(z)), CGPoint(x: right, y: py(z)), c, 2)
        label(
          "\(RiskVisuals.levelText(lvl).replacingOccurrences(of: " 경고", with: "")) \(fmt(z))m",
          CGPoint(x: px(half) + 6, y: py(z) - 17), size: 12, c, bold: true)
      }

      // 물체 (좌우 범위 막대)
      let target = decision?.target
      let warning = decision != nil && decision?.level != "off"
      for o in decision?.objectList ?? [] {
        guard let lo = o.lateralMinM, let hi = o.lateralMaxM, let z = o.distanceM else { continue }
        let color = mapColor(o)
        let zc = min(z, yMax)
        let x1 = px(max(lo, -xRangeM))
        let x2 = max(px(min(hi, xRangeM)), x1 + 4)
        let bar: CGFloat = 7
        ctx.fill(
          Path(CGRect(x: x1, y: py(zc) - bar, width: x2 - x1, height: 2 * bar)), with: .color(color))
        if lo < -xRangeM { label("◀", CGPoint(x: left - 14, y: py(zc) - 8), size: 11, color) }
        if hi > xRangeM { label("▶", CGPoint(x: right + 1, y: py(zc) - 8), size: 11, color) }

        var trackId = o.trackId
        if trackId == nil, let i = o.index, detections.indices.contains(i) {
          trackId = detections[i].trackId
        }
        let isTarget =
          warning && target?.trackId != nil && trackId == target?.trackId
          && o.classId == target?.classId
        if isTarget {
          let pad: CGFloat = 4
          let rect = CGRect(
            x: x1 - pad, y: py(zc) - bar - pad, width: x2 - x1 + 2 * pad, height: 2 * (bar + pad))
          ctx.stroke(Path(rect), with: .color(.white), lineWidth: 3)
        }
        let idText = trackId.map { " #\($0)" } ?? ""
        label(
          "\(RiskVisuals.classText(o.classId))\(idText) \(fmt(z))m",
          CGPoint(x: min(x2 + 6, right - 90), y: py(zc) - bar - 16), size: 12, .white, bold: true)
      }

      // 사용자
      zone(px(-bodyHalfM), bottom + 6, px(bodyHalfM), bottom + 16, guideColor)
      label("사용자", CGPoint(x: px(0) - 16, y: bottom + 17), size: 11, mutedText)
    }
    .background(mapBackground, in: RoundedRectangle(cornerRadius: 12))
  }
}

// MARK: - 진동 모터

/// 진동 모터 6칸. 켜진 모터를 경고 단계 색으로 채운다.
private struct MotorRow: View {
  let decision: Decision?

  var body: some View {
    let cmd = decision?.command
    let lit = Set(cmd?.motors ?? [])
    let color = RiskVisuals.levelColor(cmd?.level)
    HStack(spacing: 6) {
      Text("진동").font(.subheadline.weight(.semibold)).frame(width: 36, alignment: .leading)
      ForEach(motorNames, id: \.self) { m in
        let on = lit.contains(m)
        Text(m)
          .fontWeight(.bold)
          .foregroundStyle(on ? Color.white : Color.secondary)
          .frame(maxWidth: .infinity)
          .padding(.vertical, 8)
          .background(on ? color : Color(.secondarySystemFill), in: RoundedRectangle(cornerRadius: 6))
      }
    }
  }
}

// MARK: - 물체별 판단표

/// 물체마다 판단과 그 이유 (가까운 순). 그림에 못 그리는 판단 불가 물체도 여기서 보인다.
private struct ObjectTable: View {
  let decision: Decision?
  let detections: [Detection]

  private struct Row: Identifiable {
    let id: Int
    let detection: Detection
    let object: DecisionObject?
    var sortKey: Double { object?.distanceM ?? detection.depthMedian ?? .greatestFiniteMagnitude }
  }

  var body: some View {
    if let decision {
      let rows = detections.enumerated()
        .map { Row(id: $0.offset, detection: $0.element, object: decision.object(at: $0.offset)) }
        .sorted { $0.sortKey < $1.sortKey }
      if rows.isEmpty {
        Text("탐지된 물체 없음").font(.caption).foregroundStyle(.secondary)
      } else {
        VStack(alignment: .leading, spacing: 4) {
          ForEach(rows) { row in line(row) }
        }
      }
    }
  }

  private func line(_ row: Row) -> some View {
    let d = row.detection
    let o = row.object
    let color = o.map(mapColor) ?? RiskVisuals.unknownColor
    let isCandidate = o?.status == "candidate"
    let span: String
    if let lo = o?.lateralMinM, let hi = o?.lateralMaxM {
      span = String(format: "%+.2f~%+.2fm", lo, hi)
    } else {
      span = "-"
    }
    let dist = (o?.distanceM ?? d.depthMedian).map { fmt($0) + "m" } ?? "-"
    let name = RiskVisuals.classText(d.classId) + (d.trackId.map { " #\($0)" } ?? "")
    return HStack(spacing: 8) {
      Circle().fill(color).frame(width: 10, height: 10)
      Text(name).frame(width: 76, alignment: .leading)
      Text(dist).frame(width: 44, alignment: .leading)
      Text(span).frame(width: 96, alignment: .leading)
      Text(statusText(o) + " · " + RiskVisuals.reasonText(o?.reason))
        .fontWeight(isCandidate ? .bold : .regular)
        .foregroundStyle(isCandidate ? color : Color.primary)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
    .font(.caption)
  }
}
