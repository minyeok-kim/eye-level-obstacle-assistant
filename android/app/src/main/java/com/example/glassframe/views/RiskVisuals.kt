//
// RiskVisuals.kt
//
// 서버 위험 판단(decision_logic 결과)을 화면에 보여 주는 공통 요소: 단계 색, 문구, 미리보기 위 배너.
// 판단은 서버가 하고, 앱은 받은 값을 그대로 보여 주기만 한다.
//   level     : off(경고 없음) / normal(일반 경고) / urgent(긴급 경고)
//   direction : left / center / right = 장애물이 있는 위치 (피할 방향이 아님)
//

package com.example.glassframe.views

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.glassframe.processing.Decision
import com.example.glassframe.processing.DecisionObject
import com.example.glassframe.processing.DecisionTarget
import com.example.glassframe.wearables.DecisionState
import java.util.Locale

/** 판단할 수 없는 상태(결과 없음·끊김·판단 불가)의 색 */
val RISK_UNKNOWN_COLOR = Color(0xFF6B7280)

fun levelColor(level: String?): Color =
    when (level) {
      "urgent" -> Color(0xFFDC2626)
      "normal" -> Color(0xFFF97316)
      else -> Color(0xFF16A34A)
    }

fun levelText(level: String?): String =
    when (level) {
      "urgent" -> "긴급 경고"
      "normal" -> "일반 경고"
      else -> "경고 없음"
    }

fun directionText(direction: String?): String =
    when (direction) {
      "left" -> "왼쪽"
      "center" -> "정면"
      "right" -> "오른쪽"
      else -> "-"
    }

private fun directionArrow(direction: String?): String =
    when (direction) {
      "left" -> "←"
      "right" -> "→"
      else -> "↑"
    }

fun classText(classId: Int?): String =
    when (classId) {
      0 -> "사람"
      1 -> "자전거"
      3 -> "오토바이"
      else -> "물체"
    }

/** "사람 #3 · 2.1m" */
fun targetText(t: DecisionTarget): String {
  val id = t.trackId?.let { " #$it" } ?: ""
  val dist = t.distanceM?.let { String.format(Locale.US, " · %.1fm", it) } ?: ""
  return classText(t.classId) + id + dist
}

/** 서버 판단 사유(reason) → 화면 문구. 모르는 값은 그대로 보여 준다. */
fun reasonText(reason: String?): String =
    when (reason) {
      null -> "-"
      "distance_threshold" -> "경고 거리 안"
      "no_warning_candidate" -> "진행 경로 안에 경고할 물체 없음"
      "target_unavailable_hold" -> "대상이 잠깐 안 보여 경고 유지 중"
      "loss_timeout" -> "대상을 놓쳐 경고 해제"
      "insufficient_object_data" -> "거리·위치를 판단할 수 없는 물체 있음"
      "input_timeout" -> "서버 입력 끊김"
      "tick" -> "새 프레임 없음"
      "duplicate_or_out_of_order" -> "순서가 어긋난 프레임 (무시)"
      "outside_path" -> "진행 경로 밖"
      "beyond_warning_distance" -> "경로 안, 경고 거리 밖"
      "unsupported_class" -> "대상 종류 아님"
      "low_confidence" -> "탐지 신뢰도 낮음"
      "invalid_distance" -> "거리 없음"
      "invalid_bbox", "bbox_out_of_bounds" -> "박스 좌표 오류"
      "invalid_confidence" -> "신뢰도 값 오류"
      "invalid_or_duplicate_track_id" -> "추적 ID 중복"
      "camera_calibration_required" -> "캘리브레이션 없음"
      "calibration_resolution_mismatch" -> "이 해상도의 캘리브레이션 없음"
      "geometry_unavailable" -> "좌우 위치 계산 실패"
      "outside_eye_level" -> "눈높이 밖"
      "image_size_required", "detections_required", "invalid_frame_id", "frame_processing_error" -> "입력 오류 ($reason)"
      else -> reason
    }

/** 박스 옆에 붙일 짧은 판단 표시 ("긴급", "관찰", "경로 밖", "판단 불가") */
fun objectTag(o: DecisionObject?): String =
    when (o?.status) {
      null -> ""
      "candidate" -> if (o.level == "urgent") "긴급" else "일반"
      "watch" -> "관찰"
      "excluded" -> if (o.reason == "outside_path") "경로 밖" else ""
      else -> "판단 불가"
    }

/** 박스 색: 경고 후보면 단계 색, 판단 불가면 회색, 나머지는 null(종류 색 그대로) */
fun objectColor(o: DecisionObject?): Color? =
    when (o?.status) {
      "candidate" -> levelColor(o.level)
      "unknown" -> RISK_UNKNOWN_COLOR
      else -> null
    }

/** 끊겼을 때 배너에 덧붙이는 마지막 판단 (예: "긴급 경고 · 정면", "경고 없음") */
private fun lastDecisionText(d: Decision): String {
  val level = d.level ?: "off"
  return if (level == "off") "경고 없음" else "${levelText(level)} · ${directionText(d.command?.direction ?: d.target?.direction)}"
}

/** 미리보기 위에 붙는 위험 판단 배너. 두 미리보기(실시간·서버 결과)와 동시에 보인다. */
@Composable
fun RiskBanner(decision: Decision?, state: DecisionState, modifier: Modifier = Modifier) {
  val level = decision?.level ?: "off"
  val judging = state == DecisionState.OK && decision != null
  val active = judging && level != "off"
  val degraded = judging && !active && decision?.status in setOf("degraded", "error")
  val color = if (judging && !degraded) levelColor(level) else RISK_UNKNOWN_COLOR
  val target = decision?.target
  val title =
      when {
        state == DecisionState.NO_DATA -> "위험 판단 대기"
        state == DecisionState.STALE -> "판단 불가 · 서버 결과 끊김"
        decision == null -> "서버 위험 판단 없음"
        degraded -> "경고 없음 · 일부 판단 불가"
        !active -> "경고 없음"
        else -> "${levelText(level)} · ${directionText(decision.command?.direction ?: target?.direction)}"
      }
  val detail =
      when {
        state == DecisionState.NO_DATA -> "스트림을 시작하면 서버가 판단한 결과를 보여 줍니다"
        state == DecisionState.STALE -> "1초 넘게 결과가 없습니다. 안전하다는 뜻이 아닙니다" + (decision?.let { " · 마지막 판단: " + lastDecisionText(it) } ?: "")
        decision == null -> "서버에서 decision_logic이 꺼져 있거나 불러오지 못했습니다"
        !active -> reasonText(decision.reason)
        else -> {
          val motors = decision.command?.motors.orEmpty()
          val hold = if (decision.status == "held_missing") " · 잠깐 안 보여 유지 중" else ""
          (target?.let(::targetText) ?: "-") + (if (motors.isNotEmpty()) " · 진동 ${motors.joinToString(" ")}" else "") + hold
        }
      }
  Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = color) {
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Text(
          if (active) directionArrow(decision?.command?.direction ?: target?.direction) else if (judging && !degraded) "✓" else "…",
          Modifier.width(36.dp),
          fontSize = 30.sp,
          fontWeight = FontWeight.Bold,
          color = Color.White,
          textAlign = TextAlign.Center,
      )
      Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = Color.White)
      }
      if (active) {
        // 왼쪽·정면·오른쪽 세 칸 중 장애물이 있는 칸을 채운다 (진동 모터 위치)
        val dir = decision?.command?.direction ?: target?.direction
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          listOf("left", "center", "right").forEach { d ->
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = if (d == dir) Color.White else Color.White.copy(alpha = 0.3f),
                modifier = Modifier.width(18.dp),
            ) {
              Text(" ", fontSize = 22.sp)
            }
          }
        }
      }
    }
  }
}
