package dev.karooadjust.extension

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.MicroAdjustDirection
import timber.log.Timber

/**
 * Receives taps from [android.widget.RemoteViews] buttons rendered inside the
 * Karoo ride data field ([MicroAdjustDataType]).
 */
class MicroAdjustActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? KarooAdjustApplication ?: return
        val action = intent.getStringExtra(EXTRA_ACTION) ?: intent.action ?: return
        Timber.d("MicroAdjustActionReceiver received: $action")

        when (action) {
            ACTION_OUTBOARD -> app.controller.stepMicroAdjust(MicroAdjustDirection.OUTBOARD)
            ACTION_INBOARD -> app.controller.stepMicroAdjust(MicroAdjustDirection.INBOARD)
            ACTION_REFRESH -> app.controller.connectAndRead()
            else -> Timber.w("Unhandled data-field action: $action")
        }
    }

    companion object {
        const val INTENT_ACTION = "dev.karooadjust.DATA_FIELD_ACTION"
        const val EXTRA_ACTION = "extra_action"

        const val ACTION_OUTBOARD = "outboard"
        const val ACTION_INBOARD = "inboard"
        const val ACTION_REFRESH = "refresh"
    }
}
