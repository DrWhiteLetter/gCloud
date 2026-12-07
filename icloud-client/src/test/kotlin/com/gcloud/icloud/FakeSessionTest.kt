package com.gcloud.icloud

import kotlin.test.Test
import kotlin.test.assertEquals

class FakeSessionTest {
    @Test
    fun `logout clears session`() = kotlinx.coroutines.runBlocking {
        val session = FakeAccountSession()
        session.login("test@example.invalid", "secret".toCharArray())
        assertEquals(SessionState.Restored("test-account"), session.restore())
        session.logout()
        assertEquals(SessionState.SignedOut, session.restore())
    }
}
