package com.gcloud.icloud

import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal suspend fun <T> Call.readResponse(read: (Response) -> T): T {
    val finished = CompletableDeferred<Unit>()
    try {
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finished.complete(Unit)
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        Result.success(response.use {
                            if (isCanceled()) throw IOException("HTTP-Aufruf abgebrochen")
                            read(it)
                        })
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    } finally {
                        finished.complete(Unit)
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    } finally {
        // Wait until the callback has stopped using the caller-owned output stream.
        withContext(NonCancellable) { finished.await() }
    }
}

internal class HttpTransfer(private val client: OkHttpClient) {
    class Validation(val size: Long, val validator: String?, val onValidator: (String) -> Unit)

    suspend fun download(
        request: Request,
        destination: OutputStream,
        range: ByteRange?,
        validation: Validation? = null,
        progress: (TransferProgress) -> Unit,
    ) {
        val builder = request.newBuilder().header("Accept-Encoding", "identity")
        range?.let { builder.header("Range", "bytes=${it.start}-${it.endInclusive}") }
        validation?.validator?.let { builder.header("If-Range", it) }
        val call = client.newCall(builder.build())
        call.readResponse { response ->
            if (response.code in setOf(301, 302, 303, 307, 308, 330)) {
                throw DownloadRedirect(response.header("Location") ?: throw ProtocolFailure("Weiterleitungsziel fehlt"))
            }
            val validator = response.headers("ETag").singleOrNull()?.takeIf(::isStrongDownloadValidator)
            val encoding = response.headers("Content-Encoding").let { values ->
                values.isEmpty() || values.singleOrNull()?.equals("identity", true) == true
            }
            val requestedValidator = validation?.validator
            if (requestedValidator != null && response.code in setOf(200, 412, 416)) {
                throw DownloadResumeRejected()
            }
            val body = response.body ?: throw ProtocolFailure("Download ohne Inhalt")
            val total = if (range == null) {
                if (response.code != 200) throw ProtocolFailure("Download HTTP ${response.code}", response.code)
                body.contentLength().takeIf { it >= 0 }
            } else {
                val match = contentRange.matchEntire(response.headers("Content-Range").singleOrNull().orEmpty())
                val completeSize = match?.groupValues?.get(3)?.toLongOrNull()
                if (response.code != 206 || match == null ||
                    match.groupValues[1].toLongOrNull() != range.start ||
                    match.groupValues[2].toLongOrNull() != range.endInclusive ||
                    (match.groupValues[3] != "*" && (completeSize ?: 0) <= range.endInclusive) ||
                    (body.contentLength() >= 0 && body.contentLength() != range.length) ||
                    (requestedValidator != null && (validator != requestedValidator || completeSize != validation.size || !encoding))
                ) {
                    if (requestedValidator != null && response.code == 206) throw DownloadResumeRejected()
                    throw ProtocolFailure("Unerwartete Range-Antwort", response.code)
                }
                range.length
            }
            if (!encoding) {
                throw ProtocolFailure("Unerwartete Download-Kodierung")
            }
            if (validation != null && validator != null &&
                (range != null || total == null || total == validation.size)
            ) validation.onValidator(validator)
            val buffer = ByteArray(64 * 1024)
            val source = body.byteStream()
            var bytes = 0L
            var lastReported = 0L
            progress(TransferProgress(0, total))
            while (!call.isCanceled()) {
                val count = source.read(buffer)
                if (count < 0) break
                bytes += count
                if (total != null && bytes > total) throw ProtocolFailure("Download länger als angekündigt")
                if (call.isCanceled()) break
                destination.write(buffer, 0, count)
                if (bytes - lastReported >= 4L * 1024 * 1024) {
                    progress(TransferProgress(bytes, total))
                    lastReported = bytes
                }
            }
            if (call.isCanceled()) throw IOException("Download abgebrochen")
            if (total != null && bytes != total) throw ProtocolFailure("Download unvollständig")
            if (bytes != lastReported) progress(TransferProgress(bytes, total))
        }
    }

    private companion object {
        val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)")
    }
}

internal fun isStrongDownloadValidator(value: String): Boolean =
    value.length in 3..512 && value.first() == '"' && value.last() == '"' &&
        value.substring(1, value.lastIndex).all { it == '!' || it in '#'..'~' }

internal class DownloadRedirect(val location: String) : IOException()
