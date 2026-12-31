package dev.karooadjust.extension

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.util.TypedValue
import android.widget.RemoteViews
import dev.karooadjust.R
import dev.karooadjust.axs.AdjustUiState
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.axs.MicroAdjustState
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.ShowCustomStreamState
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Glanceable Karoo ride data field for SRAM AXS MicroAdjust.
 *
 * Adapts automatically to ANY Karoo ride-page layout (`config.gridSize`):
 *  - **Full-page / half-page** (`gridSize.second >= 25`, e.g. a dedicated 1-field ride page):
 *    giant trim counter, directional offset badge, crisp 29-point dotted scale, and tap-to-refresh.
 *  - **Wide strip** (`gridSize.first >= 40`): bold `12/29` + offset + full-width dotted scale.
 *  - **Compact tile** (`gridSize.first < 40`): bold `12/29` + compact dotted scale.
 *
 * Tapping anywhere on the field triggers an immediate BLE refresh/reconnect without leaving
 * the ride screen. Deliberately omits `DataType.Field.SINGLE` so Karoo never overlaps a
 * duplicate numeric text on top of our layout, and paces renders to ~1s to match Karoo's throttle.
 */
class MicroAdjustDataType(
    private val appContext: Context,
    extension: String,
    private val controller: MicroAdjustController,
) : DataTypeImpl(extension, TYPE_ID) {

    private data class RenderModel(
        val trim: MicroAdjustState?,
        val statusLabel: String,
        val hintLabel: String,
    )

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        val isFullPage = config.gridSize.second >= 40
        Timber.d("MicroAdjustDataType startView: grid=${config.gridSize} view=${config.viewSize} preview=${config.preview}")

        emitter.onNext(UpdateGraphicConfig(showHeader = !isFullPage && config.gridSize.second > 12))
        emitter.onNext(ShowCustomStreamState("", null))

        if (config.preview) {
            val sample = RenderModel(
                trim = MicroAdjustState(min = 1, current = 12, max = 29),
                statusLabel = "LIVE",
                hintLabel = "AUTO-UPDATES ON TRIM",
            )
            emitter.updateView(render(context, sample, config))
            return
        }

        val job = CoroutineScope(Dispatchers.IO).launch {
            controller.state
                .map { toRenderModel(it) }
                .distinctUntilChanged()
                .conflate()
                .collect { model ->
                    emitter.updateView(render(context, model, config))
                    // Karoo drops RemoteViews updates arriving < ~900ms apart
                    delay(VIEW_PACE_MS)
                }
        }
        emitter.setCancellable { job.cancel() }
    }

    private fun toRenderModel(state: AdjustUiState): RenderModel {
        val isConnecting = state.linkState == BleLinkState.CONNECTING ||
            state.linkState == BleLinkState.DISCOVERING ||
            state.isBusy
        val isLive = state.linkState == BleLinkState.READY

        val status = when {
            state.savedDevice == null || !state.savedDevice.isBonded -> "SETUP"
            isLive && state.isAutoRefreshing -> "LIVE"
            isLive -> "LINKED"
            isConnecting -> "LINKING…"
            else -> "TAP"
        }
        val hint = when {
            state.savedDevice == null || !state.savedDevice.isBonded -> "OPEN AXS ADJUST TO PAIR"
            isLive && state.isAutoRefreshing -> "AUTO-UPDATES • TAP TO REFRESH"
            isConnecting -> "CONNECTING TO DERAILLEUR…"
            else -> "TAP TO REFRESH"
        }
        return RenderModel(
            trim = state.microAdjust,
            statusLabel = status,
            hintLabel = hint,
        )
    }

    private fun render(viewContext: Context, model: RenderModel, config: ViewConfig): RemoteViews {
        val isFullPage = config.gridSize.second >= 40
        val isWide = config.gridSize.first >= 40
        val isDark = (viewContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val trim = model.trim

        val fieldWidthPx = config.viewSize.first.takeIf { it > 0 } ?: if (isWide) 440 else 220

        return when {
            isFullPage -> {
                val dotBmp = TrimDotBitmapRenderer.renderDotBar(
                    trim = trim,
                    widthPx = (fieldWidthPx - 36).coerceIn(220, 440),
                    heightPx = 56,
                    isDarkTheme = isDark,
                    compact = false,
                )
                val valueSp = if (config.gridSize.second >= 50) 72f else 56f
                RemoteViews(appContext.packageName, R.layout.widget_microadjust_full).apply {
                    setTextViewText(R.id.txt_trim_status, "AXS MICROADJUST • ${model.statusLabel}")
                    setTextViewText(R.id.txt_trim_value, trim?.current?.toString() ?: "--")
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
                    setTextViewText(R.id.txt_trim_max, trim?.let { "/${it.max}" } ?: "")
                    setTextViewText(R.id.txt_trim_offset, trim?.offsetLabel ?: "")
                    setTextViewText(R.id.txt_trim_center, (trim?.center ?: 15).toString())
                    setTextViewText(R.id.txt_trim_hint, model.hintLabel)
                    setImageViewBitmap(R.id.img_trim_dots, dotBmp)
                    setOnClickPendingIntent(R.id.widget_root, refreshPendingIntent())
                }
            }

            isWide -> {
                val isTallStrip = config.gridSize.second >= 24
                val dotBmp = TrimDotBitmapRenderer.renderDotBar(
                    trim = trim,
                    widthPx = (fieldWidthPx - 24).coerceIn(220, 440),
                    heightPx = if (isTallStrip) 50 else 36,
                    isDarkTheme = isDark,
                    compact = false,
                )
                val valueSp = if (isTallStrip) 38f else (config.textSize * 0.56f).coerceIn(20f, 30f)
                RemoteViews(appContext.packageName, R.layout.widget_microadjust).apply {
                    setTextViewText(R.id.txt_trim_value, trim?.let { "${it.current}/${it.max}" } ?: "--")
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
                    setTextViewText(R.id.txt_trim_offset, trim?.offsetLabel ?: "")
                    setTextViewText(R.id.txt_trim_status, model.statusLabel)
                    setImageViewBitmap(R.id.img_trim_dots, dotBmp)
                    setOnClickPendingIntent(R.id.widget_root, refreshPendingIntent())
                }
            }

            else -> {
                val dotBmp = TrimDotBitmapRenderer.renderDotBar(
                    trim = trim,
                    widthPx = (fieldWidthPx - 16).coerceIn(130, 240),
                    heightPx = 28,
                    isDarkTheme = isDark,
                    compact = true,
                )
                val valueSp = (config.textSize * 0.58f).coerceIn(18f, 26f)
                RemoteViews(appContext.packageName, R.layout.widget_microadjust_compact).apply {
                    setTextViewText(R.id.txt_trim_value, trim?.let { "${it.current}/${it.max}" } ?: "--")
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
                    setTextViewText(R.id.txt_trim_status, model.statusLabel)
                    setImageViewBitmap(R.id.img_trim_dots, dotBmp)
                    setOnClickPendingIntent(R.id.widget_root, refreshPendingIntent())
                }
            }
        }
    }

    private fun refreshPendingIntent(): PendingIntent {
        val intent = Intent(appContext, MicroAdjustActionReceiver::class.java).apply {
            action = MicroAdjustActionReceiver.INTENT_ACTION
            putExtra(MicroAdjustActionReceiver.EXTRA_ACTION, MicroAdjustActionReceiver.ACTION_REFRESH)
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_REFRESH,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val TYPE_ID = "micro-adjust"
        private const val VIEW_PACE_MS = 1_000L
        private const val REQ_REFRESH = 104
    }
}
