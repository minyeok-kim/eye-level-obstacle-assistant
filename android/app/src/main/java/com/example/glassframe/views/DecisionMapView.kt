//
// DecisionMapView.kt
//
// [회피 판단] 창: 서버 decision_logic이 어떻게 판단했는지 위에서 본 그림으로 보여 준다.
//   아래 가운데 = 사용자, 위쪽 = 앞. 가로 = 몸 중심 기준 좌우 위치(m, 오른쪽 +), 세로 = 앞쪽 거리(m)
//   가운데 띠   = 진행 경로 (몸 폭 + 좌우 여유). 이 띠와 겹치는 물체만 경고 후보가 된다.
//   점선        = 정면 구간. 물체가 이 띠를 가로막으면 방향 "정면"
//   가로선      = 긴급·일반 경고 거리
//   막대        = 물체 하나의 좌우 범위 (서버가 박스·거리·캘리브레이션으로 계산한 lateral_min~max)
//   아래 6칸    = 진동 모터 (L1 L2 / C1 C2 / R1 R2). 일반 경고 1개, 긴급 경고 2개
// 기준선 값은 서버 /health의 판단 설정을 쓴다 (못 받으면 decision_logic 기본값).
// 시연 기록의 review.mp4(depth/test/demo_video.py) 오른쪽 그림과 같은 그림이다.
//

package com.example.glassframe.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.glassframe.processing.Decision
import com.example.glassframe.processing.DecisionGeometry
import com.example.glassframe.processing.DecisionObject
import com.example.glassframe.processing.Detection
import com.example.glassframe.processing.uptimeSeconds
import com.example.glassframe.wearables.DecisionState
import com.example.glassframe.wearables.GlassesStreamManager
import java.util.Locale
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min

/** 그림의 좌우 범위: 몸 중심 기준 ±2m */
private const val X_RANGE_M = 2.0
/** 사용자 표시 폭의 절반 (decision_logic 기본 몸 폭 0.8m) */
private const val BODY_HALF_M = 0.4

private val MAP_BG = Color(0xFF18181B)
private val GRID = Color(0xFF3F3F46)
private val GUIDE = Color(0xFFE4E4E7)
private val WATCH_COLOR = Color(0xFF2563EB)
private val EXCLUDED_COLOR = Color(0xFFA1A1AA)
private val MOTORS = listOf("L1", "L2", "C1", "C2", "R1", "R2")

/** 위에서 본 그림의 물체 색: 경고 후보 = 단계 색, 관찰 = 파랑, 경로 밖 등 = 회색, 판단 불가 = 짙은 회색 */
private fun mapColor(o: DecisionObject): Color =
    when (o.status) {
      "candidate" -> levelColor(o.level)
      "watch" -> WATCH_COLOR
      "excluded" -> EXCLUDED_COLOR
      else -> RISK_UNKNOWN_COLOR
    }

private fun statusText(o: DecisionObject?): String =
    when (o?.status) {
      null -> "-"
      "candidate" -> levelText(o.level) + " 후보"
      "watch" -> "관찰"
      "excluded" -> "제외"
      else -> "판단 불가"
    }

@Composable
fun DecisionMapSection(stream: GlassesStreamManager) {
  val state = stream.decisionState
  // 결과가 끊겨도(STALE) 마지막 판단을 지우지 않고 그대로 그린다. 대신 몇 초 전 결과인지 위에 표시한다.
  val decision = if (state != DecisionState.NO_DATA) stream.decision else null
  val detections = if (state != DecisionState.NO_DATA) stream.latestResult?.detections.orEmpty() else emptyList()
  val geo = stream.decisionGeometry
  var tick by remember { mutableIntStateOf(0) }
  LaunchedEffect(state) {
    while (state == DecisionState.STALE) {
      delay(200)
      tick++
    }
  }
  val age = stream.latestResult?.let { if (tick >= 0) uptimeSeconds() - it.receivedUptime else 0.0 }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    RiskBanner(stream.decision, state)
    Box(Modifier.fillMaxWidth().height(440.dp)) {
      DecisionMap(decision, detections, geo, Modifier.fillMaxWidth().height(440.dp))
      if (state == DecisionState.STALE) {
        Text(
            staleLabel(age ?: GlassesStreamManager.DECISION_STALE_SECONDS),
            Modifier.align(Alignment.TopCenter).padding(8.dp).background(STALE_BADGE_COLOR, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
      }
      val overlay =
          when {
            state == DecisionState.NO_DATA -> "결과 대기 (스트림을 시작하세요)"
            state == DecisionState.OK && stream.decision == null -> "서버 판단 없음 (decision_logic 꺼짐)"
            else -> null
          }
      if (overlay != null) {
        Surface(
            Modifier.align(Alignment.Center),
            shape = RoundedCornerShape(8.dp),
            color = Color.Black.copy(alpha = 0.7f),
        ) {
          Text(overlay, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), color = Color.White)
        }
      }
    }
    MotorRow(decision)
    ObjectTable(decision, detections)
    Text(
        "기준: 일반 경고 ${fmt(geo.normalM)}m · 긴급 경고 ${fmt(geo.urgentM)}m 이하, " +
            "진행 경로 ±${fmt(geo.pathHalfWidthM)}m, 정면 구간 ±${fmt(geo.centerHalfWidthM)}m " +
            if (geo.fromServer) "(서버 설정)" else "(기본값 · 서버 설정을 아직 못 받음)",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        "막대 = 물체의 좌우 범위(몸 기준). 가운데 띠와 겹치고 경고 거리 안이면 경고 후보, 가장 위험한 하나(흰 테두리)가 진동 대상입니다. " +
            "경고 중인 대상은 ${fmt(geo.releaseDistanceM)}m 더 멀어져야 해제됩니다(깜빡임 방지). " +
            "방향은 장애물이 있는 위치이며 피할 방향이 아닙니다.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun DecisionMap(
    decision: Decision?,
    detections: List<Detection>,
    geo: DecisionGeometry,
    modifier: Modifier,
) {
  val measurer = rememberTextMeasurer()
  Canvas(modifier.background(MAP_BG, RoundedCornerShape(12.dp))) {
    val yMax = max(6.0, geo.normalM + 2.0)
    val left = 40.dp.toPx()
    val right = size.width - 16.dp.toPx()
    val top = 28.dp.toPx()
    val bottom = size.height - 36.dp.toPx()
    fun px(x: Double) = (left + (x + X_RANGE_M) / (2 * X_RANGE_M) * (right - left)).toFloat()
    fun py(z: Double) = (bottom - z / yMax * (bottom - top)).toFloat()
    val small = TextStyle(fontSize = 11.sp, color = Color(0xFFA1A1AA))

    // 진행 경로 구역: 긴급(빨강) · 일반(주황) · 그 너머(회색)
    val half = geo.pathHalfWidthM
    zone(px(-half), py(geo.urgentM), px(half), py(0.0), levelColor("urgent").copy(alpha = 0.25f))
    zone(px(-half), py(geo.normalM), px(half), py(geo.urgentM), levelColor("normal").copy(alpha = 0.25f))
    zone(px(-half), py(yMax), px(half), py(geo.normalM), Color.White.copy(alpha = 0.06f))

    // 1m 격자
    for (z in 0..yMax.toInt()) {
      drawLine(GRID, Offset(left, py(z.toDouble())), Offset(right, py(z.toDouble())), 1f)
      label(measurer, "${z}m", Offset(4.dp.toPx(), py(z.toDouble()) - 8.dp.toPx()), small)
    }
    for (x in -2..2) drawLine(GRID, Offset(px(x.toDouble()), top), Offset(px(x.toDouble()), bottom), 1f)
    label(measurer, "왼쪽", Offset(left, 6.dp.toPx()), small)
    label(measurer, "오른쪽", Offset(right - 36.dp.toPx(), 6.dp.toPx()), small)

    // 진행 경로 경계, 정면 구간(점선)
    for (x in listOf(-half, half)) drawLine(GUIDE, Offset(px(x), top), Offset(px(x), bottom), 2.dp.toPx())
    val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))
    for (x in listOf(-geo.centerHalfWidthM, geo.centerHalfWidthM)) {
      drawLine(GUIDE, Offset(px(x), top), Offset(px(x), bottom), 1.dp.toPx(), pathEffect = dash)
    }

    // 경고 거리
    for ((z, lvl) in listOf(geo.urgentM to "urgent", geo.normalM to "normal")) {
      val c = levelColor(lvl)
      drawLine(c, Offset(left, py(z)), Offset(right, py(z)), 2.dp.toPx())
      label(
          measurer,
          "${if (lvl == "urgent") "긴급" else "일반"} ${fmt(z)}m",
          Offset(px(half) + 6.dp.toPx(), py(z) - 17.dp.toPx()),
          TextStyle(fontSize = 12.sp, color = c, fontWeight = FontWeight.Bold),
      )
    }

    // 물체 (좌우 범위 막대)
    val target = decision?.target
    val warning = decision != null && decision.level != "off"
    decision?.objects?.forEach { o ->
      val lo = o.lateralMinM ?: return@forEach
      val hi = o.lateralMaxM ?: return@forEach
      val z = o.distanceM ?: return@forEach
      val color = mapColor(o)
      val zc = min(z, yMax)
      val x1 = px(max(lo, -X_RANGE_M))
      val x2 = max(px(min(hi, X_RANGE_M)), x1 + 4.dp.toPx())
      val bar = 7.dp.toPx()
      drawRect(color, Offset(x1, py(zc) - bar), Size(x2 - x1, 2 * bar))
      if (lo < -X_RANGE_M) label(measurer, "◀", Offset(left - 14.dp.toPx(), py(zc) - 8.dp.toPx()), TextStyle(fontSize = 11.sp, color = color))
      if (hi > X_RANGE_M) label(measurer, "▶", Offset(right + 1.dp.toPx(), py(zc) - 8.dp.toPx()), TextStyle(fontSize = 11.sp, color = color))
      val trackId = o.trackId ?: o.index?.let { detections.getOrNull(it)?.trackId }
      val isTarget = warning && target?.trackId != null && trackId == target.trackId && o.classId == target.classId
      if (isTarget) {
        val pad = 4.dp.toPx()
        drawRect(Color.White, Offset(x1 - pad, py(zc) - bar - pad), Size(x2 - x1 + 2 * pad, 2 * (bar + pad)), style = Stroke(3.dp.toPx()))
      }
      label(
          measurer,
          "${classText(o.classId)}${trackId?.let { " #$it" } ?: ""} ${fmt(z)}m",
          Offset(min(x2 + 6.dp.toPx(), right - 90.dp.toPx()), py(zc) - bar - 16.dp.toPx()),
          TextStyle(fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold),
      )
    }

    // 사용자
    drawRect(GUIDE, Offset(px(-BODY_HALF_M), bottom + 6.dp.toPx()), Size(px(BODY_HALF_M) - px(-BODY_HALF_M), 10.dp.toPx()))
    label(measurer, "사용자", Offset(px(0.0) - 16.dp.toPx(), bottom + 17.dp.toPx()), small)
  }
}

private fun DrawScope.zone(x1: Float, y1: Float, x2: Float, y2: Float, color: Color) {
  drawRect(color, Offset(x1, y1), Size(x2 - x1, y2 - y1))
}

private fun DrawScope.label(measurer: TextMeasurer, s: String, at: Offset, style: TextStyle) {
  drawText(measurer.measure(s, style), topLeft = at)
}

/** 진동 모터 6칸. 켜진 모터를 경고 단계 색으로 채운다. */
@Composable
private fun MotorRow(decision: Decision?) {
  val cmd = decision?.command
  val lit = cmd?.motors.orEmpty().toSet()
  val color = levelColor(cmd?.level)
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
    Text("진동", Modifier.width(36.dp), style = MaterialTheme.typography.labelLarge)
    MOTORS.forEach { m ->
      val on = m in lit
      Surface(
          Modifier.weight(1f),
          shape = RoundedCornerShape(6.dp),
          color = if (on) color else MaterialTheme.colorScheme.surfaceVariant,
      ) {
        Text(
            m,
            Modifier.padding(vertical = 8.dp),
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.Bold,
            color = if (on) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

/** 물체마다 판단과 그 이유 (가까운 순). 그림에 못 그리는 판단 불가 물체도 여기서 보인다. */
@Composable
private fun ObjectTable(decision: Decision?, detections: List<Detection>) {
  if (decision == null) return
  val rows =
      detections
          .withIndex()
          .map { (i, d) -> d to decision.objectAt(i) }
          .sortedBy { (d, o) -> o?.distanceM ?: d.depthMedian ?: Double.MAX_VALUE }
  if (rows.isEmpty()) {
    Text("탐지된 물체 없음", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    return
  }
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    rows.forEach { (d, o) ->
      val color = o?.let(::mapColor) ?: RISK_UNKNOWN_COLOR
      val span =
          if (o?.lateralMinM != null && o.lateralMaxM != null) String.format(Locale.US, "%+.2f~%+.2fm", o.lateralMinM, o.lateralMaxM)
          else "-"
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Text(classText(d.classId) + (d.trackId?.let { " #$it" } ?: ""), Modifier.width(76.dp), style = MaterialTheme.typography.bodySmall)
        Text((o?.distanceM ?: d.depthMedian)?.let { "${fmt(it)}m" } ?: "-", Modifier.width(44.dp), style = MaterialTheme.typography.bodySmall)
        Text(span, Modifier.width(96.dp), style = MaterialTheme.typography.bodySmall)
        Text(
            statusText(o) + " · " + reasonText(o?.reason),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (o?.status == "candidate") FontWeight.Bold else FontWeight.Normal,
            color = if (o?.status == "candidate") color else MaterialTheme.colorScheme.onSurface,
        )
      }
    }
  }
}

private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)
