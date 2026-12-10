package com.example.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.security.ForceUpdateInfo
import com.example.security.RuntimeEndpointAssembler
import com.example.ui.theme.InterFont
import com.example.ui.theme.SpaceGroteskFont

@Composable
fun ForceUpdateScreen(
  updateInfo: ForceUpdateInfo,
  isRefreshing: Boolean,
  onCheckAgain: () -> Unit,
  modifier: Modifier = Modifier,
) {
  // Unskippable force update gate: intercept Back button
  BackHandler(enabled = true) {}

  val context = LocalContext.current
  val infiniteTransition = rememberInfiniteTransition(label = "update_orbit")
  val orbitAngle by
    infiniteTransition.animateFloat(
      initialValue = 0f,
      targetValue = 360f,
      animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing)),
      label = "update_spin",
    )

  val bgColor = Color(0xFF080B16)
  val cyan = Color(0xFF65E6F2)
  val violet = Color(0xFF9B78FF)
  val amber = Color(0xFFFFCA78)

  Box(
    modifier = modifier.fillMaxSize().background(bgColor),
    contentAlignment = Alignment.TopCenter,
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      drawCircle(
        brush =
          Brush.radialGradient(
            colors = listOf(Color(0x2B4767FF), Color.Transparent),
            center = Offset(size.width * 0.2f, size.height * 0.1f),
            radius = size.width * 0.7f,
          )
      )
      drawCircle(
        brush =
          Brush.radialGradient(
            colors = listOf(Color(0x286844D2), Color.Transparent),
            center = Offset(size.width * 0.85f, size.height * 0.35f),
            radius = size.width * 0.65f,
          )
      )
    }

    Column(
      modifier =
        Modifier
          .widthIn(max = 460.dp)
          .fillMaxSize()
          .windowInsetsPadding(WindowInsets.statusBars)
          .windowInsetsPadding(WindowInsets.navigationBars)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 18.dp, vertical = 18.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      // Topbar
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Box(
            modifier =
              Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF8A9CFF), Color(0xFF596DFF), Color(0xFF8F69FF))))
                .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text =
                buildAnnotatedString {
                  withStyle(SpanStyle(color = Color.White)) { append("M") }
                  withStyle(SpanStyle(color = Color(0xFFD8FAFF))) { append("A") }
                },
              fontFamily = SpaceGroteskFont,
              fontWeight = FontWeight.Bold,
              fontSize = 18.sp,
            )
          }
          Spacer(modifier = Modifier.width(11.dp))
          Column {
            Text(
              text = "META AUTO PRO",
              fontFamily = SpaceGroteskFont,
              fontWeight = FontWeight.Bold,
              fontSize = 14.sp,
              letterSpacing = 1.25.sp,
              color = Color(0xFFF4F6FF),
            )
            Text(
              text = "UPDATE REQUIRED",
              fontFamily = InterFont,
              fontSize = 9.sp,
              letterSpacing = 2.2.sp,
              color = Color(0xFF8C9ABD),
            )
          }
        }

        Box(
          modifier =
            Modifier
              .clip(RoundedCornerShape(99.dp))
              .background(Color(0xFF49351F))
              .border(1.dp, Color(0x44E5AD5B), RoundedCornerShape(99.dp))
              .padding(horizontal = 11.dp, vertical = 7.dp),
        ) {
          Text(
            text = "v${updateInfo.version}",
            fontFamily = InterFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 10.sp,
            letterSpacing = 0.6.sp,
            color = amber,
            modifier = Modifier.testTag("update_version_badge"),
          )
        }
      }

      Spacer(modifier = Modifier.height(34.dp))

      // Update Orbit + Icon
      Box(modifier = Modifier.size(120.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
          drawCircle(brush = Brush.radialGradient(listOf(Color(0x42657DFF), Color.Transparent)))
          rotate(orbitAngle) {
            drawCircle(color = Color(0x387C8FFF), style = Stroke(1.dp.toPx()))
            drawArc(
              brush = Brush.sweepGradient(listOf(cyan, violet, Color.Transparent, Color.Transparent)),
              startAngle = 0f,
              sweepAngle = 170f,
              useCenter = false,
              style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
            )
          }
        }
        Box(
          modifier =
            Modifier
              .size(78.dp)
              .clip(RoundedCornerShape(26.dp))
              .background(Brush.linearGradient(listOf(Color(0xFF27365D), Color(0xFF141D35))))
              .border(1.dp, Color(0x45A7B7FF), RoundedCornerShape(26.dp)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Default.SystemUpdate,
            contentDescription = "Required app update",
            tint = cyan,
            modifier = Modifier.size(38.dp),
          )
        }
      }

      Spacer(modifier = Modifier.height(22.dp))

      Text(
        text = "MANDATORY UPDATE",
        fontFamily = InterFont,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 10.sp,
        letterSpacing = 3.sp,
        color = cyan,
      )
      Spacer(modifier = Modifier.height(10.dp))
      Text(
        text = updateInfo.title,
        fontFamily = SpaceGroteskFont,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        letterSpacing = (-0.8).sp,
        color = Color(0xFFF4F6FF),
        textAlign = TextAlign.Center,
        modifier = Modifier.testTag("force_update_title"),
      )

      Spacer(modifier = Modifier.height(18.dp))

      // Update Message Card
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.linearGradient(listOf(Color(0xED151E32), Color(0xF20F1525))))
            .border(1.dp, Color(0x28839CFF), RoundedCornerShape(24.dp))
            .padding(20.dp),
      ) {
        Text(
          text = updateInfo.message,
          fontFamily = InterFont,
          fontSize = 13.sp,
          lineHeight = 21.sp,
          color = Color(0xFFD6DFF5),
          modifier = Modifier.testTag("force_update_message"),
        )
        if (updateInfo.updatedAt.isNotBlank()) {
          Spacer(modifier = Modifier.height(12.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(cyan))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text = "Published: ${updateInfo.updatedAt}",
              fontFamily = InterFont,
              fontSize = 11.sp,
              color = Color(0xFF8994B2),
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(26.dp))

      // Join Telegram Group Button (Update Telegram Link only)
      val targetTelegramUrl =
        updateInfo.telegramChannelUrl.ifBlank { RuntimeEndpointAssembler.buildTelegramFallbackUrl() }

      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF526FFF), Color(0xFF7864F4), Color(0xFF9A68EF))))
            .border(1.dp, Color(0x55C0CAFF), RoundedCornerShape(16.dp))
            .clickable {
              runCatching {
                val parsed = Uri.parse(targetTelegramUrl)
                val safeUri =
                  if (parsed.scheme.equals("https", ignoreCase = true) || parsed.scheme.equals("http", ignoreCase = true)) {
                    parsed
                  } else {
                    Uri.parse(RuntimeEndpointAssembler.buildTelegramFallbackUrl())
                  }
                val intent =
                  Intent(Intent.ACTION_VIEW, safeUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                  }
                context.startActivity(intent)
              }
            }
            .testTag("join_telegram_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.Send,
          contentDescription = "Join Telegram Group",
          tint = Color.White,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
          text = "JOIN TELEGRAM GROUP",
          fontFamily = InterFont,
          fontWeight = FontWeight.ExtraBold,
          fontSize = 13.sp,
          letterSpacing = 0.4.sp,
          color = Color.White,
        )
      }

      Spacer(modifier = Modifier.height(12.dp))

      // Check Again Button
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x0DFFFFFF))
            .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(14.dp))
            .clickable(enabled = !isRefreshing) { onCheckAgain() }
            .testTag("check_update_again_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
      ) {
        if (isRefreshing) {
          CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = Color(0xFFEEF2FF),
          )
          Spacer(modifier = Modifier.width(9.dp))
          Text(
            text = "CHECKING...",
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            color = Color(0xFFEEF2FF),
          )
        } else {
          Icon(
            imageVector = Icons.Default.Refresh,
            contentDescription = "Check Again",
            tint = Color(0xFFEEF2FF),
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(9.dp))
          Text(
            text = "CHECK AGAIN",
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            letterSpacing = 0.4.sp,
            color = Color(0xFFEEF2FF),
          )
        }
      }

      Spacer(modifier = Modifier.height(18.dp))
      Text(
        text = "Access remains locked until the update is cleared.",
        fontFamily = InterFont,
        fontSize = 10.sp,
        color = Color(0xFF65718E),
        textAlign = TextAlign.Center,
      )
    }
  }
}
