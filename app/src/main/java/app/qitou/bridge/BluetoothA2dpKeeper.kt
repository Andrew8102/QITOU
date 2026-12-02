package app.qitou.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * Keeps the rider-selected Bluetooth audio link alive — and nothing else.
 *
 * The old code guessed by name and picked CFMOTO-1950 (the keyless-start module) as
 * the "bike audio" device, then retried A2DP connect forever. This version never
 * guesses: the rider picks the audio device once in settings (stored by MAC), and the
 * keeper only ever touches that address. Auto-connect is allowed again because the
 * target is now guaranteed to be an audio device, with a small backoff to avoid storms.
 */
class BluetoothA2dpKeeper(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var proxy: BluetoothProfile? = null
    @Volatile private var profileRequested = false
    private var connectionAttempts = 0
    private var nextAttemptAt = 0L
    private var lastReported: String? = null
    private var loggedBonded = false
    private val adapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter
    private val audioManager: AudioManager? =
        context.getSystemService(AudioManager::class.java)

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            proxy = service
            lastReported = null
            if (AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH) {
                MiniState.setBluetooth("正在检查音频蓝牙", Stage.WAIT)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            proxy = null
            profileRequested = false
            lastReported = null
            if (AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH) {
                MiniState.setBluetooth("蓝牙服务已断开", Stage.ERROR)
            }
        }
    }

    fun start() {
        if (running) return
        AudioVolumeStore.attach(context)
        running = true
        val useBikeAudio =
            AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH
        MiniState.setBluetooth(
            if (useBikeAudio) "正在检查音频蓝牙" else "手机音频模式，不主动连接车机蓝牙",
            if (useBikeAudio) Stage.WAIT else Stage.OFF,
        )
        worker = thread(name = "a2dp-keeper", isDaemon = true) {
            while (running) {
                try {
                    if (AudioVolumeStore.current.outputRoute != AudioOutputRoute.BIKE_BLUETOOTH) {
                        lastReported = null
                        connectionAttempts = 0
                        nextAttemptAt = 0L
                        MiniState.setBluetooth("手机音频模式，不主动连接车机蓝牙", Stage.OFF)
                        Thread.sleep(5_000)
                        continue
                    }
                    checkAudioLink()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (error: Exception) {
                    log("[BT] A2DP check failed: ${error.javaClass.simpleName}")
                    MiniState.setBluetooth("蓝牙检查失败", Stage.ERROR)
                }
                try {
                    Thread.sleep(5_000)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkAudioLink() {
        if (!hasBluetoothPermission()) {
            report("需要蓝牙权限", Stage.ERROR)
            return
        }
        val a = adapter
        if (a == null) {
            report("手机不支持蓝牙", Stage.ERROR)
            return
        }
        if (!a.isEnabled) {
            report("蓝牙未开启", Stage.ERROR)
            return
        }
        ensureProfileProxy(a)
        logBondedOnce(a)

        val sink = AudioSinkPrefs.load(context)
        if (sink == null) {
            report("请先在设置中选择音频蓝牙", Stage.WAIT)
            return
        }
        val device = runCatching {
            a.bondedDevices.orEmpty().firstOrNull { it.address == sink.address }
        }.getOrNull()
        if (device == null) {
            report("已选音频蓝牙未配对，请重新选择", Stage.ERROR)
            return
        }

        // A2DP output from the audio policy is the authoritative "connected" signal.
        if (isSinkConnected(sink)) {
            connectionAttempts = 0
            nextAttemptAt = 0L
            report("A2DP 已连接 · ${sink.name}", Stage.OK)
            return
        }

        val service = proxy
        if (service == null) {
            report("A2DP 服务未就绪", Stage.WAIT)
            return
        }
        val rawState = runCatching { service.getConnectionState(device) }.getOrNull()
        val state = A2dpReconnectPolicy.mapState(rawState)
        when (state) {
            A2dpLinkState.CONNECTED -> {
                connectionAttempts = 0
                nextAttemptAt = 0L
                report("A2DP 已连接 · ${sink.name}", Stage.OK)
            }
            A2dpLinkState.CONNECTING -> report("A2DP 连接中 · ${sink.name}", Stage.WAIT)
            A2dpLinkState.DISCONNECTING -> report("A2DP 正在断开 · ${sink.name}", Stage.WAIT)
            A2dpLinkState.UNKNOWN -> report("正在读取 A2DP 状态", Stage.WAIT)
            A2dpLinkState.DISCONNECTED -> {
                val now = SystemClock.elapsedRealtime()
                if (A2dpReconnectPolicy.shouldRequest(
                        state = state,
                        attempts = connectionAttempts,
                        now = now,
                        nextAttemptAt = nextAttemptAt,
                    )
                ) {
                    connectionAttempts++
                    val accepted = requestConnect(device, sink.name)
                    nextAttemptAt = if (connectionAttempts >= A2dpReconnectPolicy.MAX_ATTEMPTS) {
                        Long.MAX_VALUE
                    } else {
                        now + A2dpReconnectPolicy.delayAfterAttempt(connectionAttempts)
                    }
                    report(
                        if (accepted) {
                            "音频蓝牙未连接，已请求第 $connectionAttempts 次"
                        } else {
                            "音频蓝牙请求被拒绝，请在系统蓝牙中连接"
                        },
                        if (accepted) Stage.WAIT else Stage.ERROR,
                    )
                } else if (connectionAttempts >= A2dpReconnectPolicy.MAX_ATTEMPTS) {
                    report("音频蓝牙未连接，请在系统蓝牙中手动连接 · ${sink.name}", Stage.WAIT)
                } else {
                    report("等待重试音频蓝牙 · ${sink.name}", Stage.WAIT)
                }
            }
        }
    }

    private fun ensureProfileProxy(a: BluetoothAdapter) {
        if (profileRequested) return
        profileRequested = true
        val requested = runCatching {
            a.getProfileProxy(context, listener, BluetoothProfile.A2DP)
        }.getOrElse {
            profileRequested = false
            log("[BT] A2DP profile unavailable: ${it.javaClass.simpleName}")
            false
        }
        if (!requested) {
            profileRequested = false
            log("[BT] A2DP profile request was rejected")
        }
    }

    @SuppressLint("MissingPermission")
    private fun isSinkConnected(sink: AudioSinkPrefs.Sink): Boolean {
        val fromPolicy = connectedA2dpOutputs().any { info ->
            info.address == sink.address ||
                (info.address.isNullOrEmpty() && info.productName?.toString() == sink.name)
        }
        if (fromPolicy) return true
        return runCatching {
            proxy?.connectedDevices.orEmpty().any { it.address == sink.address }
        }.getOrDefault(false)
    }

    private fun connectedA2dpOutputs(): List<AudioDeviceInfo> = runCatching {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            .orEmpty()
    }.getOrDefault(emptyList())

    @SuppressLint("MissingPermission")
    private fun logBondedOnce(a: BluetoothAdapter) {
        if (loggedBonded) return
        loggedBonded = true
        val detail = runCatching {
            a.bondedDevices.orEmpty().joinToString(", ") { device ->
                val cls = runCatching { device.bluetoothClass }.getOrNull()
                val major = cls?.majorDeviceClass?.let { "0x%02x".format(it) } ?: "?"
                "${safeDeviceName(device) ?: "?"}(major=$major, ${device.address})"
            }
        }.getOrDefault("")
        if (detail.isNotEmpty()) log("[BT] bonded devices: $detail")
    }

    private fun requestConnect(device: BluetoothDevice, name: String): Boolean {
        if (!hasBluetoothPermission()) {
            report("蓝牙权限已撤销", Stage.ERROR)
            return false
        }
        val service = proxy ?: return false
        return try {
            val result = service.javaClass.getMethod("connect", BluetoothDevice::class.java)
                .invoke(service, device)
            val accepted = result !is Boolean || result as Boolean
            log(
                "[BT] A2DP request attempt=$connectionAttempts " +
                    "accepted=$accepted device=$name",
            )
            accepted
        } catch (error: Exception) {
            log("[BT] A2DP connect unavailable: ${error.javaClass.simpleName}")
            false
        }
    }

    private fun report(text: String, stage: Stage) {
        if (text != lastReported) {
            lastReported = text
            log("[BT] $text")
        }
        MiniState.setBluetooth(text, stage)
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String? {
        if (!hasBluetoothPermission()) return null
        return runCatching { device.name }.getOrNull()
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
        val a = adapter
        val p = proxy
        if (a != null && p != null) {
            runCatching { a.closeProfileProxy(BluetoothProfile.A2DP, p) }
        }
        proxy = null
        profileRequested = false
        if (!running) MiniState.setBluetooth("未连接", Stage.OFF)
    }
}