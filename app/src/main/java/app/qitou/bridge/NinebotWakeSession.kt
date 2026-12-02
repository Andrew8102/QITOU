package app.qitou.bridge

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * Owns an explicitly requested BLE navigation session while it moves from the
 * pairing dialog to Wi-Fi selection and finally the foreground service.
 * All operations run on the main looper.
 */
internal object NinebotWakeSession {
    private val main = Handler(Looper.getMainLooper())
    private var ble: NinebotVehicleBle? = null
    private var pending: NinebotWakeHandoff? = null
    private var generation = 0L
    private var owner: Any? = null
    private var onLost: ((String) -> Unit)? = null
    private var onResult: ((Boolean, String) -> Unit)? = null
    private var expiry: Runnable? = null

    val isClaimed: Boolean get() = owner != null

    fun controller(context: Context): NinebotVehicleBle = ble ?: NinebotVehicleBle(
        context.applicationContext,
        MiniState::log,
        ::onNavigation,
    ).also { ble = it }

    fun wake(
        context: Context,
        model: InstrumentSelection,
        result: (Long?, String) -> Unit,
    ) {
        val controller = controller(context)
        if (!model.isNinebotProjection || owner != null || pending != null ||
            controller.state.saved == null || controller.state.busy
        ) {
            result(null, "请先完成九号车辆配对，或停止当前会话")
            return
        }
        val id = ++generation
        pending = NinebotWakeHandoff(id, model)
        onResult = { ready, message -> result(id.takeIf { ready }, message) }
        if (!controller.startNavigation() && pending?.id == id) {
            onNavigation(false, controller.state.status)
        }
    }

    fun waitingForWifi(id: Long): Boolean = pending?.waitingForWifi(id) == true

    fun bindWifi(id: Long, model: InstrumentSelection, ssid: String): Boolean {
        val current = pending ?: return false
        pending = current.bindWifi(id, model, ssid) ?: return false
        expireAfter(id, 30_000L)
        return true
    }

    fun claim(
        id: Long,
        model: InstrumentSelection,
        ssid: String?,
        consumer: Any,
        lost: (String) -> Unit,
    ): Boolean {
        val current = pending ?: return false
        if (owner != null || !current.matches(id, model, ssid)) return false
        cancelExpiry()
        pending = null
        owner = consumer
        onLost = lost
        return true
    }

    fun cancelUnclaimed(id: Long? = null, onlyUnbound: Boolean = false) {
        val current = pending ?: return
        if ((id != null && current.id != id) || (onlyUnbound && current.ssid != null)) return
        cancelExpiry()
        pending = null
        onResult = null
        ble?.stopNavigation()
    }

    fun release(consumer: Any) {
        if (owner !== consumer) return
        owner = null
        onLost = null
        ble?.stopNavigation()
    }

    private fun onNavigation(ready: Boolean, message: String) {
        if (!ready && owner != null) {
            val callback = onLost
            onLost = null
            callback?.invoke(message)
            return
        }
        val current = pending ?: return
        if (ready) {
            pending = current.copy(ready = true)
            expireAfter(current.id, 90_000L)
        } else {
            cancelExpiry()
            pending = null
            MiniState.setPxc("九号：$message", Stage.WAIT)
        }
        val callback = onResult
        onResult = null
        callback?.invoke(ready, message)
    }

    private fun expireAfter(id: Long, millis: Long) {
        cancelExpiry()
        expiry = Runnable {
            cancelUnclaimed(id)
            MiniState.setPxc("九号：等待选择 Wi‑Fi 超时，请重新唤醒", Stage.WAIT)
        }.also { main.postDelayed(it, millis) }
    }

    private fun cancelExpiry() {
        expiry?.let(main::removeCallbacks)
        expiry = null
    }
}

internal data class NinebotWakeHandoff(
    val id: Long,
    val model: InstrumentSelection,
    val ready: Boolean = false,
    val ssid: String? = null,
) {
    fun waitingForWifi(id: Long): Boolean = this.id == id && ready && ssid == null

    fun bindWifi(id: Long, model: InstrumentSelection, ssid: String): NinebotWakeHandoff? =
        copy(ssid = ssid).takeIf { waitingForWifi(id) && this.model == model && ssid.isNotBlank() }

    fun matches(id: Long, model: InstrumentSelection, ssid: String?): Boolean =
        this.id == id && ready && this.model == model && this.ssid != null && this.ssid == ssid
}

internal val InstrumentSelection.isNinebotProjection: Boolean
    get() = InstrumentProjectionProfiles.forSelection(this).ninebotModel != null
