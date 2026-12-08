package com.gcloud.icloud

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody
import okio.BufferedSink

/** Stores a versioned opaque session blob in private, encrypted storage. */
interface SessionStore {
    fun load(): String?
    fun save(session: String)
    fun clear()
}

class AppleClient internal constructor(
    private val store: SessionStore,
    private val endpoints: Endpoints,
    transport: OkHttpClient,
) : AccountSession, DriveGateway {
    constructor(store: SessionStore) : this(store, Endpoints.production, defaultTransport())

    private data class Services(val accountId: String, val drive: HttpUrl, val docs: HttpUrl, val needsPcs: Boolean)
    private class Pending(val challenge: TwoFactorChallenge, var selectedPhone: String? = null, var sent: Boolean = false)
    private class Reply(val status: Int, val headers: Headers, val body: String) {
        fun json(): JsonElement = try {
            gson.fromJson(body, JsonElement::class.java) ?: throw ProtocolFailure("Leere Apple-Antwort")
        } catch (_: com.google.gson.JsonParseException) {
            throw ProtocolFailure("Ungültige Apple-Antwort")
        }
    }

    private val mutex = Mutex()
    private val cookies = SessionCookies()
    private val api = transport.newBuilder().cookieJar(cookies).build()
    private val contentClient = transport.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(0, TimeUnit.MILLISECONDS).build()
    private val transfer = HttpTransfer(contentClient)
    private val authHeaders = mutableMapOf<String, String>()
    private var frame = ""
    private var pending: Pending? = null
    private var services: Services? = null
    private var reauth = false

    override suspend fun login(username: String, password: CharArray): TwoFactorChallenge? = try {
        mutex.withLock {
            require(username.isNotBlank() && password.isNotEmpty())
            reset()
            frame = "auth-${UUID.randomUUID()}"
            val initPage = mapOf(
                "frame_id" to frame, "iframeId" to frame, "state" to frame, "language" to "en_US",
                "skVersion" to "7", "client_id" to CLIENT_ID, "redirect_uri" to ORIGIN,
                "response_type" to "code", "response_mode" to "web_message", "authVersion" to "latest",
            )
            auth("/authorize/signin", query = initPage, parseBody = false).requireSuccess()
            val remember = mapOf("isRememberMeEnabled" to "true")
            auth("/federate", "POST", mapOf("accountName" to username, "rememberMe" to true),
                remember, parseBody = false).requireSuccess()
            val srp = AppleSrp()
            val challenge = auth("/signin/init", "POST", mapOf(
                "a" to encode(srp.publicValue), "accountName" to username, "protocols" to listOf("s2k", "s2k_fo"),
            )).objectBody()
            val salt = decode(challenge.string("salt"))
            val rounds = challenge.number("iteration")
            if (rounds !in 1..1_000_000) throw ProtocolFailure("Unerwartete SRP-Iterationszahl")
            val key = try {
                AppleSrp.deriveKey(password, salt, rounds.toInt(), challenge.string("protocol"))
            } finally {
                password.fill('\u0000')
            }
            val proof = try {
                srp.prove(username, key, salt, decode(challenge.string("b")))
            } finally {
                key.fill(0)
            }
            val complete = auth("/signin/complete", "POST", mapOf(
                "accountName" to username, "m1" to encode(proof.m1), "m2" to encode(proof.m2),
                "c" to challenge.string("c"), "rememberMe" to true, "trustTokens" to emptyList<String>(),
            ), remember, parseBody = false)
            when (complete.status) {
                200 -> {
                    accountLogin()
                    null
                }
                409 -> authState().also { pending = Pending(it) }
                403 -> throw ProtocolFailure("Apple hat die Anmeldung abgelehnt. Prüfe deinen Apple Account und das Passwort.", complete.status, FailureReason.SignInRejected)
                412 -> throw ProtocolFailure("Dieses Konto erfordert eine Bestätigung bei Apple.", complete.status, FailureReason.AccountConfirmation)
                else -> throw ProtocolFailure("Apple hat die Anmeldung nicht abgeschlossen.", complete.status)
            }
        }
    } finally {
        password.fill('\u0000')
    }

    override suspend fun requestCode(phoneNumberId: String?) = mutex.withLock {
        val current = pending ?: error("Keine 2FA ausstehend")
        val challenge = current.challenge
        if (phoneNumberId == null) {
            require(challenge is TwoFactorChallenge.Device)
            auth("/verify/trusteddevice/securitycode", "PUT", parseBody = false).requireSuccess()
        } else {
            val phones = when (challenge) {
                is TwoFactorChallenge.Device -> challenge.phones
                is TwoFactorChallenge.Sms -> challenge.phones
            }
            require(phones.any { it.id == phoneNumberId })
            auth("/verify/phone", "PUT", phonePayload(phoneNumberId), parseBody = false).requireSuccess()
        }
        current.selectedPhone = phoneNumberId
        current.sent = true
    }

    override suspend fun verifyCode(code: CharArray): SessionState = try {
        mutex.withLock {
            val current = pending ?: error("Keine 2FA ausstehend")
            check(current.sent)
            require(code.size == 6 && code.all { it in '0'..'9' })
            val phone = current.selectedPhone
            val path = if (phone == null) "/verify/trusteddevice/securitycode" else "/verify/phone/securitycode"
            val payload = mutableMapOf<String, Any>("securityCode" to mapOf("code" to String(code)))
            if (phone != null) payload.putAll(phonePayload(phone))
            val reply = auth(path, "POST", payload)
            if (reply.status != 409 || reply.headers[SESSION_TOKEN].isNullOrBlank()) {
                if (reply.status == 400 && reply.hasServiceError("-21669")) {
                    throw ProtocolFailure("Der Bestätigungscode ist ungültig. Prüfe den Code oder fordere einen neuen an.", reply.status, FailureReason.InvalidCode)
                }
                reply.requireSuccess()
            }
            auth("/2sv/trust", parseBody = false).requireSuccess()
            accountLogin()
            pending = null
            SessionState.Restored(requireNotNull(services).accountId)
        }
    } finally {
        code.fill('\u0000')
    }

    override fun cachedAccountId(): String? = storedAccount(allowExpired = false)

    override fun offlineAccountId(): String? = storedAccount(allowExpired = true)

    private fun storedAccount(allowExpired: Boolean): String? = store.load()?.let(::parseSession)?.let { blob ->
        blob.optionalString("accountId").takeIf {
            blob.optionalString("version") == "1" && (allowExpired || blob.optionalString("reauth") != "true") &&
                it.isNotBlank() && it != "icloud"
        }
    }

    override suspend fun restore(): SessionState = mutex.withLock {
        services?.takeUnless { it.needsPcs }?.let { return@withLock SessionState.Restored(it.accountId) }
        val saved = store.load() ?: return@withLock if (reauth) SessionState.ReauthenticationRequired else SessionState.SignedOut
        val blob = parseSession(saved)
        if (blob?.optionalString("version") != "1") {
            expire()
            return@withLock SessionState.ReauthenticationRequired
        }
        if (blob.optionalString("reauth") == "true") {
            reauth = true
            return@withLock SessionState.ReauthenticationRequired
        }
        val serializedCookies = blob.get("cookies")?.takeIf { it.isJsonArray }?.asJsonArray
        if (serializedCookies == null || serializedCookies.any { !it.isJsonPrimitive || !it.asJsonPrimitive.isString }) {
            expire()
            return@withLock SessionState.ReauthenticationRequired
        }
        cookies.restore(serializedCookies.map { it.asString })
        try {
            acceptServices(request(endpoints.setup, "/validate", "POST").objectBody())
            SessionState.Restored(requireNotNull(services).accountId)
        } catch (_: ReauthenticationRequired) {
            expire()
            SessionState.ReauthenticationRequired
        }
    }

    override suspend fun requestDriveAccess(): SessionState {
        val session = restore()
        if (session !is SessionState.Restored) return session
        return mutex.withLock {
            val current = services?.takeIf { it.accountId == session.accountId }
                ?: throw ReauthenticationRequired()
            if (current.needsPcs) {
                val response = driveRequest(endpoints.setup, "/requestPCS", "POST",
                    mapOf("appName" to "iclouddrive", "derivedFromUserAction" to true)).objectBody()
                if (response.optionalString("status") != "success" ||
                    cookies.loadForRequest(current.drive).none { it.name == PCS_DOCUMENTS }
                ) throw WebAccessRequired()
                services = current.copy(needsPcs = false)
            }
            session
        }
    }

    override suspend fun logout() = mutex.withLock { reset() }

    override suspend fun listFolder(folderId: String): List<DriveItem> = mutex.withLock { children(folderId) }

    private suspend fun children(folderId: String): List<DriveItem> {
        val service = ready()
        val reply = driveRequest(service.drive, "/retrieveItemDetailsInFolders", "POST", listOf(mapOf(
            "drivewsid" to folderId, "partialData" to false, "includeHierarchy" to false,
        )))
        val folders = reply.json().takeIf { it.isJsonArray }?.asJsonArray
            ?: throw ProtocolFailure("Ordnerantwort ist keine Liste")
        val folder = folders.singleOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw ProtocolFailure("Ordner fehlt in der Apple-Antwort")
        val status = folder.optionalString("status")
        if (status.isNotEmpty() && status != "OK") throw ProtocolFailure("Apple konnte den Ordner nicht lesen.")
        val items = folder.getAsJsonArray("items") ?: return emptyList()
        return items.map { it.asJsonObject.toDriveItem() }
    }

    override suspend fun findItem(itemId: String): DriveItem? = mutex.withLock {
        val service = ready()
        val reply = driveRequest(service.drive, "/retrieveItemDetails", "POST", listOf(mapOf(
            "items" to listOf(mapOf("drivewsid" to itemId, "partialData" to false, "includeHierarchy" to false)),
        )))
        reply.itemDetails()?.takeIf { it.id == itemId }
    }

    override suspend fun findItemAtPath(path: String): DriveItem? = mutex.withLock {
        val reply = try {
            driveRequest(ready().docs, "/ws/$CLOUD_DOCS/list/lookup_by_path", "POST",
                data = path, query = mapOf("unified_format" to "true"))
        } catch (failure: ProtocolFailure) {
            if (failure.httpStatus == 404) return@withLock null
            throw failure
        }
        reply.itemDetails()
    }

    private fun Reply.itemDetails(): DriveItem? {
        val results = json().takeIf { it.isJsonArray }?.asJsonArray
            ?: throw ProtocolFailure("Unerwartete Apple-Dokumentantwort")
        if (results.size() == 0) return null
        val result = results.singleObject()
        return when (result.optionalString("status")) {
            "NOT_FOUND", "ID_NOT_FOUND", "ITEM_NOT_FOUND" -> null
            "", "OK" -> result.toDriveItem()
            else -> throw ProtocolFailure("Apple konnte das Dokument nicht lesen.")
        }
    }

    private fun JsonObject.toDriveItem(): DriveItem {
        val name = string("name")
        val extension = optionalString("extension")
        val type = string("type")
        val id = string("drivewsid")
        val directory = type in setOf("FOLDER", "APP_CONTAINER", "APP_LIBRARY")
        return DriveItem(
            id, if (extension.isBlank()) name else "$name.$extension",
            if (directory) 0 else optionalString("size").toLongOrNull() ?: -1,
            directory,
            try {
                Instant.parse(optionalString("dateModified"))
            } catch (_: DateTimeParseException) {
                null
            },
            optionalString("etag").ifBlank { null },
            type in setOf("FILE", "FOLDER") && id.split("::").getOrNull(1).let { it == null || it == CLOUD_DOCS },
        )
    }

    override suspend fun createFolder(parentId: String, name: String) = mutex.withLock {
        requireDriveName(name)
        folderDocument(parentId)
        children(parentId).requireAvailableName(name)
        try {
            mutate("/createFolders", mapOf(
                "destinationDrivewsId" to parentId,
                "folders" to listOf(mapOf("clientId" to "FOLDER::UNKNOWN_ZONE::TempId-${UUID.randomUUID()}", "name" to name)),
            ), "folders")
            FolderCreation.Confirmed
        } catch (failure: UnconfirmedChange) {
            val knownName = name.comparisonName()
            val visible = try {
                children(parentId).filter { it.name.comparisonName() == knownName }.singleOrNull()?.isFolder == true
            } catch (check: IOException) {
                failure.addSuppressed(check)
                false
            }
            if (!visible) throw failure
            FolderCreation.VisibleAfterUnconfirmedResponse
        }
    }

    override suspend fun rename(parentId: String, item: DriveItem, name: String) = mutex.withLock {
        requireDriveName(name)
        val siblings = children(parentId)
        val current = checkedMutation(siblings, item)
        siblings.requireAvailableName(name, item.id)
        if (current.name != name) mutate("/renameItems", mapOf("items" to listOf(
            mapOf("drivewsid" to current.id, "etag" to requireNotNull(current.revision), "name" to name),
        )))
    }

    override suspend fun move(parentId: String, item: DriveItem, targetPath: List<String>) = mutex.withLock {
        val target = targetPath.last()
        if (target == parentId) return@withLock
        if (item.id in targetPath || targetPath.first() != ROOT_ID) throw DriveConflict("Der Zielordner ist ungültig.", FailureReason.InvalidDestination)
        val current = checkedMutation(children(parentId), item)
        for ((parent, child) in targetPath.zipWithNext()) {
            if (children(parent).none { it.id == child && it.isFolder && it.manageable }) {
                throw DriveConflict("Der Zielordner ist nicht verfügbar.", FailureReason.DestinationMissing)
            }
        }
        folderDocument(target)
        children(target).requireAvailableName(current.name)
        mutate("/moveItems", mapOf("destinationDrivewsId" to target, "items" to listOf(mutationItem(current))))
    }

    override suspend fun trash(parentId: String, item: DriveItem) = mutex.withLock {
        val current = checkedMutation(children(parentId), item)
        mutate("/moveItemsToTrash", mapOf("items" to listOf(mutationItem(current))))
    }

    override suspend fun listTrash(): List<DriveItem> = mutex.withLock { children(TRASH_ROOT) }

    override suspend fun restoreFromTrash(item: DriveItem) = mutex.withLock {
        val latest = checkedMutation(children(TRASH_ROOT), item)
        mutate("/putBackItemsFromTrash", mapOf("items" to listOf(
            mapOf("drivewsid" to latest.id, "etag" to requireNotNull(latest.revision)),
        )))
    }

    override suspend fun uploadNew(
        parentId: String, name: String, source: File, type: String?,
        beforeCommit: (String) -> Unit, progress: (TransferProgress) -> Unit,
    ): String {
        requireDriveName(name)
        val parent = folderDocument(parentId)
        val size = source.length()
        val mediaType = type?.toMediaTypeOrNull() ?: BINARY
        val (service, newId, url) = mutex.withLock {
            val current = ready()
            children(parentId).requireAvailableName(name)
            val ticket = driveRequest(current.docs, "/ws/$CLOUD_DOCS/upload/web", "POST", mapOf(
                "filename" to name, "type" to "FILE", "size" to size.toString(), "content_type" to mediaType.toString(),
            )).json().singleObject()
            Triple(current, ticket.string("document_id"), checkedUrl(ticket.string("url"), content = true))
        }
        val body = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    var reported = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        sink.write(buffer, 0, read)
                        written += read
                        if (written - reported >= 1024 * 1024 || written == size) {
                            progress(TransferProgress(written, size))
                            reported = written
                        }
                    }
                    if (written != size) throw IOException("Die vorbereitete Datei hat sich geändert.")
                }
            }
        }
        progress(TransferProgress(0, size))
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).post(body).build()
        val receipt = contentClient.newCall(request).readResponse { response ->
            if (!response.isSuccessful) throw ProtocolFailure("Dateiübertragung fehlgeschlagen.", response.code)
            response.toReply().objectBody().fieldObject("singleFile")
        }
        if (receipt.number("size") != size) throw ProtocolFailure("Apple hat eine andere Dateigröße bestätigt.")
        val data = mutableMapOf<String, Any>("receipt" to receipt.string("receipt"), "size" to size)
        for ((remote, key) in UPLOAD_RECEIPT_FIELDS) {
            receipt.optionalString(remote).takeIf { it.isNotBlank() }?.let { data[key] = it }
        }
        return mutex.withLock {
            if (ready() !== service) throw ReauthenticationRequired()
            children(parentId).requireAvailableName(name)
            val now = Instant.now().toEpochMilli()
            val remoteId = "FILE::$CLOUD_DOCS::$newId"
            beforeCommit(remoteId)
            // Commit only the newly allocated document. Never supply the ID of an existing destination.
            confirmMutation {
                val response = driveRequest(service.docs, "/ws/$CLOUD_DOCS/update/documents", "POST", mapOf(
                    "command" to "add_file", "allow_conflict" to false, "create_short_guid" to true,
                    "document_id" to newId, "data" to data, "mtime" to now, "btime" to now,
                    "path" to mapOf("path" to name, "starting_document_id" to parent),
                    "file_flags" to mapOf("is_executable" to false, "is_hidden" to false, "is_writable" to true),
                )).objectBody()
                checkUploadStatus(response)
                val result = response.arrayObject("results")
                checkUploadStatus(result)
                if (result.fieldObject("document").string("document_id") != newId) throw UnconfirmedChange()
            }
            remoteId
        }
    }

    private fun checkedMutation(siblings: List<DriveItem>, item: DriveItem): DriveItem {
        val current = siblings.firstOrNull { it.id == item.id }
        if (current == null || !current.manageable || current.revision == null || current.revision != item.revision) {
            throw DriveConflict("Der Eintrag wurde geändert oder kann hier nicht bearbeitet werden. Aktualisiere den Ordner.", FailureReason.ChangedItem)
        }
        return current
    }

    private fun mutationItem(item: DriveItem) = mapOf("drivewsid" to item.id, "etag" to requireNotNull(item.revision), "clientId" to item.id)

    private fun folderDocument(id: String): String {
        val parts = id.split("::", limit = 3)
        if (parts.size != 3 || parts[0] != "FOLDER" || parts[1] != CLOUD_DOCS || parts[2].isBlank()) {
            throw DriveConflict("Dieser Ordner unterstützt keine Dateiänderungen.", FailureReason.ReadOnlyFolder)
        }
        return parts[2]
    }

    private suspend fun mutate(path: String, data: Any, resultKey: String = "items") {
        confirmMutation {
            val result = driveRequest(ready().drive, path, "POST", data).objectBody().arrayObject(resultKey)
            checkMutationStatus(result.optionalString("status"))
        }
    }

    private suspend fun confirmMutation(commit: suspend () -> Unit) {
        try {
            commit()
        } catch (failure: IOException) {
            when (failure) {
                is DriveConflict, is ReauthenticationRequired, is WebAccessRequired, is UnconfirmedChange -> throw failure
                else -> throw UnconfirmedChange(failure)
            }
        }
    }

    private fun checkMutationStatus(status: String, allowEmpty: Boolean = false) {
        when {
            status == "OK" || allowEmpty && status.isEmpty() -> Unit
            status == "ETAG_CONFLICT" -> throw DriveConflict("Der Eintrag wurde geändert. Aktualisiere den Ordner.", FailureReason.ChangedItem)
            status.contains("CONFLICT") || status.contains("EXISTS") -> throw DriveConflict("Das Ziel ist bereits belegt.", FailureReason.NameTaken)
            status.isBlank() -> throw UnconfirmedChange()
            else -> throw DriveConflict("iCloud hat die Änderung abgelehnt.", FailureReason.ChangeRejected)
        }
    }

    private fun checkUploadStatus(response: JsonObject) {
        val status = response.get("status") ?: return
        if (status.isJsonPrimitive) {
            checkMutationStatus(status.asString, allowEmpty = true)
        } else if (!status.isJsonObject || status.asJsonObject.optionalString("status_code") !in setOf("0", "200")) {
            throw UnconfirmedChange()
        }
    }

    override suspend fun download(
        itemId: String,
        destination: OutputStream,
        range: ByteRange?,
        progress: (TransferProgress) -> Unit,
    ) = downloadContent(itemId, destination, range, progress)

    override suspend fun downloadResumable(
        item: DriveItem,
        parentId: String?,
        destination: OutputStream,
        resume: DownloadResume?,
        onValidator: (String) -> Unit,
        progress: (TransferProgress) -> Unit,
    ) {
        val revision = item.revision
        if (resume == null) {
            val validation = if (!item.isFolder && revision != null && item.size > 0) {
                HttpTransfer.Validation(item.size, null, onValidator)
            } else null
            downloadContent(item.id, destination, null, progress, validation)
            return
        }
        if (item.isFolder || revision == null || resume.offset !in 1 until item.size ||
            !isStrongDownloadValidator(resume.validator)
        ) throw DownloadResumeRejected()
        val before = findItemInParent(item.id, parentId)
        if (before?.revision != revision || before.size != item.size || before.isFolder) {
            throw DriveConflict("Die Dateiversion hat sich geändert. Aktualisiere den Ordner und lade die Datei erneut.", FailureReason.ChangedRevision)
        }
        downloadContent(item.id, destination, ByteRange(resume.offset, item.size - 1), progress,
            HttpTransfer.Validation(item.size, resume.validator, onValidator))
        val after = findItemInParent(item.id, parentId)
        if (after?.revision != revision || after.size != item.size || after.isFolder) {
            throw DriveConflict("Die Dateiversion hat sich geändert. Aktualisiere den Ordner und lade die Datei erneut.", FailureReason.ChangedRevision)
        }
    }

    private suspend fun downloadContent(
        itemId: String,
        destination: OutputStream,
        range: ByteRange?,
        progress: (TransferProgress) -> Unit,
        validation: HttpTransfer.Validation? = null,
    ) {
        var url = mutex.withLock {
            val service = ready()
            val components = itemId.split("::", limit = 3)
            val zone = if (components.size == 3) components[1] else "com.apple.CloudDocs"
            require(zone.matches(Regex("[A-Za-z0-9._-]+")) && zone != "." && zone != "..")
            val reply = driveRequest(service.docs, "/ws/$zone/download/by_id",
                query = mapOf("document_id" to components.last())).objectBody()
            val token = reply.getAsJsonObject("data_token") ?: reply.getAsJsonObject("package_token")
                ?: throw ProtocolFailure("Download-Link fehlt")
            checkedUrl(token.string("url"), true)
        }
        // Download links can redirect to a CDN. No Apple cookies or auth headers go to the CDN.
        repeat(5) {
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            try {
                transfer.download(request, destination, range, validation, progress)
                return
            } catch (redirect: DownloadRedirect) {
                val next = url.resolve(redirect.location) ?: throw ProtocolFailure("Ungültige Download-Weiterleitung")
                url = checkedUrl(next.toString(), true)
            }
        }
        throw ProtocolFailure("Zu viele Download-Weiterleitungen")
    }

    private suspend fun driveRequest(
        base: HttpUrl, path: String, method: String = "GET", data: Any? = null, query: Map<String, String> = emptyMap(),
    ): Reply {
        try {
            return request(base, path, method, data, query).also { it.requireSuccess() }.also { saveSession() }
        } catch (failure: ReauthenticationRequired) {
            expire()
            throw failure
        } catch (failure: WebAccessRequired) {
            services = services?.copy(needsPcs = true)
            throw failure
        }
    }

    private fun ready(): Services {
        val result = services ?: throw ReauthenticationRequired()
        if (result.needsPcs) throw WebAccessRequired()
        return result
    }

    private suspend fun accountLogin() {
        val sessionToken = authHeaders[SESSION_TOKEN] ?: throw ProtocolFailure("Apple-Sitzungstoken fehlt")
        val account = request(endpoints.setup, "/accountLogin", "POST", mapOf(
            "accountCountryCode" to authHeaders[COUNTRY].orEmpty(),
            "dsWebAuthToken" to sessionToken, "extended_login" to true,
            "trustToken" to authHeaders[TRUST_TOKEN].orEmpty(),
        )).objectBody()
        acceptServices(account)
        authHeaders.clear()
    }

    private fun acceptServices(account: JsonObject) {
        if (account.get("hsaChallengeRequired")?.asBoolean == true) throw ReauthenticationRequired()
        val webservices = account.getAsJsonObject("webservices") ?: throw WebAccessRequired()
        val drive = webservices.getAsJsonObject("drivews") ?: throw WebAccessRequired()
        val docs = webservices.getAsJsonObject("docws") ?: throw WebAccessRequired()
        val accountId = account.getAsJsonObject("dsInfo")?.optionalString("dsid").orEmpty().ifBlank { "icloud" }
        val needsPcs = drive.get("pcsRequired")?.asBoolean == true &&
            !cookies.contains(PCS_DOCUMENTS)
        val result = Services(accountId, checkedUrl(drive.string("url")), checkedUrl(docs.string("url")), needsPcs)
        saveSession(accountId)
        services = result
        reauth = false
    }

    private suspend fun authState(): TwoFactorChallenge {
        val outer = auth("").objectBody()
        val state = outer.getAsJsonObject("phoneNumberVerification") ?: outer
        val states = listOf(state, outer).distinct()
        val numbers = states.flatMap { entry ->
            entry.getAsJsonArray("trustedPhoneNumbers")?.map { it.asJsonObject }.orEmpty() +
                listOfNotNull(entry.getAsJsonObject("trustedPhoneNumber"))
        }.map { phone ->
            val id = phone.number("id").toString()
            TrustedPhone(id, phone.optionalString("obfuscatedNumber").ifBlank { "Rufnummer $id" })
        }.distinctBy { it.id }
        return if (states.any { it.get("noTrustedDevices")?.asBoolean == true }) {
            TwoFactorChallenge.Sms(numbers)
        } else {
            TwoFactorChallenge.Device(numbers)
        }
    }

    private fun phonePayload(id: String): Map<String, Any> =
        mapOf("phoneNumber" to mapOf("id" to id.toInt()), "mode" to "sms")

    private suspend fun auth(
        path: String, method: String = "GET", data: Any? = null,
        query: Map<String, String> = emptyMap(), parseBody: Boolean = true,
    ): Reply = request(endpoints.auth, path, method, data, query, true, parseBody).also { reply ->
        for (header in AUTH_STATE) reply.headers[header]?.takeIf { it.isNotBlank() }?.let { authHeaders[header] = it }
    }

    private suspend fun request(
        base: HttpUrl, path: String, method: String, data: Any? = null, query: Map<String, String> = emptyMap(),
        auth: Boolean = false, parseBody: Boolean = true,
    ): Reply {
        val url = base.newBuilder()
        if (path.isNotEmpty()) url.encodedPath(base.encodedPath.trimEnd('/') + path)
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val origin = if (auth) "https://idmsa.apple.com" else ORIGIN
        val request = Request.Builder().url(url.build())
            .header("Accept", "application/json").header("User-Agent", USER_AGENT)
            .header("Origin", origin).header("Referer", "$origin/")
        if (auth) {
            mapOf(
                "X-Apple-Widget-Key" to CLIENT_ID, "X-Apple-OAuth-Client-Id" to CLIENT_ID,
                "X-Apple-OAuth-Client-Type" to "firstPartyAuth", "X-Apple-OAuth-Redirect-URI" to ORIGIN,
                "X-Apple-OAuth-Require-Grant-Code" to "true", "X-Apple-OAuth-Response-Mode" to "web_message",
                "X-Apple-OAuth-Response-Type" to "code", "X-Apple-OAuth-State" to frame, "X-Apple-Frame-Id" to frame,
                "X-Requested-With" to "XMLHttpRequest", "X-Apple-Mandate-Security-Upgrade" to "0",
                "X-Apple-I-Require-UE" to "true",
                "X-Apple-I-FD-Client-Info" to gson.toJson(mapOf("U" to USER_AGENT, "L" to "en-US",
                    "Z" to "GMT-05:00", "V" to "1.1", "F" to "")),
            ).forEach { (key, value) -> request.header(key, value) }
            for (key in listOf("scnt", "X-Apple-ID-Session-Id", "X-Apple-Auth-Attributes")) {
                authHeaders[key]?.let { request.header(key, it) }
            }
        }
        val body = if (method == "GET") null else {
            val payload = (data?.let(gson::toJson) ?: "").toRequestBody(JSON)
            object : RequestBody() {
                override fun contentType() = payload.contentType()
                override fun contentLength() = payload.contentLength()
                override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)
                override fun isOneShot() = true
            }
        }
        return api.newCall(request.method(method, body).build()).readResponse { response ->
            if (response.code == 503) {
                val phase = when {
                    path.startsWith("/verify/") -> ServicePhase.Verification
                    path == "/2sv/trust" -> ServicePhase.Trust
                    path == "/signin/complete" || path == "/accountLogin" -> ServicePhase.SignIn
                    auth -> ServicePhase.Setup
                    path == "/validate" -> ServicePhase.Restore
                    path == "/createFolders" -> ServicePhase.CreateFolder
                    else -> ServicePhase.Drive
                }
                throw ServiceUnavailable(phase)
            }
            val readCodeError = auth && path.endsWith("/securitycode") && response.code == 400
            response.toReply((parseBody && response.isSuccessful) || readCodeError)
        }
    }

    private fun okhttp3.Response.toReply(parseBody: Boolean = true): Reply {
        val content = if (parseBody) {
            val source = body?.source() ?: throw ProtocolFailure("Apple-Antwort fehlt")
            if (source.request(8L * 1024 * 1024 + 1)) throw ProtocolFailure("Apple-Antwort zu groß")
            source.readUtf8()
        } else ""
        return Reply(code, headers, content)
    }

    private fun Reply.hasServiceError(code: String): Boolean {
        val content = try {
            json() as? JsonObject ?: return false
        } catch (_: ProtocolFailure) {
            return false
        }
        val errors = content.get("serviceErrors")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
        return content.optionalString("code") == code ||
            errors?.any { it.isJsonObject && it.asJsonObject.optionalString("code") == code } == true
    }

    private fun Reply.requireSuccess() {
        when (status) {
            in 200..299 -> Unit
            401, 421 -> throw ReauthenticationRequired()
            423 -> throw WebAccessRequired()
            else -> throw ProtocolFailure("Apple-Dienst HTTP $status", httpStatus = status)
        }
    }

    private fun Reply.objectBody(): JsonObject {
        requireSuccess()
        val json = json()
        return json.takeIf { it.isJsonObject }?.asJsonObject ?: throw ProtocolFailure("Apple-Antwort ist kein Objekt")
    }

    private fun checkedUrl(value: String, content: Boolean = false): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw ProtocolFailure("Ungültige Dienst-URL")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) throw ProtocolFailure("Dienst-URL mit Zugangsdaten")
        if (endpoints.local && url.host == endpoints.setup.host && url.port == endpoints.setup.port) return url
        val knownHost = url.host.endsWith(".icloud.com") ||
            (content && (url.host.endsWith(".icloud-content.com") || url.host.endsWith(".cdn-apple.com")))
        if (!url.isHttps || url.port != 443 || !knownHost) throw ProtocolFailure("Unbekannter Apple-Diensthost")
        return url
    }

    private fun parseSession(saved: String): JsonObject? = try {
        gson.fromJson(saved, JsonObject::class.java)
    } catch (_: com.google.gson.JsonParseException) {
        null
    }

    private fun saveSession(accountId: String? = services?.accountId) =
        store.save(gson.toJson(mapOf("version" to 1, "cookies" to cookies.snapshot(), "accountId" to accountId)))

    private fun expire() {
        val accountId = services?.accountId ?: offlineAccountId()
        store.save(gson.toJson(mapOf("version" to 1, "reauth" to true, "accountId" to accountId)))
        clearMemory()
        reauth = true
    }

    private fun reset() {
        store.clear()
        clearMemory()
    }

    private fun clearMemory() {
        cookies.clear()
        authHeaders.clear()
        services = null
        pending = null
        reauth = false
    }

    internal class Endpoints(val auth: HttpUrl, val setup: HttpUrl, val local: Boolean = false) {
        companion object {
            val production = Endpoints(
                "https://idmsa.apple.com/appleauth/auth".toHttpUrl(),
                "https://setup.icloud.com/setup/ws/1".toHttpUrl(),
            )
        }
    }

    private companion object {
        const val ORIGIN = "https://www.icloud.com"
        const val CLIENT_ID = "d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d"
        const val SESSION_TOKEN = "X-Apple-Session-Token"
        const val COUNTRY = "X-Apple-ID-Account-Country"
        const val TRUST_TOKEN = "X-Apple-TwoSV-Trust-Token"
        private const val PCS_DOCUMENTS = "X-APPLE-WEBAUTH-PCS-Documents"
        private const val TRASH_ROOT = "FOLDER::com.apple.CloudDocs::TRASH_ROOT"
        const val CLOUD_DOCS = "com.apple.CloudDocs"
        const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3.1 Safari/605.1.15"
        val AUTH_STATE = listOf(SESSION_TOKEN, COUNTRY, TRUST_TOKEN, "scnt", "X-Apple-ID-Session-Id", "X-Apple-Auth-Attributes")
        val JSON = "application/json".toMediaType()
        val BINARY = "application/octet-stream".toMediaType()
        val UPLOAD_RECEIPT_FIELDS = mapOf("fileChecksum" to "signature", "referenceChecksum" to "reference_signature", "wrappingKey" to "wrapping_key")
        val gson: Gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
        fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        fun decode(value: String): ByteArray = Base64.getDecoder().decode(value)
        fun JsonObject.optionalString(name: String): String =
            get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        fun JsonObject.string(name: String): String =
            optionalString(name).ifBlank { throw ProtocolFailure("Apple-Feld fehlt: $name") }
        fun JsonObject.number(name: String): Long =
            string(name).toLongOrNull() ?: throw ProtocolFailure("Ungültige Apple-Zahl: $name")
        fun JsonObject.fieldObject(name: String): JsonObject =
            get(name)?.takeIf { it.isJsonObject }?.asJsonObject ?: throw ProtocolFailure("Apple-Objekt fehlt: $name")
        fun JsonObject.arrayObject(name: String): JsonObject =
            (get(name) ?: throw ProtocolFailure("Apple-Liste fehlt: $name")).singleObject()
        fun JsonElement.singleObject(): JsonObject = takeIf { it.isJsonArray }?.asJsonArray?.singleOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: throw ProtocolFailure("Unerwartete Apple-Liste")

        fun defaultTransport(): OkHttpClient = OkHttpClient.Builder().followRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build()
    }
}

private class SessionCookies : CookieJar {
    private val cookies = mutableListOf<Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) {
            this.cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > System.currentTimeMillis()) this.cookies.add(cookie)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }

    @Synchronized
    fun snapshot(): List<String> = cookies.filter { it.expiresAt > System.currentTimeMillis() }
        .map { "https://${it.domain}\n$it" }

    @Synchronized
    fun restore(serialized: List<String>) {
        clear()
        for (entry in serialized) {
            val parts = entry.split('\n', limit = 2)
            if (parts.size == 2) {
                val url = parts.first().toHttpUrlOrNull() ?: continue
                Cookie.parse(url, parts.last())?.let { saveFromResponse(url, listOf(it)) }
            }
        }
    }

    @Synchronized
    fun contains(name: String): Boolean = cookies.any { it.name == name && it.expiresAt > System.currentTimeMillis() }

    @Synchronized
    fun clear() = cookies.clear()
}
