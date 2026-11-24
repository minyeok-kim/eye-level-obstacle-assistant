//
// GlassesStreamManager.kt  (iOS: Wearables/GlassesStreamManager.swift)
//
// [2단계] 안경과 세션을 열고  →  [3단계] 카메라 스트림을 켜서 프레임을 받는다.
//
//   DeviceSession : 안경과의 "연결". 먼저 시작해서 STARTED 상태가 돼야 카메라를 붙일 수 있다.
//   Camera/Stream : 세션에 붙이는 카메라 기능. stream.start() 하면 프레임이 계속 들어온다.
//   VideoFrame    : 프레임 한 장. compressVideo = false면 SDK가 디코딩한 YUV(I420) 바이트가 들어 있다.
//
// 프레임은 백그라운드 스레드에서 처리하고, 화면 갱신만 메인으로 넘긴다.
//

package com.example.glassframe.wearables

import android.app.Application
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.glassframe.processing.Decision
import com.example.glassframe.processing.DecisionGeometry
import com.example.glassframe.processing.DemoTarget
import com.example.glassframe.processing.DetectionResult
import com.example.glassframe.processing.FrameProcessor
import com.example.glassframe.processing.FrameUploader
import com.example.glassframe.processing.GlassFrame
import com.example.glassframe.processing.StreamingService
import com.example.glassframe.processing.YuvConverter
import com.example.glassframe.processing.uptimeSeconds
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 위험 판단 표시 상태: 서버 결과를 아직 못 받음 / 판단 중 / 결과가 끊김(판단 불가) */
enum class DecisionState {
  NO_DATA,
  OK,
  STALE,
}

/** 스트림 해상도 (SDK의 VideoQuality를 화면용으로 감싼 것) */
enum class StreamQuality(val label: String, val sdkValue: VideoQuality, val width: Int, val height: Int) {
  LOW("Low 360×640", VideoQuality.LOW, 360, 640),
  MEDIUM("Medium 504×896", VideoQuality.MEDIUM, 504, 896),
  HIGH("High 720×1280", VideoQuality.HIGH, 720, 1280);

  companion object {
    /** 실제 프레임 크기 → 해상도 단계 (없으면 null) */
    fun of(width: Int, height: Int): StreamQuality? = entries.firstOrNull { it.width == width && it.height == height }
  }
}

class GlassesStreamManager(application: Application) : AndroidViewModel(application) {
  // MARK: 화면에 보여줄 상태

  /** 연결 가능한 안경이 있는지 */
  var hasActiveDevice by mutableStateOf(false)
    private set

  var sessionState by mutableStateOf(DeviceSessionState.IDLE)
    private set

  var streamState by mutableStateOf(StreamState.STOPPED)
    private set

  /** 가장 최근 프레임 (미리보기용) */
  var latestFrame by mutableStateOf<Bitmap?>(null)
    private set

  var stats by mutableStateOf(FrameProcessor.Stats())
    private set

  /** 서버 전송 지표 (왕복 지연, 처리 시간, 전송 FPS 등) */
  var upload by mutableStateOf(FrameUploader.Metrics())
    private set

  /** 가장 최근의 유효한 서버 결과 (박스, ID, 거리, 해당 프레임) */
  var latestResult by mutableStateOf<DetectionResult?>(null)
    private set

  /**
   * 가장 최근 위험 판단. 서버가 decision_logic(DecisionEngine)으로 프레임마다 계산해 보낸 결과 그대로다.
   * 앱은 판단하지 않고 보여 주기만 한다. 서버에서 판단을 끄면 null.
   */
  var decision by mutableStateOf<Decision?>(null)
    private set

  /** 결과를 받는 중인지, 끊겼는지 (끊기면 "판단 불가". 안전하다는 뜻이 아니다) */
  var decisionState by mutableStateOf(DecisionState.NO_DATA)
    private set

  /** 서버 판단 설정 (경고 거리·진행 경로 폭). 서버에 연결될 때 /health에서 받는다. 받기 전에는 기본값. */
  var decisionGeometry by mutableStateOf(DecisionGeometry.DEFAULT)
    private set

  var errorMessage by mutableStateOf<String?>(null)
  /** 안경 안의 DAT 앱이 오래돼 세션이 거부됐다 → 화면에 "안경 앱 업데이트" 버튼을 보여 준다 */
  var glassesAppUpdateRequired by mutableStateOf(false)
    private set
  /** 카메라 권한이 없을 때 "Meta AI 앱으로 이동할까요?" 확인창을 띄우기 위한 플래그 */
  var showCameraPermissionPrompt by mutableStateOf(false)

  // MARK: 스트림 설정 (스트림 시작 전에 바꿀 수 있음)

  /** 낮을수록 블루투스 압축이 덜 돼서 프레임당 화질은 오히려 좋아진다 */
  var quality by mutableStateOf(StreamQuality.LOW)
  /** 허용값: 2, 7, 15, 24, 30 */
  var frameRate by mutableIntStateOf(15)

  // MARK: 시연 기록
  //   [시연 시작] ~ [시연 종료] 사이에만 기록 서버(UploaderConfig.RECORD_PORT)로 보낸다.
  //   서버는 시연마다 폴더를 하나 만들어 프레임·서버 결과(위험 판단 포함)·깊이 맵을 저장한다.
  //   앱이 하는 일(탐지·위험 판단 표시)은 평소와 같고 보내는 곳만 다르다.

  /** 시연 이름 (실험 조건). 시작 전에 입력하고, 서버 저장 폴더 이름에 들어간다. */
  var demoName by mutableStateOf("")
  var demoActive by mutableStateOf(false)
    private set
  /** 시연 시작 시각 (단조 시계, 경과 시간 표시용) */
  var demoStartedUptime by mutableStateOf(0.0)
    private set
  /** 기록 서버가 알려 준 저장 폴더. 받기 전(서버 연결 전)에는 null */
  var demoFolder by mutableStateOf<String?>(null)
    private set
  /** 직전에 끝난 시연의 저장 폴더 */
  var lastDemoFolder by mutableStateOf<String?>(null)
    private set
  private var demoId: String? = null

  // MARK: 파생 상태

  val hasSession: Boolean
    get() =
        when (sessionState) {
          DeviceSessionState.STARTING,
          DeviceSessionState.STARTED,
          DeviceSessionState.PAUSED,
          DeviceSessionState.STOPPING -> true
          else -> false
        }

  val isSessionStarted: Boolean
    get() = sessionState == DeviceSessionState.STARTED

  val hasStream: Boolean
    get() = streamState != StreamState.STOPPED && streamState != StreamState.CLOSED

  val streamStateText: String
    get() =
        when (streamState) {
          StreamState.PAUSED -> "paused (안경 옆면을 탭하면 재개)"
          else -> streamState.name.lowercase()
        }

  // MARK: 내부

  /** 프레임 연산 담당. 나중에 진동 연산은 이 클래스에 붙인다. */
  val frameProcessor = FrameProcessor()

  /** Wearables.initialize 뒤에 만들어야 해서 startMonitoring에서 채운다 */
  private var deviceSelector: DeviceSelector? = null
  private var deviceSession: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null

  private val sessionJobs = ArrayList<Job>()
  private val streamJobs = ArrayList<Job>()
  private var unexpectedSizeReported = false

  // 프레임 순서가 섞이지 않도록 한 번에 하나만 처리한다
  @OptIn(ExperimentalCoroutinesApi::class)
  private val frameDispatcher = Dispatchers.Default.limitedParallelism(1)

  init {
    frameProcessor.uploader.setHandlers(
        onMetrics = { metrics -> viewModelScope.launch(Dispatchers.Main) { upload = metrics } },
        onResult = { result -> viewModelScope.launch(Dispatchers.Main) { apply(result) } },
        onDemoSaved = { saved ->
          viewModelScope.launch(Dispatchers.Main) { if (saved.demoId == demoId) demoFolder = saved.folder }
        },
        onDecisionGeometry = { geo ->
          viewModelScope.launch(Dispatchers.Main) { if (geo != null) decisionGeometry = geo }
        },
    )
    // 서버 결과가 끊겼는지 0.1초마다 확인 (끊기면 "판단 불가"로 바뀐다)
    viewModelScope.launch {
      while (true) {
        delay(100)
        val r = latestResult ?: continue
        decisionState =
            if (uptimeSeconds() - r.receivedUptime > DECISION_STALE_SECONDS) DecisionState.STALE
            else DecisionState.OK
      }
    }
  }

  private fun resetDecision() {
    decision = null
    decisionState = DecisionState.NO_DATA
  }

  /** Wearables.initialize 뒤에 부른다 */
  fun startMonitoring() {
    if (deviceSelector != null) return
    // 연결된 안경 중 사용 가능한 것을 자동으로 고르는 선택기
    val selector = AutoDeviceSelector()
    deviceSelector = selector
    viewModelScope.launch {
      selector.activeDeviceFlow().collect { device -> hasActiveDevice = device != null }
    }
  }

  /** 서버 결과(박스·거리·위험 판단)를 화면 상태에 반영하고, 화면까지 넘어온 시간을 지연 통계에 더한다. */
  private fun apply(result: DetectionResult) {
    latestResult = result
    decision = result.decision
    decisionState = DecisionState.OK
    val uiMs = (uptimeSeconds() - result.receivedUptime) * 1000
    frameProcessor.uploader.recordUI(uiMs, result.totalBeforeUiMs)
  }

  // MARK: - 시연 기록

  /** 스트림 중에만 시작할 수 있다. 이름을 비워 두면 "시연"으로 저장된다. */
  fun startDemo() {
    if (!hasStream || demoActive) return
    val id = UUID.randomUUID().toString().take(8)
    demoId = id
    demoActive = true
    demoFolder = null
    demoStartedUptime = uptimeSeconds()
    frameProcessor.uploader.switchDemo(DemoTarget(id, demoName.trim().ifEmpty { "시연" }))
  }

  fun stopDemo() {
    if (!demoActive) return
    demoActive = false
    lastDemoFolder = demoFolder
    demoId = null
    frameProcessor.uploader.switchDemo(null)
  }

  // MARK: - 2단계: 세션

  fun startSession() {
    val selector = deviceSelector ?: return
    if (hasSession) return
    Wearables.createSession(selector)
        .onSuccess { session ->
          deviceSession = session
          // start() 전에 구독해야 초기 상태 변화를 놓치지 않는다
          observeSession(session)
          sessionState = DeviceSessionState.STARTING
          session.start()
        }
        .onFailure { error, _ ->
          errorMessage = error.description
          noteSessionError(error)
          sessionState = DeviceSessionState.IDLE
          cleanupSession()
        }
  }

  fun endSession() {
    val session = deviceSession ?: return
    sessionState = DeviceSessionState.STOPPING
    // 세션을 끄면 붙어 있던 카메라/스트림도 같이 꺼진다
    session.stop()
  }

  private fun observeSession(session: DeviceSession) {
    sessionJobs += viewModelScope.launch {
      session.state.collect { state ->
        sessionState = state
        if (state == DeviceSessionState.STARTED) glassesAppUpdateRequired = false
        if (state == DeviceSessionState.STOPPED) cleanupSession()
      }
    }
    sessionJobs += viewModelScope.launch {
      session.errors.collect { error ->
        errorMessage = error.description
        noteSessionError(error)
      }
    }
  }

  private fun noteSessionError(error: DeviceSessionError) {
    Log.w(TAG, "세션 에러: $error (상태 $sessionState)")
    when (error) {
      DeviceSessionError.DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED -> glassesAppUpdateRequired = true
      // 시작 도중 안경이 끊으면 대개 안경 앱 버전 문제다 (SDK가 이 에러로 덮어쓰는 경우가 있다)
      DeviceSessionError.SESSION_ENDED_BY_DEVICE ->
          if (sessionState != DeviceSessionState.STARTED) glassesAppUpdateRequired = true
      else -> {}
    }
  }

  private fun cleanupSession() {
    sessionJobs.forEach { it.cancel() }
    sessionJobs.clear()
    deviceSession = null
  }

  // MARK: - 3단계: 카메라 스트림

  /** 카메라 권한부터 확인하고, 있으면 바로 스트림 시작. 없으면 확인창을 띄운다. */
  fun startStream() {
    if (!isSessionStarted) {
      errorMessage = "먼저 세션을 시작하세요."
      return
    }
    if (camera != null) return

    viewModelScope.launch {
      Wearables.checkPermissionStatus(Permission.CAMERA)
          .onSuccess { status ->
            if (status == PermissionStatus.Granted) beginStream()
            else showCameraPermissionPrompt = true
          }
          .onFailure { error, _ -> errorMessage = error.description }
    }
  }

  /** 확인창에서 "허용하러 가기"를 누른 경우: Meta AI 앱으로 이동해 카메라 권한 요청 */
  fun requestCameraPermissionAndStart(requestPermission: suspend (Permission) -> PermissionStatus) {
    showCameraPermissionPrompt = false
    if (!isSessionStarted || camera != null) return
    viewModelScope.launch {
      if (requestPermission(Permission.CAMERA) == PermissionStatus.Granted) {
        beginStream()
      } else {
        errorMessage = "카메라 권한이 거부되었습니다."
      }
    }
  }

  private fun beginStream() {
    val session = deviceSession ?: return
    if (camera != null) return
    unexpectedSizeReported = false
    // 화면이 꺼져도 스트림이 유지되도록 포그라운드 서비스를 함께 켠다
    StreamingService.start(getApplication())

    // compressVideo = false: SDK가 디코딩까지 해준 YUV 프레임 (iOS의 .raw에 해당)
    val config =
        StreamConfiguration(
            videoQuality = quality.sdkValue,
            frameRate = frameRate,
            compressVideo = false,
        )

    session
        .addCamera(config)
        .onSuccess { newCamera ->
          camera = newCamera
          stream = newCamera.stream
          frameProcessor.reset()
          resetDecision()
          frameProcessor.uploader.start()
          observeStream(newCamera.stream)
          streamState = StreamState.STARTING
          newCamera.stream.start().onFailure { error, _ ->
            errorMessage = error.description
            clearStreamResources()
          }
        }
        .onFailure { error, _ ->
          StreamingService.stop(getApplication())
          errorMessage = error.description
        }
  }

  /** 스트림만 끄고 세션은 유지 (다시 startStream 가능) */
  fun stopStream() {
    val active = camera ?: return
    streamState = StreamState.STOPPING
    active.stop()
  }

  /** 스트리밍 중 사진 한 장 캡처 */
  fun capturePhoto() {
    val active = stream ?: return
    if (streamState != StreamState.STREAMING) return
    viewModelScope.launch {
      active
          .capturePhoto()
          .onSuccess { photo ->
            // TODO: 필요하면 고화질 사진을 저장하거나 PC로 전송
            Log.i(TAG, "사진 수신: $photo")
          }
          .onFailure { error, _ -> errorMessage = error.description }
    }
  }

  private fun observeStream(stream: Stream) {
    streamJobs += viewModelScope.launch {
      // state는 구독하자마자 현재 값(STOPPED)을 주므로, 한 번이라도 켜진 뒤의 종료만 처리한다
      var hasBeenActive = false
      stream.state.collect { state ->
        streamState = state
        val isTerminal = state == StreamState.STOPPED || state == StreamState.CLOSED
        if (!isTerminal) {
          hasBeenActive = true
        } else if (hasBeenActive) {
          clearStreamResources()
        }
      }
    }

    // ★ 핵심: 프레임이 들어올 때마다 호출됨
    streamJobs += viewModelScope.launch(frameDispatcher) {
      stream.videoStream.collect { handleFrame(it) }
    }

    streamJobs += viewModelScope.launch {
      stream.errorStream.collect { error -> errorMessage = error.description }
    }
  }

  private fun handleFrame(videoFrame: VideoFrame) {
    if (videoFrame.isCompressed || videoFrame.isCodecConfig) return
    val frame = videoFrame.toGlassFrame() ?: return

    // 연산은 여기(백그라운드)에서. 메인 스레드를 막으면 화면이 멈춘다.
    val newStats = frameProcessor.process(frame)

    viewModelScope.launch(Dispatchers.Main) {
      latestFrame = frame.bitmap
      stats = newStats
    }
  }

  /** SDK 버퍼는 재사용될 수 있으므로 여기서 복사한다. 크기가 I420과 다르면 null. */
  private fun VideoFrame.toGlassFrame(): GlassFrame? {
    val source = buffer.duplicate()
    if (source.remaining() != YuvConverter.expectedSize(width, height)) {
      Log.e(TAG, "예상과 다른 프레임 크기: ${source.remaining()} bytes, ${width}x$height")
      if (!unexpectedSizeReported) {
        unexpectedSizeReported = true
        val message = "프레임 크기가 I420과 다릅니다: ${source.remaining()} bytes, ${width}x$height"
        viewModelScope.launch(Dispatchers.Main) { errorMessage = message }
      }
      return null
    }
    val i420 = ByteArray(source.remaining()).also { source.get(it) }
    val nv21 = YuvConverter.i420ToNv21(i420, width, height)
    val argb = YuvConverter.nv21ToArgb(nv21, width, height)
    val bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
    return GlassFrame(nv21, width, height, bitmap)
  }

  private fun clearStreamResources() {
    stopDemo() // 스트림이 끝나면 시연도 끝낸다
    streamJobs.forEach { it.cancel() }
    streamJobs.clear()
    StreamingService.stop(getApplication())
    // 스트림이 스스로 멈춘 경우에도 카메라를 닫아야 다음 addCamera가 된다
    closeCapability(camera)
    camera = null
    stream = null
    streamState = StreamState.STOPPED
    latestFrame = null
    latestResult = null
    resetDecision()
    frameProcessor.uploader.stop()
    upload = FrameUploader.Metrics()
  }

  private fun closeCapability(capability: Closeable?) {
    capability?.close()
  }

  override fun onCleared() {
    super.onCleared()
    if (camera != null) StreamingService.stop(getApplication())
    closeCapability(camera)
    deviceSession?.stop()
    frameProcessor.uploader.close()
  }

  companion object {
    private const val TAG = "GlassFrame"
    val ALLOWED_FRAME_RATES = listOf(2, 7, 15, 24, 30)
    /** 이 시간(초) 넘게 서버 결과가 없으면 "판단 불가" (decision_logic의 stale_after_s와 같은 값) */
    const val DECISION_STALE_SECONDS = 1.0
  }
}
