package com.gcloud.icloud

import java.io.OutputStream
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/** Fixed loopback endpoint for the MS0 HTTP fixture, reachable via adb reverse. */
class LocalTransferProbe {
    private val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(5, TimeUnit.SECONDS).build()
    private val transfer = HttpTransfer(client)

    suspend fun download(
        destination: OutputStream,
        range: ByteRange? = null,
        scenario: Scenario = Scenario.Large,
        progress: (TransferProgress) -> Unit = {},
    ) {
        val request = Request.Builder().url("http://127.0.0.1:8765/${scenario.path}").build()
        transfer.download(request, destination, range, progress = progress)
    }

    suspend fun downloadReference(destination: OutputStream, scenario: Scenario) {
        val request = Request.Builder().url("http://127.0.0.1:8765/${scenario.path}").build()
        client.newCall(request).readResponse { response ->
            val body = response.body ?: throw ProtocolFailure("Download ohne Inhalt")
            if (response.code != 200) throw ProtocolFailure("Download HTTP ${response.code}")
            val bytes = body.byteStream().copyTo(destination)
            if (bytes != body.contentLength()) throw ProtocolFailure("Download unvollständig")
        }
    }

    enum class Scenario(internal val path: String) {
        Large("large"),
        Medium("medium"),
        Small("small"),
        Interrupted("interrupted"),
        Stalled("stalled"),
    }
}
