package app.qitou.bridge

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.RequiresPermission
import java.util.UUID

private val A2DP_SINK_UUID = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb")

/** Read the system's cached SDP result; do not connect to or actively query an unverified device. */
@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
internal fun BluetoothDevice.hasCachedA2dpSink(): Boolean =
    runCatching { uuids.orEmpty().any { it.uuid == A2DP_SINK_UUID } }.getOrDefault(false)

/**
 * The one Bluetooth audio device the rider explicitly picked.
 *
 * The old code guessed by name and picked CFMOTO-1950 (keyless start). Now we never
 * guess: the first time the rider chooses an audio device we remember its MAC, and
 * the keeper only ever touches that address.
 */
object AudioSinkPrefs {
    private const val PREFS = "qitou_audio_sink"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"

    data class Sink(val address: String, val name: String)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Sink? {
        val prefs = prefs(context)
        val address = A2dpSinkMatcher.normalize(prefs.getString(KEY_ADDRESS, null)) ?: return null
        val name = prefs.getString(KEY_NAME, null)?.trim().orEmpty()
        return Sink(address, name.ifEmpty { address })
    }

    fun save(context: Context, address: String, name: String) {
        val normalized = A2dpSinkMatcher.normalize(address) ?: return
        prefs(context).edit()
            .putString(KEY_ADDRESS, normalized)
            .putString(KEY_NAME, name)
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ADDRESS).remove(KEY_NAME).apply()
    }

    fun observeSelection(context: Context, onChanged: () -> Unit): () -> Unit {
        val prefs = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_ADDRESS || key == null) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
