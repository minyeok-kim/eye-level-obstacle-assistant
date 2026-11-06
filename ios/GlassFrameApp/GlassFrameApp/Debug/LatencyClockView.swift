//
// LatencyClockView.swift
//
// 안경 → 폰 구간 지연을 재는 화면.
//
// 원리: 폰 화면에 "지금 시각"을 크게 띄우고, 안경이 그 화면을 보게 한다.
//   아래 미리보기에는 안경이 본 화면(= 조금 전 시각)이 나오므로,
//   스크린샷 한 장에서  (큰 숫자) − (미리보기 속 숫자)  가 안경 촬영 → 폰 화면 표시까지의 지연이다.
//   (60초마다 0으로 돌아가므로, 값이 음수면 60을 더한다)
//

import SwiftUI

struct LatencyClockView: View {
  let stream: GlassesStreamManager

  var body: some View {
    VStack(spacing: 8) {
      TimelineView(.animation) { context in
        Text(Self.format(context.date))
          .font(.system(size: 64, weight: .bold, design: .monospaced))
          .minimumScaleFactor(0.5)
          .lineLimit(1)
      }

      ZStack {
        Rectangle().fill(.black)
        if let frame = stream.latestFrame {
          Image(uiImage: frame)
            .resizable()
            .scaledToFit()
        } else {
          Text("프레임 없음 (스트림을 먼저 시작하세요)")
            .foregroundStyle(.secondary)
        }
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)

      Text("폰 화면을 안경 쪽으로 들고 스크린샷 (큰 숫자 − 미리보기 속 숫자)")
        .font(.caption2)
        .foregroundStyle(.secondary)
    }
    .padding()
    .navigationTitle("지연 측정")
    .navigationBarTitleDisplayMode(.inline)
  }

  /// 초.밀리초 (예: 37.482). 60초마다 0으로 돌아간다.
  private static func format(_ date: Date) -> String {
    let seconds = date.timeIntervalSince1970.truncatingRemainder(dividingBy: 60)
    return String(format: "%06.3f", seconds)
  }
}
