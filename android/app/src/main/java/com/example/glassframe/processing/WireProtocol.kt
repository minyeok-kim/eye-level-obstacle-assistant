//
// WireProtocol.kt  (iOS: Processing/FrameUploader.swift의 전송 형식, 응답 모델)
//
// 전송 형식 (이진 메시지 = 22바이트 헤더(빅엔디안) + JPEG 바이트)
//   [0]      protocolVersion  UInt8
//   [1]      orientation      UInt8   (0 = 정방향)
//   [2..5]   frameId          UInt32
//   [6..13]  capturedAtMs     UInt64  (폰이 프레임을 받은 시각, 폰 시계 기준 epoch ms)
//   [14..15] width            UInt16
//   [16..17] height           UInt16
//   [18..21] imageLength      UInt32
//
// 응답 (텍스트 JSON)
//   protocol_version, frame_id, processing_ms, server_ms{...},
//   detections[ {track_id, class_id, class_name, conf, bbox, bbox_area, depth_median} ],
//   decision{ status, reason, target, objects[], command }   <- 서버 decision_logic 엔진의 위험 판단 결과
//

package com.example.glassframe.processing

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Detection(
    val trackId: Int? = null,
    val classId: Int? = null,
    val className: String? = null,
    val conf: Double? = null,
    /** [x1, y1, x2, y2], 보낸 프레임 기준 픽셀 좌표 */
    val bbox: List<Double>? = null,
    val bboxArea: Double? = null,
    /** 미터. 거리를 계산하지 않았거나 값이 없으면 null */
    val depthMedian: Double? = null,
)

/** 서버가 단계별로 잰 시간 (ms). 서버 시계로 잰 "구간 길이"라서 폰 시계와 섞어도 된다. */
data class ServerTiming(
    val queue: Double? = null,
    val decode: Double? = null,
    val detectTrack: Double? = null,
    val depth: Double? = null,
    val post: Double? = null,
    /** 위험 판단 (decision_logic) */
    val decision: Double? = null,
    val total: Double? = null,
)

// MARK: - 위험 판단 (서버 decision_logic 결과. 값 이름은 서버 그대로)
//   level     : off / normal(일반 경고) / urgent(긴급 경고)
//   direction : left / center / right  - 장애물이 있는 위치 (피할 방향이 아님)

/** 판단 대상으로 고른 물체 */
data class DecisionTarget(
    val trackId: Int? = null,
    val classId: Int? = null,
    val distanceM: Double? = null,
    val level: String = "off",
    val direction: String? = null,
    /** 몸 중심 기준 좌우 범위 (m, 오른쪽 +) */
    val lateralMinM: Double? = null,
    val lateralMaxM: Double? = null,
)

/**
 * detections[index] 하나에 대한 판단.
 * status: candidate(경고 후보) / watch(경로 안이지만 경고 거리 밖) / excluded(경로 밖 등) / unknown(판단 불가)
 */
data class DecisionObject(
    val index: Int? = null,
    val status: String = "unknown",
    val reason: String? = null,
    val level: String? = null,
    val direction: String? = null,
    val distanceM: Double? = null,
    val pathOverlap: Boolean? = null,
    val trackId: Int? = null,
    val classId: Int? = null,
    /** 몸 중심 기준 좌우 범위 (m, 오른쪽 +). 거리·캘리브레이션이 있어 계산된 물체만 */
    val lateralMinM: Double? = null,
    val lateralMaxM: Double? = null,
)

/**
 * 서버 판단 설정 (/health의 decision 항목). [회피 판단] 창의 그림 기준선이다.
 * 서버에서 못 받으면 decision_logic 기본값(DEFAULT)으로 그린다.
 */
data class DecisionGeometry(
    val normalM: Double = 4.0,
    val urgentM: Double = 2.5,
    /** 진행 경로 반폭 = 몸 폭/2 + 좌우 여유 */
    val pathHalfWidthM: Double = 0.5,
    /** 이 띠를 가로막으면 정면(center) */
    val centerHalfWidthM: Double = 0.1,
    /** 경고 중인 대상은 이만큼 더 멀어져야 해제 */
    val releaseDistanceM: Double = 0.2,
    val fromServer: Boolean = false,
) {
  companion object {
    val DEFAULT = DecisionGeometry()
  }
}

/** 진동 명령 (논리 명령. 실제 BLE 전송은 아직 없음) */
data class DecisionCommand(
    val seq: Long? = null,
    val direction: String? = null,
    val level: String = "off",
    val motors: List<String> = emptyList(),
    val changed: Boolean = false,
    val validForMs: Int? = null,
    val targetTrackId: Int? = null,
)

data class Decision(
    /** ok / held_missing / target_lost / degraded / ignored / error 등 */
    val status: String = "ok",
    val reason: String? = null,
    val target: DecisionTarget? = null,
    val objects: List<DecisionObject> = emptyList(),
    val command: DecisionCommand? = null,
) {
  /** 지금 경고 단계 (명령 기준) */
  val level: String
    get() = command?.level ?: target?.level ?: "off"

  fun objectAt(index: Int): DecisionObject? = objects.firstOrNull { it.index == index }

  /** 판단 대상에 해당하는 detections 인덱스 (추적 ID, 없으면 종류·거리로 찾는다) */
  fun targetIndex(detections: List<Detection>): Int? {
    val t = target ?: return null
    val byId = t.trackId?.let { id -> detections.indexOfFirst { it.trackId == id && it.classId == t.classId } }
    if (byId != null && byId >= 0) return byId
    return objects.firstOrNull { it.status == "candidate" && it.distanceM == t.distanceM }?.index
  }
}

data class WireResponse(
    val frameId: Long,
    val processingMs: Double?,
    val serverMs: ServerTiming?,
    val detections: List<Detection>?,
    /** 서버에서 판단 엔진이 꺼져 있으면 null */
    val decision: Decision? = null,
)

object WireProtocol {
  const val PROTOCOL_VERSION = 1
  const val HEADER_SIZE = 22

  /** frameId는 UInt32 범위(0..2^32-1)의 값이다. */
  fun makePacket(
      frameId: Long,
      capturedAtMs: Long,
      width: Int,
      height: Int,
      jpeg: ByteArray,
  ): ByteArray {
    val buffer = ByteBuffer.allocate(HEADER_SIZE + jpeg.size).order(ByteOrder.BIG_ENDIAN)
    buffer.put(PROTOCOL_VERSION.toByte())
    buffer.put(0) // orientation
    buffer.putInt(frameId.toInt())
    buffer.putLong(capturedAtMs)
    buffer.putShort(width.coerceIn(0, 0xFFFF).toShort())
    buffer.putShort(height.coerceIn(0, 0xFFFF).toShort())
    buffer.putInt(jpeg.size)
    buffer.put(jpeg)
    return buffer.array()
  }

  /** frame_id가 없거나 JSON이 아니면 null. 나머지 항목은 없어도 된다. */
  fun parseResponse(text: String): WireResponse? =
      try {
        val json = JSONObject(text)
        json.longOrNull("frame_id")?.let { frameId ->
          WireResponse(
              frameId = frameId,
              processingMs = json.doubleOrNull("processing_ms"),
              serverMs = json.optJSONObject("server_ms")?.let(::parseTiming),
              detections = json.optJSONArray("detections")?.let(::parseDetections),
              decision = json.optJSONObject("decision")?.let(::parseDecision),
          )
        }
      } catch (_: JSONException) {
        null
      }

  /** 서버 /health 응답에서 판단 설정. 판단이 꺼져 있거나 형식이 다르면 null. 빠진 값은 기본값. */
  fun parseHealthDecision(text: String): DecisionGeometry? =
      try {
        val d = JSONObject(text).optJSONObject("decision")
        if (d == null || !d.optBoolean("enabled")) null
        else {
          val def = DecisionGeometry.DEFAULT
          DecisionGeometry(
              normalM = d.doubleOrNull("normal_m") ?: def.normalM,
              urgentM = d.doubleOrNull("urgent_m") ?: def.urgentM,
              pathHalfWidthM = d.doubleOrNull("path_half_width_m") ?: def.pathHalfWidthM,
              centerHalfWidthM = d.doubleOrNull("center_half_width_m") ?: def.centerHalfWidthM,
              releaseDistanceM = d.doubleOrNull("release_distance_margin_m") ?: def.releaseDistanceM,
              fromServer = true,
          )
        }
      } catch (_: JSONException) {
        null
      }

  private fun parseTiming(o: JSONObject) =
      ServerTiming(
          queue = o.doubleOrNull("queue"),
          decode = o.doubleOrNull("decode"),
          detectTrack = o.doubleOrNull("detect_track"),
          depth = o.doubleOrNull("depth"),
          post = o.doubleOrNull("post"),
          decision = o.doubleOrNull("decision"),
          total = o.doubleOrNull("total"),
      )

  private fun parseDecision(o: JSONObject): Decision {
    val objects = o.optJSONArray("objects")
    return Decision(
        status = o.stringOrNull("status") ?: "ok",
        reason = o.stringOrNull("reason"),
        target =
            o.optJSONObject("target")?.let { t ->
              DecisionTarget(
                  trackId = t.longOrNull("track_id")?.toInt(),
                  classId = t.longOrNull("class_id")?.toInt(),
                  distanceM = t.doubleOrNull("distance_m"),
                  level = t.stringOrNull("level") ?: "off",
                  direction = t.stringOrNull("direction"),
                  lateralMinM = t.doubleOrNull("lateral_min_m"),
                  lateralMaxM = t.doubleOrNull("lateral_max_m"),
              )
            },
        objects =
            if (objects == null) emptyList()
            else
                (0 until objects.length()).mapNotNull { i ->
                  objects.optJSONObject(i)?.let { b ->
                    DecisionObject(
                        index = b.longOrNull("index")?.toInt(),
                        status = b.stringOrNull("status") ?: "unknown",
                        reason = b.stringOrNull("reason"),
                        level = b.stringOrNull("level"),
                        direction = b.stringOrNull("direction"),
                        distanceM = b.doubleOrNull("distance_m"),
                        pathOverlap = b.opt("path_overlap") as? Boolean,
                        trackId = b.longOrNull("track_id")?.toInt(),
                        classId = b.longOrNull("class_id")?.toInt(),
                        lateralMinM = b.doubleOrNull("lateral_min_m"),
                        lateralMaxM = b.doubleOrNull("lateral_max_m"),
                    )
                  }
                },
        command =
            o.optJSONObject("command")?.let { c ->
              val motors = c.optJSONArray("motors")
              DecisionCommand(
                  seq = c.longOrNull("command_seq"),
                  direction = c.stringOrNull("direction"),
                  level = c.stringOrNull("level") ?: "off",
                  motors =
                      if (motors == null) emptyList()
                      else (0 until motors.length()).mapNotNull { motors.opt(it) as? String },
                  changed = c.optBoolean("changed"),
                  validForMs = c.longOrNull("valid_for_ms")?.toInt(),
                  targetTrackId = c.longOrNull("target_track_id")?.toInt(),
              )
            },
    )
  }

  private fun parseDetections(array: JSONArray): List<Detection> =
      (0 until array.length()).mapNotNull { i ->
        array.optJSONObject(i)?.let { o ->
          Detection(
              trackId = o.longOrNull("track_id")?.toInt(),
              classId = o.longOrNull("class_id")?.toInt(),
              className = o.opt("class_name") as? String,
              conf = o.doubleOrNull("conf"),
              bbox = o.optJSONArray("bbox")?.let(::parseDoubles),
              bboxArea = o.doubleOrNull("bbox_area"),
              depthMedian = o.doubleOrNull("depth_median"),
          )
        }
      }

  /** 숫자가 아닌 값이 섞여 있으면 null */
  private fun parseDoubles(array: JSONArray): List<Double>? {
    val out = ArrayList<Double>(array.length())
    for (i in 0 until array.length()) {
      out += (array.opt(i) as? Number)?.toDouble() ?: return null
    }
    return out
  }

  private fun JSONObject.doubleOrNull(key: String): Double? = (opt(key) as? Number)?.toDouble()

  private fun JSONObject.longOrNull(key: String): Long? = (opt(key) as? Number)?.toLong()

  private fun JSONObject.stringOrNull(key: String): String? = opt(key) as? String
}
