package dev.karooadjust.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import io.hammerhead.karooext.KarooSystemService

/**
 * Full-screen glanceable in-ride MicroAdjust monitor sized for Karoo 3 (256x426 dp).
 * Launchable via a Karoo AXS Bonus Action without leaving an active ride recording.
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
        if (controller.state.value.savedDevice?.isBonded == true &&
            controller.state.value.linkState == BleLinkState.DISCONNECTED
        ) {
            controller.refreshNow()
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
                    surface = Color(0xFF151C25),
                ),
            ) {
                InRideMonitorScreen(
                    controller = controller,
                    onDone = { finish() },
                )
            }
        }
    }
}

@Composable
private fun InRideMonitorScreen(
    controller: MicroAdjustController,
    onDone: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val isConnecting = state.linkState == BleLinkState.CONNECTING ||
        state.linkState == BleLinkState.DISCOVERING ||
        state.isBusy
    val isLive = state.linkState == BleLinkState.READY

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val dotColor = when {
                    isLive -> Color(0xFF12B76A)
                    isConnecting -> Color(0xFFF79009)
                    else -> Color(0xFF667085)
                }
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = when {
                        isLive && state.isAutoRefreshing -> "LIVE"
                        isLive -> "CONNECTED"
                        isConnecting -> "CONNECTING…"
                        else -> "SLEEPING"
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    color = when {
                        isLive -> Color(0xFF32D583)
                        isConnecting -> Color(0xFFFEC84B)
                        else -> Color(0xFF98A2B3)
                    },
                )
            }

            OutlinedButton(
                onClick = onDone,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.height(34.dp),
            ) {
                Text("DONE", fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
            }
        }

        TrimReadoutHero(
            trim = state.microAdjust,
            modifier = Modifier.padding(vertical = 8.dp),
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (isLive && state.isAutoRefreshing) {
                    "Trim with shifter — updates live"
                } else {
                    "Wake bike & tap Refresh"
                },
                fontSize = 11.sp,
                color = Color(0xFF667085),
                maxLines = 1,
            )

            Button(
                onClick = { controller.refreshNow() },
                enabled = !isConnecting,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isLive) Color(0xFF1D2939) else Color(0xFFF04438),
                    contentColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                if (isConnecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.2.dp,
                        color = Color.White,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Refresh",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
