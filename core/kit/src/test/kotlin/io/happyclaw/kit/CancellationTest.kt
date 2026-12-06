package io.happyclaw.kit

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class CancellationTest {
    @Test fun recognizesWrappedAndOkHttpCancellations() {
        for (error in listOf(CancellationException(), IOException("Canceled"), IOException("Cancelled"), IllegalStateException(IOException("Canceled")), IOException("wrapped", CancellationException()))) {
            try { error.rethrowIfCancellation(); fail("Expected cancellation") } catch (_: CancellationException) { }
        }
    }
    @Test fun realNetworkFailuresAndTimeoutsRemainErrors() {
        IOException("Network unreachable").rethrowIfCancellation()
        SocketTimeoutException("timeout").rethrowIfCancellation()
    }
}
