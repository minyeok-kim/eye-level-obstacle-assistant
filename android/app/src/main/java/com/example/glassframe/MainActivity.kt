//
// MainActivity.kt  (iOS: GlassFrameApp.swift)
//
// 앱 시작점.
// 1) Android 권한을 받은 뒤 DAT SDK를 초기화(Wearables.initialize)한다.
//    다른 SDK 호출보다 반드시 먼저 해야 한다. (Android는 권한이 있어야 초기화할 수 있어서 iOS와 순서가 다르다)
// 2) Meta AI 앱에서 안경 카메라 권한을 받는 요청을 담당한다.
//

package com.example.glassframe

import android.Manifest.permission.BLUETOOTH
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.CAMERA
import android.Manifest.permission.INTERNET
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.glassframe.debug.MockGlassesHelper
import com.example.glassframe.views.ContentActions
import com.example.glassframe.views.ContentView
import com.example.glassframe.wearables.GlassesStreamManager
import com.example.glassframe.wearables.WearablesManager
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.WearablesError
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MainActivity : ComponentActivity() {
  private val wearables: WearablesManager by viewModels()
  private val stream: GlassesStreamManager by viewModels()

  private val androidPermissionLauncher =
      registerForActivityResult(RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) {
          val startMonitoring = {
            wearables.startMonitoring()
            stream.startMonitoring()
          }
          Wearables.initialize(this)
              .onSuccess { startMonitoring() }
              .onFailure { error, _ ->
                // onStart는 권한 창이나 Meta AI에서 돌아올 때마다 다시 불리므로 이미 초기화된 상태는 정상이다
                if (error == WearablesError.ALREADY_INITIALIZED) {
                  startMonitoring()
                } else {
                  wearables.errorMessage = "SDK 초기화 실패: ${error.description}"
                }
              }
        } else {
          wearables.errorMessage = "블루투스 권한이 있어야 안경에 연결할 수 있습니다."
        }
      }

  // 권한 요청은 한 번에 하나씩만 진행한다
  private val permissionMutex = Mutex()

  private var wearablesContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesPermissionLauncher =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        wearablesContinuation?.resume(result.getOrDefault(PermissionStatus.Denied))
        wearablesContinuation = null
      }

  private var phoneCameraContinuation: CancellableContinuation<Boolean>? = null
  private val phoneCameraLauncher =
      registerForActivityResult(RequestPermission()) { granted ->
        phoneCameraContinuation?.resume(granted)
        phoneCameraContinuation = null
      }

  /** Meta AI 앱으로 이동해서 안경 권한을 요청한다 */
  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      permissionMutex.withLock {
        suspendCancellableCoroutine { continuation ->
          wearablesContinuation = continuation
          continuation.invokeOnCancellation { wearablesContinuation = null }
          wearablesPermissionLauncher.launch(permission)
        }
      }

  /** 가짜 안경 전용: 폰 카메라 권한 */
  private suspend fun requestPhoneCamera(): Boolean {
    if (ContextCompat.checkSelfPermission(this, CAMERA) == PackageManager.PERMISSION_GRANTED) {
      return true
    }
    return permissionMutex.withLock {
      suspendCancellableCoroutine { continuation ->
        phoneCameraContinuation = continuation
        continuation.invokeOnCancellation { phoneCameraContinuation = null }
        phoneCameraLauncher.launch(CAMERA)
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    val actions =
        ContentActions(
            register = { wearables.connect(this) },
            unregister = { wearables.disconnect(this) },
            allowCameraPermission = {
              stream.requestCameraPermissionAndStart(::requestWearablesPermission)
            },
            connectMock = {
              lifecycleScope.launch {
                MockGlassesHelper.connect(this@MainActivity, ::requestPhoneCamera)?.let {
                  stream.errorMessage = it
                }
              }
            },
            disconnectMock = { MockGlassesHelper.disconnect(this) },
            openGlassesAppUpdate = {
              // Meta AI 앱의 "안경 DAT 앱 업데이트" 화면을 연다
              Wearables.openDATGlassesAppUpdate(this).onFailure { error, _ ->
                stream.errorMessage = "업데이트 화면을 열 수 없습니다: ${error.description}"
              }
            },
        )

    setContent {
      val context = LocalContext.current
      val colors =
          if (isSystemInDarkTheme()) dynamicDarkColorScheme(context)
          else dynamicLightColorScheme(context)
      MaterialTheme(colorScheme = colors) { ContentView(wearables, stream, actions) }
    }
  }

  override fun onStart() {
    super.onStart()
    androidPermissionLauncher.launch(arrayOf(BLUETOOTH, BLUETOOTH_CONNECT, INTERNET))
  }
}
