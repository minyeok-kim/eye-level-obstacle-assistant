// iOS 앱과 같은 서버를 쓰므로, 패킷 바이트 배치와 응답 해석이 iOS 정의와 같은지 확인한다.

package com.example.glassframe

import com.example.glassframe.processing.Detection
import com.example.glassframe.processing.WireProtocol
import com.example.glassframe.processing.YuvConverter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireProtocolTest {
  @Test
  fun packetIsBigEndianHeaderPlusJpeg() {
    val packet =
        WireProtocol.makePacket(
            frameId = 0x01020304L,
            capturedAtMs = 0x0102030405060708L,
            width = 360,
            height = 640,
            jpeg = byteArrayOf(0x7F, 0x11),
        )
    val expected =
        intArrayOf(
                1, 0, // version, orientation
                1, 2, 3, 4, // frameId
                1, 2, 3, 4, 5, 6, 7, 8, // capturedAtMs
                0x01, 0x68, // 360
                0x02, 0x80, // 640
                0, 0, 0, 2, // imageLength
                0x7F, 0x11,
            )
            .map { it.toByte() }
            .toByteArray()
    assertArrayEquals(expected, packet)
  }

  @Test
  fun largestUInt32FrameIdIsPreserved() {
    val packet = WireProtocol.makePacket(0xFFFFFFFFL, 0, 0, 0, ByteArray(0))
    assertEquals(WireProtocol.HEADER_SIZE, packet.size)
    (2..5).forEach { assertEquals(0xFF.toByte(), packet[it]) }
  }

  @Test
  fun parsesFullResponse() {
    val r =
        WireProtocol.parseResponse(
            """
            {"protocol_version":1,"frame_id":4294967295,"processing_ms":12.5,
             "server_ms":{"queue":1,"decode":2.5,"detect_track":3,"depth":null,"post":0.5,"total":7},
             "detections":[{"track_id":7,"class_id":0,"class_name":"person","conf":0.9,
               "bbox":[1,2,3.5,4],"bbox_area":10,"depth_median":1.25,"direction":"left"}]}
            """)!!
    assertEquals(4294967295L, r.frameId)
    assertEquals(12.5, r.processingMs!!, 0.0)
    assertEquals(3.0, r.serverMs!!.detectTrack!!, 0.0)
    assertNull(r.serverMs!!.depth)
    val d = r.detections!!.single()
    assertEquals(7, d.trackId)
    assertEquals(listOf(1.0, 2.0, 3.5, 4.0), d.bbox)
    assertEquals(1.25, d.depthMedian!!, 0.0)
  }

  @Test
  fun optionalFieldsMayBeMissingButFrameIdIsRequired() {
    val minimal = WireProtocol.parseResponse("""{"frame_id":3}""")!!
    assertNull(minimal.detections)
    assertNull(minimal.serverMs)
    assertNull(WireProtocol.parseResponse("""{"detections":[]}"""))
    assertNull(WireProtocol.parseResponse("not json"))
  }

  @Test
  fun parsesDecisionFromServer() {
    // 서버 decision_logic 결과 (DecisionEngine.update 출력 그대로)
    val r =
        WireProtocol.parseResponse(
            """
            {"frame_id":5,"server_ms":{"decision":0.3},
             "detections":[{"track_id":9,"class_id":1,"conf":0.8,"bbox":[0,0,10,10],"depth_median":3.0},
                           {"track_id":17,"class_id":0,"conf":0.9,"bbox":[1,2,3,4],"depth_median":2.4}],
             "decision":{"session_id":"conn1","frame_id":5,"status":"ok","reason":"distance_threshold",
               "target":{"track_id":17,"class_id":0,"distance_m":2.4,"lateral_min_m":-0.2,"lateral_max_m":0.1,
                         "level":"urgent","direction":"center","frame_id":5,"reason":"distance_threshold"},
               "objects":[{"status":"excluded","reason":"outside_path","track_id":9,"class_id":1,"index":0,
                           "distance_m":3.0,"path_overlap":false},
                          {"status":"candidate","reason":"distance_threshold","track_id":17,"class_id":0,"index":1,
                           "distance_m":2.4,"lateral_min_m":-0.2,"lateral_max_m":0.1,
                           "level":"urgent","direction":"center","path_overlap":true}],
               "command":{"session_id":"conn1","command_seq":12,"source_frame_id":5,"target_track_id":17,
                          "direction":"center","level":"urgent","motors":["C1","C2"],"changed":true,"valid_for_ms":300}}}
            """)!!
    assertEquals(0.3, r.serverMs!!.decision!!, 0.0)
    val d = r.decision!!
    assertEquals("urgent", d.level)
    assertEquals(listOf("C1", "C2"), d.command!!.motors)
    assertEquals("excluded", d.objectAt(0)!!.status)
    assertEquals(false, d.objectAt(0)!!.pathOverlap)
    assertEquals(1, d.targetIndex(r.detections!!))
    assertEquals(-0.2, d.objectAt(1)!!.lateralMinM!!, 0.0)
    assertEquals(0.1, d.objectAt(1)!!.lateralMaxM!!, 0.0)
    assertEquals(17, d.objectAt(1)!!.trackId)
    assertNull(d.objectAt(0)!!.lateralMinM)
    assertNull(WireProtocol.parseResponse("""{"frame_id":1}""")!!.decision) // 서버에 판단 엔진이 없을 때
  }

  @Test
  fun parsesDecisionGeometryFromHealth() {
    val g =
        WireProtocol.parseHealthDecision(
            """{"ok":true,"decision":{"enabled":true,"normal_m":5.0,"urgent_m":3.0,
                "path_half_width_m":0.6,"center_half_width_m":0.15,"release_distance_margin_m":0.25}}""")!!
    assertEquals(5.0, g.normalM, 0.0)
    assertEquals(3.0, g.urgentM, 0.0)
    assertEquals(0.6, g.pathHalfWidthM, 0.0)
    assertEquals(0.15, g.centerHalfWidthM, 0.0)
    assertTrue(g.fromServer)
    // 예전 서버(경로 폭 없음)면 빠진 값은 기본값
    assertEquals(0.5, WireProtocol.parseHealthDecision("""{"decision":{"enabled":true,"normal_m":4.0}}""")!!.pathHalfWidthM, 0.0)
    assertNull(WireProtocol.parseHealthDecision("""{"decision":{"enabled":false}}"""))
    assertNull(WireProtocol.parseHealthDecision("not json"))
  }

  @Test
  fun i420ToNv21SwapsChromaOrder() {
    // 2x2: Y 4개, U 1개, V 1개
    val nv21 = YuvConverter.i420ToNv21(byteArrayOf(1, 2, 3, 4, 50, 60), 2, 2)
    assertArrayEquals(byteArrayOf(1, 2, 3, 4, 60, 50), nv21)
    assertEquals(6, YuvConverter.expectedSize(2, 2))
    assertEquals(360 * 640 * 3 / 2, YuvConverter.expectedSize(360, 640))
  }

  @Test
  fun nv21ToArgbColors() {
    // 흰색(Y=235), 검은색(Y=16), 빨간색(Y=81 U=90 V=240)
    assertEquals(0xFFFFFFFF.toInt(), YuvConverter.nv21ToArgb(bytes(235, 128, 128), 2, 2)[0])
    assertEquals(0xFF000000.toInt(), YuvConverter.nv21ToArgb(bytes(16, 128, 128), 2, 2)[0])
    val red = YuvConverter.nv21ToArgb(bytes(81, 240, 90), 2, 2)[0]
    assertTrue((red shr 16 and 0xFF) > 240)
    assertTrue((red shr 8 and 0xFF) < 15)
    assertTrue((red and 0xFF) < 15)
  }

  private fun bytes(y: Int, v: Int, u: Int) =
      byteArrayOf(y.toByte(), y.toByte(), y.toByte(), y.toByte(), v.toByte(), u.toByte())
}
