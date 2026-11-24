//
// FrameProcessor.kt  (iOS: Processing/FrameProcessor.swift)
//
// 안경에서 들어온 프레임을 "처리"하는 곳. 프레임 수 / FPS / 해상도를 세고 서버로 넘긴다.
//
// process()는 프레임 수신 스레드에서 호출되므로 메인 스레드를 신경 쓰지 않아도 된다.
// (단, 프레임 간격보다 오래 걸리면 밀리니 주의: 15fps면 약 66ms)
//

package com.example.glassframe.processing

import android.graphics.Bitmap

/** 프레임 한 장. iOS의 UIImage 역할 (Android SDK는 이미지를 만들어 주지 않아서 직접 들고 다닌다) */
class GlassFrame(
    /** JPEG 인코딩 입력 */
    val nv21: ByteArray,
    val width: Int,
    val height: Int,
    /** 미리보기와 박스 표시용 */
    val bitmap: Bitmap,
)

class FrameProcessor {
  data class Stats(
      val totalFrames: Int = 0,
      val fps: Double = 0.0,
      val frameWidth: Int = 0,
      val frameHeight: Int = 0,
  )

  private val lock = Any()
  private var stats = Stats()
  private var windowStart = uptimeSeconds()
  private var windowCount = 0

  /** 서버 전송 담당. 시작/종료는 GlassesStreamManager가 스트림과 함께 한다. */
  val uploader = FrameUploader()

  /** 프레임 한 장 처리. 처리 후 통계를 돌려준다. */
  fun process(frame: GlassFrame): Stats {
    val now = uptimeSeconds()
    val current =
        synchronized(lock) {
          windowCount += 1
          // 1초마다 FPS 갱신
          val elapsed = now - windowStart
          val fps =
              if (elapsed >= 1.0) {
                val value = windowCount / elapsed
                windowCount = 0
                windowStart = now
                value
              } else {
                stats.fps
              }
          stats = Stats(stats.totalFrames + 1, fps, frame.width, frame.height)
          stats
        }

    // 서버로 전송 (보낼 수 있을 때만 JPEG 인코딩하고, 아니면 최신 프레임 1장만 대기시킨다)
    uploader.submit(frame)

    return current
  }

  fun reset() {
    synchronized(lock) {
      stats = Stats()
      windowStart = uptimeSeconds()
      windowCount = 0
    }
  }
}
