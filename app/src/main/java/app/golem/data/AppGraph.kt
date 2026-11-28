package app.golem.data

import android.content.Context
import app.golem.core.DischargeManifest
import app.golem.core.DirEntry
import app.golem.core.GolemApi
import app.golem.core.ModuleContents
import app.golem.core.ModuleInfo
import app.golem.core.Resp
import app.golem.core.Sample
import app.golem.core.Shot
import app.golem.core.ShotRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** App-wide singletons. Created lazily from the Application context. */
class AppGraph private constructor(context: Context) {
    private val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    val dataPolicy = DataPolicy(context, appScope)
    private val ranges = RangeCache(File(context.cacheDir, "ranges"), RANGE_CACHE_BYTES)

    val http: OkHttpClient = OkHttpClient.Builder()
        .cache(Cache(File(context.cacheDir, "http"), HTTP_CACHE_BYTES))
        // Mobile data turned off: answer from the cache only, or fail with NoWifiException.
        .addInterceptor { chain ->
            if (dataPolicy.allowedNow()) return@addInterceptor chain.proceed(chain.request())
            val resp = chain.proceed(chain.request().newBuilder().cacheControl(okhttp3.CacheControl.FORCE_CACHE).build())
            if (resp.code == 504) {
                resp.close()
                throw NoWifiException()
            }
            resp
        }
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val resp = chain.proceed(chain.request().newBuilder().header("User-Agent", GolemApi.USER_AGENT).build())
            // Never keep a "not found": a shot's folder is copied into place ~20 s after its files'
            // timestamps, so OkHttp would revalidate a cached 404 by its date, get "304 Not
            // Modified" and serve the 404 for good (seen with #55118).
            if (resp.code >= 400) return@addNetworkInterceptor resp.newBuilder().header("Cache-Control", "no-store").removeHeader("Expires").build()
            // Apache's mod_deflate tags compressed answers "<etag>-gzip" but only recognises the
            // plain tag when asked "changed since?", so every revalidation (e.g. the 130 kB
            // shift page) came back in full. Keep the plain tag: unchanged files now cost a 304.
            val etag = resp.header("ETag")
            if (etag != null && etag.endsWith("-gzip\"")) resp.newBuilder().header("ETag", etag.removeSuffix("-gzip\"") + "\"").build() else resp
        }
        .build()

    val api = GolemApi(fetch = ::fetch)
    val favourites = Favourites(context)
    val sshSettings = SshSettings(context)
    val watchPrefs = app.golem.notify.WatchPrefs(context)
    val live = LiveRepository(appScope, sshSettings, http, dataPolicy)
    private val downloads = File(context.cacheDir, "downloads")

    /** Images go through the same client: shared disk cache and HARICA trust. */
    val imageLoader: coil.ImageLoader = coil.ImageLoader.Builder(context)
        .okHttpClient(http)
        .components { add(coil.decode.SvgDecoder.Factory()) }
        .crossfade(true)
        .build()

    /** Downloads a shot-server file (e.g. a PDF) to the cache folder; reuses an earlier copy. */
    suspend fun download(path: String): File? = withContext(Dispatchers.IO) {
        val file = File(downloads, path.replace('/', '_'))
        if (file.length() > 0) return@withContext file
        downloads.mkdirs()
        http.newCall(Request.Builder().url(GolemApi.BASE + path).build()).execute().use { resp ->
            if (resp.code == 404) return@withContext null
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $path")
            val tmp = File(downloads, file.name + ".part")
            resp.body!!.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(file)
        }
        file
    }

    /** Bytes used by the HTTP and download caches. */
    fun cacheBytes(): Long = (http.cache?.size() ?: 0) + ranges.size() + (downloads.listFiles()?.sumOf { it.length() } ?: 0)

    fun clearCache() {
        http.cache?.evictAll()
        downloads.deleteRecursively()
        ranges.clear()
        imageLoader.memoryCache?.clear()
        shots.clear()
    }
    val shots = ShotRepository(api, onForget = ranges::removeShot)

    /**
     * [GolemApi]'s fetcher on OkHttp. Shot files never change once published, so the disk cache
     * serves them offline; the "latest" pointer and folder listings always go to the network.
     */
    private suspend fun fetch(path: String, range: String?, force: Boolean = false): Resp? {
        val keep = range != null && !force && ranges.accepts(path)
        if (keep) withContext(Dispatchers.IO) { ranges.get(path, range!!) }?.let { return it }
        val req = Request.Builder().url(GolemApi.BASE + path).apply {
            if (range != null) header("Range", range)
            // "max-age=0", not "no-cache": OkHttp then asks "changed since?" (ETag) and gets a
            // tiny 304 when nothing changed, where "no-cache" downloads the whole file again.
            // [force] does want the file again, without asking (see the 404 below).
            if (force) header("Cache-Control", "no-cache")
            else if (path.startsWith("0/") || path.endsWith("/")) header("Cache-Control", "max-age=0")
        }.build()
        return http.newCall(req).await().use { resp ->
            // A 404 that came out of the cache (stored before errors were kept out of it): drop it
            // (revalidating it only returns "304, still the same") and ask again.
            if (resp.code in setOf(404, 410) && resp.cacheResponse != null && !force) {
                withContext(Dispatchers.IO) { evict(GolemApi.BASE + path) }
                return fetch(path, range, force = true)
            }
            when (resp.code) {
                200, 206 -> withContext(Dispatchers.IO) {
                    val total = resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?: resp.body?.contentLength()?.takeIf { it >= 0 }
                    Resp(
                        body = resp.body?.string().orEmpty(),
                        contentType = resp.header("Content-Type"),
                        partial = resp.code == 206,
                        totalSize = total,
                    ).also { if (keep && it.partial) ranges.put(path, range!!, it) }
                }
                // Range on an empty file.
                416 -> Resp(body = "", totalSize = 0)
                404, 410 -> null
                else -> throw IOException("HTTP ${resp.code} for $path")
            }
        }
    }

    private fun evict(url: String) {
        val it = http.cache?.urls() ?: return
        while (it.hasNext()) if (it.next() == url) it.remove()
    }

    companion object {
        const val HTTP_CACHE_BYTES = 250L * 1024 * 1024
        const val RANGE_CACHE_BYTES = 50L * 1024 * 1024

        @Volatile private var instance: AppGraph? = null

        fun get(context: Context): AppGraph =
            instance ?: synchronized(this) { instance ?: AppGraph(context.applicationContext).also { instance = it } }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) = cont.resume(response)
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation { cancel() }
}

/** In-memory caches over [GolemApi], so navigating back and forth doesn't refetch. */
class ShotRepository(val api: GolemApi, private val onForget: (Int) -> Unit = {}) {
    private val all get() = listOf(rows, shotSummaries, manifests, modules, contents, traces, listings, csvs)

    /** Forgets everything held in memory (after the disk cache was cleared). */
    fun clear() = all.forEach { it.clear() }

    private val rows = Lru<Int, ShotRow?>(1000)
    private val shotSummaries = Lru<Int, Shot>(50)
    private val manifests = Lru<Int, DischargeManifest?>(6)
    private val modules = Lru<Int, List<ModuleInfo>>(20)
    private val contents = Lru<String, ModuleContents>(40)
    private val traces = Lru<String, List<Sample>?>(40)
    private val listings = Lru<String, List<DirEntry>?>(60)
    private val csvs = Lru<String, app.golem.core.CsvSource?>(30)

    suspend fun latestNumber(): Int = api.latestNumber()

    suspend fun row(n: Int): ShotRow? = rows.getOrLoad(n) { api.row(n) }.also {
        // Still being analysed: its values will change, so don't keep it.
        if (it?.status == app.golem.core.ShotStatus.ANALYSING) rows.remove(n)
    }

    suspend fun shot(n: Int, refresh: Boolean = false): Shot {
        if (refresh) forget(n)
        return shotSummaries.getOrLoad(n) { api.shot(n) }
    }

    /** Drops what memory holds for shot [n], including "not there" answers, so a reload asks again. */
    fun forget(n: Int) {
        onForget(n)
        shotSummaries.remove(n)
        rows.remove(n)
        manifests.remove(n)
        modules.remove(n)
        listOf(contents, traces, listings, csvs).forEach { c -> c.removeIf { it.startsWith("$n/") } }
    }

    suspend fun manifest(n: Int): DischargeManifest? = manifests.getOrLoad(n) { api.manifest(n) }

    suspend fun modules(n: Int, refresh: Boolean = false): List<ModuleInfo> {
        if (refresh) modules.remove(n)
        return modules.getOrLoad(n) { api.modules(n, manifest(n)) }
    }

    suspend fun module(n: Int, id: String): ModuleInfo? = modules(n).firstOrNull { it.id == id }

    suspend fun contents(m: ModuleInfo): ModuleContents = contents.getOrLoad(m.analysisDir ?: m.id) { api.moduleContents(m) }

    suspend fun trace(n: Int, signal: String, tStart: Double?, tEnd: Double?): List<Sample>? =
        traces.getOrLoad("$n/$signal/$tStart/$tEnd") { api.trace(n, signal, tStart, tEnd) }

    suspend fun sample(path: String): List<Sample>? = traces.getOrLoad(path) { api.sampleCsv(path, null, null) }

    /** A CSV opened for windowed sampling (2 requests), kept so zooming doesn't reopen it. */
    suspend fun csv(path: String): app.golem.core.CsvSource? = csvs.getOrLoad(path) { api.csv(path) }

    suspend fun listing(dir: String): List<DirEntry>? = listings.getOrLoad(dir) { api.listing(dir) }
}

/** A tiny thread-safe LRU that also caches null results. */
class Lru<K, V>(private val max: Int) {
    private val map = object : LinkedHashMap<K, Any?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Any?>?) = size > max
    }
    private object Null

    @Suppress("UNCHECKED_CAST")
    suspend fun getOrLoad(key: K, load: suspend () -> V): V {
        synchronized(map) { map[key] }?.let { return (if (it === Null) null else it) as V }
        val v = load()
        synchronized(map) { map[key] = v ?: Null }
        return v
    }

    fun remove(key: K) = synchronized(map) { map.remove(key) }
    fun removeIf(test: (K) -> Boolean) = synchronized(map) { map.keys.removeAll(test) }
    fun clear() = synchronized(map) { map.clear() }
}
