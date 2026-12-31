package dev.karooadjust.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.karooadjust.axs.MicroAdjustState
import kotlin.math.max
import kotlin.math.min

/**
 * High-contrast dotted MicroAdjust scale showing every discrete trim step (`min..max`)
 * as crisp points, with a subtle center tick, tinted offset trail from center to current,
 * and a prominent active point so riders can read trim position at a glance.
 */
@Composable
fun TrimDotScale(
    trim: MicroAdjustState?,
    modifier: Modifier = Modifier,
) {
    val minStep = trim?.min ?: 1
    val maxStep = trim?.max ?: 29
    val centerStep = (minStep + maxStep) / 2
    val currentStep = trim?.current

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp),
        ) {
            val count = (maxStep - minStep + 1).coerceAtLeast(2)
            val horizontalPad = 8.dp.toPx()
            val usableWidth = (size.width - horizontalPad * 2f).coerceAtLeast(1f)
            val stepPx = usableWidth / (count - 1).toFloat()
            val centerY = size.height / 2f

            val inactiveColor = Color(0xFF344054)
            val trailColor = Color(0xFFFB7185).copy(alpha = 0.72f)
            val centerTickColor = Color(0xFF667085)
            val activeGlowColor = Color(0xFFF04438).copy(alpha = 0.30f)
            val activeColor = Color(0xFFF04438)
            val activeCenterColor = Color(0xFFFFFFFF)

            // Center reference tick above and below the midpoint dot
            val centerIdx = centerStep - minStep
            val centerX = horizontalPad + centerIdx * stepPx
            drawLine(
                color = centerTickColor,
                start = Offset(centerX, centerY - 12.dp.toPx()),
                end = Offset(centerX, centerY - 6.dp.toPx()),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = centerTickColor,
                start = Offset(centerX, centerY + 6.dp.toPx()),
                end = Offset(centerX, centerY + 12.dp.toPx()),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // Compute dot radius so 29 points never touch on 236dp Karoo width
            val baseRadius = (stepPx * 0.25f).coerceIn(1.8.dp.toPx(), 2.8.dp.toPx())
            val trailRadius = (baseRadius * 1.15f)
            val activeOuterRadius = 9.5.dp.toPx()
            val activeRadius = 6.dp.toPx()
            val activeCoreRadius = 2.2.dp.toPx()

            val lowTrail = currentStep?.let { min(it, centerStep) }
            val highTrail = currentStep?.let { max(it, centerStep) }

            for (i in 0 until count) {
                val stepVal = minStep + i
                val x = horizontalPad + i * stepPx
                if (stepVal == currentStep) continue // draw active dot on top last

                val inTrail = lowTrail != null && highTrail != null && stepVal in lowTrail..highTrail
                val isCenter = stepVal == centerStep

                val dotColor = when {
                    inTrail -> trailColor
                    isCenter -> Color(0xFF98A2B3)
                    else -> inactiveColor
                }
                val dotRadius = when {
                    isCenter -> baseRadius * 1.35f
                    inTrail -> trailRadius
                    else -> baseRadius
                }
                drawCircle(
                    color = dotColor,
                    radius = dotRadius,
                    center = Offset(x, centerY),
                )
            }

            // Draw glowing active trim dot on top
            if (currentStep != null && currentStep in minStep..maxStep) {
                val activeX = horizontalPad + (currentStep - minStep) * stepPx
                drawCircle(
                    color = activeGlowColor,
                    radius = activeOuterRadius,
                    center = Offset(activeX, centerY),
                )
                drawCircle(
                    color = activeColor,
                    radius = activeRadius,
                    center = Offset(activeX, centerY),
                )
                drawCircle(
                    color = activeCenterColor,
                    radius = activeCoreRadius,
                    center = Offset(activeX, centerY),
                )
            }
        }

        Spacer(modifier = Modifier.height(2.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "OUT",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF667085),
                maxLines = 1,
            )
            Text(
                text = "$centerStep",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF667085),
                maxLines = 1,
            )
            Text(
                text = "IN",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF667085),
                maxLines = 1,
            )
        }
    }
}

/**
 * Clean centered MicroAdjust hero: giant trim readout, subtle `/ max`, directional offset badge,
 * and the discrete dotted trim scale.
 */
@Composable
fun TrimReadoutHero(
    trim: MicroAdjustState?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "MICROADJUST",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.4.sp,
            color = Color(0xFF98A2B3),
            maxLines = 1,
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text = trim?.current?.toString() ?: "--",
                fontSize = 84.sp,
                fontWeight = FontWeight.Black,
                color = Color.White,
                lineHeight = 84.sp,
                maxLines = 1,
            )
            if (trim != null) {
                Text(
                    text = "/${trim.max}",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF667085),
                    modifier = Modifier.padding(start = 4.dp, bottom = 12.dp),
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (trim != null) {
            val (badgeBg, badgeFg) = when {
                trim.offsetFromCenter == 0 -> Color(0xFF0A3222) to Color(0xFF32D583)
                trim.offsetFromCenter < 0 -> Color(0xFF341A1A) to Color(0xFFFDA29B)
                else -> Color(0xFF102A43) to Color(0xFF7CD4FD)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(badgeBg)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = trim.offsetLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeFg,
                    maxLines = 1,
                )
            }
        } else {
            Text(
                text = "Waiting for derailleur…",
                fontSize = 12.sp,
                color = Color(0xFF667085),
                maxLines = 1,
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        TrimDotScale(trim = trim)
    }
}
