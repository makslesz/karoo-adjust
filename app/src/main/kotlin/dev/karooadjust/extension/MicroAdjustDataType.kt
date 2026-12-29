package dev.karooadjust.extension

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.widget.RemoteViews
import dev.karooadjust.R
import dev.karooadjust.axs.AdjustUiState
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.ui.InRideAdjustActivity
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.ShowCustomStreamState
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Interactive Karoo ride data field for SRAM AXS MicroAdjust.
 *
 * Adapts to the tile size configured in the Karoo ride profile (`config.gridSize`):
 *  - Wide / full-width tile (`gridSize.first >= 40`): `[ - ]  15/29  [ + ]`
 *    with tappable outboard/inboard buttons and a center tap to open the full-screen adjuster.
 *  - Compact half-width tile: shows `15/29` (or `--`); tapping anywhere opens the full-screen adjuster.
 *
 * Deliberately does NOT emit [io.hammerhead.karooext.models.DataType.Field.SINGLE] in `startStream`,
 * so Karoo OS does not overlay a duplicate large number on top of our buttons.
 * Also paces view updates to ~1s so Karoo's ~900ms `ViewEmitter` throttle never drops renders.
 */
class MicroAdjustDataType(
    private val appContext: Context,
    extension: String,
    private val controller: MicroAdjustController,
) : DataTypeImpl(extension, TYPE_ID) {

    private data class RenderModel(
        val valueText: String,
        val subText: String,
    )

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        Timber.d("MicroAdjustDataType startView: grid=${config.gridSize} preview=${config.preview}")

        emitter.onNext(UpdateGraphicConfig(showHeader = config.gridSize.second > 20))
        emitter.onNext(ShowCustomStreamState("", null))

        if (config.preview) {
            emitter.updateView(render(RenderModel("15/29", "PREVIEW"), config))
            return
        }

        val job = CoroutineScope(Dispatchers.IO).launch {
            controller.state
                .map { toRenderModel(it) }
                .distinctUntilChanged()
                .conflate()
                .collect { model ->
                    emitter.updateView(render(model, config))
                    // Karoo drops RemoteViews updates arriving < ~900ms apart
                    delay(VIEW_PACE_MS)
                }
        }
        emitter.setCancellable { job.cancel() }
    }

    private fun toRenderModel(state: AdjustUiState): RenderModel {
        val trim = state.microAdjust
        val value = when {
            trim != null -> "${trim.current}/${trim.max}"
            state.linkState == BleLinkState.CONNECTING || state.linkState == BleLinkState.DISCOVERING -> "…"
            else -> "--"
        }
        val sub = when {
            state.savedDevice == null -> "SETUP"
            state.linkState == BleLinkState.CONNECTING || state.linkState == BleLinkState.DISCOVERING -> "LINKING"
            state.linkState == BleLinkState.READY && !state.writeEnabled -> "PROBE"
            state.linkState == BleLinkState.READY -> "LIVE"
            else -> "TAP"
        }
        return RenderModel(value, sub)
    }

    private fun render(model: RenderModel, config: ViewConfig): RemoteViews {
        val isWide = config.gridSize.first >= 40
        val layoutRes = if (isWide) R.layout.widget_microadjust else R.layout.widget_microadjust_compact
        val valueScale = if (isWide) 0.58f else 0.72f
        val valueSp = (config.textSize * valueScale).coerceIn(18f, 44f)

        return RemoteViews(appContext.packageName, layoutRes).apply {
            setTextViewText(R.id.txt_trim_value, model.valueText)
            setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
            setTextViewText(R.id.txt_trim_sub, model.subText)

            setOnClickPendingIntent(R.id.btn_center, openAdjusterPendingIntent())

            if (isWide) {
                setOnClickPendingIntent(
                    R.id.btn_outboard,
                    broadcastPendingIntent(MicroAdjustActionReceiver.ACTION_OUTBOARD, REQ_OUTBOARD),
                )
                setOnClickPendingIntent(
                    R.id.btn_inboard,
                    broadcastPendingIntent(MicroAdjustActionReceiver.ACTION_INBOARD, REQ_INBOARD),
                )
            }
        }
    }

    private fun broadcastPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(appContext, MicroAdjustActionReceiver::class.java).apply {
            this.action = MicroAdjustActionReceiver.INTENT_ACTION
            putExtra(MicroAdjustActionReceiver.EXTRA_ACTION, action)
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun openAdjusterPendingIntent(): PendingIntent {
        val intent = Intent(appContext, InRideAdjustActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            appContext,
            REQ_OPEN_UI,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val TYPE_ID = "micro-adjust"
        private const val VIEW_PACE_MS = 1_000L

        private const val REQ_OUTBOARD = 101
        private const val REQ_INBOARD = 102
        private const val REQ_OPEN_UI = 103
    }
}
