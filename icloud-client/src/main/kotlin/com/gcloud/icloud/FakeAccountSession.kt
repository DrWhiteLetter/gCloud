package com.gcloud.icloud

class FakeAccountSession(
    private val challenge: TwoFactorChallenge? = null,
) : AccountSession {
    private var state: SessionState = SessionState.SignedOut
    private var waitingForCode = false
    private var requestedCode = false

    override suspend fun login(username: String, password: CharArray): TwoFactorChallenge? {
        try {
            require(username.isNotBlank() && password.isNotEmpty())
            requestedCode = false
            waitingForCode = challenge != null
            state = if (waitingForCode) SessionState.SignedOut else SessionState.Restored("test-account")
            return challenge
        } finally {
            password.fill('\u0000')
        }
    }

    override suspend fun requestCode(phoneNumberId: String?) {
        check(waitingForCode)
        val phones = when (challenge) {
            is TwoFactorChallenge.Device -> challenge.phones
            is TwoFactorChallenge.Sms -> challenge.phones
            null -> error("Keine 2FA ausstehend")
        }
        require(if (phoneNumberId == null) challenge is TwoFactorChallenge.Device else phones.any { it.id == phoneNumberId })
        requestedCode = true
    }

    override suspend fun verifyCode(code: CharArray): SessionState {
        try {
            check(waitingForCode && requestedCode)
            require(code.size == 6 && code.all { it in '0'..'9' })
            waitingForCode = false
            state = SessionState.Restored("test-account")
            return state
        } finally {
            code.fill('\u0000')
        }
    }

    fun expire() {
        waitingForCode = false
        state = SessionState.ReauthenticationRequired
    }

    override suspend fun restore(): SessionState = state

    override suspend fun logout() {
        waitingForCode = false
        state = SessionState.SignedOut
    }
}
