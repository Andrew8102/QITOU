package app.qitou.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NinebotWakeHandoffTest {
    @Test
    fun eachNinebotProfileRequiresItsOwnAcknowledgedWakeAndSelectedWifi() {
        listOf(
            InstrumentSelection.NINEBOT_FIVE,
            InstrumentSelection.NINEBOT_SEVEN,
            InstrumentSelection.NINEBOT_FOUR_THREE,
        ).forEach { model ->
            assertTrue(model.isNinebotProjection)
            val attempt = NinebotWakeHandoff(42, model)
            assertNull(attempt.bindWifi(42, model, "DIRECT-own"))
            val ready = attempt.copy(ready = true)
            assertNull(ready.bindWifi(41, model, "DIRECT-own"))
            assertNull(ready.bindWifi(42, InstrumentSelection.GENERIC_PXC, "DIRECT-own"))
            val bound = checkNotNull(ready.bindWifi(42, model, "DIRECT-own"))
            assertFalse(bound.matches(41, model, "DIRECT-own"))
            assertFalse(bound.matches(42, model, "DIRECT-other"))
            assertTrue(bound.matches(42, model, "DIRECT-own"))
        }
        assertFalse(InstrumentSelection.GENERIC_PXC.isNinebotProjection)
        assertFalse(InstrumentSelection.KOVE_450RR_EC.isNinebotProjection)
    }

    @Test
    fun jpegWaitsForMatchingHeartbeatAndCannotBeRevivedAfterLoss() {
        val session = NinebotHeartbeatSession(InstrumentTransport.NINEBOT_JPEG_RTP, 0)
        val gate = NinebotJpegSendGate()
        session.sent(1, 0)
        val reply = NinebotJpegPacketizer.heartbeat(1)
        assertNull(session.receive(NinebotJpegPacketizer.heartbeat(2), 50))
        assertTrue(gate.state(50) == NinebotJpegSendGate.State.WAITING)
        checkNotNull(session.receive(reply, 100)).also { gate.onMatchedReply(100) }
        assertTrue(gate.state(100) == NinebotJpegSendGate.State.SENDING)
        assertNull(session.receive(reply, 4_000))
        assertTrue(gate.state(4_100) == NinebotJpegSendGate.State.LOST)
        gate.onMatchedReply(4_101)
        assertTrue(gate.state(4_101) == NinebotJpegSendGate.State.LOST)
    }
}
