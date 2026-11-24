//
// WearablesManager.kt  (iOS: Wearables/WearablesManager.swift)
//
// [1단계] 우리 앱을 Meta AI 앱에 "등록"하고, 연결된 안경 목록을 지켜본다.
//
// 등록(registration)이란?
//   우리 앱이 안경을 써도 되는지 Meta AI 앱에게 허락받는 과정.
//   connect()를 부르면 Meta AI 앱이 열리고, 사용자가 승인하면 우리 앱으로 돌아온다.
//   (Developer Mode가 켜져 있어야 함. 켜는 방법은 android/README.md 참고)
//

package com.example.glassframe.wearables

import android.app.Activity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.DeviceCompatibility
import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class WearablesManager : ViewModel() {
  /** 등록 상태: AVAILABLE(등록 가능) / REGISTERING(진행 중) / REGISTERED(완료) / UNAVAILABLE */
  var registrationState by mutableStateOf(RegistrationState.UNAVAILABLE)
    private set

  /** 현재 보이는 안경 ID 목록 */
  var devices by mutableStateOf<List<DeviceIdentifier>>(emptyList())
    private set

  var errorMessage by mutableStateOf<String?>(null)

  val isRegistered: Boolean
    get() = registrationState == RegistrationState.REGISTERED

  private val deviceNames = mutableStateMapOf<DeviceIdentifier, String>()
  private val deviceJobs = HashMap<DeviceIdentifier, Job>()
  private var monitoringStarted = false

  /** SDK가 알려주는 상태 변화를 계속 받아서 화면에 반영. Wearables.initialize 뒤에 부른다. */
  fun startMonitoring() {
    if (monitoringStarted) return
    monitoringStarted = true

    viewModelScope.launch { Wearables.registrationState.collect { registrationState = it } }
    viewModelScope.launch {
      Wearables.registrationErrorStream.collect { errorMessage = it.description }
    }
    viewModelScope.launch {
      Wearables.devices.collect { ids ->
        devices = ids.toList()
        observeDevices(ids)
      }
    }
  }

  private fun observeDevices(ids: Set<DeviceIdentifier>) {
    (deviceJobs.keys - ids).forEach { id ->
      deviceJobs.remove(id)?.cancel()
      deviceNames.remove(id)
    }
    (ids - deviceJobs.keys).forEach { id ->
      deviceJobs[id] =
          viewModelScope.launch {
            Wearables.devicesMetadata[id]?.collect { device ->
              deviceNames[id] = device.name
              if (device.compatibility == DeviceCompatibility.DEVICE_UPDATE_REQUIRED) {
                errorMessage = "${deviceName(id)}: 안경 소프트웨어 업데이트가 필요합니다."
              }
            }
          }
    }
  }

  /** 안경 이름 (화면 표시용) */
  fun deviceName(id: DeviceIdentifier): String = deviceNames[id]?.takeIf { it.isNotEmpty() } ?: id.toString()

  /** Meta AI 앱으로 이동해서 우리 앱 등록을 요청 */
  fun connect(activity: Activity) {
    if (registrationState == RegistrationState.REGISTERING) return
    Wearables.startRegistration(activity)
  }

  /** 등록 해제 */
  fun disconnect(activity: Activity) {
    Wearables.startUnregistration(activity)
  }
}
