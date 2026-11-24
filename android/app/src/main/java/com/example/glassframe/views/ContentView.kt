//
// ContentView.kt  (iOS: Views/ContentView.swift)
//
// 화면 구성
//   미리보기 : 위험 판단 배너 + 실시간 안경 영상 | 서버 결과(처리한 프레임 + 박스 + 위험 표시)  → 항상 보인다
//   창 [사용 순서]   : 진행 상황 한 줄 + ① 등록 → ② 세션 → ③ 스트림 → ④ 시연 기록  (실제로 누르는 것만)
//   창 [회피 판단]   : 서버 decision_logic 판단을 위에서 본 그림 (진행 경로·경고 거리·물체 좌우 범위·진동 모터) + 물체별 판단 이유
//   창 [개발용 수치] : 위험 판단, 프레임 통계, 서버 전송, 지연 분석, 측정 도구, 가짜 안경
//   창은 위쪽 막대의 버튼으로 각각 열고 닫는다 (여러 개를 같이 열 수도 있다).
//   넓은 화면(태블릿 가로 등)에서는 미리보기 왼쪽, 열린 창 오른쪽. 좁으면 미리보기 아래에 창.
//

package com.example.glassframe.views

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.example.glassframe.BuildConfig
import com.example.glassframe.R
import com.example.glassframe.debug.LatencyClockView
import com.example.glassframe.processing.LatencyStage
import com.example.glassframe.processing.UploaderConfig
import com.example.glassframe.wearables.DecisionState
import com.example.glassframe.wearables.GlassesStreamManager
import com.example.glassframe.wearables.StreamQuality
import com.example.glassframe.wearables.WearablesManager
import com.meta.wearable.dat.camera.types.StreamState
import com.example.glassframe.processing.uptimeSeconds
import java.util.Locale
import kotlinx.coroutines.delay
import kotlin.math.max

/** Activity가 필요한 동작. MainActivity가 넣어 준다. */
class ContentActions(
    val register: () -> Unit,
    val unregister: () -> Unit,
    val allowCameraPermission: () -> Unit,
    val connectMock: () -> Unit,
    val disconnectMock: () -> Unit,
    val openGlassesAppUpdate: () -> Unit,
)

/** 이 폭 이상이면 미리보기와 창을 좌우로 나눈다 */
private val WIDE_LAYOUT = 900.dp

/** 열고 닫는 창 하나 */
private class PanelSpec(
    val title: String,
    val onClose: () -> Unit,
    val content: LazyListScope.() -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContentView(
    wearables: WearablesManager,
    stream: GlassesStreamManager,
    actions: ContentActions,
) {
  var showGuide by rememberSaveable { mutableStateOf(true) }
  var showDev by rememberSaveable { mutableStateOf(false) }
  var showDecision by rememberSaveable { mutableStateOf(false) }
  var showClock by rememberSaveable { mutableStateOf(false) }
  BackHandler(enabled = showClock) { showClock = false }

  Scaffold(
      topBar = {
        TopAppBar(
            title = {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (showClock) "지연 측정" else stringResource(R.string.app_name))
                if (stream.demoActive && !showClock) DemoBadge(stream)
              }
            },
            actions = {
              if (!showClock) {
                PanelToggle("사용 순서", showGuide) { showGuide = !showGuide }
                PanelToggle("회피 판단", showDecision) { showDecision = !showDecision }
                PanelToggle("개발용 수치", showDev) { showDev = !showDev }
              }
            },
        )
      },
  ) { padding ->
    if (showClock) {
      LatencyClockView(stream, Modifier.padding(padding))
      return@Scaffold
    }
    val panels = buildList {
      if (showGuide) {
        add(
            PanelSpec("사용 순서", { showGuide = false }) {
              item { ProgressRow(wearables, stream) }
              item { RegistrationSection(wearables, actions) }
              item { SessionSection(wearables, stream, actions) }
              item { StreamSection(stream) }
              item { DemoSection(stream) }
            })
      }
      if (showDecision) {
        add(PanelSpec("회피 판단 (위에서 본 그림)", { showDecision = false }) { item { DecisionMapSection(stream) } })
      }
      if (showDev) {
        add(
            PanelSpec("개발용 수치", { showDev = false }) {
              item { RiskSection(stream) }
              item { FrameStatsSection(stream) }
              item { UploadSection(stream) }
              item { LatencySection(stream) }
              item { ToolsSection(stream) { showClock = true } }
              if (BuildConfig.DEBUG) item { MockSection(actions) }
            })
      }
    }

    BoxWithConstraints(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
      if (maxWidth >= WIDE_LAYOUT) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          PreviewArea(stream, Modifier.weight(1.1f).fillMaxHeight())
          if (panels.isNotEmpty()) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
              panels.forEach { Panel(it, Modifier.weight(1f).fillMaxWidth()) }
            }
          }
        }
      } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          PreviewArea(stream, Modifier.weight(1.2f).fillMaxWidth())
          panels.forEach { Panel(it, Modifier.weight(1f).fillMaxWidth()) }
        }
      }
    }
  }

  val error = wearables.errorMessage ?: stream.errorMessage
  if (error != null) {
    val dismiss = {
      wearables.errorMessage = null
      stream.errorMessage = null
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("오류") },
        text = { Text(error) },
        confirmButton = { TextButton(onClick = dismiss) { Text("확인") } },
    )
  }

  if (stream.showCameraPermissionPrompt) {
    AlertDialog(
        onDismissRequest = { stream.showCameraPermissionPrompt = false },
        text = { Text("안경 카메라 권한이 필요합니다. Meta AI 앱으로 이동해서 허용할까요?") },
        confirmButton = { TextButton(onClick = actions.allowCameraPermission) { Text("허용하러 가기") } },
        dismissButton = {
          TextButton(onClick = { stream.showCameraPermissionPrompt = false }) { Text("취소") }
        },
    )
  }
}

// MARK: - 미리보기 (항상 두 화면 동시)

/** 미리보기 제목 뒤에 붙이는 실제 프레임 크기 (예: " · 720×1280") */
private fun sizeSuffix(width: Int?, height: Int?): String =
    if (width == null || height == null) "" else " · ${width}×$height"

/** 미리보기 칸. 주어진 높이에 맞춰 영상 크기를 정한다 (넘치면 스크롤). */
@Composable
private fun PreviewArea(stream: GlassesStreamManager, modifier: Modifier) {
  BoxWithConstraints(modifier) {
    // 배너·제목·거리 목록·안내 문구 몫을 빼고 남는 높이를 영상에 준다
    val previewHeight = maxHeight - 300.dp
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
      PreviewSection(stream, maxPreviewHeight = previewHeight)
    }
  }
}

@Composable
private fun PreviewSection(stream: GlassesStreamManager, maxPreviewHeight: Dp) {
  Section("미리보기") {
    RiskBanner(stream.decision, stream.decisionState)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      val live = stream.latestFrame
      val processed = stream.latestResult?.image
      PreviewPane("실시간 안경 영상${sizeSuffix(live?.width, live?.height)}", Modifier.weight(1f), maxPreviewHeight) { m ->
        LivePreview(stream, m)
      }
      PreviewPane(
          "서버 결과 (박스 + 위험 표시)${sizeSuffix(processed?.width, processed?.height)}",
          Modifier.weight(1f),
          maxPreviewHeight,
      ) { m ->
        ResultPreview(stream, m)
      }
    }
    Hint(
        "오른쪽은 서버가 처리한 바로 그 프레임이라 박스가 정확히 맞고, 처리 시간만큼 늦게 보입니다. " +
            "위험 판단은 서버(decision_logic)가 몸 폭 기준 진행 경로와 거리로 계산합니다. " +
            "박스 색 주황 = 일반 경고, 빨강 = 긴급 경고, 회색 = 판단 불가, 굵은 박스 = 판단 대상. " +
            "영상 아래 목록은 서버가 잰 거리(박스 안 깊이 중앙값)를 가까운 순으로 보여 줍니다.")
  }
}

@Composable
private fun PreviewPane(
    title: String,
    modifier: Modifier,
    maxHeight: Dp,
    content: @Composable (Modifier) -> Unit,
) {
  Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    content(Modifier.heightIn(max = maxHeight.coerceAtLeast(200.dp)).aspectRatio(9f / 16f))
  }
}

// MARK: - 창

/** 위쪽 막대의 창 열기/닫기 버튼 */
@Composable
private fun PanelToggle(title: String, open: Boolean, onClick: () -> Unit) {
  FilterChip(
      selected = open,
      onClick = onClick,
      label = { Text(title) },
      modifier = Modifier.padding(end = 8.dp),
  )
}

/** 제목 줄 + 닫기 버튼 + 스크롤되는 내용 */
@Composable
private fun Panel(spec: PanelSpec, modifier: Modifier) {
  Surface(
      modifier,
      shape = RoundedCornerShape(16.dp),
      tonalElevation = 2.dp,
      shadowElevation = 4.dp,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column {
      Row(
          Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(spec.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        TextButton(onClick = spec.onClose) { Text("닫기 ✕") }
      }
      HorizontalDivider()
      LazyColumn(
          Modifier.fillMaxSize(),
          contentPadding = PaddingValues(12.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
          content = spec.content,
      )
    }
  }
}

// MARK: - [사용 순서] 진행 상황

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProgressRow(wearables: WearablesManager, stream: GlassesStreamManager) {
  val steps =
      listOf(
          "① 등록" to wearables.isRegistered,
          "② 세션" to stream.isSessionStarted,
          "③ 스트림" to (stream.streamState == StreamState.STREAMING),
          "서버 전송" to stream.upload.isConnected,
      )
  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    steps.forEach { (name, done) ->
      Surface(
          shape = RoundedCornerShape(50),
          color = if (done) Color(0xFFDCFCE7) else MaterialTheme.colorScheme.surfaceVariant,
      ) {
        Text(
            (if (done) "✓ " else "○ ") + name,
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (done) Color(0xFF166534) else MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

// MARK: - [사용 순서] ① 등록

@Composable
private fun RegistrationSection(wearables: WearablesManager, actions: ContentActions) {
  Section("① Meta AI 앱에 등록") {
    Labeled("등록 상태", registrationText(wearables.registrationState.name))
    Labeled("보이는 안경", "${wearables.devices.size}대")
    wearables.devices.forEach {
      Text(wearables.deviceName(it), style = MaterialTheme.typography.bodySmall)
    }
    if (wearables.isRegistered) {
      ActionButton("등록 해제", destructive = true, onClick = actions.unregister)
    } else {
      ActionButton("등록하기 (Meta AI 앱 열림)", onClick = actions.register)
    }
  }
}

// MARK: - [사용 순서] ② 세션

@Composable
private fun SessionSection(
    wearables: WearablesManager,
    stream: GlassesStreamManager,
    actions: ContentActions,
) {
  Section("② 안경 세션") {
    Labeled("사용 가능한 안경", if (stream.hasActiveDevice) "있음" else "없음")
    Labeled("세션 상태", sessionText(stream.sessionState.name))
    if (stream.glassesAppUpdateRequired) {
      Hint("안경 안의 앱 업데이트가 필요합니다. 아래 버튼 → Meta AI 앱에서 업데이트 → 끝나면 다시 '세션 시작'. 안경은 충전·연결된 상태로 두세요.")
      ActionButton("안경 앱 업데이트", onClick = actions.openGlassesAppUpdate)
    }
    if (stream.hasSession) {
      ActionButton("세션 종료", destructive = true, onClick = stream::endSession)
    } else {
      ActionButton(
          "세션 시작",
          enabled = wearables.isRegistered && stream.hasActiveDevice,
          onClick = stream::startSession,
      )
      when {
        !wearables.isRegistered -> Hint("먼저 ① 등록을 해 주세요.")
        !stream.hasActiveDevice -> Hint("안경이 보이지 않습니다. 안경을 켜고 Meta AI 앱에 연결돼 있는지 확인하세요.")
      }
    }
  }
}

// MARK: - [사용 순서] ③ 스트림

@Composable
private fun StreamSection(stream: GlassesStreamManager) {
  Section("③ 카메라 스트림") {
    Text("해상도", style = MaterialTheme.typography.bodyMedium)
    ChoiceRow(StreamQuality.entries, stream.quality, { it.label }, !stream.hasStream) {
      stream.quality = it
    }
    Text("FPS", style = MaterialTheme.typography.bodyMedium)
    ChoiceRow(
        GlassesStreamManager.ALLOWED_FRAME_RATES,
        stream.frameRate,
        { "$it" },
        !stream.hasStream,
    ) {
      stream.frameRate = it
    }
    Labeled("스트림 상태", stream.streamStateText)
    if (stream.hasStream) {
      ActualResolution(stream)
      ActionButton("스트림 중지", destructive = true, onClick = stream::stopStream)
    } else {
      ActionButton("스트림 시작", enabled = stream.isSessionStarted, onClick = stream::startStream)
      if (!stream.isSessionStarted) Hint("먼저 ② 세션을 시작해 주세요.")
    }
  }
}

/** 시연 경과 시간 "01:23" (1초마다 갱신) */
@Composable
private fun demoElapsed(stream: GlassesStreamManager): String {
  var now by remember { mutableStateOf(uptimeSeconds()) }
  LaunchedEffect(stream.demoStartedUptime) {
    while (true) {
      now = uptimeSeconds()
      delay(1000)
    }
  }
  val sec = max(0, (now - stream.demoStartedUptime).toInt())
  return format("%02d:%02d", sec / 60, sec % 60)
}

// MARK: - [사용 순서] ④ 시연 기록

@Composable
private fun DemoSection(stream: GlassesStreamManager) {
  Section("④ 시연 기록") {
    OutlinedTextField(
        value = stream.demoName,
        onValueChange = { stream.demoName = it.take(40) },
        label = { Text("시연 이름 (실험 조건)") },
        placeholder = { Text("예: 정지_4m, 걸어오기_1") },
        singleLine = true,
        enabled = !stream.demoActive,
        modifier = Modifier.fillMaxWidth(),
    )
    if (stream.demoActive) {
      Labeled("기록 중", "${stream.demoName.trim().ifEmpty { "시연" }} · ${demoElapsed(stream)}", emphasized = true)
      Labeled("서버 저장 폴더", stream.demoFolder ?: "기록 서버 연결 기다리는 중…")
      if (!stream.upload.isConnected) {
        Text(
            "기록 서버(${UploaderConfig.RECORD_PORT}번 포트)에 연결되지 않았습니다. " +
                "서버 PC에서 record_server.py가 켜져 있는지 확인하세요. 연결되기 전 프레임은 저장되지 않습니다.",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFD32F2F),
        )
      }
      ActionButton("시연 종료", destructive = true, onClick = stream::stopDemo)
    } else {
      ActionButton("시연 시작", enabled = stream.hasStream, onClick = stream::startDemo)
      if (!stream.hasStream) Hint("먼저 ③ 스트림을 시작해 주세요.")
      stream.lastDemoFolder?.let { Labeled("마지막 시연", it) }
      Hint(
          "시작~종료 사이의 프레임·서버 결과·깊이 맵·위험 판단을 서버 PC에 시연 하나의 폴더로 저장하고, " +
              "끝나면 영상(stream.mp4 안경 영상, review.mp4 판단 시각화)도 만들어 같은 폴더에 둡니다. " +
              "그동안은 기록 서버(${UploaderConfig.RECORD_PORT}번)로 보내므로 서버 PC에서 record_server.py를 먼저 켜 두세요.")
    }
  }
}

/** 위쪽 막대 제목 옆 표시: 시연 기록 중 */
@Composable
private fun DemoBadge(stream: GlassesStreamManager) {
  Surface(Modifier.padding(start = 12.dp), shape = RoundedCornerShape(50), color = Color(0xFFDC2626)) {
    Text(
        "● 시연 기록 중 · ${demoElapsed(stream)}",
        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        style = MaterialTheme.typography.labelMedium,
        color = Color.White,
    )
  }
}

/** 지금 실제로 들어오는 해상도. 요청과 다르면(안경이 대역폭 때문에 낮춤) 주황색으로 알린다. */
@Composable
private fun ActualResolution(stream: GlassesStreamManager) {
  val w = stream.stats.frameWidth
  val h = stream.stats.frameHeight
  if (w == 0 || h == 0) {
    Labeled("실제 해상도", "프레임 기다리는 중")
    return
  }
  val actual = StreamQuality.of(w, h)
  val lowered = actual != stream.quality
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
    Text("실제 해상도", style = MaterialTheme.typography.bodyMedium)
    Text(
        "${w}×$h" + (actual?.let { " (${it.name.lowercase().replaceFirstChar(Char::uppercase)})" } ?: ""),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = if (lowered) Color(0xFFD97706) else MaterialTheme.colorScheme.onSurface,
    )
  }
  if (lowered) {
    Hint("요청한 ${stream.quality.label}보다 낮게 들어오고 있습니다. 블루투스 대역폭이 부족하면 안경이 자동으로 낮춥니다.")
  }
}

// MARK: - [개발용 수치] 위험 판단

@Composable
private fun RiskSection(stream: GlassesStreamManager) {
  val d = stream.decision
  Section("위험 판단 (서버 decision_logic)") {
    Labeled(
        "상태",
        when (stream.decisionState) {
          DecisionState.NO_DATA -> "결과 대기"
          DecisionState.STALE -> "끊김 (판단 불가)"
          DecisionState.OK -> d?.status ?: "서버 판단 없음"
        },
    )
    if (d == null) {
      Hint("서버 응답에 판단 결과가 없습니다. 서버에서 decision_logic을 불러왔는지 /health의 decision 항목을 확인하세요.")
      return@Section
    }
    Labeled("사유", reasonText(d.reason))
    Labeled("경고", levelText(d.level), emphasized = true)
    Labeled("방향 (장애물 위치)", directionText(d.command?.direction ?: d.target?.direction))
    Labeled("대상", d.target?.let(::targetText) ?: "-")
    d.target?.let { t ->
      if (t.lateralMinM != null && t.lateralMaxM != null) {
        Labeled("대상 좌우 범위 (몸 기준)", format("%+.2f ~ %+.2f m", t.lateralMinM, t.lateralMaxM))
      }
    }
    d.command?.let { c ->
      Labeled("진동 명령", if (c.motors.isEmpty()) "없음" else c.motors.joinToString(" "))
      Labeled("명령 번호 · 유효 시간", "#${c.seq ?: "-"} · ${c.validForMs ?: "-"} ms" + if (c.changed) " · 바뀜" else "")
    }
    val counts = d.objects.groupingBy { it.status }.eachCount()
    Labeled(
        "물체 판단",
        "후보 ${counts["candidate"] ?: 0} · 관찰 ${counts["watch"] ?: 0} · 제외 ${counts["excluded"] ?: 0} · 판단 불가 ${counts["unknown"] ?: 0}",
    )
    Labeled("판단 시간 (서버)", stream.latestResult?.server?.decision?.let { format("%.2f ms", it) } ?: "—")
    Hint(
        "기준은 서버 decision_logic 설정입니다 (기본: 일반 4.0m · 긴급 2.5m 이하, 진행 경로 = 몸 폭 0.8m + 좌우 여유 0.1m, " +
            "중앙 구간 ±0.1m). 서버 /health의 decision 항목에서 실제 값을 확인할 수 있습니다. " +
            "방향은 장애물이 있는 위치이며 피할 방향이 아닙니다.")
  }
}

// MARK: - [개발용 수치] 프레임 통계

@Composable
private fun FrameStatsSection(stream: GlassesStreamManager) {
  Section("프레임") {
    Labeled("받은 프레임", "${stream.stats.totalFrames}")
    Labeled("FPS", format("%.1f", stream.stats.fps))
    Labeled("해상도", "${stream.stats.frameWidth}×${stream.stats.frameHeight}")
    Labeled("탐지 수 (최근 응답)", "${stream.upload.detectionCount}")
  }
}

// MARK: - [개발용 수치] 서버 전송

@Composable
private fun UploadSection(stream: GlassesStreamManager) {
  val upload = stream.upload
  Section("서버 전송") {
    Labeled("서버 연결", if (upload.isConnected) "연결됨" else "끊김 (재연결 중)")
    if (!upload.isConnected) {
      Labeled("접속 시도 횟수", "${upload.connectAttempts}")
      if (upload.lastError.isNotEmpty()) Hint(upload.lastError)
    }
    Labeled("왕복 지연 (최근 / 평균)", format("%.0f / %.0f ms", upload.rttMs, upload.rttAvgMs))
    Labeled("서버 처리 시간", format("%.1f ms", upload.processingMs))
    Labeled("네트워크 구간 (추정)", format("%.0f ms", max(0.0, upload.rttAvgMs - upload.processingMs)))
    Labeled("전송 / 응답 FPS", format("%.1f / %.1f", upload.sendFPS, upload.responseFPS))
    Labeled("건너뜀 / 타임아웃 / 폐기", "${upload.skipped} / ${upload.timeouts} / ${upload.discarded}")
    Labeled("JPEG 크기", "${upload.jpegBytes / 1024} KB")
  }
}

// MARK: - [개발용 수치] 지연 분석

@Composable
private fun LatencySection(stream: GlassesStreamManager) {
  Section("지연 분석 (최근 120장, 평균 / p95)") {
    Labeled("안경 → 폰 (capture, 측정 상수)", format("%.0f ms", UploaderConfig.GLASSES_TO_PHONE_MS))
    LatencyRow(stream, "폰 대기 (upload 일부)", LatencyStage.WAIT)
    LatencyRow(stream, "JPEG 인코딩 (upload 일부)", LatencyStage.ENCODE)
    LatencyRow(stream, "네트워크 업+다운 합산", LatencyStage.NETWORK)
    LatencyRow(stream, "서버 대기", LatencyStage.SERVER_QUEUE)
    LatencyRow(stream, "서버 디코딩", LatencyStage.DECODE)
    LatencyRow(stream, "탐지 + 추적 (detect)", LatencyStage.DETECT_TRACK)
    LatencyRow(stream, "거리 추정 (depth)", LatencyStage.DEPTH)
    LatencyRow(stream, "서버 결과 정리", LatencyStage.POST)
    LatencyRow(stream, "위험 판단 (decision)", LatencyStage.DECISION)
    Labeled("진동 출력 (ble)", "미구현")
    LatencyRow(stream, "서버 합계", LatencyStage.SERVER_TOTAL)
    LatencyRow(stream, "화면 반영 대기", LatencyStage.UI)
    LatencyRow(stream, "총 지연 (진동 제외)", LatencyStage.TOTAL, emphasized = true)
    Hint("네트워크 = 폰이 잰 왕복 − 서버 합계. 업로드와 다운로드는 시계가 달라 나누지 않고 합쳐서 봅니다.")
  }
}

@Composable
private fun LatencyRow(
    stream: GlassesStreamManager,
    title: String,
    stage: LatencyStage,
    emphasized: Boolean = false,
) {
  val stat = stream.upload.stages[stage]
  val value = if (stat != null) format("%.1f / %.1f ms", stat.avg, stat.p95) else "—"
  Labeled(title, value, emphasized)
}

// MARK: - [개발용 수치] 측정 도구

@Composable
private fun ToolsSection(stream: GlassesStreamManager, onOpenClock: () -> Unit) {
  Section("측정 도구") {
    ActionButton("지연 측정 화면 (안경 → 폰)", onClick = onOpenClock)
    ActionButton(
        "사진 캡처",
        enabled = stream.streamState == StreamState.STREAMING,
        onClick = stream::capturePhoto,
    )
  }
}

// MARK: - [개발용 수치] 가짜 안경 (DEBUG)

@Composable
private fun MockSection(actions: ContentActions) {
  Section("테스트용 (실제 안경 없이)") {
    ActionButton("가짜 안경 연결 (폰 카메라 사용)", onClick = actions.connectMock)
    ActionButton("가짜 안경 해제", onClick = actions.disconnectMock)
    Hint("가짜 안경을 연결한 뒤 [사용 순서] 창에서 ② 세션 시작 → ③ 스트림 시작을 누르세요.")
  }
}

// MARK: - 상태 문구

private fun registrationText(name: String) =
    when (name) {
      "REGISTERED" -> "등록됨"
      "AVAILABLE" -> "등록 가능 (아직 등록 안 함)"
      "REGISTERING" -> "등록 중"
      "UNREGISTERING" -> "등록 해제 중"
      "UNAVAILABLE" -> "사용 불가 (Meta AI 앱 확인)"
      else -> name.lowercase()
    }

private fun sessionText(name: String) =
    when (name) {
      "IDLE" -> "대기"
      "STARTING" -> "시작 중"
      "STARTED" -> "연결됨"
      "PAUSED" -> "일시 정지"
      "STOPPING" -> "종료 중"
      "STOPPED" -> "종료됨"
      else -> name.lowercase()
    }

// MARK: - helpers

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleSmall)
      content()
    }
  }
}

@Composable
private fun Hint(text: String) {
  Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Labeled(title: String, value: String, emphasized: Boolean = false) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    Text(
        value,
        Modifier.padding(start = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.End,
    )
  }
}

@Composable
private fun ActionButton(
    title: String,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
  TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
    Text(title, color = if (destructive && enabled) Color(0xFFD32F2F) else Color.Unspecified)
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    options.forEach { option ->
      FilterChip(
          selected = option == selected,
          onClick = { onSelect(option) },
          label = { Text(label(option)) },
          enabled = enabled,
      )
    }
  }
}

private fun format(pattern: String, vararg args: Any): String =
    String.format(Locale.US, pattern, *args)
