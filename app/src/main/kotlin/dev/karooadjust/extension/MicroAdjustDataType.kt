package dev.karooadjust.extension

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.util.TypedValue
import android.view.Gravity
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
 * Karoo-native ride data field (`ADJUST`) for SRAM AXS MicroAdjust.
 *
 * Matches Karoo's native field typography, alignment (`config.alignment`), and day/night colors,
 * displaying crisp `12/29` trim numbers with a discrete dotted scale underneath:
 *  - **Full-page** (`gridSize.second >= 40`): dedicated ride page with large `12/29` + dotted scale.
 *  - **Wide strip** (`gridSize.first >= 40`): native `ADJUST` header + aligned `12/29` + dot bar.
 *  - **Compact tile** (`gridSize.first < 40`): native `ADJUST` header + aligned `12/29` + compact dot bar.
 *
 * Tapping anywhere on the field triggers an immediate BLE refresh/reconnect without leaving the ride.
 */
class MicroAdjustDataType(
    private val appContext: Context,
    extension: String,
    private val controller: MicroAdjustController,
) : DataTypeImpl(extension, TYPE_ID) {

    private data class RenderModel(
        val trim: MicroAdjustState?,
        val valueText: String,
        val hintLabel: String,
    )

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        val isFullPage = config.gridSize.second >= 40
        Timber.d("MicroAdjustDataType startView: grid=${config.gridSize} view=${config.viewSize} text=${config.textSize} align=${config.alignment} preview=${config.preview}")

        emitter.onNext(UpdateGraphicConfig(showHeader = !isFullPage && config.gridSize.second > 12))
        emitter.onNext(ShowCustomStreamState("", null))

        if (config.preview) {
            val sample = RenderModel(
                trim = MicroAdjustState(min = 1, current = 12, max = 29),
                valueText = "12/29",
                hintLabel = "LIVE • TAP TO REFRESH",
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
        val trim = state.microAdjust

        val valueText = when {
            trim != null -> "${trim.current}/${trim.max}"
            isConnecting -> "…"
            else -> "--"
        }
        val hint = when {
            state.savedDevice == null || !state.savedDevice.isBonded -> "OPEN AXS ADJUST TO PAIR"
            isLive && state.isAutoRefreshing -> "LIVE • TAP TO REFRESH"
            isConnecting -> "CONNECTING…"
            else -> "TAP TO REFRESH"
        }
        return RenderModel(
            trim = trim,
            valueText = valueText,
            hintLabel = hint,
        )
    }

    private fun render(viewContext: Context, model: RenderModel, config: ViewConfig): RemoteViews {
        val isFullPage = config.gridSize.second >= 40
        val isWide = config.gridSize.first >= 40
        val isDark = (viewContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val trim = model.trim
        val gravity = when (config.alignment) {
            ViewConfig.Alignment.LEFT -> Gravity.START
            ViewConfig.Alignment.CENTER -> Gravity.CENTER_HORIZONTAL
            ViewConfig.Alignment.RIGHT -> Gravity.END
        }

        val fieldWidthPx = config.viewSize.first.takeIf { it > 0 } ?: if (isWide) 440 else 220

        return when {
            isFullPage -> {
                val dotBmp = TrimDotBitmapRenderer.renderDotBar(
                    trim = trim,
                    widthPx = (fieldWidthPx - 40).coerceIn(220, 440),
                    heightPx = 56,
                    isDarkTheme = isDark,
                    compact = false,
                )
                val valueSp = if (config.gridSize.second >= 50) 64f else 52f
                RemoteViews(appContext.packageName, R.layout.widget_microadjust_full).apply {
                    setTextViewText(R.id.txt_trim_status, "ADJUST")
                    setTextViewText(R.id.txt_trim_value, model.valueText)
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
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
                    widthPx = (fieldWidthPx - 28).coerceIn(220, 440),
                    heightPx = if (isTallStrip) 48 else 36,
                    isDarkTheme = isDark,
                    compact = false,
                )
                val valueSp = if (isTallStrip) {
                    (config.textSize * 0.90f).coerceIn(34f, 52f)
                } else {
                    (config.textSize * 0.78f).coerceIn(26f, 40f)
                }
                RemoteViews(appContext.packageName, R.layout.widget_microadjust).apply {
                    setTextViewText(R.id.txt_trim_value, model.valueText)
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
                    setInt(R.id.txt_trim_value, "setGravity", gravity)
                    setImageViewBitmap(R.id.img_trim_dots, dotBmp)
                    setOnClickPendingIntent(R.id.widget_root, refreshPendingIntent())
                }
            }

            else -> {
                val dotBmp = TrimDotBitmapRenderer.renderDotBar(
                    trim = trim,
                    widthPx = (fieldWidthPx - 20).coerceIn(130, 240),
                    heightPx = 30,
                    isDarkTheme = isDark,
                    compact = true,
                )
                val valueSp = (config.textSize * 0.74f).coerceIn(22f, 34f)
                RemoteViews(appContext.packageName, R.layout.widget_microadjust_compact).apply {
                    setTextViewText(R.id.txt_trim_value, model.valueText)
                    setTextViewTextSize(R.id.txt_trim_value, TypedValue.COMPLEX_UNIT_SP, valueSp)
                    setInt(R.id.txt_trim_value, "setGravity", gravity)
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
