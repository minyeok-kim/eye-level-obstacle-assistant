//
// YuvConverter.kt  (Android 전용)
//
// iOS는 SDK가 UIImage를 만들어 주지만, Android SDK는 YUV 바이트를 그대로 준다
// (StreamConfiguration의 compressVideo = false).
//   - I420 → NV21 : 안드로이드 기본 JPEG 인코더(YuvImage)의 입력 형식
//   - NV21 → ARGB : 미리보기용 Bitmap
//

package com.example.glassframe.processing

object YuvConverter {
  /** 가로 세로가 w, h인 4:2:0 이미지의 바이트 수 */
  fun expectedSize(width: Int, height: Int): Int =
      width * height + 2 * ((width + 1) / 2) * ((height + 1) / 2)

  /** I420 (Y.. U.. V..) → NV21 (Y.. VUVU..) */
  fun i420ToNv21(i420: ByteArray, width: Int, height: Int): ByteArray {
    val ySize = width * height
    val chromaSize = (i420.size - ySize) / 2
    val nv21 = ByteArray(i420.size)
    System.arraycopy(i420, 0, nv21, 0, ySize)
    val uStart = ySize
    val vStart = ySize + chromaSize
    for (i in 0 until chromaSize) {
      nv21[ySize + 2 * i] = i420[vStart + i]
      nv21[ySize + 2 * i + 1] = i420[uStart + i]
    }
    return nv21
  }

  /** NV21 → ARGB_8888 픽셀 배열 (BT.601 limited range) */
  fun nv21ToArgb(nv21: ByteArray, width: Int, height: Int): IntArray {
    val argb = IntArray(width * height)
    val chromaStride = ((width + 1) / 2) * 2
    var out = 0
    for (row in 0 until height) {
      val chromaRow = width * height + (row / 2) * chromaStride
      for (col in 0 until width) {
        // 512를 더해 반올림 (아래 shr 10은 1024로 나누기)
        val y = ((nv21[row * width + col].toInt() and 0xFF) - 16).coerceAtLeast(0) * 1192 + 512
        val chroma = chromaRow + (col / 2) * 2
        val v = (nv21[chroma].toInt() and 0xFF) - 128
        val u = (nv21[chroma + 1].toInt() and 0xFF) - 128
        val r = ((y + 1634 * v) shr 10).coerceIn(0, 255)
        val g = ((y - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
        val b = ((y + 2066 * u) shr 10).coerceIn(0, 255)
        argb[out++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    return argb
  }
}
