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

  var body: some View {
    NavigationStack {
      List {
        previewSection
        registrationSection
        sessionSection
        streamSection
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
      ZStack {
        Rectangle().fill(.black)
        if let frame = stream.latestFrame {
          Image(uiImage: frame)
            .resizable()
            .scaledToFit()
        } else {
          Text("프레임 없음")
            .foregroundStyle(.secondary)
        }
      }
      .aspectRatio(9.0 / 16.0, contentMode: .fit)
      .frame(maxHeight: 360)
      .frame(maxWidth: .infinity)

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
