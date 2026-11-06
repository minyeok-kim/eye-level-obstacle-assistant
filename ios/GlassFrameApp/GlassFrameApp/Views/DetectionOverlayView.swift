//
// DetectionOverlayView.swift
//
// 미리보기 위에 서버 결과(박스, 추적 ID, 거리)를 그린다.
//   결과 프레임 : 서버가 처리한 바로 그 프레임 위에 그린다. 박스가 정확히 맞고, 화면은 처리 시간만큼 늦다.
//   라이브      : 실시간 영상 위에 가장 최근 결과를 그린다. 움직이면 박스가 어긋난다.
//

import SwiftUI
import UIKit

enum PreviewMode: String, CaseIterable, Identifiable {
  case resultFrame = "결과 프레임"
  case live = "라이브"

  var id: String { rawValue }

  var hint: String {
    switch self {
    case .resultFrame: "서버가 처리한 프레임에 박스를 정확히 맞춰 보여줍니다. 화면이 지연만큼 늦습니다."
    case .live: "실시간 영상 위에 최근 결과를 그립니다. 움직이면 박스가 어긋납니다."
    }
  }
}

struct DetectionPreview: View {
  let stream: GlassesStreamManager
  let mode: PreviewMode

  /// 이 시간(초)보다 오래된 결과는 박스를 그리지 않는다
  private let maxResultAge: TimeInterval = 1.0

  var body: some View {
    TimelineView(.periodic(from: .now, by: 0.2)) { _ in
      content
    }
  }

  @ViewBuilder
  private var content: some View {
    let result = stream.latestResult
    let fresh = result.map { ProcessInfo.processInfo.systemUptime - $0.receivedUptime < maxResultAge } ?? false
    let resultImage = (mode == .resultFrame && fresh) ? result?.image : nil
    let shown = resultImage ?? stream.latestFrame
    let boxes = (fresh ? result?.detections : nil) ?? []

    ZStack {
      Rectangle().fill(.black)
      if let shown {
        GeometryReader { geo in
          let pixel = Self.pixelSize(of: shown)
          let scale = min(geo.size.width / pixel.width, geo.size.height / pixel.height)
          let offsetX = (geo.size.width - pixel.width * scale) / 2
          let offsetY = (geo.size.height - pixel.height * scale) / 2

          ZStack(alignment: .topLeading) {
            Image(uiImage: shown)
              .resizable()
              .scaledToFit()
              .frame(width: geo.size.width, height: geo.size.height)
            ForEach(Array(boxes.enumerated()), id: \.offset) { _, detection in
              if let b = detection.bbox, b.count == 4 {
                box(detection, b, scale: scale, offsetX: offsetX, offsetY: offsetY)
              }
            }
          }
        }
      } else {
        Text("프레임 없음").foregroundStyle(.secondary)
      }
    }
  }

  private func box(
    _ d: Detection, _ b: [Double], scale: CGFloat, offsetX: CGFloat, offsetY: CGFloat
  ) -> some View {
    let x = CGFloat(b[0]) * scale + offsetX
    let y = CGFloat(b[1]) * scale + offsetY
    let w = CGFloat(b[2] - b[0]) * scale
    let h = CGFloat(b[3] - b[1]) * scale
    let color = Self.color(for: d.classId)
    return ZStack(alignment: .topLeading) {
      Rectangle()
        .stroke(color, lineWidth: 2)
        .frame(width: w, height: h)
      Text(Self.label(for: d))
        .font(.system(size: 11, weight: .bold, design: .monospaced))
        .foregroundStyle(.black)
        .padding(.horizontal, 3)
        .background(color)
        .offset(y: -15)
    }
    .offset(x: x, y: y)
  }

  private static func label(for d: Detection) -> String {
    let name = d.className ?? "?"
    let id = d.trackId.map { " #\($0)" } ?? ""
    let dist = d.depthMedian.map { String(format: " %.1fm", $0) } ?? " –"
    return name + id + dist
  }

  private static func color(for classId: Int?) -> Color {
    switch classId {
    case 0: .green
    case 1: .yellow
    case 3: .orange
    default: .cyan
    }
  }

  /// 서버가 본 프레임의 픽셀 크기 (bbox 좌표 기준)
  private static func pixelSize(of image: UIImage) -> CGSize {
    if let cg = image.cgImage { return CGSize(width: cg.width, height: cg.height) }
    return CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
  }
}
