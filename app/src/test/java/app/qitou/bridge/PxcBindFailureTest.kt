package app.qitou.bridge

import java.io.IOException
import java.net.BindException
import org.junit.Assert.assertEquals
import org.junit.Test

class PxcBindFailureTest {
    @Test
    fun separatesPortConflictsFromAnExpiredHotspotAddress() {
        assertEquals(
            PxcBindFailure.PORT_IN_USE,
            PxcBindFailure.classify(IOException(BindException("bind failed: EADDRINUSE"))),
        )
        assertEquals(
            PxcBindFailure.ADDRESS_UNAVAILABLE,
            PxcBindFailure.classify(BindException("bind failed: EADDRNOTAVAIL (Cannot assign requested address)")),
        )
        assertEquals(PxcBindFailure.OTHER, PxcBindFailure.classify(BindException("Permission denied")))
        assertEquals(PxcBindFailure.OTHER, PxcBindFailure.classify(IOException("Address already in use")))
    }
}
