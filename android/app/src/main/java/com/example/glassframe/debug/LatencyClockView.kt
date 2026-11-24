//
// LatencyClockView.kt  (iOS: Debug/LatencyClockView.swift)
//
// 안경 → 폰 구간 지연을 재는 화면.
//
// 원리: 폰 화면에 "지금 시각"을 크게 띄우고, 안경이 그 화면을 보게 한다.
//   아래 미리보기에는 안경이 본 화면(= 조금 전 시각)이 나오므로,
//   스크린샷 한 장에서  (큰 숫자) − (미리보기 속 숫자)  가 안경 촬영 → 폰 화면 표시까지의 지연이다.
//   (60초마다 0으로 돌아가므로, 값이 음수면 60을 더한다)
//

package com.example.glassframe.debug

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.glassframe.wearables.GlassesStreamManager
import java.util.Locale

@Composable
fun LatencyClockView(stream: GlassesStreamManager, modifier: Modifier = Modifier) {
  var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      withFrameMillis { nowMs = System.currentTimeMillis() }
    }
  }

  Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(
        text = formatClock(nowMs),
        fontSize = 64.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
    )

    Box(
        modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
      val frame = stream.latestFrame
      if (frame != null) {
        Image(
            bitmap = frame.asImageBitmap(),
            contentDescription = "안경 영상",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
      } else {
        Text("프레임 없음 (스트림을 먼저 시작하세요)", color = Color.Gray)
      }
    }

    Text(
        "폰 화면을 안경 쪽으로 들고 스크린샷 (큰 숫자 − 미리보기 속 숫자)",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

/** 초.밀리초 (예: 37.482). 60초마다 0으로 돌아간다. */
private fun formatClock(epochMs: Long): String =
    String.format(Locale.US, "%06.3f", (epochMs % 60_000) / 1000.0)
