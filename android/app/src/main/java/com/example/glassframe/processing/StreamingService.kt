//
// StreamingService.kt  (Android 전용)
//
// 화면이 꺼지거나 앱이 뒤로 가도 스트림과 서버 전송이 끊기지 않게 하는 포그라운드 서비스.
// Android는 백그라운드 앱을 제한하므로 필요하다.
//
// 정지도 startForegroundService로 보낸다. 시작 직후 stopService를 부르면 startForeground를 호출하기 전에
// 서비스가 내려가 앱이 죽을 수 있기 때문이다. (Meta 샘플 CameraAccess와 같은 방식)
//

package com.example.glassframe.processing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.example.glassframe.MainActivity
import com.example.glassframe.R

class StreamingService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    try {
      startForeground(
          NOTIFICATION_ID,
          createNotification(),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
      )
    } catch (e: Exception) {
      Log.e(TAG, "포그라운드 진입 실패", e)
      stopSelf()
      return START_NOT_STICKY
    }

    if (intent?.action == ACTION_STOP) {
      releaseWakeLock()
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
      return START_NOT_STICKY
    }

    if (wakeLock == null) {
      wakeLock =
          getSystemService(PowerManager::class.java)
              .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlassFrame::Streaming")
              .apply { acquire(WAKELOCK_TIMEOUT_MS) }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    releaseWakeLock()
    super.onDestroy()
  }

  private fun releaseWakeLock() {
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
  }

  private fun createNotification(): Notification {
    val channel = NotificationChannel(CHANNEL_ID, "안경 스트림", NotificationManager.IMPORTANCE_LOW)
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    val openApp =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
    return Notification.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.app_name))
        .setContentText("안경 카메라 스트림 실행 중")
        .setSmallIcon(R.drawable.ic_glasses)
        .setOngoing(true)
        .setContentIntent(openApp)
        .build()
  }

  companion object {
    private const val TAG = "GlassFrame"
    private const val CHANNEL_ID = "stream"
    private const val NOTIFICATION_ID = 1001
    private const val ACTION_STOP = "com.example.glassframe.STOP_STREAMING"
    private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L // 해제 누락 대비

    fun start(context: Context) {
      context.startForegroundService(Intent(context, StreamingService::class.java))
    }

    fun stop(context: Context) {
      context.startForegroundService(
          Intent(context, StreamingService::class.java).setAction(ACTION_STOP))
    }
  }
}
