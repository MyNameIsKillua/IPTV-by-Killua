package dev.killua.iptv.data.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.killua.iptv.core.database.MovieFavoriteEntity
import dev.killua.iptv.core.database.RecentChannelEntity
import dev.killua.iptv.core.database.SeriesFavoriteEntity
import dev.killua.iptv.core.database.UserDataDao
import dev.killua.iptv.core.database.WatchProgressEntity
import dev.killua.iptv.core.database.WatchlistEntity
import dev.killua.iptv.data.repository.AccountDataCoordinator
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
import dev.killua.iptv.domain.sync.applying
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.ProgressRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.WatchlistRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Sync on the phone and the television: the same rules as the desktop, in `:shared`, with this
 * app's own storage around them.
 *
 * The owner's sync server is their own — in practice a WebDAV share on their Raspberry Pi, reached
 * over Tailscale. Nothing here knows an address; one is typed in Settings, and until then sync is
 * simply off.
 */
interface SyncLoginStore {
    suspend fun load(): SyncLogin?
    suspend fun save(login: SyncLogin): Boolean
    suspend fun forget()
}

/**
 * The sync login, encrypted with a key held by the Android keystore, exactly as the provider
 * credentials are — see `AndroidCredentialVault` — under its own key alias, so forgetting one never
 * touches the other. In the no-backup preferences file, so it never leaves the device in a backup.
 */
class KeystoreSyncLoginStore(private val dataStore: DataStore<Preferences>) : SyncLoginStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): SyncLogin? {
        val preferences = dataStore.data.first()
        val iv = preferences[IV] ?: return null
        val sealed = preferences[CIPHERTEXT] ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP)))
            val plain = cipher.doFinal(Base64.decode(sealed, Base64.NO_WRAP)).decodeToString()
            json.decodeFromString<SyncLogin>(plain).takeIf { it.isUsable } ?: run { forget(); null }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Unopenable now means unopenable every time; keeping it would fail every sync.
            forget()
            null
        }
    }

    override suspend fun save(login: SyncLogin): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.doFinal(json.encodeToString(login).toByteArray())
        dataStore.edit {
            it[IV] = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            it[CIPHERTEXT] = Base64.encodeToString(sealed, Base64.NO_WRAP)
        }
        true
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        false
    }

    override suspend fun forget() {
        dataStore.edit {
            it.remove(IV)
            it.remove(CIPHERTEXT)
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        val IV = stringPreferencesKey("secure.sync.iv")
        val CIPHERTEXT = stringPreferencesKey("secure.sync.ciphertext")
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "killuas_iptv_sync_login_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

/**
 * This installation's random id, and per **local account id** the file it last uploaded.
 *
 * Keyed by the local account id rather than the fingerprint on purpose. That id is minted fresh at
 * every sign-in, and signing out empties this account's rows — so after signing back in there is no
 * "last upload" to compare against, and nothing can be mistaken for something the viewer removed.
 * Comparing the emptied database with the old upload would otherwise read as removing everything,
 * one favourite at a time if a single one was set before the first sync.
 *
 * A plain file, not a Room table: it is a cache of what is on the server, and an unreadable one is
 * deleted rather than migrated.
 */
class SyncStateFile(private val file: File) {
    fun load(): SyncMemory {
        val stored = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
            ?.let(SyncMemoryCodec::decode)
        if (stored != null) return stored
        if (file.exists()) file.delete()
        return SyncMemoryCodec.fresh()
    }

    fun save(state: SyncMemory) {
        runCatching {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(SyncMemoryCodec.encode(state))
            if (!temporary.renameTo(file)) {
                file.delete()
                temporary.renameTo(file)
            }
        }
    }

    fun forget() {
        runCatching { file.delete() }
    }
}

/**
 * The rows to write and remove so that the database matches `current.applying(changes)`.
 *
 * Worked out from the shared rule rather than restated: the same `applying` the desktop uses, then a
 * difference against what is stored. That keeps "never overwrite anything newer than the plan" in one
 * tested place.
 */
data class SyncWrites(
    val progress: List<ProgressRecord>,
    val movieFavorites: List<MarkRecord>,
    val seriesFavorites: List<MarkRecord>,
    val watchlist: List<WatchlistRecord>,
    val recentChannels: List<MarkRecord>,
    val deletedProgress: List<ProgressRecord>,
    val deletedMovieFavorites: List<MarkRecord>,
    val deletedSeriesFavorites: List<MarkRecord>,
    val deletedWatchlist: List<WatchlistRecord>,
    val deletedRecentChannels: List<MarkRecord>,
) {
    companion object {
        fun between(current: UserDataExport, changes: SyncChanges): SyncWrites {
            val target = current.applying(changes)
            fun <R> added(before: List<R>, after: List<R>) = after.filter { it !in before }
            fun <R, K> gone(before: List<R>, after: List<R>, key: (R) -> K): List<R> {
                val kept = after.mapTo(HashSet(), key)
                return before.filter { key(it) !in kept }
            }
            // Compared without the series id: the database has nowhere to keep one it did not work
            // out itself, so a row differing only in that is not worth a write.
            val bare = { r: ProgressRecord -> r.copy(seriesId = null) }
            return SyncWrites(
                progress = added(current.watchProgress.map(bare), target.watchProgress.map(bare)),
                movieFavorites = added(current.movieFavorites, target.movieFavorites),
                seriesFavorites = added(current.seriesFavorites, target.seriesFavorites),
                watchlist = added(current.watchlist, target.watchlist),
                recentChannels = added(current.recentChannels, target.recentChannels),
                deletedProgress = gone(current.watchProgress, target.watchProgress) { it.contentType to it.contentId },
                deletedMovieFavorites = gone(current.movieFavorites, target.movieFavorites) { it.contentId },
                deletedSeriesFavorites = gone(current.seriesFavorites, target.seriesFavorites) { it.contentId },
                deletedWatchlist = gone(current.watchlist, target.watchlist) { it.contentType to it.contentId },
                deletedRecentChannels = gone(current.recentChannels, target.recentChannels) { it.contentId },
            )
        }
    }
}

/**
 * Applies a sync's changes inside `AccountDataCoordinator.commitTransaction`, like an import: it
 * serializes with logout, account replacement and refresh, and lands all or nothing.
 *
 * The current rows are read **inside** the transaction, so a mark set while the server was being
 * asked is what the changes are laid over — and, being newer, survives them.
 */
class UserDataSyncApplier(
    private val dao: UserDataDao,
    private val accountData: AccountDataCoordinator,
) {
    suspend fun apply(accountId: String, fingerprint: String, changes: SyncChanges) {
        accountData.commitTransaction(accountId) {
            val writes = SyncWrites.between(currentState(accountId, fingerprint), changes)
            dao.upsertWatchProgress(
                writes.progress.map {
                    WatchProgressEntity(
                        accountId = accountId,
                        contentType = it.contentType,
                        contentId = it.contentId,
                        positionMs = it.positionMs,
                        durationMs = it.durationMs,
                        completed = it.completed,
                        updatedAtEpochMillis = it.updatedAtEpochMillis,
                    )
                },
            )
            dao.upsertMovieFavorites(writes.movieFavorites.map { MovieFavoriteEntity(accountId, it.contentId, it.atEpochMillis) })
            dao.upsertSeriesFavorites(writes.seriesFavorites.map { SeriesFavoriteEntity(accountId, it.contentId, it.atEpochMillis) })
            dao.upsertWatchlist(writes.watchlist.map { WatchlistEntity(accountId, it.contentType, it.contentId, it.addedAtEpochMillis) })
            dao.upsertRecentChannels(writes.recentChannels.map { RecentChannelEntity(accountId, it.contentId, it.atEpochMillis) })
            writes.deletedProgress.forEach { dao.deleteWatchProgress(accountId, it.contentType, it.contentId) }
            writes.deletedMovieFavorites.forEach { dao.deleteMovieFavorite(accountId, it.contentId) }
            writes.deletedSeriesFavorites.forEach { dao.deleteSeriesFavorite(accountId, it.contentId) }
            writes.deletedWatchlist.forEach { dao.deleteWatchlist(accountId, it.contentType, it.contentId) }
            writes.deletedRecentChannels.forEach { dao.deleteRecentChannel(accountId, it.contentId) }
        }
    }

    private suspend fun currentState(accountId: String, fingerprint: String) = UserDataExport(
        exportedAtEpochMillis = 0,
        accountFingerprint = fingerprint,
        watchProgress = dao.watchProgress(accountId).map {
            ProgressRecord(it.contentType, it.contentId, it.positionMs, it.durationMs, it.completed, it.updatedAtEpochMillis)
        },
        movieFavorites = dao.movieFavorites(accountId).map { MarkRecord(it.remoteStreamId, it.favoritedAtEpochMillis) },
        seriesFavorites = dao.seriesFavorites(accountId).map { MarkRecord(it.remoteSeriesId, it.favoritedAtEpochMillis) },
        watchlist = dao.watchlist(accountId).map { WatchlistRecord(it.contentType, it.contentId, it.addedAtEpochMillis) },
        recentChannels = dao.recentChannels(accountId).map { MarkRecord(it.remoteStreamId, it.lastWatchedAtEpochMillis) },
    )
}

/**
 * Sync for this app: the login, the remembered state, and one run at a time.
 *
 * Order of a run, the same as on the desktop: read the other devices' files, apply the changes here,
 * and only then write this device's own file — so a failed write here can never look, next time,
 * like the viewer having removed things.
 */
class AndroidSync(
    private val loginStore: SyncLoginStore,
    private val stateFile: SyncStateFile,
    /** The active account's local id, or null when nobody is signed in. */
    private val activeAccountId: () -> String?,
    /** This account's data as an export — the same one the Export button writes. */
    private val exportOf: suspend (accountId: String) -> UserDataExport,
    private val applier: suspend (accountId: String, fingerprint: String, changes: SyncChanges) -> Unit,
    private val folderFor: (HttpUrl, String, SyncLogin) -> SyncFolder = { base, fingerprint, login ->
        OkHttpSyncFolder(defaultClient(), base, fingerprint, login)
    },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val running = Mutex()
    private var login: SyncLogin? = null
    private var loaded = false

    private val mutableStatus = MutableStateFlow<SyncStatus>(SyncStatus.Off)
    val status: StateFlow<SyncStatus> = mutableStatus.asStateFlow()

    private val mutableOn = MutableStateFlow(false)
    val isOn: StateFlow<Boolean> = mutableOn.asStateFlow()

    private suspend fun ensureLoaded() {
        if (loaded) return
        login = loginStore.load()
        loaded = true
        mutableOn.value = login != null
        if (login != null && mutableStatus.value == SyncStatus.Off) mutableStatus.value = SyncStatus.Waiting
    }

    /** Reads the stored login, so a settings screen can say whether sync is on. */
    suspend fun refresh() {
        running.withLock { ensureLoaded() }
    }

    /** Tries [candidate] by listing (and so creating) the account's folder, and keeps it only if that worked. */
    suspend fun connect(candidate: SyncLogin): String? = running.withLock {
        ensureLoaded()
        val accountId = activeAccountId() ?: return@withLock "Sign in first."
        val base = when (val parsed = SyncAddress.parse(candidate.address)) {
            is SyncAddress.Parsed.Ok -> parsed.base
            SyncAddress.Parsed.NotHttps -> return@withLock "The address must start with https:// - " +
                "on a Tailscale network, `tailscale serve` gives the Pi one."
            SyncAddress.Parsed.Invalid -> return@withLock "That is not an address this app can use."
        }
        if (candidate.username.isBlank() || candidate.password.isBlank()) {
            return@withLock "Enter the username and password the server was set up with."
        }
        try {
            withContext(Dispatchers.IO) {
                val fingerprint = exportOf(accountId).accountFingerprint
                folderFor(base, fingerprint, candidate).list()
            }
            if (!loginStore.save(candidate)) return@withLock "The login could not be stored on this device."
            login = candidate
            mutableOn.value = true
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

    /** Forgets the login and the remembered state. The files on the server stay where they are. */
    suspend fun turnOff() = running.withLock {
        loginStore.forget()
        withContext(Dispatchers.IO) { stateFile.forget() }
        login = null
        loaded = true
        mutableOn.value = false
        mutableStatus.value = SyncStatus.Off
    }

    suspend fun syncNow(): SyncStatus = running.withLock {
        ensureLoaded()
        val active = login ?: return@withLock SyncStatus.Off
        val accountId = activeAccountId() ?: return@withLock mutableStatus.value
        val base = (SyncAddress.parse(active.address) as? SyncAddress.Parsed.Ok)?.base
            ?: return@withLock fail("The stored address is no longer usable.")
        mutableStatus.value = SyncStatus.Running
        try {
            withContext(Dispatchers.IO) {
                val state = stateFile.load()
                val local = exportOf(accountId)
                val session = SyncSession(folderFor(base, local.accountFingerprint, active), state.deviceId)
                val previous = state.lastUploads[accountId]
                val plan = session.prepare(local, previous, now())
                if (!plan.result.changes.isEmpty) applier(accountId, local.accountFingerprint, plan.result.changes)
                session.publish(plan, previous)
                // Only the account in use is kept: an old account id is a sign-in that is over.
                stateFile.save(state.copy(lastUploads = mapOf(accountId to plan.result.upload)))
                SyncStatus.Done(now(), plan.otherDevices, plan.result.changes.count, plan.skippedFiles)
            }.also { mutableStatus.value = it }
        } catch (cancellation: CancellationException) {
            mutableStatus.value = SyncStatus.Waiting
            throw cancellation
        } catch (failure: SyncFailure.Unauthorized) {
            loginStore.forget()
            login = null
            mutableOn.value = false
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
        /** No redirects, so the login never goes anywhere but the address typed; no logging. */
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
 * The account's folder on a WebDAV server.
 *
 * The desktop client has a twin of this, deliberately: `:shared` keeps OkHttp only as a URL type and
 * never as an HTTP client, so each client carries its own few dozen lines of transport while the
 * rules — addresses, listing, merge — exist once.
 */
internal class OkHttpSyncFolder(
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
