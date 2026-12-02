package app.qitou.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlin.concurrent.thread

/**
 * Watches the bike's A2DP audio link WITHOUT treating arbitrary bonded devices as audio.
 *
 * History: the old implementation picked any paired device whose name contained
 * CFMOTO/ZEEHO and then repeatedly called the hidden A2DP `connect()`. On an AE4 MAX2+
 * that selected CFMOTO-1950 (the keyless-start module), which has no A2DP profile, so
 * the request never succeeded and was retried forever — interfering with the real
 * audio link. This version:
 *
 *  - trusts AudioManager's TYPE_BLUETOOTH_A2DP outputs as "audio is connected";
 *  - only considers bonded devices whose BluetoothClass actually advertises audio;
 *  - never auto-connects to anything; the system/user owns the A2DP link.
 */
class BluetoothA2dpKeeper(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var proxy: BluetoothProfile? = null
    @Volatile private var profileRequested = false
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
        if (!profileRequested) {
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

        // 1) The authoritative signal: the system already has an A2DP output.
        //    Observe only — never call connect() while audio is live.
        val outputs = connectedA2dpOutputs()
        if (outputs.isNotEmpty()) {
            val savedName = MotoVehiclePrefs.load(context)?.displayName
            val best = outputs.maxByOrNull {
                DashboardBluetoothMatcher.score(it.productName?.toString(), savedName)
            } ?: outputs.first()
            val name = best.productName?.toString()?.ifBlank { null } ?: "音频蓝牙"
            report("A2DP 已连接 · $name", Stage.OK)
            return
        }

        // 2) No A2DP output. Only look at bonded devices that really advertise audio;
        //    keyless/vehicle-control modules are excluded by class.
        val candidate = findBondedAudioSink(a)
        if (candidate == null) {
            report("未找到音频蓝牙，请在系统设置中连接", Stage.WAIT)
            return
        }
        val service = proxy
        if (service == null) {
            report("A2DP 服务未就绪", Stage.WAIT)
            return
        }
        val rawState = runCatching { service.getConnectionState(candidate) }.getOrNull()
        val state = A2dpReconnectPolicy.mapState(rawState)
        val name = safeDeviceName(candidate) ?: "音频蓝牙"
        when (state) {
            A2dpLinkState.CONNECTED -> report("A2DP 已连接 · $name", Stage.OK)
            A2dpLinkState.CONNECTING -> report("A2DP 连接中 · $name", Stage.WAIT)
            A2dpLinkState.DISCONNECTING -> report("A2DP 正在断开 · $name", Stage.WAIT)
            A2dpLinkState.UNKNOWN -> report("正在读取 A2DP 状态", Stage.WAIT)
            A2dpLinkState.DISCONNECTED -> {
                // Observation only. Calling the hidden connect() here is exactly what
                // used to disturb the bike's keyless/audio links.
                report("音频蓝牙未连接，请在系统蓝牙中连接 · $name", Stage.WAIT)
            }
        }
    }

    private fun connectedA2dpOutputs(): List<AudioDeviceInfo> = runCatching {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            .orEmpty()
    }.getOrDefault(emptyList())

    @SuppressLint("MissingPermission")
    private fun findBondedAudioSink(adapter: BluetoothAdapter): BluetoothDevice? {
        if (!hasBluetoothPermission()) return null
        val savedName = MotoVehiclePrefs.load(context)?.displayName
        return runCatching {
            val bonded = adapter.bondedDevices.orEmpty()
            if (!loggedBonded) {
                loggedBonded = true
                val detail = bonded.joinToString(", ") { device ->
                    val cls = runCatching { device.bluetoothClass }.getOrNull()
                    val major = cls?.majorDeviceClass?.let { "0x%02x".format(it) } ?: "?"
                    "${safeDeviceName(device) ?: "?"}(major=$major)"
                }
                log("[BT] bonded devices: $detail")
            }
            bonded
                .filter(::isAudioCapable)
                .map { it to DashboardBluetoothMatcher.score(safeDeviceName(it), savedName) }
                .sortedByDescending { it.second }
                .firstOrNull()
                ?.first
        }.getOrNull()
    }

    /**
     * A2DP sink modules report AUDIO_VIDEO or the AUDIO service bit. The keyless-start
     * module (e.g. CFMOTO-1950) does not, which is exactly the distinction the old
     * name-only matcher missed.
     */
    @SuppressLint("MissingPermission")
    private fun isAudioCapable(device: BluetoothDevice): Boolean {
        val cls = runCatching { device.bluetoothClass }.getOrNull() ?: return false
        if (cls.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO) return true
        if (cls.hasService(BluetoothClass.Service.AUDIO)) return true
        return false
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