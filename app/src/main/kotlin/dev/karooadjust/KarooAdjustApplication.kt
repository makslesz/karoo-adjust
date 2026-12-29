package dev.karooadjust

import android.app.Application
import dev.karooadjust.axs.AxsBleClient
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.storage.DeviceStore
import timber.log.Timber

class KarooAdjustApplication : Application() {

    val deviceStore: DeviceStore by lazy { DeviceStore(applicationContext) }
    val bleClient: AxsBleClient by lazy { AxsBleClient(applicationContext) }
    val controller: MicroAdjustController by lazy {
        MicroAdjustController(applicationContext, bleClient, deviceStore)
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
    }
}
