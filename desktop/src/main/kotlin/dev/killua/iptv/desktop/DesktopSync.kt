package dev.killua.iptv.desktop

import dev.killua.iptv.domain.sync.SyncAddress
import dev.killua.iptv.domain.sync.SyncChanges
import dev.killua.iptv.domain.sync.SyncFailure
import dev.killua.iptv.domain.sync.SyncFolder
import dev.killua.iptv.domain.sync.SyncLogin
import dev.killua.iptv.domain.sync.SyncMemory
import dev.killua.iptv.domain.sync.SyncMemoryCodec
import dev.killua.iptv.domain.sync.SyncSession
import dev.killua.iptv.domain.sync.SyncStatus
import dev.killua.iptv.domain.sync.WebDavListing
import dev.killua.iptv.domain.userdata.UserDataExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The sync login, sealed exactly like the sign-in and under the same rules — see [CredentialVault].
 *
 * Written only when the viewer connects, deleted when they turn sync off or the server refuses it,
 * and never written at all on a system without DPAPI: there, sync is simply not offered.
 */
class SyncLoginVault(
    private val directory: File = DesktopUserData.defaultDirectory(),
    private val cipher: SecretCipher = SecretCipher.forThisMachine(),
) {
    private val file: File get() = File(directory, FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true }

    val isSupported: Boolean get() = cipher.isAvailable

    fun load(): SyncLogin? {
        if (!isSupported) return null
        val sealed = runCatching { file.takeIf { it.isFile }?.readBytes() }.getOrNull() ?: return null
        val login = cipher.unprotect(sealed)
            ?.let { runCatching { json.decodeFromString<SyncLogin>(it.decodeToString()) }.getOrNull() }
            ?.takeIf { it.isUsable }
        if (login == null) forget()
        return login
    }

    fun save(login: SyncLogin): Boolean {
        if (!isSupported || !login.isUsable) return false
        val sealed = cipher.protect(json.encodeToString(login).toByteArray()) ?: return false
        return runCatching {
            writeAtomically(directory, FILE_NAME) { it.writeBytes(sealed) }
            true
        }.getOrDefault(false)
    }

    fun forget() {
        runCatching { file.delete() }
    }

    private companion object {
        const val FILE_NAME = "sync-login.bin"
    }
}

/**
 * What this installation remembers about syncing: its own random id, and per account the file it
 * last uploaded.
 *
 * The last upload is what removals are worked out from — see `SyncReconciler` — so it is the
 * export format again, with no credentials in it. Like the library cache it is **not a database**:
 * a file that cannot be read is deleted rather than repaired. Losing it costs one thing, a removal
 * made since the last sync that will not travel; the device then simply reads everyone's files
 * again.
 */
class SyncStateStore(private val directory: File = DesktopUserData.defaultDirectory()) {
    private val file: File get() = File(directory, FILE_NAME)

    fun load(): SyncMemory {
        val stored = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
            ?.let(SyncMemoryCodec::decode)
        if (stored != null) return stored
        if (file.exists()) forget()
        return SyncMemoryCodec.fresh()
    }

    fun save(state: SyncMemory) {
        runCatching { writeAtomically(directory, FILE_NAME) { it.writeText(SyncMemoryCodec.encode(state)) } }
    }

    fun forget() {
        runCatching { file.delete() }
    }

    private companion object {
        const val FILE_NAME = "sync-state.json"
    }
}

/**
 * Sync for this client: the login, the remembered state, and one run at a time.
 *
 * A run reads the others' files on the IO dispatcher, hands the changes to [syncNow]'s `apply` in
 * the caller's context — the screen owns the state, so the screen changes it — and only after that
 * writes this device's own file. See `SyncSession` for why that order is the safe one.
 */
class DesktopSync(
    directory: File = DesktopUserData.defaultDirectory(),
    cipher: SecretCipher = SecretCipher.forThisMachine(),
    private val http: OkHttpClient = defaultClient(),
    private val now: () -> Long = System::currentTimeMillis,
    /** How a folder is reached; replaced only by tests, which have no WebDAV server to talk to. */
    private val folderFor: (HttpUrl, String, SyncLogin) -> SyncFolder =
        { base, fingerprint, login -> WebDavSyncFolder(http, base, fingerprint, login) },
) {
    private val vault = SyncLoginVault(directory, cipher)
    private val stateStore = SyncStateStore(directory)
    private val running = Mutex()

    val isSupported: Boolean get() = vault.isSupported

    private var login: SyncLogin? = vault.load()

    private val mutableStatus = MutableStateFlow(if (login == null) SyncStatus.Off else SyncStatus.Waiting)
    val status: StateFlow<SyncStatus> = mutableStatus.asStateFlow()

    val isOn: Boolean get() = login != null

    /**
     * Tries [candidate] against the server — by listing the account's folder, which also creates it
     * — and keeps it only if that worked. Returns null on success, or what to tell the viewer.
     */
    suspend fun connect(candidate: SyncLogin, fingerprint: String): String? {
        if (!isSupported) return "Sync needs Windows' credential protection, which this system does not have."
        val base = when (val parsed = SyncAddress.parse(candidate.address)) {
            is SyncAddress.Parsed.Ok -> parsed.base
            SyncAddress.Parsed.NotHttps -> return "The address must start with https:// — " +
                "on a Tailscale network, `tailscale serve` gives the Pi one."
            SyncAddress.Parsed.Invalid -> return "That is not an address this client can use."
        }
        if (candidate.username.isBlank() || candidate.password.isBlank()) {
            return "Enter the username and password the server was set up with."
        }
        return try {
            withContext(Dispatchers.IO) { folderFor(base, fingerprint, candidate).list() }
            if (!vault.save(candidate)) return "The login could not be stored on this computer."
            login = candidate
            mutableStatus.value = SyncStatus.Waiting
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: SyncFailure) {
            failure.message
        } catch (_: Exception) {
            "The sync server could not be used."
        }
    }

    /** Forgets the login and everything remembered about syncing. The files on the server stay. */
    fun turnOff() {
        vault.forget()
        stateStore.forget()
        login = null
        mutableStatus.value = SyncStatus.Off
    }

    /**
     * One sync of [fingerprint]'s account. [current] is read once, after the others' files are in;
     * [apply] receives what to change here and must lay it over the state as it is *then*.
     */
    suspend fun syncNow(
        fingerprint: String,
        current: () -> UserDataExport?,
        apply: suspend (SyncChanges) -> Unit,
    ): SyncStatus = running.withLock {
        val active = login ?: return@withLock SyncStatus.Off
        val base = (SyncAddress.parse(active.address) as? SyncAddress.Parsed.Ok)?.base
            ?: return@withLock fail("The stored address is no longer usable.")
        mutableStatus.value = SyncStatus.Running
        try {
            val state = withContext(Dispatchers.IO) { stateStore.load() }
            val session = SyncSession(folderFor(base, fingerprint, active), state.deviceId)
            val previous = state.lastUploads[fingerprint]
            val local = current() ?: return@withLock SyncStatus.Waiting.also { mutableStatus.value = it }
            val plan = withContext(Dispatchers.IO) { session.prepare(local, previous, now()) }
            if (!plan.result.changes.isEmpty) apply(plan.result.changes)
            withContext(Dispatchers.IO) {
                session.publish(plan, previous)
                stateStore.save(
                    state.copy(
                        lastUploads = state.lastUploads + (fingerprint to plan.result.upload),
                        lastSyncedAt = state.lastSyncedAt + (fingerprint to now()),
                    ),
                )
            }
            SyncStatus.Done(now(), plan.otherDevices, plan.result.changes.count, plan.skippedFiles)
                .also { mutableStatus.value = it }
        } catch (cancellation: CancellationException) {
            mutableStatus.value = SyncStatus.Waiting
            throw cancellation
        } catch (failure: SyncFailure.Unauthorized) {
            // A login the server refuses will be refused every time; keeping it would retry it every
            // few minutes for ever. The same rule as a provider rejecting the sign-in.
            vault.forget()
            login = null
            fail(failure.message.orEmpty())
        } catch (failure: SyncFailure) {
            fail(failure.message.orEmpty())
        } catch (_: Exception) {
            fail("Sync did not finish.")
        }
    }

    private fun fail(reason: String): SyncStatus =
        SyncStatus.Failed(now(), reason).also { mutableStatus.value = it }

    companion object {
        /**
         * No redirects: the login is on every request, and a server that sends it elsewhere is not
         * one to follow. No logging interceptor, as everywhere in this project.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * The account's folder on a WebDAV server. Blocking calls — every caller is already on the IO
 * dispatcher — with every failure turned into a [SyncFailure] that says nothing about the server.
 */
internal class WebDavSyncFolder(
    private val http: OkHttpClient,
    private val base: HttpUrl,
    fingerprint: String,
    login: SyncLogin,
) : SyncFolder {
    private val authorization = Credentials.basic(login.username, login.password, Charsets.UTF_8)
    private val folder = SyncAddress.accountFolder(base, fingerprint)

    override suspend fun list(): List<String> {
        val (status, body) = call(
            Request.Builder().url(folder)
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
                .header("Depth", "1")
                .build(),
        )
        return when (status) {
            207, 200 -> WebDavListing.deviceFileNames(body.orEmpty())
            404 -> {
                makeFolder(SyncAddress.rootFolder(base))
                makeFolder(folder)
                emptyList()
            }
            else -> throw failureFor(status)
        }
    }

    override suspend fun read(name: String): String? {
        val (status, body) = call(Request.Builder().url(fileUrl(name)).get().build())
        return when (status) {
            200 -> body
            404 -> null
            else -> throw failureFor(status)
        }
    }

    override suspend fun write(name: String, content: String) {
        val (status, _) = call(Request.Builder().url(fileUrl(name)).put(content.toRequestBody(JSON)).build())
        if (status !in 200..299) throw failureFor(status)
    }

    private fun makeFolder(url: HttpUrl) {
        val (status, _) = call(Request.Builder().url(url).method("MKCOL", null).build())
        // 405: it is already there, which is what was wanted.
        if (status !in 200..299 && status != 405) throw failureFor(status)
    }

    private fun fileUrl(name: String): HttpUrl {
        require(name.endsWith(".json") && SyncAddress.isDeviceId(name.removeSuffix(".json"))) { "Not a device file" }
        return requireNotNull(folder.resolve(name))
    }

    private fun call(request: Request): Pair<Int, String?> = try {
        http.newCall(request.newBuilder().header("Authorization", authorization).build()).execute().use { response ->
            response.code to (if (response.isSuccessful) response.body.string() else null)
        }
    } catch (_: IOException) {
        throw SyncFailure.Unreachable()
    }

    private fun failureFor(status: Int): SyncFailure =
        if (status == 401 || status == 403) SyncFailure.Unauthorized() else SyncFailure.Server(status)

    private companion object {
        val XML = "application/xml; charset=utf-8".toMediaType()
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
    }
}
