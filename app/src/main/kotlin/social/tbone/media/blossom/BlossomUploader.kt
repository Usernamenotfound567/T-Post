package social.tbone.media.blossom

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import social.tbone.account.AccountRepository
import social.tbone.account.signer.NostrSigner
import social.tbone.di.ImageClientProvider
import social.tbone.lists.PublishedRelayLists
import social.tbone.lists.RelayListFetcher
import social.tbone.nostr.EventKind
import social.tbone.settings.AppSettings
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Uploads media to Blossom servers (BUD-01/BUD-02 authorization via BUD-11).
 *
 * ### Server selection (upstream T-Bone's rules, unchanged)
 *  - a server chosen explicitly on the upload screen is a hard override: only
 *    that server is tried, and Settings rules are bypassed;
 *  - otherwise, with **Beaver Mode** on, the account's published Blossom server
 *    list (BUD-03, kind 10063) is used, re-read from the relays on every
 *    upload — and if it cannot be read, the local server list is used;
 *  - otherwise the user's default server (Settings → Blossom), then a random
 *    member of the enabled pool.
 *
 * The exact rules live in [BlossomServerPool.resolveUploadCandidates]; this
 * class feeds it the current settings and the relay read.
 *
 * ### What happens after a failure
 * In auto mode every candidate is a failover target, so one dead or full server
 * can no longer kill an upload. An explicitly chosen server never fails over:
 * its error is reported instead of the file silently landing elsewhere.
 *
 * ### Signing cost
 * The whole candidate pool is authorized by a **single** kind 24242 token
 * (multiple BUD-11 `server` tags), so an external signer (Amber/nsecBunker)
 * prompts the user exactly once per upload regardless of how many servers we
 * end up trying. Without that, failover would mean a fresh signing prompt per
 * server.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class BlossomUploader @Inject constructor(
    private val appSettings: AppSettings,
    private val accountRepository: AccountRepository,
    private val relayListFetcher: RelayListFetcher,
    scope: CoroutineScope,
) {

    /**
     * Test seam — lets unit tests drive the uploader against a MockWebServer
     * without touching the process-wide media client. Never set in app code.
     */
    internal var clientOverride: OkHttpClient? = null

    /** Cached derived client; rebuilt whenever the shared media client changes (Tor toggle). */
    @Volatile private var derivedFrom: OkHttpClient? = null
    @Volatile private var derived: OkHttpClient? = null

    /** What an upload screen offers for an explicit pick, and how to label "auto". */
    data class ServerChoices(
        /** Local enabled pool plus, while Beaver Mode is on, the published servers. */
        val servers: List<String> = emptyList(),
        /** How an upload without an explicit pick picks its server. */
        val autoLabel: String = AUTO_RANDOM,
        val beaverMode: Boolean = false,
    )

    /** The active account's published Blossom servers (kind 10063), as last read. */
    private val _publishedServers = MutableStateFlow<List<String>>(emptyList())
    val publishedServers: StateFlow<List<String>> = _publishedServers.asStateFlow()

    /**
     * Servers the upload screens may offer, following upstream's Write tab:
     * the local pool, plus the published servers while Beaver Mode is on, so
     * the user can explicitly click any single server to override Settings
     * rules for that upload.
     */
    val serverChoices: Flow<ServerChoices> = combine(
        appSettings.blossomServers,
        appSettings.blossomDefaultServer,
        appSettings.blossomBeaverMode,
        publishedServers,
    ) { localPool, defaultServer, beaverMode, published ->
        val merged = LinkedHashSet<String>()
        merged += localPool
        if (beaverMode) merged += published
        val autoLabel = when {
            beaverMode -> AUTO_BEAVER
            defaultServer != null && defaultServer in localPool -> AUTO_DEFAULT
            else -> AUTO_RANDOM
        }
        ServerChoices(servers = merged.sorted(), autoLabel = autoLabel, beaverMode = beaverMode)
    }

    init {
        // When Beaver Mode is on, keep the account's published servers warm so
        // the upload screens can offer them for an explicit pick.
        scope.launch {
            combine(
                appSettings.blossomBeaverMode,
                accountRepository.activeAccount.map { it?.pubkey }.distinctUntilChanged(),
            ) { beaverMode, pubkey -> beaverMode to pubkey }
                .collectLatest { (beaverMode, pubkey) ->
                    if (!beaverMode || pubkey == null) {
                        _publishedServers.value = emptyList()
                        return@collectLatest
                    }
                    _publishedServers.value = runCatching { fetchPublishedServers(pubkey) }
                        .onFailure { Timber.w(it, "blossom: could not read the published server list") }
                        .getOrDefault(emptyList())
                }
        }
    }

    /**
     * Uploads [file] to an allowed server and returns the public URL of the
     * stored blob.
     *
     * @param mime exact MIME type of [file]'s bytes — must describe the file as
     *   it exists on disk (servers validate it, and it becomes the blob's
     *   `Content-Type` forever after).
     * @param preferredServer server picked on the upload screen, or null.
     * @param alt human-readable description carried in the auth token.
     * @param extension file extension for the fallback URL when a server
     *   answers without a descriptor body.
     * @throws IllegalStateException when there is no server to try at all
     *   (Beaver Mode off and the local pool empty).
     */
    suspend fun upload(
        file: File,
        mime: String,
        preferredServer: String?,
        signer: NostrSigner,
        alt: String = "Uploading media",
        extension: String = "",
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        require(file.exists() && file.length() > 0) { "nothing to upload" }
        // Never act on the pre-load default pool: a user who removed every
        // server must not have an upload silently sent to a default one.
        appSettings.initialized.first { it }

        val candidates = BlossomServerPool.resolveUploadCandidates(
            preferredServer = preferredServer,
            beaverMode = appSettings.blossomBeaverMode.value,
            localPool = appSettings.blossomServers.value.toList(),
            defaultServer = appSettings.blossomDefaultServer.value,
            fetchPublished = { fetchPublishedServers() },
        )
        if (candidates.isEmpty()) {
            error("no Blossom servers enabled — add one in Settings → Blossom")
        }
        val hash = BlossomClient.sha256Hex(file)
        val size = file.length()

        // One token, scoped to every server we might try (BUD-11 `server` tags).
        val authHeader = BlossomAuth.header(
            signer = signer,
            type = BlossomAuth.TYPE_UPLOAD,
            alt = alt,
            hash = hash,
            size = size,
            servers = candidates,
        )

        Timber.d("blossom: uploading ${file.name} ($size B, $mime) sha=$hash to $candidates")

        val client = BlossomClient(clientOverride ?: uploadClient())
        val failures = mutableListOf<String>()

        for (server in candidates) {
            try {
                val result = client.upload(
                    file = file,
                    mime = mime,
                    serverBaseUrl = server,
                    authHeader = authHeader,
                    hash = hash,
                    extension = extension,
                    onProgress = onProgress,
                )
                val url = result.url ?: BlossomServerUrl.blob(server, hash, extension)
                Timber.i("blossom: uploaded to $server -> $url")
                return@withContext url
            } catch (e: Exception) {
                // Keep going: a 413 on one server says nothing about the next.
                val host = BlossomServerUrl.domain(server).ifEmpty { server }
                val detail = (e as? BlossomException)?.shortReason ?: (e.message ?: "Upload failed.")
                failures += "$host: $detail"
                Timber.w(e, "blossom: upload failed on $server")
            }
        }

        throw BlossomUploadException(failures)
    }

    /**
     * Reads kind 10063 for [pubkey] (or the active account) from its relays.
     * Returns an empty list on any failure — callers decide what to fall back to.
     */
    private suspend fun fetchPublishedServers(pubkey: String? = null): List<String> {
        val account = pubkey?.let { accountRepository.getAccount(it) }
            ?: accountRepository.activeAccount.first()
            ?: return emptyList()
        val result = relayListFetcher.fetchLatest(
            pubkey = account.pubkey,
            kind = EventKind.BLOSSOM_SERVER_LIST,
            seedRelays = account.effectiveRelays(),
        )
        return result.event?.let { PublishedRelayLists.blossomServers(it) }.orEmpty()
    }

    /**
     * The shared media client is configured for WebSockets
     * (`readTimeout(0)` = block forever), which would leave the upload screen
     * showing "…uploading" indefinitely if a server accepted the connection
     * and then stalled. Derive a copy with real timeouts — `newBuilder()` keeps
     * the proxy, so uploads still honour the user's Tor setting.
     */
    private fun uploadClient(): OkHttpClient {
        val base = ImageClientProvider.client
        derived?.let { if (derivedFrom === base) return it }
        val built = base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        derived = built
        derivedFrom = base
        return built
    }

    companion object {
        const val AUTO_BEAVER = "beaver"
        const val AUTO_DEFAULT = "default"
        const val AUTO_RANDOM = "random"
    }
}

/**
 * Thrown when every candidate server refused the upload. Aggregates the
 * per-server reasons so the user sees the full picture (e.g.
 * "nostr.download: file too large | ditto.pub: authorization rejected")
 * instead of whichever failure happened to come last.
 */
class BlossomUploadException(
    val failures: List<String>,
) : Exception(
    if (failures.isEmpty()) {
        "Upload failed."
    } else {
        "Upload failed on every server — ${failures.joinToString(" | ")}"
    },
)
