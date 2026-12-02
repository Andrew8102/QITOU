package app.qitou.bridge

import java.util.Locale

internal enum class A2dpLinkState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    UNKNOWN,
}

/** Prevents repeated hidden-API connect calls from disrupting a healthy A2DP link. */
internal object A2dpReconnectPolicy {
    const val MAX_ATTEMPTS = 3

    fun mapState(rawState: Int?): A2dpLinkState = when (rawState) {
        0 -> A2dpLinkState.DISCONNECTED
        1 -> A2dpLinkState.CONNECTING
        2 -> A2dpLinkState.CONNECTED
        3 -> A2dpLinkState.DISCONNECTING
        else -> A2dpLinkState.UNKNOWN
    }

    fun shouldRequest(
        state: A2dpLinkState,
        attempts: Int,
        now: Long,
        nextAttemptAt: Long,
    ): Boolean =
        state == A2dpLinkState.DISCONNECTED &&
            attempts < MAX_ATTEMPTS &&
            now >= nextAttemptAt

    fun delayAfterAttempt(attempts: Int): Long = when (attempts) {
        1 -> 15_000L
        2 -> 60_000L
        else -> Long.MAX_VALUE
    }
}

internal object A2dpSinkMatcher {
    private val addressPattern = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    fun normalize(address: String?): String? = address?.trim()?.uppercase(Locale.ROOT)?.takeIf {
        addressPattern.matches(it) && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00"
    }

    fun <T> find(selectedAddress: String?, candidates: Iterable<T>, addressOf: (T) -> String?): T? {
        val target = normalize(selectedAddress) ?: return null
        return candidates.firstOrNull { normalize(addressOf(it)) == target }
    }
}

/** A new selection must never inherit backoff, capability evidence, or failures from an old one. */
internal class A2dpSinkRetryState {
    private var selectedAddress: String? = null
    private var observedConnected = false
    private var nextAttemptAt = 0L
    var attempts = 0
        private set

    fun select(address: String?) {
        val next = A2dpSinkMatcher.normalize(address)
        if (next == selectedAddress) return
        selectedAddress = next
        observedConnected = false
        attempts = 0
        nextAttemptAt = 0L
    }

    fun markConnected() {
        observedConnected = true
        attempts = 0
        nextAttemptAt = 0L
    }

    fun isVerified(advertisesA2dp: Boolean): Boolean =
        selectedAddress != null && (advertisesA2dp || observedConnected)

    fun shouldRequest(state: A2dpLinkState, now: Long, advertisesA2dp: Boolean): Boolean =
        isVerified(advertisesA2dp) &&
            A2dpReconnectPolicy.shouldRequest(state, attempts, now, nextAttemptAt)

    fun recordAttempt(now: Long) {
        attempts++
        nextAttemptAt = if (attempts >= A2dpReconnectPolicy.MAX_ATTEMPTS) {
            Long.MAX_VALUE
        } else {
            now + A2dpReconnectPolicy.delayAfterAttempt(attempts)
        }
    }
}
