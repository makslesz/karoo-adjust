package dev.karooadjust.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.karooadjust.axs.ByteUtils
import dev.karooadjust.axs.MicroAdjustState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "karoo_adjust_prefs")

data class SavedDerailleur(
    val address: String,
    val name: String,
    val serial: String?,
    val modelName: String?,
    val firmware: String?,
    val deviceKeyHex: String?,
    val cachedMicroAdjust: MicroAdjustState?,
) {
    val isBonded: Boolean get() = !deviceKeyHex.isNullOrBlank()
    val deviceKeyBytes: ByteArray?
        get() = deviceKeyHex?.takeIf { it.length == 32 }?.let { ByteUtils.hexToBytes(it) }
}

class DeviceStore(private val context: Context) {

    private object Keys {
        val ADDRESS = stringPreferencesKey("rd_address")
        val NAME = stringPreferencesKey("rd_name")
        val SERIAL = stringPreferencesKey("rd_serial")
        val MODEL_NAME = stringPreferencesKey("rd_model_name")
        val FIRMWARE = stringPreferencesKey("rd_firmware")
        val DEVICE_KEY_HEX = stringPreferencesKey("rd_device_key_hex")
        val LAST_MIN = intPreferencesKey("rd_last_min")
        val LAST_CURRENT = intPreferencesKey("rd_last_current")
        val LAST_MAX = intPreferencesKey("rd_last_max")
    }

    val savedDerailleur: Flow<SavedDerailleur?> = context.dataStore.data.map { prefs ->
        val address = prefs[Keys.ADDRESS] ?: return@map null
        val min = prefs[Keys.LAST_MIN]
        val cur = prefs[Keys.LAST_CURRENT]
        val max = prefs[Keys.LAST_MAX]
        val cached = if (min != null && cur != null && max != null) {
            MicroAdjustState(min = min, current = cur, max = max)
        } else {
            null
        }
        SavedDerailleur(
            address = address,
            name = prefs[Keys.NAME] ?: "SRAM AXS RD",
            serial = prefs[Keys.SERIAL],
            modelName = prefs[Keys.MODEL_NAME],
            firmware = prefs[Keys.FIRMWARE],
            deviceKeyHex = prefs[Keys.DEVICE_KEY_HEX],
            cachedMicroAdjust = cached,
        )
    }

    suspend fun saveSelectedDevice(address: String, name: String, serial: String?) {
        context.dataStore.edit { prefs ->
            val changed = prefs[Keys.ADDRESS] != address
            prefs[Keys.ADDRESS] = address
            prefs[Keys.NAME] = name
            if (serial != null) prefs[Keys.SERIAL] = serial
            if (changed) {
                prefs.remove(Keys.DEVICE_KEY_HEX)
                prefs.remove(Keys.MODEL_NAME)
                prefs.remove(Keys.FIRMWARE)
                prefs.remove(Keys.LAST_MIN)
                prefs.remove(Keys.LAST_CURRENT)
                prefs.remove(Keys.LAST_MAX)
            }
        }
    }

    suspend fun updateIdentity(serial: String?, modelName: String?, firmware: String?) {
        context.dataStore.edit { prefs ->
            if (serial != null) prefs[Keys.SERIAL] = serial
            if (modelName != null) prefs[Keys.MODEL_NAME] = modelName
            if (firmware != null) prefs[Keys.FIRMWARE] = firmware
        }
    }

    suspend fun saveDeviceKey(deviceKey: ByteArray) {
        context.dataStore.edit { prefs ->
            prefs[Keys.DEVICE_KEY_HEX] = ByteUtils.bytesToHex(deviceKey)
        }
    }

    suspend fun clearDeviceKey() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.DEVICE_KEY_HEX)
        }
    }

    suspend fun saveMicroAdjust(state: MicroAdjustState) {
        context.dataStore.edit { prefs ->
            prefs[Keys.LAST_MIN] = state.min
            prefs[Keys.LAST_CURRENT] = state.current
            prefs[Keys.LAST_MAX] = state.max
        }
    }

    suspend fun forgetDevice() {
        context.dataStore.edit { it.clear() }
    }
}
