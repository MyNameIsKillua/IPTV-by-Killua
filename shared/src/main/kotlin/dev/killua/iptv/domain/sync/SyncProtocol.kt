package dev.killua.iptv.domain.sync

import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.UserDataExportCodec
import dev.killua.iptv.domain.userdata.UserDataImportResult
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Keeping the owner's devices in step through a folder on a server **the owner runs** — in practice
 * a WebDAV share on their own Raspberry Pi, reached over their own Tailscale network.
 *
 * Nothing here talks to a server this project operates, because there is none: the address, the
 * login and the machine are the owner's. The layout is one file per device per account:
 *
 * ```
 * <address>/killua-iptv/<account fingerprint>/<device id>.json
 * ```
 *
 * **Each device writes only its own file and reads everyone else's.** That is what makes a plain
 * file share enough: two devices never write the same file, so there is no locking, no conflict
 * copy and nothing for the server to understand. Every file is an ordinary export, so one can be
 * opened, read or imported by hand like any other.
 *
 * The transport lives in each client — `:shared` keeps OkHttp only for [HttpUrl] — behind
 * [SyncFolder]. What is here is everything that should behave identically on both: the address
 * rules, reading a listing, and the order of a sync.
 */
object SyncAddress {

    /** The folder under the address that holds every account's files. */
    const val ROOT_FOLDER = "killua-iptv"

    sealed interface Parsed {
        data class Ok(val base: HttpUrl) : Parsed

        /**
         * `http://` was typed. Refused rather than accepted with a warning: the file is a record of
         * what someone watches, and the login protecting it would travel in the clear. A Tailscale
         * name gets a real certificate from `tailscale serve`, so there is no reason to need it.
         */
        data object NotHttps : Parsed

        data object Invalid : Parsed
    }

    /**
     * Reads what someone typed into the address field. A bare host gets `https://` in front, since
     * that is the only scheme accepted anyway; query and fragment are dropped; the path always ends
     * in a slash, so that it names a folder.
     */
    fun parse(input: String): Parsed {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return Parsed.Invalid
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        if (withScheme.startsWith("http://", ignoreCase = true)) return Parsed.NotHttps
        val url = withScheme.toHttpUrlOrNull() ?: return Parsed.Invalid
        if (!url.isHttps || url.host.isBlank()) return Parsed.Invalid
        val folder = url.newBuilder().query(null).fragment(null).apply {
            if (url.pathSegments.lastOrNull().orEmpty().isNotEmpty()) addPathSegment("")
        }.build()
        return Parsed.Ok(folder)
    }

    /**
     * The folders and the file, resolved against [base] — which [parse] guarantees ends in a slash,
     * so these land inside it rather than beside it. The fingerprint is hex and the device id is
     * checked, so neither can carry a `/` or `..` out of the folder.
     */
    fun rootFolder(base: HttpUrl): HttpUrl = base.resolved("$ROOT_FOLDER/")

    fun accountFolder(base: HttpUrl, fingerprint: String): HttpUrl {
        require(FINGERPRINT.matches(fingerprint)) { "Not an account fingerprint" }
        return base.resolved("$ROOT_FOLDER/$fingerprint/")
    }

    fun deviceFile(base: HttpUrl, fingerprint: String, deviceId: String): HttpUrl {
        require(isDeviceId(deviceId)) { "Not a device id" }
        return accountFolder(base, fingerprint).resolved(fileNameOf(deviceId))
    }

    fun fileNameOf(deviceId: String): String = "$deviceId.json"

    /** A device id this client would mint: letters, digits and dashes, of a sensible length. */
    fun isDeviceId(value: String): Boolean = DEVICE_ID.matches(value)

    private fun HttpUrl.resolved(relative: String): HttpUrl =
        requireNotNull(resolve(relative)) { "Unresolvable sync path" }

    private val FINGERPRINT = Regex("^[0-9a-f]{16,128}$")
    private val DEVICE_ID = Regex("^[A-Za-z0-9-]{8,64}$")
}

/**
 * The file names in a WebDAV `PROPFIND` answer — only the ones that could be a device's file.
 *
 * A regular expression rather than an XML parser on purpose. Servers disagree on namespace prefixes
 * (`D:`, `d:`, `lp1:`, none), on absolute versus relative hrefs and on encoding, and every one of
 * them still writes `<…href>…</…href>`. Anything that is not `<device id>.json` is ignored, which
 * also means a stray file someone drops into the folder cannot be mistaken for a device.
 */
object WebDavListing {
    private val HREF = Regex(
        "<(?:[A-Za-z0-9_.-]+:)?href\\b[^>]*>\\s*([^<]*?)\\s*</(?:[A-Za-z0-9_.-]+:)?href>",
        RegexOption.IGNORE_CASE,
    )

    fun deviceFileNames(xml: String): List<String> = HREF.findAll(xml)
        .map { it.groupValues[1].replace("&amp;", "&").substringBefore('?') }
        .filterNot { it.endsWith("/") }
        .map { it.substringAfterLast('/') }
        .filter { it.endsWith(".json") && SyncAddress.isDeviceId(it.removeSuffix(".json")) }
        .distinct()
        .toList()
}

/** The account's folder on the owner's server, as each client reaches it. */
interface SyncFolder {
    /** The device files in the folder, creating the folder first when it does not exist yet. */
    suspend fun list(): List<String>

    /** One file's text, or null when it vanished between listing and reading. */
    suspend fun read(name: String): String?

    suspend fun write(name: String, content: String)
}

/**
 * Why a sync did not happen, in words a settings screen can use. Never carries a response body or
 * an address — the address is the owner's, but a message is the kind of thing that gets pasted.
 */
sealed class SyncFailure(message: String) : Exception(message) {
    /** The server refused the login. */
    class Unauthorized : SyncFailure("The sync server did not accept the login")

    /** No answer at all — the Pi is off, or this device is not on the Tailscale network. */
    class Unreachable : SyncFailure("The sync server could not be reached")

    /** An answer, but not one this client understands. */
    class Server(val status: Int) : SyncFailure("The sync server answered with $status")
}

/** What [SyncSession.prepare] found and decided, ready for this device to apply. */
data class SyncPlan(
    val result: SyncResult,
    /** How many other devices' files were read and used. */
    val otherDevices: Int,
    /** Files that could not be used: written by a newer build, or not an export at all. */
    val skippedFiles: Int,
)

/**
 * The order of one sync, the same on every client: read the others, decide, apply here, then
 * publish. Split into [prepare] and [publish] because applying happens in between, in each client's
 * own storage — and publishing only **after** that apply succeeded is what keeps a failed write from
 * looking, on the next sync, like the viewer having removed things.
 */
class SyncSession(private val folder: SyncFolder, private val deviceId: String) {

    init {
        require(SyncAddress.isDeviceId(deviceId)) { "Not a device id" }
    }

    /**
     * Reads every other device's file for [local]'s account and works out the result.
     *
     * Files belonging to another account are passed over, not merged — the same rule as import.
     * This device's own file is read only when [previous] is missing: then it is the best record
     * there is of what this device last said, and treating it like any other device's file brings
     * back what a reinstall lost.
     */
    suspend fun prepare(
        local: UserDataExport,
        previous: UserDataExport?,
        nowEpochMillis: Long,
    ): SyncPlan {
        val own = SyncAddress.fileNameOf(deviceId)
        var skipped = 0
        val remotes = folder.list()
            .filter { it != own || previous == null }
            .mapNotNull { name ->
                val text = folder.read(name) ?: return@mapNotNull null
                when (val decoded = UserDataExportCodec.decode(text)) {
                    is UserDataImportResult.Ok -> decoded.export
                        .takeIf { it.accountFingerprint == local.accountFingerprint }
                    else -> { skipped++; null }
                }
            }
        val result = SyncReconciler.reconcile(local, previous, remotes, deviceId, nowEpochMillis)
        return SyncPlan(
            result = result,
            otherDevices = remotes.count { it.deviceId != deviceId },
            skippedFiles = skipped,
        )
    }

    /** Writes this device's file, when it changed. Returns whether a write happened. */
    suspend fun publish(plan: SyncPlan, previous: UserDataExport?): Boolean {
        if (!plan.result.uploadNeeded(previous)) return false
        folder.write(SyncAddress.fileNameOf(deviceId), UserDataExportCodec.encode(plan.result.upload))
        return true
    }
}

/**
 * The login for the owner's own sync server, as both clients keep it: sealed on the device —
 * Windows' DPAPI, Android's keystore — and never shown, logged, exported or written into a file
 * like the ones above. Here so the two clients cannot disagree about its shape.
 */
@kotlinx.serialization.Serializable
data class SyncLogin(
    val address: String = "",
    val username: String = "",
    val password: String = "",
) {
    val isUsable: Boolean
        get() = address.isNotBlank() && username.isNotBlank() && password.isNotBlank()

    /** Never the password, so a login printed by accident gives nothing away. */
    override fun toString(): String = "SyncLogin(username=$username)"
}

/** Where a sync stands, for a settings screen. The same states on both clients. */
sealed interface SyncStatus {
    /** No login stored. */
    data object Off : SyncStatus

    /** Connected, nothing run yet this launch. */
    data object Waiting : SyncStatus

    data object Running : SyncStatus

    data class Done(val atEpochMillis: Long, val otherDevices: Int, val changed: Int, val skipped: Int) : SyncStatus

    data class Failed(val atEpochMillis: Long, val reason: String) : SyncStatus
}

/**
 * What one installation remembers about syncing: its random id, and the file it last uploaded per
 * account — which is what removals are worked out from, see [SyncReconciler]. The export format
 * again, so no credentials. Each client keys [lastUploads] its own way; see where it is stored.
 */
@kotlinx.serialization.Serializable
data class SyncMemory(
    val deviceId: String,
    val lastUploads: Map<String, UserDataExport> = emptyMap(),
    val lastSyncedAt: Map<String, Long> = emptyMap(),
)

object SyncMemoryCodec {
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun fresh(): SyncMemory = SyncMemory(deviceId = java.util.UUID.randomUUID().toString())

    fun encode(memory: SyncMemory): String = json.encodeToString(SyncMemory.serializer(), memory)

    /** Null for anything unusable — damaged, or with a device id this client would never mint. */
    fun decode(text: String): SyncMemory? = runCatching {
        json.decodeFromString(SyncMemory.serializer(), text)
    }.getOrNull()?.takeIf { SyncAddress.isDeviceId(it.deviceId) }
}
