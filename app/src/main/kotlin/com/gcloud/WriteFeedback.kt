package com.gcloud

import com.gcloud.icloud.UnconfirmedChange
import java.io.IOException

internal data class WriteCheck(val name: String, val verify: suspend () -> Boolean) {
    suspend fun confirmed(): Boolean = try {
        verify()
    } catch (_: IOException) {
        false
    }
}

internal sealed interface WriteResult {
    data class Confirmed(val name: String) : WriteResult
    data class Uncertain(val check: WriteCheck, val failure: UnconfirmedChange, val operation: String) : WriteResult
}

/** Reconciliation only reads the target state. The original mutation is invoked once. */
internal suspend fun performWrite(
    operation: String,
    check: WriteCheck,
    commit: suspend () -> Unit,
): WriteResult = try {
    commit()
    WriteResult.Confirmed(check.name)
} catch (failure: UnconfirmedChange) {
    if (check.confirmed()) WriteResult.Confirmed(check.name)
    else WriteResult.Uncertain(check, failure, operation)
}
