package app.qitou.bridge

/** The 4.3-inch instrument must answer a current-session heartbeat before receiving JPEG. */
internal class NinebotJpegSendGate {
    enum class State { WAITING, SENDING, LOST }
    private var lastMatchedReply: Long? = null
    private var lost = false

    fun state(now: Long): State {
        val last = lastMatchedReply ?: return State.WAITING
        if (now - last >= TIMEOUT_MS) lost = true
        return if (lost) State.LOST else State.SENDING
    }

    fun onMatchedReply(now: Long) {
        if (state(now) != State.LOST) lastMatchedReply = now
    }

    companion object {
        const val TIMEOUT_MS = 4_000L
    }
}
