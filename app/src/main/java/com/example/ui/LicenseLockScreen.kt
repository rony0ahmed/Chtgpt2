package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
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
import com.example.security.GateUiState
import com.example.security.LockReason
import com.example.ui.theme.InterFont
import com.example.ui.theme.SpaceGroteskFont
import kotlinx.coroutines.delay

@Composable
fun LicenseLockScreen(
  gateState: GateUiState,
  onRetryVerify: () -> Unit,
  onActivateKey: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  // Prevent system Back dismissal of the license lock gate
  BackHandler(enabled = true) {}

  val context = LocalContext.current
  val hwid = gateState.hwid
  val isChecking = gateState is GateUiState.Checking
  val lockedState = gateState as? GateUiState.Locked
  val reason = lockedState?.reason

  var copied by remember { mutableStateOf(false) }
  var licenseKey by remember { mutableStateOf("") }
  LaunchedEffect(copied) {
    if (copied) {
      delay(1600L)
      copied = false
    }
  }

  val infiniteTransition = rememberInfiniteTransition(label = "lock_orbit")
  val outerAngle by
    infiniteTransition.animateFloat(
      initialValue = 0f,
      targetValue = 360f,
      animationSpec = infiniteRepeatable(tween(8000, easing = LinearEasing)),
      label = "outer_spin",
    )
  val innerAngle by
    infiniteTransition.animateFloat(
      initialValue = 360f,
      targetValue = 0f,
      animationSpec = infiniteRepeatable(tween(18000, easing = LinearEasing)),
      label = "inner_spin",
    )
  val pulseAlpha by
    infiniteTransition.animateFloat(
      initialValue = 0.28f,
      targetValue = 1f,
      animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
      label = "pulse",
    )

  val bgColor = Color(0xFF080B16)
  val cyan = Color(0xFF65E6F2)
  val violet = Color(0xFF9B78FF)
  val green = Color(0xFF54E0B0)
  val amber = Color(0xFFFFCA78)
  val muted = Color(0xFF8994B2)

  Box(
    modifier = modifier.fillMaxSize().background(bgColor),
    contentAlignment = Alignment.TopCenter,
  ) {
    // Background radial atmosphere + subtle 34dp technical grid matching HTML lock UI
    Canvas(modifier = Modifier.fillMaxSize()) {
      drawCircle(
        brush =
          Brush.radialGradient(
            colors = listOf(Color(0x2B4767FF), Color.Transparent),
            center = Offset(size.width * 0.15f, size.height * 0.08f),
            radius = size.width * 0.72f,
          )
      )
      drawCircle(
        brush =
          Brush.radialGradient(
            colors = listOf(Color(0x266844D2), Color.Transparent),
            center = Offset(size.width * 0.92f, size.height * 0.34f),
            radius = size.width * 0.65f,
          )
      )
      val step = 34.dp.toPx()
      val gridColor = Color(0x06FFFFFF)
      var x = 0f
      while (x < size.width) {
        drawLine(gridColor, Offset(x, 0f), Offset(x, size.height * 0.88f), strokeWidth = 1f)
        x += step
      }
      var y = 0f
      while (y < size.height * 0.88f) {
        drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        y += step
      }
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
      // Topbar: MA Logo + META AUTO PRO + SECURE CHECK pill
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
                .background(
                  Brush.linearGradient(
                    listOf(Color(0xFF8A9CFF), Color(0xFF596DFF), Color(0xFF8F69FF))
                  )
                )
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
              letterSpacing = (-1).sp,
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
              modifier = Modifier.testTag("lock_brand_title"),
            )
            Text(
              text = "AUTOMATION SUITE",
              fontFamily = InterFont,
              fontSize = 9.sp,
              letterSpacing = 2.3.sp,
              color = Color(0xFF8C9ABD),
            )
          }
        }

        Row(
          modifier =
            Modifier
              .clip(RoundedCornerShape(99.dp))
              .background(Color(0x08FFFFFF))
              .border(1.dp, Color(0x1FBECDFF), RoundedCornerShape(99.dp))
              .padding(horizontal = 11.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Box(
            modifier =
              Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (reason == LockReason.TAMPERED) amber else green)
          )
          Spacer(modifier = Modifier.width(7.dp))
          Text(
            text = "SECURE CHECK",
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
            color = Color(0xFFB9C4DF),
          )
        }
      }

      Spacer(modifier = Modifier.height(26.dp))

      // Rotating Orbit + Shield Hero
      Box(modifier = Modifier.size(124.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
          drawCircle(
            brush = Brush.radialGradient(listOf(Color(0x42657DFF), Color.Transparent)),
            radius = size.minDimension * 0.45f,
          )
          rotate(outerAngle) {
            drawCircle(
              color = Color(0x407C8FFF),
              style = Stroke(width = 1.dp.toPx()),
            )
            drawArc(
              brush = Brush.sweepGradient(listOf(cyan, violet, Color.Transparent, Color.Transparent)),
              startAngle = 0f,
              sweepAngle = 150f,
              useCenter = false,
              style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round),
            )
          }
          rotate(innerAngle) {
            val insetPx = 10.dp.toPx()
            drawCircle(
              color = Color(0x358CA0FF),
              radius = (size.minDimension / 2f) - insetPx,
              style =
                Stroke(
                  width = 1.dp.toPx(),
                  pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f),
                ),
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
            imageVector = Icons.Outlined.Shield,
            contentDescription = "Device authentication shield",
            tint = Color(0xFF8CECF4),
            modifier = Modifier.size(38.dp),
          )
          if (isChecking) {
            Box(
              modifier =
                Modifier
                  .size(7.dp)
                  .alpha(pulseAlpha)
                  .clip(CircleShape)
                  .background(Color(0xFF8CECF4)),
            )
          } else {
            Icon(
              imageVector = Icons.Default.ErrorOutline,
              contentDescription = null,
              tint = amber,
              modifier = Modifier.size(16.dp),
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(20.dp))

      Text(
        text = "DEVICE AUTHENTICATION",
        fontFamily = InterFont,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 10.sp,
        letterSpacing = 3.sp,
        color = cyan,
      )
      Spacer(modifier = Modifier.height(8.dp))

      val headline =
        when {
          isChecking -> "Verifying your device"
          reason == LockReason.OFFLINE_OR_ERROR -> "Connection required"
          reason == LockReason.TAMPERED -> "Security check failed"
          else -> "Activation required"
        }
      val subtitle =
        when {
          isChecking -> "Please wait while META AUTO PRO securely checks your license."
          else ->
            lockedState?.detailMessage
              ?: "This device is not registered in the license list yet."
        }

      Text(
        text = headline,
        fontFamily = SpaceGroteskFont,
        fontWeight = FontWeight.Bold,
        fontSize = 27.sp,
        letterSpacing = (-1).sp,
        color = Color(0xFFF4F6FF),
        textAlign = TextAlign.Center,
        modifier = Modifier.testTag("lock_headline"),
      )
      Spacer(modifier = Modifier.height(10.dp))
      Text(
        text = subtitle,
        fontFamily = InterFont,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = muted,
        textAlign = TextAlign.Center,
        modifier = Modifier.widthIn(max = 310.dp),
      )

      Spacer(modifier = Modifier.height(22.dp))

      // Panel Card
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(25.dp))
            .background(Brush.linearGradient(listOf(Color(0xED151E32), Color(0xF20F1525))))
            .border(1.dp, Color(0x1FBECDFF), RoundedCornerShape(25.dp))
            .padding(19.dp),
      ) {
        // 3-step tracker: CONNECTED -> DEVICE READ -> LICENSE
        Box(modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
          Box(
            modifier =
              Modifier
                .align(Alignment.TopCenter)
                .padding(top = 13.dp, start = 46.dp, end = 46.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0x1AFFFFFF)),
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            LockStepNode(
              label = "CONNECTED",
              state =
                when {
                  reason == LockReason.OFFLINE_OR_ERROR -> StepVisualState.WARNING
                  else -> StepVisualState.DONE
                },
              pulseAlpha = pulseAlpha,
            )
            LockStepNode(
              label = "DEVICE READ",
              state = if (isChecking) StepVisualState.RUNNING else StepVisualState.DONE,
              pulseAlpha = pulseAlpha,
            )
            LockStepNode(
              label = "LICENSE",
              state = if (isChecking) StepVisualState.RUNNING else StepVisualState.WARNING,
              pulseAlpha = pulseAlpha,
            )
          }
        }

        // Device ID Inner Card
        Box(
          modifier =
            Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(19.dp))
              .background(Brush.linearGradient(listOf(Color(0xFF1B2A4B), Color(0xFF172039), Color(0xFF211D42))))
              .border(1.dp, Color(0x38839CFF), RoundedCornerShape(19.dp)),
        ) {
          Canvas(modifier = Modifier.matchParentSize()) {
            drawCircle(
              brush = Brush.radialGradient(listOf(Color(0x337462D6), Color.Transparent)),
              center = Offset(size.width, 0f),
              radius = size.width * 0.45f,
            )
            val cornerCenter = Offset(size.width - 10.dp.toPx(), size.height + 30.dp.toPx())
            drawCircle(Color(0x12A6B4FF), radius = 90.dp.toPx(), center = cornerCenter, style = Stroke(1.dp.toPx()))
            drawCircle(Color(0x08A6B4FF), radius = 110.dp.toPx(), center = cornerCenter, style = Stroke(1.dp.toPx()))
          }

          Column(modifier = Modifier.fillMaxWidth().padding(17.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = "YOUR DEVICE ID",
                fontFamily = InterFont,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 10.sp,
                letterSpacing = 1.5.sp,
                color = Color(0xFF9EACCB),
              )

              val chipText =
                when {
                  isChecking -> "CHECKING"
                  reason == LockReason.OFFLINE_OR_ERROR -> "OFFLINE"
                  reason == LockReason.TAMPERED -> "BLOCKED"
                  else -> "NOT ACTIVATED"
                }
              val chipBg = if (isChecking) Color(0xFF173D3C) else Color(0xFF49351F)
              val chipFg = if (isChecking) Color(0xFF71E6BD) else Color(0xFFFFD18A)
              val chipBorder = if (isChecking) Color(0x354BD9AD) else Color(0x44E5AD5B)

              Box(
                modifier =
                  Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(chipBg)
                    .border(1.dp, chipBorder, RoundedCornerShape(99.dp))
                    .padding(horizontal = 9.dp, vertical = 5.dp),
              ) {
                Text(
                  text = chipText,
                  fontFamily = InterFont,
                  fontWeight = FontWeight.ExtraBold,
                  fontSize = 9.sp,
                  letterSpacing = 0.8.sp,
                  color = chipFg,
                )
              }
            }

            Spacer(modifier = Modifier.height(14.dp))

            val formattedId =
              remember(hwid) {
                buildAnnotatedString {
                  val parts = hwid.split("-")
                  parts.forEachIndexed { idx, part ->
                    withStyle(SpanStyle(color = Color(0xFFF4F6FF))) { append(part) }
                    if (idx < parts.lastIndex) {
                      withStyle(SpanStyle(color = Color(0xFF7587B1))) { append("-") }
                    }
                  }
                }
              }

            Text(
              text = formattedId,
              fontFamily = SpaceGroteskFont,
              fontWeight = FontWeight.SemiBold,
              fontSize = 19.sp,
              letterSpacing = 1.sp,
              maxLines = 1,
              modifier = Modifier.testTag("device_hwid_text"),
            )

            Spacer(modifier = Modifier.height(15.dp))

            val copyBg by
              animateColorAsState(
                targetValue = if (copied) Color(0xFFDFFCF2) else Color(0x0CFFFFFF),
                label = "copy_bg",
              )
            val copyFg by
              animateColorAsState(
                targetValue = if (copied) Color(0xFF087E5B) else Color(0xFFEEF2FF),
                label = "copy_fg",
              )
            val copyBorder = if (copied) Color(0xFFDFFCF2) else Color(0x20FFFFFF)

            Row(
              modifier =
                Modifier
                  .fillMaxWidth()
                  .height(48.dp)
                  .clip(RoundedCornerShape(13.dp))
                  .background(copyBg)
                  .border(1.dp, copyBorder, RoundedCornerShape(13.dp))
                  .clickable {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Device ID", hwid))
                    copied = true
                  }
                  .testTag("copy_hwid_button"),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.Center,
            ) {
              Icon(
                imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                contentDescription = "Copy Device ID",
                tint = copyFg,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(9.dp))
              Text(
                text = if (copied) "DEVICE ID COPIED" else "COPY DEVICE ID",
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.4.sp,
                color = copyFg,
              )
            }
          }
        }

        // Instruction note (without Telegram name/link per user instruction)
        Row(
          modifier = Modifier.fillMaxWidth().padding(top = 16.dp, start = 3.dp, end = 3.dp),
          verticalAlignment = Alignment.Top,
        ) {
          Box(
            modifier =
              Modifier
                .size(23.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF273451)),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = "i",
              fontFamily = SpaceGroteskFont,
              fontWeight = FontWeight.ExtraBold,
              fontSize = 12.sp,
              color = Color(0xFF9FB4FF),
            )
          }
          Spacer(modifier = Modifier.width(11.dp))
          Text(
            text =
              buildAnnotatedString {
                withStyle(SpanStyle(color = Color(0xFFE5EAFF), fontWeight = FontWeight.Bold)) {
                  append("Activation required. ")
                }
                append("Copy your device ID and request license activation, then tap Verify Access to unlock.")
              },
            fontFamily = InterFont,
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = muted,
          )
        }
      }

      Spacer(modifier = Modifier.height(18.dp))
      OutlinedTextField(
        value = licenseKey, onValueChange = { licenseKey = it },
        modifier = Modifier.fillMaxWidth().testTag("license_key_input"),
        label = { Text("Google Sheet License Key") }, singleLine = true,
        enabled = !isChecking,
      )
      Spacer(modifier = Modifier.height(10.dp))
      Button(onClick = { onActivateKey(licenseKey.trim()) }, enabled = !isChecking && licenseKey.isNotBlank(), modifier = Modifier.fillMaxWidth().height(48.dp)) {
        Text("ACTIVATE LICENSE KEY")
      }

      Spacer(modifier = Modifier.height(22.dp))

      // Primary Retry / Verify Access CTA (replaces Contact Admin on Key UI)
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
              Brush.linearGradient(
                if (isChecking) {
                  listOf(Color(0xFF2B3863), Color(0xFF333163))
                } else {
                  listOf(Color(0xFF526FFF), Color(0xFF7864F4), Color(0xFF9A68EF))
                }
              )
            )
            .border(1.dp, Color(0x55C0CAFF), RoundedCornerShape(16.dp))
            .clickable(enabled = !isChecking) { onRetryVerify() }
            .testTag("verify_access_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
      ) {
        if (isChecking) {
          CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = Color.White,
          )
          Spacer(modifier = Modifier.width(10.dp))
          Text(
            text = "VERIFYING LICENSE...",
            fontFamily = InterFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 13.sp,
            letterSpacing = 0.3.sp,
            color = Color.White,
          )
        } else {
          Icon(
            imageVector = Icons.Default.Refresh,
            contentDescription = "Verify Access",
            tint = Color.White,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(10.dp))
          Text(
            text = if (reason == LockReason.OFFLINE_OR_ERROR) "RETRY VERIFICATION" else "VERIFY ACCESS",
            fontFamily = InterFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 13.sp,
            letterSpacing = 0.3.sp,
            color = Color.White,
          )
        }
      }

      Spacer(modifier = Modifier.height(16.dp))

      Text(
        text =
          buildAnnotatedString {
            append("Protected access for ")
            withStyle(SpanStyle(color = Color(0xFF91A0C5))) { append("META AUTO PRO") }
            append("\nLicense status is checked online when the app opens.")
          },
        fontFamily = InterFont,
        fontSize = 10.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.25.sp,
        color = Color(0xFF65718E),
        textAlign = TextAlign.Center,
      )
    }
  }
}

private enum class StepVisualState {
  DONE,
  RUNNING,
  WARNING,
}

@Composable
private fun LockStepNode(
  label: String,
  state: StepVisualState,
  pulseAlpha: Float,
) {
  val dotBg =
    when (state) {
      StepVisualState.DONE -> Color(0xFF173D3C)
      StepVisualState.RUNNING -> Color(0xFF202D55)
      StepVisualState.WARNING -> Color(0xFF49351F)
    }
  val dotBorder =
    when (state) {
      StepVisualState.DONE -> Color(0x664BD9AD)
      StepVisualState.RUNNING -> Color(0xFF7790FF)
      StepVisualState.WARNING -> Color(0xFFD89C4B)
    }
  val dotFg =
    when (state) {
      StepVisualState.DONE -> Color(0xFF54E0B0)
      StepVisualState.RUNNING -> Color(0xFF91A5FF)
      StepVisualState.WARNING -> Color(0xFFFFCA78)
    }
  val labelColor =
    when (state) {
      StepVisualState.DONE, StepVisualState.RUNNING -> Color(0xFFDCE5FF)
      StepVisualState.WARNING -> Color(0xFFF4D7B2)
    }

  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Box(
      modifier =
        Modifier
          .size(27.dp)
          .clip(CircleShape)
          .background(dotBg)
          .border(1.dp, dotBorder, CircleShape),
      contentAlignment = Alignment.Center,
    ) {
      when (state) {
        StepVisualState.DONE ->
          Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = dotFg,
            modifier = Modifier.size(13.dp),
          )
        StepVisualState.RUNNING ->
          Box(
            modifier =
              Modifier
                .size(7.dp)
                .alpha(pulseAlpha)
                .clip(CircleShape)
                .background(dotFg),
          )
        StepVisualState.WARNING ->
          Icon(
            imageVector = Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = dotFg,
            modifier = Modifier.size(13.dp),
          )
      }
    }
    Spacer(modifier = Modifier.height(7.dp))
    Text(
      text = label,
      fontFamily = InterFont,
      fontWeight = FontWeight.Bold,
      fontSize = 10.sp,
      letterSpacing = 0.2.sp,
      color = labelColor,
    )
  }
}
