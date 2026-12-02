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
        riskSection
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
      RiskBanner(decision: stream.decision, state: stream.decisionState)
        .listRowInsets(EdgeInsets())
        .listRowBackground(Color.clear)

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

  // MARK: - 위험 판단 (서버 decision_logic)

  private var riskSection: some View {
    Section("위험 판단 (서버 decision_logic)") {
      let d = stream.decision
      LabeledContent("상태") {
        switch stream.decisionState {
        case .noData: Text("결과 대기")
        case .stale: Text("끊김 (판단 불가)")
        case .ok: Text(d?.status ?? "서버 판단 없음")
        }
      }
      if let d {
        LabeledContent("사유", value: RiskVisuals.reasonText(d.reason))
        LabeledContent("경고") {
          Text(RiskVisuals.levelText(d.level)).fontWeight(.bold)
        }
        LabeledContent(
          "방향 (장애물 위치)",
          value: RiskVisuals.directionText(d.command?.direction ?? d.target?.direction))
        LabeledContent("대상", value: d.target.map(RiskVisuals.targetText) ?? "-")
        if let t = d.target, let lo = t.lateralMinM, let hi = t.lateralMaxM {
          LabeledContent("대상 좌우 범위 (몸 기준)", value: String(format: "%+.2f ~ %+.2f m", lo, hi))
        }
        if let c = d.command {
          let motors = c.motors ?? []
          LabeledContent("진동 명령", value: motors.isEmpty ? "없음" : motors.joined(separator: " "))
          let seq = c.commandSeq.map { String($0) } ?? "-"
          let valid = c.validForMs.map { String($0) } ?? "-"
          let changed = c.changed == true ? " · 바뀜" : ""
          LabeledContent("명령 번호 · 유효 시간", value: "#\(seq) · \(valid) ms\(changed)")
        }
        let counts = Dictionary(grouping: d.objectList, by: { $0.status ?? "unknown" }).mapValues(\.count)
        LabeledContent(
          "물체 판단",
          value:
            "후보 \(counts["candidate"] ?? 0) · 관찰 \(counts["watch"] ?? 0) · 제외 \(counts["excluded"] ?? 0) · 판단 불가 \(counts["unknown"] ?? 0)"
        )
        LabeledContent(
          "판단 시간 (서버)",
          value: stream.latestResult?.server?.decision.map { String(format: "%.2f ms", $0) } ?? "—")
      } else {
        Text("서버 응답에 판단 결과가 없습니다. 서버에서 decision_logic을 불러왔는지 /health의 decision 항목을 확인하세요.")
          .font(.caption)
          .foregroundStyle(.secondary)
      }
      Text(
        "기준은 서버 decision_logic 설정입니다 (기본: 예고 4.0m · 일반 3.0m · 긴급 2.0m · 정지 1.2m 이하, 진행 경로 = 몸 폭 0.8m + 좌우 여유 0.1m, 중앙 구간 ±0.1m). 서버 /health의 decision 항목에서 실제 값을 확인할 수 있습니다. 방향은 장애물이 있는 위치이며 피할 방향이 아닙니다."
      )
      .font(.caption)
      .foregroundStyle(.secondary)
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

      LabeledContent("조끼") {
        Text(stream.vestStatus.text).foregroundStyle(vestColor)
      }

      NavigationLink("지연 측정 화면 (안경 → 폰)") {
        LatencyClockView(stream: stream)
      }

      NavigationLink("회피 판단 (위에서 본 그림)") {
        DecisionMapView(stream: stream)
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

  private var vestColor: Color {
    switch stream.vestStatus {
    case .ready: RiskVisuals.offColor
    case .bluetoothOff, .unauthorized, .error: RiskVisuals.urgentColor
    case .idle: Color.secondary
    case .searching, .connecting: RiskVisuals.normalColor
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
      latencyRow("판단 (decision)", .decision)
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
