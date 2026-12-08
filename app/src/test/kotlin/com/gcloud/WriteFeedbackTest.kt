package com.gcloud

import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ServiceUnavailable
import com.gcloud.icloud.ServicePhase
import com.gcloud.icloud.UnconfirmedChange
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WriteFeedbackTest {
    @Test
    fun lostWriteResponseIsConfirmedByOneReadWithoutRepeatingWrite() = runBlocking {
        var writes = 0
        var reads = 0
        val result = performWrite("Verschieben", WriteCheck("Datei") { reads++; true }) {
            writes++
            throw UnconfirmedChange(SocketTimeoutException())
        }
        assertEquals(WriteResult.Confirmed("Datei"), result)
        assertEquals(1, writes)
        assertEquals(1, reads)
    }

    @Test
    fun unconfirmedWriteCanBeCheckedAgainWithoutRepeatingWrite() = runBlocking {
        var writes = 0
        var visible = false
        val result = performWrite("Verschieben", WriteCheck("Datei") { visible }) {
            writes++
            throw UnconfirmedChange(ServiceUnavailable(ServicePhase.Drive))
        } as WriteResult.Uncertain
        assertFalse(result.check.confirmed())
        visible = true
        assertTrue(result.check.confirmed())
        assertEquals(1, writes)
        assertEquals(503, result.failure.failurePresentation().http)
    }

    @Test
    fun rejectedWriteDoesNotRunReconciliation() = runBlocking {
        var checked = false
        try {
            performWrite("Verschieben", WriteCheck("Datei") { checked = true; true }) {
                throw DriveConflict("Ziel belegt")
            }
            fail("Expected the conflict to reach the caller")
        } catch (_: DriveConflict) {
            assertFalse(checked)
        }
    }

    @Test
    fun protocolErrorsUseStructuredStatusAndSafeDetail() {
        val error = ProtocolFailure("private.txt https://example.invalid/?token=sekret", 400)
        assertEquals(FailurePresentation(R.string.error_protocol, 400), error.failurePresentation())
    }

    @Test
    fun networkAndLocalSpaceHaveDistinctMessages() {
        assertEquals(R.string.error_network, SocketTimeoutException().failurePresentation().detail)
        assertEquals(R.string.error_space, OfflineSpaceException().failurePresentation().detail)
    }
}
