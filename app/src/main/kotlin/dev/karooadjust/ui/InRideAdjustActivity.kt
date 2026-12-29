package dev.karooadjust.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.axs.MicroAdjustDirection
import io.hammerhead.karooext.KarooSystemService

/**
 * Full-screen gloved-finger MicroAdjust interface designed for Karoo 3's 480x800 display.
 * Launchable by tapping the center of the ride data field or via an AXS Bonus Action.
 */
class InRideAdjustActivity : ComponentActivity() {

    private val controller: MicroAdjustController
        get() = (application as KarooAdjustApplication).controller

    private val karooSystem by lazy { KarooSystemService(applicationContext) }

    override fun onStart() {
        super.onStart()
        karooSystem.connect { connected ->
            if (connected) controller.attachKarooSystem(karooSystem)
        }
        if (controller.state.value.savedDevice != null &&
            controller.state.value.linkState == BleLinkState.DISCONNECTED
        ) {
            controller.connectAndRead()
        }
    }

    override fun onStop() {
        karooSystem.disconnect()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFF04438),
                    background = Color(0xFF0A0E14),
                    surface = Color(0xFF1A222C),
                ),
            ) {
                InRideAdjustScreen(
                    controller = controller,
                    onDone = { finish() },
                )
            }
        }
    }
}

@Composable
private fun InRideAdjustScreen(
    controller: MicroAdjustController,
    onDone: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val trim = state.microAdjust
    val gear = state.rearGearFromKaroo ?: state.rearGearFromBle
    val maxGear = state.rearGearMaxFromKaroo

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Top bar: status dot, gear indicator, Done
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val dotColor = when (state.linkState) {
                    BleLinkState.READY -> Color(0xFF12B76A)
                    BleLinkState.CONNECTING, BleLinkState.DISCOVERING -> Color(0xFFF79009)
                    BleLinkState.DISCONNECTED -> Color(0xFF667085)
                }
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column {
                    Text(
                        text = state.savedDevice?.name ?: "No Derailleur",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    if (gear != null) {
                        Text(
                            text = if (maxGear != null) "Rear Gear $gear / $maxGear" else "Rear Gear $gear",
                            fontSize = 12.sp,
                            color = Color(0xFF38BDF8),
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onDone,
                modifier = Modifier.height(44.dp),
            ) {
                Text("DONE", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }

        // Center readout
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!state.writeEnabled) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF3B2A0A))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "PHASE 1 PROBE MODE (READ-ONLY)",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFFEDF89),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            Text(
                text = trim?.current?.toString() ?: "--",
                fontSize = 84.sp,
                fontWeight = FontWeight.Black,
                color = Color.White,
                lineHeight = 84.sp,
            )

            Text(
                text = trim?.let { "of ${it.min} – ${it.max}" } ?: "Waiting for derailleur…",
                fontSize = 16.sp,
                color = Color(0xFF98A2B3),
            )

            Spacer(modifier = Modifier.height(14.dp))

            LinearProgressIndicator(
                progress = { trim?.fraction ?: 0.5f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp)),
                color = Color(0xFFF04438),
                trackColor = Color(0xFF1F2937),
            )

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("← OUTBOARD", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF98A2B3))
                Text("INBOARD →", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF98A2B3))
            }
        }

        // Giant gloved-finger control buttons
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = { controller.stepMicroAdjust(MicroAdjustDirection.OUTBOARD) },
                    enabled = !state.isBusy,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263241)),
                    modifier = Modifier
                        .weight(1f)
                        .height(116.dp),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("−", fontSize = 44.sp, fontWeight = FontWeight.Black, color = Color.White)
                        Text("OUTBOARD", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFD0D5DD))
                    }
                }

                Button(
                    onClick = { controller.stepMicroAdjust(MicroAdjustDirection.INBOARD) },
                    enabled = !state.isBusy,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF04438)),
                    modifier = Modifier
                        .weight(1f)
                        .height(116.dp),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("+", fontSize = 44.sp, fontWeight = FontWeight.Black, color = Color.White)
                        Text("INBOARD", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = state.statusMessage,
                    fontSize = 12.sp,
                    color = Color(0xFF98A2B3),
                    textAlign = TextAlign.Start,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { controller.connectAndRead() },
                    enabled = !state.isBusy,
                    modifier = Modifier.height(40.dp),
                ) {
                    Text("Refresh", fontSize = 13.sp)
                }
            }
        }
    }
}
