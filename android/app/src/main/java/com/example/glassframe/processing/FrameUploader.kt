//
// FrameUploader.kt  (iOS: Processing/FrameUploader.swift)
//
// 안경 프레임을 JPEG으로 압축해서 GPU 서버(WebSocket)로 보내고, 응답(탐지 결과)을 받는다.
//
// 동작 요약
//   - submit(frame)은 프레임 수신 스레드에서 프레임마다 호출된다. 여기서는 "보낼 수 있는지"만 먼저 검사한다.
//       · 서버에 연결돼 있고 처리 중인 프레임이 MAX_IN_FLIGHT 미만이면 → 바로 전송 (이때만 JPEG 인코딩)
//       · 아니면 → 대기 슬롯 1개에 최신 프레임을 덮어쓴다 (이전 대기 프레임은 버림)
//   - 응답이 오거나 타임아웃 되면 슬롯이 비고, 대기 중인 최신 프레임이 있으면 바로 이어서 보낸다.
//   - 응답이 계속 안 오면 연결을 끊고 재연결한다 (지수 백오프).
//   - 너무 늦게 도착했거나 순서가 뒤바뀐 응답은 결과로 쓰지 않고 버린다.
//
// 전송 형식과 응답 형식은 WireProtocol.kt 참고.
//

package com.example.glassframe.processing

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder

// MARK: - 설정 (값은 여기서만 바꾼다)

object UploaderConfig {
  /**
   * Tailscale 주소. 평문(ws://) 연결이라 res/xml/network_security_config.xml에 같은 주소가 들어 있어야 한다.
   * 서버 주소를 바꾸면 두 곳을 같이 바꿀 것.
   */
  const val SERVER_HOST = "100.95.70.55"
  /** 평소 서버 (app_server, glass-server 서비스) */
  const val SERVER_PORT = 8000
  /** 시연 기록 서버 (depth/test/record_server.py). [시연 시작]을 누르면 [시연 종료]까지 이쪽으로 보낸다. */
  const val RECORD_PORT = 8001

  /** 시연 중이면 기록 서버 주소 + 시연 ID·이름 (서버가 이 값으로 저장 폴더를 정한다) */
  fun serverUrl(demo: DemoTarget?): String =
      if (demo == null) "ws://$SERVER_HOST:$SERVER_PORT/ws"
      else
          "ws://$SERVER_HOST:$RECORD_PORT/ws?demo=${URLEncoder.encode(demo.id, "UTF-8")}" +
              "&name=${URLEncoder.encode(demo.name, "UTF-8")}"

  /** 연결한 서버의 상태 주소. 판단 설정(경고 거리·진행 경로 폭)을 여기서 받아 [회피 판단] 창 그림에 쓴다. */
  fun healthUrl(demo: DemoTarget?): String =
      "http://$SERVER_HOST:${if (demo == null) SERVER_PORT else RECORD_PORT}/health"

  /** JPEG 시작 품질. MAX_JPEG_BYTES를 넘으면 품질을 낮춰서 다시 압축한다. */
  const val JPEG_QUALITY = 0.7
  const val MAX_JPEG_BYTES = 60_000
  /** 응답을 기다리는 프레임을 동시에 몇 장까지 둘지 */
  const val MAX_IN_FLIGHT = 2
  /** 이 시간 안에 응답이 없으면 유실로 처리 (초) */
  const val RESPONSE_TIMEOUT = 1.0
  /**
   * 이 시간보다 늦게 도착한 응답은 결과로 쓰지 않음 (초).
   * 야외 시연(LTE 핫스팟)은 왕복이 0.5초를 자주 넘어 0.5 → 0.8로 늘렸다. RESPONSE_TIMEOUT(1.0)보다 작아야 한다.
   */
  const val RESULT_TTL = 0.8
  const val MAX_CONSECUTIVE_TIMEOUTS = 3
  const val RECONNECT_BASE_DELAY = 0.5
  const val RECONNECT_MAX_DELAY = 5.0
  /**
   * 안경 → 폰 지연 (ms). 프레임마다는 잴 수 없어서 따로 측정한 중앙값을 상수로 더한다.
   * 지금 값은 iPhone에서 잰 값(30 FPS, 10회 중앙값)이다. Android 폰에서 지연 측정 화면으로 다시 재서 바꿀 것.
   */
  const val GLASSES_TO_PHONE_MS = 168.0
}

/** 시연 하나. id는 시연마다 새로 만들고, 연결이 잠깐 끊겼다 다시 붙어도 같은 id라 같은 폴더에 이어서 저장된다. */
data class DemoTarget(val id: String, val name: String)

/** 기록 서버가 시연 연결을 받으면 알려 주는 저장 위치 */
data class DemoSaved(val demoId: String, val folder: String, val resumed: Boolean)

/** 단조 시계 (초). 지연 계산용 */
fun uptimeSeconds(): Double = SystemClock.elapsedRealtimeNanos() / 1e9

/** 지연 분석에 쓰는 단계 */
enum class LatencyStage {
  WAIT, // 폰: 프레임 도착 ~ 인코딩 시작 (대기 슬롯 포함)
  ENCODE, // 폰: JPEG 인코딩
  NETWORK, // 업로드 + 다운로드 합산 (왕복 - 서버 합계)
  SERVER_QUEUE, // 서버: 수신 ~ 처리 시작
  DECODE, // 서버: JPEG 디코딩
  DETECT_TRACK, // 서버: 탐지 + 추적
  DEPTH, // 서버: 거리 추정 (계산한 프레임만)
  POST, // 서버: 결과 정리
  DECISION, // 서버: 위험 판단 (decision_logic)
  SERVER_TOTAL, // 서버 합계
  UI, // 폰: 응답 수신 ~ 화면 반영 시작
  TOTAL, // 안경 → 화면 반영까지 합계 (진동 출력 제외)
}

data class StageStat(val avg: Double, val p95: Double, val last: Double, val count: Int)

/** 유효하다고 판단된(너무 늦지 않고 순서가 맞는) 서버 결과 */
class DetectionResult(
    val frameId: Long,
    /** 프레임을 보낸 뒤 이 결과가 도착할 때까지 걸린 시간 (ms, 폰 시계 기준) */
    val ageMs: Double,
    val processingMs: Double?,
    val detections: List<Detection>,
    /** 서버 decision_logic의 위험 판단 (서버에서 꺼져 있으면 null) */
    val decision: Decision?,
    val server: ServerTiming?,
    /** 이 결과가 나온 프레임. 미리보기에서 박스를 정확히 맞춰 그리려고 보관한다. */
    val image: Bitmap,
    val receivedUptime: Double,
    /** 안경→폰 상수부터 응답 수신까지의 합 (화면 반영 시간 제외) */
    val totalBeforeUiMs: Double,
)

// MARK: - 업로더

class FrameUploader {
  data class Metrics(
      val isConnected: Boolean = false,
      /** 최근 왕복 지연 / 이동 평균 (보낸 시점 ~ 응답 도착, ms) */
      val rttMs: Double = 0.0,
      val rttAvgMs: Double = 0.0,
      /** 서버가 보고한 처리 시간 (ms) */
      val processingMs: Double = 0.0,
      val sendFPS: Double = 0.0,
      val responseFPS: Double = 0.0,
      /** 대기 슬롯에서 덮어써져 보내지 못한 프레임 수 */
      val skipped: Int = 0,
      val timeouts: Int = 0,
      /** 늦게 왔거나 순서가 뒤바뀌어 버린 응답 수 */
      val discarded: Int = 0,
      val jpegBytes: Int = 0,
      val detectionCount: Int = 0,
      /** 연결 진단용: 접속 시도 횟수와 마지막 실패 사유 */
      val connectAttempts: Int = 0,
      val lastError: String = "",
      /** 최근 120개 응답 기준 단계별 지연 (평균, p95, 최근값) */
      val stages: Map<LatencyStage, StageStat> = emptyMap(),
  )

  private class QueuedFrame(
      val id: Long,
      val frame: GlassFrame,
      val capturedAtMs: Long,
      /** 폰이 프레임을 받은 시점 (단조 시계, 지연 계산용) */
      val arrivedUptime: Double,
  )

  private class Pending(
      val sentAt: Double,
      val image: Bitmap,
      val waitMs: Double,
      val encodeMs: Double,
  )

  // iOS의 actor 대신, 한 번에 하나만 실행되는 코루틴 범위를 쓴다.
  // 아래 private 상태는 모두 이 범위 안에서만 만진다. (gate만 예외: 프레임 스레드도 쓰므로 락으로 보호)
  @OptIn(ExperimentalCoroutinesApi::class)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

  private val gateLock = Any()
  private var gateActive = false
  private var gateConnected = false
  private var gateInFlight = 0
  private var gateWaiting: QueuedFrame? = null
  private var gateNextId = 0L
  private var gateSkipped = 0

  private val client =
      OkHttpClient.Builder()
          .connectTimeout(5, TimeUnit.SECONDS)
          .readTimeout(0, TimeUnit.SECONDS) // 응답 유실은 sweepTimeouts가 판단한다
          .build()
  /** 시연 중이면 기록 서버로 보낸다 (null = 평소 서버). switchDemo로만 바꾼다. */
  @Volatile private var demo: DemoTarget? = null

  private var socket: WebSocket? = null
  private var connectionJob: Job? = null
  private var housekeepingJob: Job? = null
  private val pending = HashMap<Long, Pending>()
  private var consecutiveTimeouts = 0
  private var lastAppliedId: Long? = null
  private var metrics = Metrics()
  private var rttInitialized = false
  private val samples = HashMap<LatencyStage, ArrayDeque<Double>>()

  private var sentCount = 0
  private var responseCount = 0
  private var timeoutCount = 0
  private var discardedCount = 0
  private var lastSentSnapshot = 0
  private var lastResponseSnapshot = 0
  private var lastTick = 0.0

  @Volatile private var onMetrics: ((Metrics) -> Unit)? = null
  @Volatile private var onResult: ((DetectionResult) -> Unit)? = null

  @Volatile private var onDemoSaved: ((DemoSaved) -> Unit)? = null
  @Volatile private var onDecisionGeometry: ((DecisionGeometry?) -> Unit)? = null

  fun setHandlers(
      onMetrics: (Metrics) -> Unit,
      onResult: (DetectionResult) -> Unit,
      onDemoSaved: (DemoSaved) -> Unit = {},
      onDecisionGeometry: (DecisionGeometry?) -> Unit = {},
  ) {
    this.onMetrics = onMetrics
    this.onResult = onResult
    this.onDemoSaved = onDemoSaved
    this.onDecisionGeometry = onDecisionGeometry
  }

  /** 연결된 서버의 /health에서 판단 설정을 받는다. 실패하면 null (화면은 기본값으로 그린다). */
  private fun fetchDecisionGeometry(target: DemoTarget?) {
    client
        .newCall(Request.Builder().url(UploaderConfig.healthUrl(target)).build())
        .enqueue(
            object : okhttp3.Callback {
              override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onDecisionGeometry?.invoke(null)
              }

              override fun onResponse(call: okhttp3.Call, response: Response) {
                val body = response.use { if (it.isSuccessful) it.body?.string() else null }
                onDecisionGeometry?.invoke(body?.let(WireProtocol::parseHealthDecision))
              }
            })
  }

  // MARK: 시연 기록

  /**
   * 시연 시작(target) / 종료(null). 스트림 중이면 바로 그 서버로 다시 연결한다.
   * 시작: 평소 서버 → 기록 서버, 종료: 기록 서버 → 평소 서버. 연결을 끊는 순간이 시연의 시작·끝이다.
   */
  fun switchDemo(target: DemoTarget?) {
    scope.launch {
      demo = target
      if (connectionJob == null) return@launch // 스트림 전이면 다음 start()에 적용
      connectionJob?.cancel()
      socket?.cancel()
      socket = null
      synchronized(gateLock) {
        gateConnected = false
        gateInFlight = 0
      }
      pending.clear()
      metrics = metrics.copy(isConnected = false)
      publish()
      connectionJob = scope.launch { connectLoop() }
    }
  }

  // MARK: 시작 / 종료

  fun start() {
    scope.launch {
      if (connectionJob != null) return@launch
      synchronized(gateLock) {
        resetGate()
        gateActive = true
      }
      pending.clear()
      resetCounters()
      connectionJob = scope.launch { connectLoop() }
      housekeepingJob = scope.launch { housekeepingLoop() }
    }
  }

  fun stop() {
    scope.launch { stopNow() }
  }

  /** 앱 종료 시. 이후에는 다시 시작할 수 없다. */
  fun close() {
    scope.launch {
      stopNow()
      client.dispatcher.executorService.shutdown()
      scope.cancel()
    }
  }

  private fun stopNow() {
    connectionJob?.cancel()
    connectionJob = null
    housekeepingJob?.cancel()
    housekeepingJob = null
    synchronized(gateLock) { resetGate() }
    socket?.cancel()
    socket = null
    pending.clear()
    metrics = metrics.copy(isConnected = false)
    publish()
  }

  private fun resetGate() {
    gateActive = false
    gateConnected = false
    gateInFlight = 0
    gateWaiting = null
    gateNextId = 0
    gateSkipped = 0
  }

  // MARK: 프레임 제출 (프레임 수신 스레드에서 호출)

  /** 프레임마다 호출된다. 가볍게 끝나야 한다 (인코딩은 보낼 수 있을 때만, 다른 곳에서). */
  fun submit(frame: GlassFrame) {
    val nowMs = System.currentTimeMillis()
    val arrived = uptimeSeconds()
    val toSend =
        synchronized(gateLock) {
          if (!gateActive) return
          val queued = QueuedFrame(gateNextId, frame, nowMs, arrived)
          gateNextId = (gateNextId + 1) and 0xFFFFFFFFL
          if (gateConnected && gateInFlight < UploaderConfig.MAX_IN_FLIGHT) {
            gateInFlight += 1
            queued
          } else {
            // 보낼 수 없으면 최신 프레임 1장만 대기시킨다 (이전 대기 프레임은 버림)
            if (gateWaiting != null) gateSkipped += 1
            gateWaiting = queued
            null
          }
        }
    if (toSend != null) scope.launch { transmit(toSend) }
  }

  // MARK: 전송

  private fun transmit(queued: QueuedFrame) {
    val ws = socket
    if (ws == null) {
      releaseSlot()
      return
    }
    val encodeStart = uptimeSeconds()
    val jpeg = encodeJPEG(queued.frame)
    if (jpeg == null) {
      releaseSlot()
      return
    }
    val packet =
        WireProtocol.makePacket(
            queued.id, queued.capturedAtMs, queued.frame.width, queued.frame.height, jpeg)

    val preparedAt = uptimeSeconds()
    pending[queued.id] =
        Pending(
            sentAt = preparedAt,
            image = queued.frame.bitmap,
            waitMs = (encodeStart - queued.arrivedUptime) * 1000,
            encodeMs = (preparedAt - encodeStart) * 1000,
        )
    metrics = metrics.copy(jpegBytes = jpeg.size)
    if (ws.send(packet.toByteString())) {
      sentCount += 1
    } else {
      pending.remove(queued.id)
      releaseSlot()
      // 소켓이 닫히면서 재연결이 시작된다
      ws.cancel()
    }
  }

  /** 처리 중이던 슬롯을 비우고, 대기 중인 최신 프레임이 있으면 이어서 보낸다. */
  private fun releaseSlot() {
    val next =
        synchronized(gateLock) {
          gateInFlight = max(0, gateInFlight - 1)
          val waiting = gateWaiting
          if (gateActive &&
              gateConnected &&
              gateInFlight < UploaderConfig.MAX_IN_FLIGHT &&
              waiting != null) {
            gateWaiting = null
            gateInFlight += 1
            waiting
          } else {
            null
          }
        }
    if (next != null) scope.launch { transmit(next) }
  }

  private fun encodeJPEG(frame: GlassFrame): ByteArray? {
    val image = YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
    val rect = Rect(0, 0, frame.width, frame.height)
    fun compress(quality: Double): ByteArray? {
      val out = ByteArrayOutputStream(UploaderConfig.MAX_JPEG_BYTES)
      return if (image.compressToJpeg(rect, (quality * 100).toInt(), out)) out.toByteArray()
      else null
    }

    var quality = UploaderConfig.JPEG_QUALITY
    var data = compress(quality)
    var retries = 0
    while (data != null &&
        data.size > UploaderConfig.MAX_JPEG_BYTES &&
        retries < 3 &&
        quality > 0.3) {
      quality *= 0.75
      data = compress(quality)
      retries += 1
    }
    return data
  }

  // MARK: 연결 / 재연결

  private suspend fun connectLoop() {
    var attempt = 0
    while (currentCoroutineContext().isActive) {
      val opened = CompletableDeferred<Throwable?>()
      val closed = CompletableDeferred<Unit>()
      val ws =
          client.newWebSocket(
              Request.Builder().url(UploaderConfig.serverUrl(demo)).build(),
              object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                  opened.complete(null)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                  scope.launch { handle(text) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                  val text = bytes.utf8()
                  scope.launch { handle(text) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                  webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                  opened.complete(null)
                  closed.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                  opened.complete(t)
                  closed.complete(Unit)
                }
              },
          )
      metrics = metrics.copy(connectAttempts = metrics.connectAttempts + 1)
      publish()

      try {
        val error = opened.await()
        if (error == null) {
          attempt = 0
          socket = ws
          synchronized(gateLock) {
            gateConnected = true
            gateInFlight = 0
          }
          consecutiveTimeouts = 0
          metrics = metrics.copy(isConnected = true)
          publish()
          fetchDecisionGeometry(demo)

          closed.await() // 연결이 끊기면 돌아온다

          synchronized(gateLock) {
            gateConnected = false
            gateInFlight = 0
          }
          pending.clear()
          socket = null
          metrics = metrics.copy(isConnected = false)
          publish()
        } else {
          metrics = metrics.copy(lastError = "${error.javaClass.simpleName}: ${error.message}")
          publish()
        }
      } finally {
        ws.cancel()
      }

      val backoff =
          min(
              UploaderConfig.RECONNECT_BASE_DELAY * 2.0.pow(attempt),
              UploaderConfig.RECONNECT_MAX_DELAY,
          )
      attempt += 1
      delay((backoff * 1000).toLong())
    }
  }

  // MARK: 수신

  private fun handle(text: String) {
    if (handleDemoMessage(text)) return
    val response = WireProtocol.parseResponse(text) ?: return

    val now = uptimeSeconds()
    val entry = pending.remove(response.frameId)
    if (entry == null) {
      discardedCount += 1 // 이미 타임아웃 처리한 프레임의 늦은 응답
      return
    }

    consecutiveTimeouts = 0
    responseCount += 1
    val rttMs = (now - entry.sentAt) * 1000
    metrics =
        metrics.copy(
            rttMs = rttMs,
            rttAvgMs = if (rttInitialized) metrics.rttAvgMs * 0.8 + rttMs * 0.2 else rttMs,
            processingMs = response.processingMs ?: metrics.processingMs,
        )
    rttInitialized = true

    // 단계별 지연 기록 (폰에서 잰 것 + 서버가 보고한 것)
    val serverTotal = response.serverMs?.total ?: response.processingMs ?: 0.0
    record(LatencyStage.WAIT, entry.waitMs)
    record(LatencyStage.ENCODE, entry.encodeMs)
    record(LatencyStage.NETWORK, max(0.0, rttMs - serverTotal))
    record(LatencyStage.SERVER_QUEUE, response.serverMs?.queue)
    record(LatencyStage.DECODE, response.serverMs?.decode)
    record(LatencyStage.DETECT_TRACK, response.serverMs?.detectTrack)
    record(LatencyStage.DEPTH, response.serverMs?.depth)
    record(LatencyStage.POST, response.serverMs?.post)
    record(LatencyStage.DECISION, response.serverMs?.decision)
    record(LatencyStage.SERVER_TOTAL, serverTotal)
    releaseSlot()

    // 순서가 뒤바뀌었거나 너무 늦은 응답은 결과로 쓰지 않는다
    val outOfOrder = lastAppliedId?.let { response.frameId <= it } ?: false
    if (outOfOrder || rttMs > UploaderConfig.RESULT_TTL * 1000) {
      discardedCount += 1
      return
    }
    lastAppliedId = response.frameId

    val detections = response.detections ?: emptyList()
    metrics = metrics.copy(detectionCount = detections.size)
    onResult?.invoke(
        DetectionResult(
            frameId = response.frameId,
            ageMs = rttMs,
            processingMs = response.processingMs,
            detections = detections,
            decision = response.decision,
            server = response.serverMs,
            image = entry.image,
            receivedUptime = now,
            totalBeforeUiMs =
                UploaderConfig.GLASSES_TO_PHONE_MS + entry.waitMs + entry.encodeMs + rttMs,
        ))
  }

  /** 기록 서버의 저장 위치 알림 {"type":"demo", ...}. 처리했으면 true. */
  private fun handleDemoMessage(text: String): Boolean {
    if (!text.contains("\"type\"")) return false
    val json =
        try {
          JSONObject(text)
        } catch (_: JSONException) {
          return false
        }
    if (json.optString("type") != "demo") return false
    onDemoSaved?.invoke(
        DemoSaved(json.optString("demo"), json.optString("folder"), json.optBoolean("resumed")))
    return true
  }

  /** 결과가 화면 쪽(메인)에 넘어간 시간과, 그걸 더한 총 지연을 기록한다. */
  fun recordUI(uiMs: Double, totalBeforeUiMs: Double) {
    scope.launch {
      record(LatencyStage.UI, uiMs)
      record(LatencyStage.TOTAL, totalBeforeUiMs + uiMs)
    }
  }

  private fun record(stage: LatencyStage, value: Double?) {
    if (value == null || !value.isFinite()) return
    val list = samples.getOrPut(stage) { ArrayDeque() }
    list.addLast(value)
    while (list.size > MAX_SAMPLES) list.removeFirst()
  }

  private fun computeStages(): Map<LatencyStage, StageStat> =
      samples
          .filterValues { it.isNotEmpty() }
          .mapValues { (_, list) ->
            val sorted = list.sorted()
            val idx = min(sorted.size - 1, ceil(sorted.size * 0.95).toInt() - 1)
            StageStat(
                avg = list.sum() / list.size,
                p95 = sorted[max(0, idx)],
                last = list.last(),
                count = list.size,
            )
          }

  // MARK: 타임아웃 / 지표

  private suspend fun housekeepingLoop() {
    lastTick = uptimeSeconds()
    var tick = 0
    while (true) {
      delay(100)
      sweepTimeouts()
      tick += 1
      if (tick % 10 == 0) publishWithRates() // 1초마다
    }
  }

  private fun sweepTimeouts() {
    val now = uptimeSeconds()
    val expired =
        pending.filterValues { now - it.sentAt > UploaderConfig.RESPONSE_TIMEOUT }.keys.toList()
    if (expired.isEmpty()) return

    for (id in expired) {
      pending.remove(id)
      timeoutCount += 1
      consecutiveTimeouts += 1
      releaseSlot()
    }
    if (consecutiveTimeouts >= UploaderConfig.MAX_CONSECUTIVE_TIMEOUTS) {
      consecutiveTimeouts = 0
      // 연결을 끊으면 소켓이 닫히면서 재연결이 시작된다
      socket?.cancel()
    }
  }

  private fun resetCounters() {
    metrics = Metrics()
    rttInitialized = false
    sentCount = 0
    responseCount = 0
    timeoutCount = 0
    discardedCount = 0
    lastSentSnapshot = 0
    lastResponseSnapshot = 0
    consecutiveTimeouts = 0
    lastAppliedId = null
    samples.clear()
  }

  private fun publishWithRates() {
    val now = uptimeSeconds()
    val elapsed = max(now - lastTick, 0.001)
    metrics =
        metrics.copy(
            sendFPS = (sentCount - lastSentSnapshot) / elapsed,
            responseFPS = (responseCount - lastResponseSnapshot) / elapsed,
            stages = computeStages(),
        )
    lastSentSnapshot = sentCount
    lastResponseSnapshot = responseCount
    lastTick = now
    publish()
  }

  private fun publish() {
    metrics =
        metrics.copy(
            timeouts = timeoutCount,
            discarded = discardedCount,
            skipped = synchronized(gateLock) { gateSkipped },
        )
    onMetrics?.invoke(metrics)
  }

  private companion object {
    const val MAX_SAMPLES = 120
  }
}
