package com.gcloud.icloud

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class AppleClientTest {
    @Test
    fun `SMS sign in then restore list range and require reauth`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore()
            val client = server.client(store)
            server.enqueueSignIn("""{"phoneNumberVerification":{"noTrustedDevices":true,"trustedPhoneNumber":{"id":7,"obfuscatedNumber":"••42"}}}""")
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(409).setHeader("X-Apple-Session-Token", "fake-token"))
            server.enqueue(MockResponse().setResponseCode(204).setHeader("X-Apple-TwoSV-Trust-Token", "fake-trust"))
            server.enqueue(server.account().setHeader("Set-Cookie", "session=mock-value; Path=/"))
            val password = "test-only".toCharArray()
            val challenge = assertIs<TwoFactorChallenge.Sms>(client.login("test@example.invalid", password))
            assertTrue(password.all { it == '\u0000' })
            assertEquals(listOf(TrustedPhone("7", "••42")), challenge.phones)
            client.requestCode("7")
            val code = "123456".toCharArray()
            assertEquals(SessionState.Restored("123"), client.verifyCode(code))
            assertTrue(code.all { it == '\u0000' })
            val requests = List(9) { requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(listOf(
                "/auth/authorize/signin", "/auth/federate", "/auth/signin/init", "/auth/signin/complete", "/auth",
                "/auth/verify/phone", "/auth/verify/phone/securitycode", "/auth/2sv/trust", "/setup/accountLogin",
            ), requests.map { it.requestUrl?.encodedPath })
            assertEquals("abc", requests[2].getHeader("scnt"))
            assertTrue(requests[3].body.readUtf8().contains("\"m1\""))
            assertEquals("PUT", requests[5].method)
            assertTrue(requests[5].body.readUtf8().contains("\"id\":7"))
            assertTrue(requests[8].body.readUtf8().contains("fake-trust"))
            assertFalse(store.blob.orEmpty().contains("fake-token"))
            assertFalse(store.blob.orEmpty().contains("123456"))

            val restarted = server.client(store)
            assertEquals("123", restarted.cachedAccountId())
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
            server.enqueue(server.account())
            assertEquals(SessionState.Restored("123"), restarted.restore())
            assertEquals("session=mock-value", server.takeRequest().getHeader("Cookie"))
            server.enqueue(MockResponse().setBody("""[{"status":"OK","items":[{"name":"Pages","type":"APP_CONTAINER","drivewsid":"folder"}]}]"""))
            assertEquals(listOf(DriveItem("folder", "Pages", 0, true, manageable = false)), restarted.listRoot())
            assertTrue(server.takeRequest().body.readUtf8().contains(ROOT_ID))
            server.enqueue(MockResponse().setBody("""[{"status":"OK","items":[]}]"""))
            assertTrue(restarted.listFolder("folder").isEmpty())
            assertTrue(server.takeRequest().body.readUtf8().contains("folder"))
            assertEquals("123", restarted.cachedAccountId())
            server.enqueue(MockResponse().setBody("""{"data_token":{"url":"${server.url("/asset")}"}}"""))
            server.enqueue(MockResponse().setResponseCode(330).setHeader("Location", "/data"))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4294967296-4294967298/4294967300").setBody("abc"))
            val progress = mutableListOf<TransferProgress>()
            val output = ByteArrayOutputStream()
            restarted.download("FILE::com.apple.Pages::file", output, ByteRange(4294967296, 4294967298), progress::add)
            assertEquals("abc", output.toString())
            assertEquals(listOf(TransferProgress(0, 3), TransferProgress(3, 3)), progress)
            val link = server.takeRequest()
            assertEquals("/docs/ws/com.apple.Pages/download/by_id", link.requestUrl?.encodedPath)
            assertEquals("file", link.requestUrl?.queryParameter("document_id"))
            repeat(2) {
                val contentRequest = server.takeRequest()
                assertNull(contentRequest.getHeader("Cookie"))
                assertEquals("bytes=4294967296-4294967298", contentRequest.getHeader("Range"))
            }

            server.enqueue(MockResponse().setResponseCode(421))
            assertFailsWith<ReauthenticationRequired> { restarted.listRoot() }
            assertEquals(SessionState.ReauthenticationRequired, restarted.restore())
            assertFalse(store.blob.orEmpty().contains("mock-value"))
            assertNull(restarted.cachedAccountId())
            assertEquals("123", restarted.offlineAccountId())
            assertEquals(SessionState.ReauthenticationRequired, server.client(store).restore())
            restarted.logout()
            assertNull(restarted.offlineAccountId())
            assertNull(store.blob)
        }
    }

    @Test
    fun `device code and ADP-required drive are distinguished`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.client(MemoryStore())
            server.enqueueSignIn("""{"noTrustedDevices":false}""")
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204).setHeader("X-Apple-Session-Token", "fake-token"))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(server.account(needsPcs = true))
            assertIs<TwoFactorChallenge.Device>(client.login("test@example.invalid", "test-only".toCharArray()))
            client.requestCode()
            assertIs<SessionState.Restored>(client.verifyCode("123456".toCharArray()))
            assertFailsWith<WebAccessRequired> { client.listRoot() }
            val requests = List(9) { requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(listOf("PUT", "POST"), requests.subList(5, 7).map { it.method })
            assertTrue(requests.subList(5, 7).all { it.path == "/auth/verify/trusteddevice/securitycode" })
        }
    }

    @Test
    fun `invalid device code retains status and leaves the challenge available`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.client(MemoryStore())
            server.enqueueSignIn("""{"noTrustedDevices":false}""")
            server.enqueue(MockResponse().setResponseCode(204))
            client.login("test@example.invalid", "synthetic".toCharArray())
            client.requestCode()
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"serviceErrors":[{"code":"-21669"}]}"""))
            val failure = assertFailsWith<ProtocolFailure> { client.verifyCode("123456".toCharArray()) }
            assertEquals(400, failure.httpStatus)
            assertTrue(failure.message.orEmpty().contains("Bestätigungscode ist ungültig"))
            server.enqueue(MockResponse().setResponseCode(204).setHeader("X-Apple-Session-Token", "fixture"))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(server.account())
            assertIs<SessionState.Restored>(client.verifyCode("123457".toCharArray()))
        }
    }

    @Test
    fun `range mismatch and broken body fail and cancellation closes the HTTP call`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            val download = HttpTransfer(client)
            val request = Request.Builder().url(server.url("/fixture")).build()
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 8-9/30").setBody("ab"))
            assertFailsWith<ProtocolFailure> { download.download(request, ByteArrayOutputStream(), ByteRange(7, 8)) {} }
            server.enqueue(MockResponse().setBody("x".repeat(4096)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            assertFailsWith<IOException> { download.download(request, ByteArrayOutputStream(), null) {} }
            server.enqueue(MockResponse().setBody("test").setBodyDelay(2, TimeUnit.SECONDS))
            val started = CompletableDeferred<Unit>()
            val job = launch {
                download.download(request, ByteArrayOutputStream(), null) { started.complete(Unit) }
            }
            withTimeout(3_000) {
                started.await()
                job.cancelAndJoin()
            }
            assertTrue(job.isCancelled)
        }
    }

    @Test
    fun `resume validates the CDN representation and the drive revision`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val item = DriveItem("FILE::com.apple.CloudDocs::doc", "test", 6, false, revision = "drive-rev")
            val validator = "\"content-v1\""
            fun link() = MockResponse().setBody("""{"data_token":{"url":"${server.url("/asset")}"}}""")
            fun listing(revision: String = "drive-rev") = MockResponse().setBody(
                """[{"status":"OK","items":[{"name":"test","type":"FILE","drivewsid":"${item.id}","size":6,"etag":"$revision"}]}]""",
            )
            server.enqueue(link())
            server.enqueue(MockResponse().setHeader("ETag", validator).setBody("abcdef")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val assembled = ByteArrayOutputStream()
            var savedValidator: String? = null
            assertFailsWith<IOException> {
                client.downloadResumable(item, ROOT_ID, assembled, null, { savedValidator = it }) {}
            }
            assertEquals(validator, savedValidator)
            assertEquals("abc", assembled.toString())
            repeat(2) { server.takeRequest() }

            val resume = DownloadResume(3, validator)
            server.enqueue(listing())
            server.enqueue(link())
            server.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", validator)
                .setHeader("Content-Range", "bytes 3-5/6").setBody("def"))
            server.enqueue(listing())
            client.downloadResumable(item, ROOT_ID, assembled, resume, {}) {}
            assertEquals("abcdef", assembled.toString())
            val requests = List(4) { server.takeRequest() }
            assertEquals(listOf("/drive/retrieveItemDetailsInFolders",
                "/docs/ws/com.apple.CloudDocs/download/by_id", "/asset",
                "/drive/retrieveItemDetailsInFolders"), requests.map { it.requestUrl?.encodedPath })
            assertEquals("bytes=3-5", requests[2].getHeader("Range"))
            assertEquals(validator, requests[2].getHeader("If-Range"))

            server.enqueue(listing())
            server.enqueue(link())
            server.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", validator)
                .setHeader("Content-Range", "bytes 3-5/6").setBody("def"))
            server.enqueue(listing("changed"))
            assertFailsWith<DriveConflict> {
                client.downloadResumable(item, ROOT_ID, ByteArrayOutputStream(), resume, {}) {}
            }

            server.enqueue(listing("changed"))
            val untouched = ByteArrayOutputStream()
            assertFailsWith<DriveConflict> {
                client.downloadResumable(item, ROOT_ID, untouched, resume, {}) {}
            }
            assertEquals(0, untouched.size())
        }
    }

    @Test
    fun `unconfirmed range never writes to the existing download`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val transfer = HttpTransfer(OkHttpClient())
            val request = Request.Builder().url(server.url("/asset")).build()
            val validator = "\"content-v1\""
            fun partial(range: String, etag: String) = MockResponse().setResponseCode(206)
                .setHeader("Content-Range", range).setHeader("ETag", etag).setBody("def")
            for (response in listOf(
                MockResponse().setBody("abcdef"),
                MockResponse().setResponseCode(416),
                partial("bytes 3-5/6", "\"different\""),
                partial("bytes 3-5/6", "W/$validator"),
                partial("bytes 3-5/7", validator),
                partial("bytes 2-4/6", validator),
            )) {
                server.enqueue(response)
                val destination = ByteArrayOutputStream()
                assertFailsWith<DownloadResumeRejected> {
                    transfer.download(request, destination, ByteRange(3, 5),
                        HttpTransfer.Validation(6, validator) { error("Range is unconfirmed") }) {}
                }
                assertEquals(0, destination.size())
            }
            server.enqueue(MockResponse().setHeader("ETag", "W/$validator").setBody("abcdef"))
            transfer.download(request, ByteArrayOutputStream(), null,
                HttpTransfer.Validation(6, null) { error("Weak validator is not resumable") }) {}
        }
    }

    @Test
    fun `restore checks a stored cookie and maps HTTP 401 to reauthentication`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore().apply {
                blob = """{"version":1,"cookies":["https://localhost\nsession=expired; path=/"]}"""
            }
            assertNull(server.client(store).cachedAccountId())
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(SessionState.ReauthenticationRequired, server.client(store).restore())
            assertEquals("/setup/validate", server.takeRequest().requestUrl?.encodedPath)
            assertFalse(store.blob.orEmpty().contains("expired"))
        }
    }

    @Test
    fun `full download streams verified bytes and rejects an untrusted target`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore().apply { blob = """{"version":1,"cookies":[]}""" }
            val client = server.client(store)
            server.enqueue(server.account())
            assertIs<SessionState.Restored>(client.restore())
            server.enqueue(MockResponse().setBody("""{"data_token":{"url":"${server.url("/asset")}"}}"""))
            server.enqueue(MockResponse().setBody("fixture"))
            val output = ByteArrayOutputStream()
            client.download("FILE::com.apple.CloudDocs::mock-id", output)
            assertEquals("fixture", output.toString())
            assertEquals(3, server.requestCount)
            server.enqueue(MockResponse().setBody("""{"data_token":{"url":"http://192.0.2.1/asset"}}"""))
            assertFailsWith<ProtocolFailure> { client.download("other", ByteArrayOutputStream()) }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun `retry checks ADP access again and preserves optional file dates`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore().apply { blob = """{"version":1,"cookies":[]}""" }
            val client = server.client(store)
            server.enqueue(server.account(needsPcs = true))
            assertIs<SessionState.Restored>(client.restore())
            assertFailsWith<WebAccessRequired> { client.listRoot() }

            server.enqueue(server.account())
            assertIs<SessionState.Restored>(client.restore())
            server.enqueue(MockResponse().setBody("""
                [{"status":"OK","items":[
                    {"name":"Files","type":"FOLDER","drivewsid":"folder","dateModified":null},
                    {"name":"note","extension":"txt","type":"FILE","drivewsid":"file","size":9,
                    "dateModified":"2026-12-03T08:30:01Z"}
                ]}]
            """.trimIndent()))
            assertEquals(
                listOf(
                    DriveItem("folder", "Files", 0, true),
                    DriveItem("file", "note.txt", 9, false, Instant.parse("2026-12-03T08:30:01Z")),
                ),
                client.listRoot(),
            )
        }
    }

    private fun MockWebServer.account(needsPcs: Boolean = false) = MockResponse().setBody(
        """{"dsInfo":{"dsid":"123"},"webservices":{"drivews":{"url":"${url("/drive")}","pcsRequired":$needsPcs},"docws":{"url":"${url("/docs")}"}}}""",
    )

    private fun MockWebServer.enqueueSignIn(state: String) {
        enqueue(MockResponse().setHeader("scnt", "abc"))
        enqueue(MockResponse())
        enqueue(MockResponse().setBody("""{"iteration":100,"salt":"dGVzdA==","protocol":"s2k","b":"Ag==","c":"mock"}"""))
        enqueue(MockResponse().setResponseCode(409))
        enqueue(MockResponse().setBody(state))
    }

    @Test
    fun `503 after cancelling two factor sign in identifies the phase and does not replay login POST`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.client(MemoryStore())
            server.enqueueSignIn("""{"noTrustedDevices":false}""")
            assertIs<TwoFactorChallenge.Device>(client.login("test@example.invalid", "synthetic".toCharArray()))
            repeat(5) { assertTrue(server.takeRequest(1, TimeUnit.SECONDS) != null) }
            client.logout()
            server.enqueue(MockResponse())
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))

            val failure = assertFailsWith<ServiceUnavailable> {
                client.login("test@example.invalid", "synthetic".toCharArray())
            }
            assertEquals("Anmeldung vorbereiten", failure.phase)
            assertEquals("/auth/authorize/signin", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/auth/federate", server.takeRequest().requestUrl?.encodedPath)
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `trash verification reads the trash and matches exact item identity`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val item = """{"drivewsid":"FILE::com.apple.CloudDocs::original","type":"FILE","name":"Datei","size":12}"""
            server.enqueue(folderReply(item))
            assertFalse(client.isInTrash("FILE::com.apple.CloudDocs::different"))
            assertTrue(server.takeRequest().body.readUtf8().contains("FOLDER::com.apple.CloudDocs::TRASH_ROOT"))
            server.enqueue(folderReply(item))
            assertTrue(client.isInTrash("FILE::com.apple.CloudDocs::original"))
        }
    }

    @Test
    fun `uncertain create is checked by listing without a second create`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val folder = """{"drivewsid":"FOLDER::com.apple.CloudDocs::new","type":"FOLDER","name":"Übung"}"""
            server.enqueue(folderReply())
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(folderReply(folder))

            assertEquals(FolderCreation.VisibleAfterUnconfirmedResponse, client.createFolder(ROOT_ID, "Übung"))
            assertEquals(listOf("/drive/retrieveItemDetailsInFolders", "/drive/createFolders", "/drive/retrieveItemDetailsInFolders"),
                List(3) { server.takeRequest().requestUrl?.encodedPath })
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))

            server.enqueue(folderReply())
            server.enqueue(MockResponse().setBody("""{"folders":[{}]}"""))
            server.enqueue(folderReply(folder.replace("\"FOLDER\",\"name\"", "\"FILE\",\"name\"")))
            assertFailsWith<UnconfirmedChange> { client.createFolder(ROOT_ID, "Übung") }
            repeat(3) { assertTrue(server.takeRequest(1, TimeUnit.SECONDS) != null) }
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `file mutations use selected revisions and refuse stale writes`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val id = "FILE::com.apple.CloudDocs::test"
            val folder = "FOLDER::com.apple.CloudDocs::destination"
            val directory = """{"drivewsid":"$folder","type":"FOLDER","name":"Ziel","etag":"folder-rev"}"""
            val file = """{"drivewsid":"$id","type":"FILE","name":"Muster","extension":"txt","etag":"r1"}"""
            val item = DriveItem(id, "Muster.txt", -1, false, revision = "r1")
            server.enqueue(folderReply())
            server.enqueue(MockResponse().setBody("""{"folders":[{"status":"OK"}]}"""))
            assertEquals(FolderCreation.Confirmed, client.createFolder(ROOT_ID, "Übung"))
            server.takeRequest()
            val create = server.takeRequest()
            assertEquals("/drive/createFolders", create.requestUrl?.encodedPath)
            assertTrue(create.body.readUtf8().contains("Übung"))

            server.enqueue(folderReply(file))
            server.enqueue(MockResponse().setBody("""{"items":[{"status":"OK"}]}"""))
            client.rename(ROOT_ID, item, "Datei ü.txt")
            server.takeRequest()
            val rename = server.takeRequest()
            assertEquals("/drive/renameItems", rename.requestUrl?.encodedPath)
            assertTrue(rename.body.readUtf8().contains("Datei ü.txt"))

            server.enqueue(folderReply(file))
            server.enqueue(folderReply(directory))
            server.enqueue(folderReply())
            server.enqueue(MockResponse().setBody("""{"items":[{"status":"OK"}]}"""))
            client.move(ROOT_ID, item, listOf(ROOT_ID, folder))
            repeat(3) { server.takeRequest() }
            val move = server.takeRequest()
            assertEquals("/drive/moveItems", move.requestUrl?.encodedPath)
            assertTrue(move.body.readUtf8().contains(folder))

            server.enqueue(folderReply(file.replace("r1", "r2")))
            assertFailsWith<DriveConflict> { client.trash(ROOT_ID, item) }
            assertEquals("/drive/retrieveItemDetailsInFolders", server.takeRequest().requestUrl?.encodedPath)
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))

            server.enqueue(folderReply(file))
            server.enqueue(MockResponse().setBody("""{"items":[{"status":"OK"}]}"""))
            client.trash(ROOT_ID, item)
            server.takeRequest()
            val trash = server.takeRequest()
            assertEquals("/drive/moveItemsToTrash", trash.requestUrl?.encodedPath)
            assertTrue(trash.body.readUtf8().contains("r1"))
        }
    }

    @Test
    fun `single large folder response preserves all known ids`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val expected = List(12_000) { "FILE::com.apple.CloudDocs::entry-$it" }
            server.enqueue(folderReply(expected.joinToString(",") { id ->
                """{"drivewsid":"$id","type":"FILE","name":"Datei","size":1}"""
            }))
            assertEquals(expected, client.listRoot().map(DriveItem::id))
            assertEquals("/drive/retrieveItemDetailsInFolders", server.takeRequest().requestUrl?.encodedPath)
        }
    }

    @Test
    fun `upload commits fresh document only and does not retry unknown outcome`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val file = kotlin.io.path.createTempFile().toFile()
            try {
                file.writeText("abc")
                server.enqueue(folderReply())
                server.enqueue(MockResponse().setBody("""[{"url":"${server.url("/upload-target")}","document_id":"new-doc"}]"""))
                server.enqueue(MockResponse().setBody("""{"singleFile":{"receipt":"receipt","size":3,"fileChecksum":"checksum"}}"""))
                server.enqueue(folderReply())
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                var reserved: String? = null
                assertFailsWith<UnconfirmedChange> {
                    client.uploadNew(ROOT_ID, "Import.txt", file, "text/plain", beforeCommit = { reserved = it }) {}
                }
                assertEquals("FILE::com.apple.CloudDocs::new-doc", reserved)
                server.takeRequest()
                assertEquals("/docs/ws/com.apple.CloudDocs/upload/web", server.takeRequest().requestUrl?.encodedPath)
                val transfer = server.takeRequest()
                assertEquals("abc", transfer.body.readUtf8())
                assertNull(transfer.getHeader("Cookie"))
                server.takeRequest()
                val commit = server.takeRequest()
                assertEquals("/docs/ws/com.apple.CloudDocs/update/documents", commit.requestUrl?.encodedPath)
                val payload = com.google.gson.JsonParser.parseString(commit.body.readUtf8()).asJsonObject
                assertEquals("new-doc", payload.get("document_id").asString)
                assertEquals("add_file", payload.get("command").asString)
                assertFalse(payload.get("allow_conflict").asBoolean)
                assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `upload permits listing during CDN transfer and cannot commit after logout`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val source = kotlin.io.path.createTempFile().toFile()
            try {
                server.enqueue(folderReply())
                server.enqueue(MockResponse().setBody("""[{"url":"${server.url("/upload-target")}","document_id":"new-doc"}]"""))
                server.enqueue(MockResponse().setBody("""{"singleFile":{"receipt":"receipt","size":0}}""")
                    .setBodyDelay(2_500, TimeUnit.MILLISECONDS))
                server.enqueue(folderReply("""{"drivewsid":"folder","type":"FOLDER","name":"Parallel"}"""))
                val upload = async(Dispatchers.IO) {
                    assertFailsWith<ReauthenticationRequired> {
                        client.uploadNew(ROOT_ID, "Import.txt", source, null) {}
                    }
                }
                repeat(3) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
                assertEquals("Parallel", withTimeout(1_500) { client.listRoot().single().name })
                client.logout()
                withTimeout(5_000) { upload.await() }
                assertEquals("/drive/retrieveItemDetailsInFolders", server.takeRequest().requestUrl?.encodedPath)
                assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
            } finally {
                source.delete()
            }
        }
    }

    @Test
    fun `restore from trash sends the checked id and revision`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val id = "FILE::com.apple.CloudDocs::deleted"
            val listing = folderReply("""{"drivewsid":"$id","type":"FILE","etag":"trash-rev","name":"Datei","size":1}""")
            server.enqueue(listing)
            val item = client.listTrash().single()
            server.takeRequest()
            server.enqueue(listing)
            server.enqueue(MockResponse().setBody("""{"items":[{"status":"OK"}]}"""))
            client.restoreFromTrash(item)
            server.takeRequest()
            val restore = server.takeRequest()
            assertEquals("/drive/putBackItemsFromTrash", restore.requestUrl?.encodedPath)
            val body = restore.body.readUtf8()
            assertTrue(body.contains(id))
            assertTrue(body.contains("trash-rev"))
        }
    }

    @Test
    fun `drive access requests PCS only on demand and requires matching service cookie`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore().apply { blob = """{"version":1,"cookies":[]}""" }
            val client = server.client(store)
            server.enqueue(server.account(needsPcs = true))
            server.enqueue(MockResponse().setBody("""{"status":"success"}"""))
            assertFailsWith<WebAccessRequired> { client.requestDriveAccess() }
            assertEquals("/setup/validate", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/setup/requestPCS", server.takeRequest().requestUrl?.encodedPath)

            server.enqueue(server.account(needsPcs = true))
            server.enqueue(MockResponse().setBody("""{"status":"success"}""")
                .setHeader("Set-Cookie", "X-APPLE-WEBAUTH-PCS-Documents=fixture; Path=/"))
            assertIs<SessionState.Restored>(client.requestDriveAccess())
            server.takeRequest()
            val request = server.takeRequest()
            assertEquals("/setup/requestPCS", request.requestUrl?.encodedPath)
            assertTrue(request.body.readUtf8().contains("iclouddrive"))
            server.enqueue(folderReply())
            assertTrue(client.listRoot().isEmpty())
            assertEquals("/drive/retrieveItemDetailsInFolders", server.takeRequest().requestUrl?.encodedPath)
        }
    }

    @Test
    fun `upload preserves a destination that appears before commit`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val file = kotlin.io.path.createTempFile().toFile()
            try {
                server.enqueue(folderReply())
                server.enqueue(MockResponse().setBody("""[{"url":"${server.url("/upload-target")}","document_id":"new-doc"}]"""))
                server.enqueue(MockResponse().setBody("""{"singleFile":{"receipt":"receipt","size":0}}"""))
                server.enqueue(folderReply("""{"drivewsid":"existing","type":"FILE","name":"übung","extension":"txt"}"""))
                assertFailsWith<DriveConflict> { client.uploadNew(ROOT_ID, "Übung.txt", file, null) {} }
                repeat(4) { server.takeRequest() }
                assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `document lookup follows its remote ID and never substitutes another file`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val id = "FILE::com.apple.CloudDocs::fixed"
            val item = """[{"status":"OK","drivewsid":"$id","type":"FILE","name":"Neu","extension":"txt","etag":"rev2"}]"""
            server.enqueue(MockResponse().setBody(item))
            val current = client.findItem(id)
            assertEquals(id, current?.id)
            assertEquals("Neu.txt", current?.name)
            assertEquals("rev2", current?.revision)
            val requested = server.takeRequest()
            assertEquals("/drive/retrieveItemDetails", requested.requestUrl?.encodedPath)
            assertTrue(requested.body.readUtf8().contains(id))

            server.enqueue(MockResponse().setBody(item.replace("::fixed", "::other")))
            assertNull(client.findItem(id))
            server.enqueue(MockResponse().setBody("""[{"status":"ID_NOT_FOUND"}]"""))
            assertNull(client.findItem(id))
        }
    }

    @Test
    fun `lookup with parent uses complete folder metadata before falling back to exact ID`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val id = "FILE::com.apple.CloudDocs::fixed"
            val parent = "FOLDER::com.apple.CloudDocs::photos"
            val item = """{"drivewsid":"$id","type":"FILE","name":"Bild","extension":"jpg","etag":"rev2","size":1928264}"""

            server.enqueue(folderReply(item))
            val fromFolder = client.findItemInParent(id, parent)
            assertEquals(1928264L, fromFolder?.size)
            assertEquals("rev2", fromFolder?.revision)
            val listing = server.takeRequest()
            assertEquals("/drive/retrieveItemDetailsInFolders", listing.requestUrl?.encodedPath)
            assertTrue(listing.body.readUtf8().contains(parent))
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))

            server.enqueue(folderReply(item.replace("::fixed", "::other")))
            server.enqueue(MockResponse().setBody("[$item]"))
            assertEquals(id, client.findItemInParent(id, parent)?.id)
            assertEquals("/drive/retrieveItemDetailsInFolders", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/drive/retrieveItemDetails", server.takeRequest().requestUrl?.encodedPath)
        }
    }

    private fun folderReply(items: String = "") = MockResponse().setBody("""[{"status":"OK","items":[$items]}]""")

    @Test
    fun `path lookup uses the docs service and keeps HTTP status available`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val client = server.signedInClient()
            val path = "gCloudTest/Foto ü.jpg"
            val item = """[{"drivewsid":"FILE::com.apple.CloudDocs::fixed","type":"FILE","name":"Foto ü","extension":"jpg","etag":"rev2","size":"42"}]"""
            server.enqueue(MockResponse().setBody(item))

            val found = client.findItemAtPath(path)
            assertEquals("FILE::com.apple.CloudDocs::fixed", found?.id)
            assertEquals("rev2", found?.revision)
            val request = server.takeRequest()
            assertEquals("/docs/ws/com.apple.CloudDocs/list/lookup_by_path", request.requestUrl?.encodedPath)
            assertEquals("true", request.requestUrl?.queryParameter("unified_format"))
            assertEquals("POST", request.method)
            assertEquals("\"$path\"", request.body.readUtf8())

            server.enqueue(MockResponse().setResponseCode(404))
            assertNull(client.findItemAtPath(path))
            server.enqueue(MockResponse().setResponseCode(400))
            assertEquals(400, assertFailsWith<ProtocolFailure> { client.findItemAtPath(path) }.httpStatus)
        }
    }

    private suspend fun MockWebServer.signedInClient(): AppleClient {
        val store = MemoryStore().apply { blob = """{"version":1,"cookies":[]}""" }
        enqueue(account().setHeader("Set-Cookie", "session=mock-value; Path=/"))
        return client(store).also {
            assertIs<SessionState.Restored>(it.restore())
            takeRequest()
        }
    }

    private fun MockWebServer.client(store: MemoryStore) =
        AppleClient(store, AppleClient.Endpoints(url("/auth"), url("/setup"), true),
            OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build())

    private class MemoryStore : SessionStore {
        var blob: String? = null
        override fun load() = blob
        override fun save(session: String) { blob = session }
        override fun clear() { blob = null }
    }
}
