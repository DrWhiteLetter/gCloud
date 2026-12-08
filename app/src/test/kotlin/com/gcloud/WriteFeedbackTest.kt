package com.gcloud

import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ServiceUnavailable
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
            throw UnconfirmedChange(ServiceUnavailable("iCloud Drive"))
        } as WriteResult.Uncertain
        assertFalse(result.check.confirmed())
        visible = true
        assertTrue(result.check.confirmed())
        assertEquals(1, writes)
        assertTrue(result.feedback.diagnostic.contains("HTTP: 503"))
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
    fun diagnosticContainsOnlyOperationPhaseStatusVersionAndTime() {
        val error = ProtocolFailure("private.txt https://example.invalid/?token=sekret", 400)
        val result = error.feedback("Offline-Datei", "iCloud-Dateiversion prüfen")
        assertTrue(result.message.contains("HTTP 400"))
        assertEquals(listOf("Vorgang", "Phase", "HTTP", "App-Version", "Zeitpunkt"),
            result.diagnostic.lines().map { it.substringBefore(':') })
        assertFalse(result.diagnostic.contains("private.txt"))
        assertFalse(result.diagnostic.contains("https"))
        assertFalse(result.diagnostic.contains("sekret"))
    }

    @Test
    fun networkAndLocalSpaceHaveDistinctMessages() {
        val network = SocketTimeoutException().feedback("Download")
        val storage = OfflineSpaceException().feedback("Offline-Datei")
        assertTrue(network.message.contains("Internetverbindung"))
        assertTrue(storage.message.contains("Gerätespeicher"))
        assertFalse(network.message.contains("Gerätespeicher"))
    }
}
