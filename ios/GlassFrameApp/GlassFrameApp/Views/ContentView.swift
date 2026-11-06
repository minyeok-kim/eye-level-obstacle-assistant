//
// ContentView.swift
//
// 한 화면짜리 테스트 UI. 위에서 아래로 순서대로 누르면 된다.
//   ① Meta AI에 등록  →  ② 세션 시작  →  ③ 스트림 시작  →  미리보기 확인
//

import SwiftUI

struct ContentView: View {
  var wearables: WearablesManager
  @Bindable var stream: GlassesStreamManager
  @State private var previewMode: PreviewMode = .resultFrame

  var body: some View {
    NavigationStack {
      List {
        previewSection
        registrationSection
        sessionSection
        streamSection
        uploadSection
        latencySection
        #if DEBUG
        mockSection
        #endif
      }
      .navigationTitle("Glass Frame")
    }
    .alert("오류", isPresented: errorBinding) {
      Button("확인") {
        wearables.errorMessage = nil
        stream.errorMessage = nil
      }
    } message: {
      Text(wearables.errorMessage ?? stream.errorMessage ?? "")
    }
    .confirmationDialog(
      "안경 카메라 권한이 필요합니다. Meta AI 앱으로 이동해서 허용할까요?",
      isPresented: $stream.showCameraPermissionPrompt,
      titleVisibility: .visible
    ) {
      Button("허용하러 가기") {
        Task { await stream.requestCameraPermissionAndStart() }
      }
      Button("취소", role: .cancel) {}
    }
  }

  // MARK: - 미리보기

  private var previewSection: some View {
    Section("미리보기") {
      DetectionPreview(stream: stream, mode: previewMode)
        .aspectRatio(9.0 / 16.0, contentMode: .fit)
        .frame(maxHeight: 360)
        .frame(maxWidth: .infinity)

      Picker("표시", selection: $previewMode) {
        ForEach(PreviewMode.allCases) { Text($0.rawValue).tag($0) }
      }
      .pickerStyle(.segmented)
      Text(previewMode.hint)
        .font(.caption)
        .foregroundStyle(.secondary)

      LabeledContent("받은 프레임", value: "\(stream.stats.totalFrames)")
      LabeledContent("FPS", value: String(format: "%.1f", stream.stats.fps))
      LabeledContent(
        "해상도",
        value: "\(Int(stream.stats.frameSize.width))×\(Int(stream.stats.frameSize.height))"
      )
    }
  }

  // MARK: - ① 등록

  private var registrationSection: some View {
    Section("① Meta AI 앱에 등록") {
      LabeledContent("등록 상태", value: "\(wearables.registrationState)")
      LabeledContent("보이는 안경", value: "\(wearables.devices.count)대")
      ForEach(wearables.devices, id: \.self) { id in
        Text(wearables.deviceName(id)).font(.footnote)
      }
      if wearables.isRegistered {
        Button("등록 해제", role: .destructive) { wearables.disconnect() }
      } else {
        Button("등록하기 (Meta AI 앱 열림)") { wearables.connect() }
      }
    }
  }

  // MARK: - ② 세션

  private var sessionSection: some View {
    Section("② 안경 세션") {
      LabeledContent("사용 가능한 안경", value: stream.hasActiveDevice ? "있음" : "없음")
      LabeledContent("세션 상태", value: "\(stream.sessionState)")
      if stream.hasSession {
        Button("세션 종료", role: .destructive) { stream.endSession() }
      } else {
        Button("세션 시작") { stream.startSession() }
          .disabled(!wearables.isRegistered || !stream.hasActiveDevice)
      }
    }
  }

  // MARK: - ③ 스트림

  private var streamSection: some View {
    Section("③ 카메라 스트림") {
      Picker("해상도", selection: $stream.quality) {
        ForEach(StreamQuality.allCases) { q in
          Text(q.rawValue).tag(q)
        }
      }
      .disabled(stream.hasStream)

      Picker("FPS", selection: $stream.frameRate) {
        ForEach(GlassesStreamManager.allowedFrameRates, id: \.self) { fps in
          Text("\(fps)").tag(fps)
        }
      }
      .disabled(stream.hasStream)

      LabeledContent("스트림 상태", value: stream.streamStateText)

      NavigationLink("지연 측정 화면 (안경 → 폰)") {
        LatencyClockView(stream: stream)
      }

      if stream.hasStream {
        Button("사진 캡처") { stream.capturePhoto() }
          .disabled(stream.streamState != .streaming)
        Button("스트림 중지", role: .destructive) { stream.stopStream() }
      } else {
        Button("스트림 시작") {
          Task { await stream.startStream() }
        }
        .disabled(!stream.isSessionStarted)
      }
    }
  }

  // MARK: - ④ 서버 전송

  private var uploadSection: some View {
    Section("④ 서버 전송") {
      LabeledContent("서버 연결", value: stream.upload.isConnected ? "연결됨" : "끊김 (재연결 중)")
      if !stream.upload.isConnected {
        LabeledContent("접속 시도 횟수", value: "\(stream.upload.connectAttempts)")
        if !stream.upload.lastError.isEmpty {
          Text(stream.upload.lastError)
            .font(.caption)
            .foregroundStyle(.secondary)
        }
      }
      LabeledContent(
        "왕복 지연 (최근 / 평균)",
        value: String(format: "%.0f / %.0f ms", stream.upload.rttMs, stream.upload.rttAvgMs))
      LabeledContent("서버 처리 시간", value: String(format: "%.1f ms", stream.upload.processingMs))
      LabeledContent(
        "네트워크 구간 (추정)",
        value: String(format: "%.0f ms", max(0, stream.upload.rttAvgMs - stream.upload.processingMs)))
      LabeledContent(
        "전송 / 응답 FPS",
        value: String(format: "%.1f / %.1f", stream.upload.sendFPS, stream.upload.responseFPS))
      LabeledContent(
        "건너뜀 / 타임아웃 / 폐기",
        value: "\(stream.upload.skipped) / \(stream.upload.timeouts) / \(stream.upload.discarded)")
      LabeledContent("JPEG 크기", value: "\(stream.upload.jpegBytes / 1024) KB")
      LabeledContent("탐지 수 (최근 응답)", value: "\(stream.upload.detectionCount)")
    }
  }

  // MARK: - ⑤ 지연 분석

  private var latencySection: some View {
    Section("⑤ 지연 분석 (최근 120장, 평균 / p95)") {
      LabeledContent(
        "안경 → 폰 (capture, 측정 상수)",
        value: String(format: "%.0f ms", UploaderConfig.glassesToPhoneMs))
      latencyRow("폰 대기 (upload 일부)", .wait)
      latencyRow("JPEG 인코딩 (upload 일부)", .encode)
      latencyRow("네트워크 업+다운 합산", .network)
      latencyRow("서버 대기", .serverQueue)
      latencyRow("서버 디코딩", .decode)
      latencyRow("탐지 + 추적 (detect)", .detectTrack)
      latencyRow("거리 추정 (depth)", .depth)
      latencyRow("서버 결과 정리", .post)
      LabeledContent("판단 (decision)", value: "미구현")
      LabeledContent("진동 출력 (ble)", value: "미구현")
      latencyRow("서버 합계", .serverTotal)
      latencyRow("화면 반영 대기", .ui)
      latencyRow("총 지연 (진동 제외)", .total, emphasized: true)
      Text("네트워크 = 폰이 잰 왕복 − 서버 합계. 업로드와 다운로드는 시계가 달라 나누지 않고 합쳐서 봅니다.")
        .font(.caption)
        .foregroundStyle(.secondary)
    }
  }

  private func latencyRow(_ title: String, _ stage: LatencyStage, emphasized: Bool = false) -> some View {
    let value: String
    if let stat = stream.upload.stages[stage] {
      value = String(format: "%.1f / %.1f ms", stat.avg, stat.p95)
    } else {
      value = "—"
    }
    return LabeledContent(title) {
      Text(value).fontWeight(emphasized ? .bold : .regular)
    }
  }

  // MARK: - 가짜 안경 (DEBUG)

  #if DEBUG
  private var mockSection: some View {
    Section {
      Button("가짜 안경 연결 (폰 카메라 사용)") {
        Task {
          do {
            try await MockGlassesHelper.connect()
          } catch {
            stream.errorMessage = error.localizedDescription
          }
        }
      }
      Button("가짜 안경 해제") { MockGlassesHelper.disconnect() }
    } header: {
      Text("테스트용 (실제 안경 없이)")
    } footer: {
      Text("가짜 안경을 연결한 뒤 ② 세션 시작 → ③ 스트림 시작을 누르세요.")
    }
  }
  #endif

  // MARK: - helpers

  private var errorBinding: Binding<Bool> {
    Binding(
      get: { wearables.errorMessage != nil || stream.errorMessage != nil },
      set: { shown in
        if !shown {
          wearables.errorMessage = nil
          stream.errorMessage = nil
        }
      }
    )
  }
}
