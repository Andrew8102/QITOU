package app.qitou.bridge

import android.content.Context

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

    fun load(context: Context): Sink? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = prefs.getString(KEY_ADDRESS, null)?.trim().orEmpty()
        if (address.isEmpty()) return null
        val name = prefs.getString(KEY_NAME, null)?.trim().orEmpty()
        return Sink(address, name.ifEmpty { address })
    }

    fun save(context: Context, address: String, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ADDRESS, address)
            .putString(KEY_NAME, name)
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}