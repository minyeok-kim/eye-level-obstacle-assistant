//
// RiskAdapter.swift
//
// 서버 응답(Detection)을 판단기 입력(ObstacleObservation)으로 바꾼다.
// 서버 응답 형식(bbox 좌표 단위, direction 문자열)이 확정되면 이 파일만 고치면 된다.
//

import Foundation

extension RiskDirection {
  /// 서버가 보내는 방향 문자열을 해석한다. 형식 미확정이라 흔한 표기만 받는다.
  init?(serverString s: String?) {
    guard let text = s?.lowercased() else { return nil }
    if text.hasPrefix("left") { self = .left }
    else if text.hasPrefix("center") || text.hasPrefix("centre") || text.hasPrefix("middle") { self = .center }
    else if text.hasPrefix("right") { self = .right }
    else { return nil }
  }
}

extension ObstacleObservation {
  /// classId가 없으면 className으로 보완한다. 둘 다 없으면 nil (판단 불가).
  init?(_ d: Detection) {
    let id: Int
    if let cid = d.classId {
      id = cid
    } else if let name = d.className?.lowercased(),
              let mapped = ["person": 0, "bicycle": 1, "motorcycle": 3][name] {
      id = mapped
    } else {
      return nil
    }
    self.init(
      classId: id,
      confidence: d.conf ?? 0,
      bbox: d.bbox,
      distanceM: d.depthMedian,
      directionHint: RiskDirection(serverString: d.direction)
    )
  }
}

extension RiskAssessor {
  /// 서버 결과를 그대로 넘기는 편의 함수
  @discardableResult
  mutating func update(_ detections: [Detection], now: TimeInterval) -> RiskAlert {
    update(detections.compactMap(ObstacleObservation.init), now: now)
  }
}
