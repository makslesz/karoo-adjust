package dev.karooadjust.extension

import android.content.Intent
import dev.karooadjust.BuildConfig
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustDirection
import dev.karooadjust.ui.InRideAdjustActivity
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.extension.KarooExtension
import io.hammerhead.karooext.models.ActiveRidePage
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.SavedDevices
import io.hammerhead.karooext.models.StreamState
import timber.log.Timber

/**
 * Main Hammerhead Karoo Extension service.
 *
 * Bridges Karoo OS (Bluetooth radio arbitration, SavedDevices serial matching,
 * live rear-gear telemetry, ActiveRidePage visibility, tappable ride data field,
 * and SRAM AXS Bonus Actions) with [dev.karooadjust.axs.MicroAdjustController].
 */
class KarooAdjustExtension : KarooExtension(EXTENSION_ID, BuildConfig.VERSION_NAME) {

    private val karooSystem by lazy { KarooSystemService(applicationContext) }
    private val controller by lazy { (application as KarooAdjustApplication).controller }

    private val microAdjustDataType by lazy {
        MicroAdjustDataType(applicationContext, extension, controller)
    }

    override val types by lazy {
        listOf(microAdjustDataType)
    }

    private val consumerIds = mutableListOf<String>()

    override fun onCreate() {
        super.onCreate()
        Timber.i("KarooAdjustExtension starting (v${BuildConfig.VERSION_NAME})")

        karooSystem.connect { connected ->
            Timber.i("KarooSystem connected=$connected")
            if (connected) {
                controller.attachKarooSystem(karooSystem)
            } else {
                controller.attachKarooSystem(null)
            }
        }

        // Auto-extract serial numbers from AXS / shifting devices already paired on Karoo
        consumerIds += karooSystem.addConsumer { saved: SavedDevices ->
            val serials = buildSet {
                for (dev in saved.devices) {
                    val isRelevant = dev.supportedDataTypes.any { it.contains("SHIFTING") } ||
                        dev.name.contains("SRAM", ignoreCase = true) ||
                        dev.name.contains("AXS", ignoreCase = true) ||
                        dev.details.manufacturer.orEmpty().contains("SRAM", ignoreCase = true)
                    if (!isRelevant) continue
                    dev.details.serialNumber?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    dev.components?.values?.forEach { comp ->
                        comp.serialNumber?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
            Timber.d("Karoo paired AXS/shifting serials: $serials")
            controller.updateKarooPairedSerials(serials)
        }

        // Stream native rear gear from Karoo's ANT+ AXS integration for display in the adjuster UI
        consumerIds += karooSystem.addConsumer(
            OnStreamState.StartStreaming(DataType.Type.SHIFTING_REAR_GEAR),
        ) { event: OnStreamState ->
            val streaming = event.state as? StreamState.Streaming
            if (streaming != null) {
                val values = streaming.dataPoint.values
                val rearGear = (values[DataType.Field.SHIFTING_REAR_GEAR] ?: streaming.dataPoint.singleValue)?.toInt()
                val rearMax = values[DataType.Field.SHIFTING_REAR_GEAR_MAX]?.toInt()
                controller.updateKarooRearGear(rearGear, rearMax)
            }
        }

        // Battery-friendly on-demand connect: only wake BLE when the rider flips to a page
        // containing our MicroAdjust data field (and disconnect cleanly after idle timeout).
        consumerIds += karooSystem.addConsumer { activePage: ActiveRidePage ->
            val visible = activePage.page.elements.any { it.dataTypeId == microAdjustDataType.dataTypeId }
            if (visible &&
                controller.state.value.savedDevice != null &&
                controller.state.value.linkState == BleLinkState.DISCONNECTED
            ) {
                Timber.d("MicroAdjust data field became visible — connecting on demand")
                controller.connectAndRead()
            }
        }
    }

    override fun onBonusAction(actionId: String) {
        Timber.i("onBonusAction: $actionId")
        when (actionId) {
            ACTION_OUTBOARD -> controller.stepMicroAdjust(MicroAdjustDirection.OUTBOARD)
            ACTION_INBOARD -> controller.stepMicroAdjust(MicroAdjustDirection.INBOARD)
            ACTION_OPEN_UI -> {
                val intent = Intent(this, InRideAdjustActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
            else -> Timber.w("Unknown BonusAction: $actionId")
        }
    }

    override fun onDestroy() {
        Timber.i("KarooAdjustExtension stopping")
        consumerIds.forEach { karooSystem.removeConsumer(it) }
        consumerIds.clear()
        controller.disconnectNow()
        controller.attachKarooSystem(null)
        karooSystem.disconnect()
        super.onDestroy()
    }

    companion object {
        const val EXTENSION_ID = "karoo-adjust"
        const val ACTION_OUTBOARD = "microadjust-outboard"
        const val ACTION_INBOARD = "microadjust-inboard"
        const val ACTION_OPEN_UI = "open-adjust-ui"
    }
}
