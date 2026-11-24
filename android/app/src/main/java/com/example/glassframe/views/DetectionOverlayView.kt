//
// DetectionOverlayView.kt  (iOS: Views/DetectionOverlayView.swift)
//
// 미리보기 두 화면을 나란히 동시에 보여준다.
//   실시간 안경 영상 : 안경에서 지금 들어오는 프레임 그대로 (박스 없음)
//   서버 결과        : 서버가 처리한 바로 그 프레임 위에 박스·추적 ID·거리를 그린다.
//                      박스가 정확히 맞고, 화면은 처리 시간만큼 늦다.
//                      서버 위험 판단(decision_logic)도 함께 그린다:
//                      박스 색 = 그 물체의 판단(일반·긴급 경고 후보), 굵은 박스 = 판단 대상,
//                      박스 옆 표시 = 긴급 / 일반 / 관찰(경로 안·경고 거리 밖) / 경로 밖 / 판단 불가
//

package com.example.glassframe.views

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.glassframe.processing.Decision
import com.example.glassframe.processing.Detection
import com.example.glassframe.processing.uptimeSeconds
import com.example.glassframe.wearables.GlassesStreamManager
import java.util.Locale
import kotlin.math.min
import kotlinx.coroutines.delay

/** 이 시간(초)보다 오래된 결과는 지우지 않고 "N초 전 결과"로 표시한다 (판단 불가 기준과 같은 값) */
private const val MAX_RESULT_AGE = GlassesStreamManager.DECISION_STALE_SECONDS

/** 서버 결과 아래 거리 목록에 보여 줄 최대 줄 수 */
private const val MAX_DISTANCE_ROWS = 4

/** 실시간 안경 영상 (박스 없음) */
@Composable
fun LivePreview(stream: GlassesStreamManager, modifier: Modifier = Modifier) {
  FramePreview(stream.latestFrame, emptyList(), "프레임 없음", modifier, decision = null)
}

/** 끊긴 결과 위에 붙이는 문구 (예: "⚠ 1.4초 전 결과 · 서버 결과 끊김") */
fun staleLabel(ageSeconds: Double): String =
    String.format(Locale.US, "⚠ %.1f초 전 결과 · 서버 결과 끊김", ageSeconds)

/** 서버가 처리한 프레임 + 그 프레임의 탐지 박스와 위험 판단 */
@Composable
fun ResultPreview(stream: GlassesStreamManager, modifier: Modifier = Modifier) {
  // 결과가 끊기면 "N초 전 결과" 표시가 갱신되도록 0.2초마다 다시 그린다
  var tick by remember { mutableIntStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(200)
      tick++
    }
  }
  val result = stream.latestResult
  // 결과가 끊겨도 마지막 결과(영상·박스·거리)를 지우지 않고 유지한다. 대신 몇 초 전 결과인지 표시한다.
  val age = if (tick >= 0 && result != null) uptimeSeconds() - result.receivedUptime else 0.0
  val staleText = if (result != null && age >= MAX_RESULT_AGE) staleLabel(age) else null
  val boxes = result?.detections.orEmpty()
  // 판단의 objects[i]는 이 결과의 detections[i]와 짝이다 (같은 응답에 들어 있다)
  val decision = result?.decision
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    FramePreview(result?.image, boxes, "서버 결과 없음", modifier, decision, staleText)
    if (result != null) DistanceList(boxes, decision)
  }
}

/** 서버 결과 아래 거리 목록 (가까운 순). 박스 라벨이 작거나 가려져도 거리와 판단을 읽을 수 있게 한다. */
@Composable
private fun DistanceList(boxes: List<Detection>, decision: Decision?) {
  val sorted = boxes.withIndex().sortedBy { it.value.depthMedian ?: Double.MAX_VALUE }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    if (sorted.isEmpty()) {
      Text("탐지 없음", color = Color.Gray, fontSize = 13.sp)
    }
    sorted.take(MAX_DISTANCE_ROWS).forEach { (i, d) ->
      val o = decision?.objectAt(i)
      val color = objectColor(o) ?: colorFor(d.classId)
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Text((d.className ?: "?") + (d.trackId?.let { " #$it" } ?: ""), Modifier.weight(1f), fontSize = 13.sp)
        Text(
            d.depthMedian?.let { String.format(Locale.US, "%.1f m", it) } ?: "거리 없음",
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            objectTag(o),
            Modifier.width(56.dp),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = objectColor(o) ?: Color.Gray,
        )
      }
    }
    if (sorted.size > MAX_DISTANCE_ROWS) {
      Text("외 ${sorted.size - MAX_DISTANCE_ROWS}개", color = Color.Gray, fontSize = 12.sp)
    }
  }
}

@Composable
private fun FramePreview(
    shown: Bitmap?,
    boxes: List<Detection>,
    emptyText: String,
    modifier: Modifier,
    decision: Decision?,
    staleText: String? = null,
) {
  val measurer = rememberTextMeasurer()
  Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
    if (shown != null) {
      Image(
          bitmap = shown.asImageBitmap(),
          contentDescription = "안경 영상",
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxSize(),
      )
      Canvas(Modifier.fillMaxSize()) {
        val scale = min(size.width / shown.width, size.height / shown.height)
        val offsetX = (size.width - shown.width * scale) / 2
        val offsetY = (size.height - shown.height * scale) / 2
        val target = if (decision != null && decision.level != "off") decision.targetIndex(boxes) else null
        boxes.forEachIndexed { i, detection ->
          val b = detection.bbox
          if (b != null && b.size == 4) {
            drawBox(detection, b, scale, offsetX, offsetY, measurer, decision, i, i == target)
          }
        }
      }
      if (staleText != null) {
        // 오래된 결과임을 알 수 있게 화면을 어둡게 하고 위에 문구를 붙인다
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        Text(
            staleText,
            Modifier.align(Alignment.TopCenter).padding(6.dp).background(STALE_BADGE_COLOR, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
      }
    } else {
      Text(emptyText, color = Color.Gray)
    }
  }
}

/** 끊긴 결과 문구 배경색 */
val STALE_BADGE_COLOR = Color(0xE6B71C1C)

private fun DrawScope.drawBox(
    d: Detection,
    b: List<Double>,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    measurer: TextMeasurer,
    decision: Decision?,
    index: Int,
    isTarget: Boolean,
) {
  val x = b[0].toFloat() * scale + offsetX
  val y = b[1].toFloat() * scale + offsetY
  val w = (b[2] - b[0]).toFloat() * scale
  val h = (b[3] - b[1]).toFloat() * scale
  val o = decision?.objectAt(index)
  // 경고 후보면 단계 색, 판단 불가면 회색, 나머지(경로 밖·경고 거리 밖)는 종류 색
  val color = objectColor(o) ?: colorFor(d.classId)
  drawRect(color, Offset(x, y), Size(w, h), style = Stroke((if (isTarget) 5 else 2).dp.toPx()))

  val tag = objectTag(o)
  val layout =
      measurer.measure(
          label(d) + if (tag.isNotEmpty()) " $tag" else "",
          TextStyle(
              fontSize = 13.sp,
              fontWeight = FontWeight.Bold,
              fontFamily = FontFamily.Monospace,
              color = if (color == RISK_UNKNOWN_COLOR) Color.White else Color.Black,
          ),
      )
  val pad = 3.dp.toPx()
  // 박스 위에 둘 자리가 없으면(영상 위쪽 끝) 박스 안쪽 위에 붙인다
  val above = y - layout.size.height
  val top = if (above >= offsetY) above else y
  drawRect(color, Offset(x, top), Size(layout.size.width + 2 * pad, layout.size.height.toFloat()))
  drawText(layout, topLeft = Offset(x + pad, top))
}

private fun label(d: Detection): String {
  val name = d.className ?: "?"
  val id = d.trackId?.let { " #$it" } ?: ""
  val dist = d.depthMedian?.let { String.format(Locale.US, " %.1fm", it) } ?: " –"
  return name + id + dist
}

private fun colorFor(classId: Int?): Color =
    when (classId) {
      0 -> Color.Green
      1 -> Color.Yellow
      3 -> Color(0xFFFF9500)
      else -> Color.Cyan
    }
