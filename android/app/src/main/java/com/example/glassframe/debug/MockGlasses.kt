//
// MockGlasses.kt  (iOS: Debug/MockGlasses.swift)
//
// 실제 안경 없이 테스트하기 위한 "가짜 안경" (화면에는 DEBUG 빌드에서만 나온다).
// 가짜 안경의 카메라 영상으로 폰 뒷면 카메라를 사용한다.
// 등록/권한도 이미 허용된 상태로 시작하므로 Meta AI 앱 없이도 흐름을 확인할 수 있다.
//

package com.example.glassframe.debug

import android.content.Context
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import com.meta.wearable.dat.mockdevice.api.camera.CameraFacing

object MockGlassesHelper {
  /** 실패하면 오류 메시지를 돌려준다 */
  suspend fun connect(context: Context, requestPhoneCamera: suspend () -> Boolean): String? {
    val kit = MockDeviceKit.getInstance(context.applicationContext)
    kit.enable()

    var failure: String? = null
    val glasses =
        kit.pairedDevices.filterIsInstance<MockGlasses>().firstOrNull()
            ?: kit.pairGlasses(GlassesModel.RAYBAN_META)
                .fold(
                    onSuccess = { it },
                    onFailure = { error, _ ->
                      failure = error.description
                      null
                    },
                )
    if (glasses == null) return failure

    // 전원 켜기 → 안경 펼치기 → 착용
    glasses.powerOn()
    glasses.unfold()
    glasses.don()

    if (requestPhoneCamera()) {
      glasses.services.camera.setCameraFeed(CameraFacing.BACK)
    }
    return null
  }

  fun disconnect(context: Context) {
    MockDeviceKit.getInstance(context.applicationContext).disable()
  }
}
