package io.github.twyora.douyinenhancer.utils

import com.highcapable.yukihookapi.YukiHook
import com.highcapable.yukihookapi.hook.log.YLog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Resolves a GeoNames id (stored in `Aweme.city` for overseas videos) into a place string
 * such as "美国-加利福尼亚州-克恩县" using the Wikidata Query Service (property P1566).
 *
 * Results are cached in memory and persisted to sharedFiles so each id is requested at most
 * once. The network call runs on a worker thread with a bounded wait, because the hook
 * callback is invoked on the main thread.
 */
object ForeignRegionResolver {
    private const val TAG = "ForeignRegionResolver"
    private const val CACHE_FILE = "douyinenhancer_foreign_region.json"
    private const val ENDPOINT = "https://query-next.wikidata.org/sparql"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36 Edg/159.0.0.0"
    private const val API_USER_AGENT = "query-service-ui (https://query-next.wikidata.org)"
    private const val CONNECT_TIMEOUT_MS = 3000
    private const val READ_TIMEOUT_MS = 5000
    private const val JOIN_TIMEOUT_MS = 6000L
    private const val NEGATIVE_TTL_MS = 10 * 60 * 1000L

    private val cache = ConcurrentHashMap<String, String>()
    private val negativeUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var diskLoaded = false

    fun resolve(geonameId: String?): String? {
        val id = geonameId?.trim().orEmpty()
        if (id.isEmpty() || id.any { !it.isDigit() }) return null

        cache[id]?.let { return it }
        ensureDiskLoaded()
        cache[id]?.let { return it }

        val now = System.currentTimeMillis()
        val until = negativeUntil[id]
        if (until != null && until > now) return null

        synchronized(this) {
            cache[id]?.let { return it }
            val fetched = fetchAwait(id)
            if (fetched != null) {
                cache[id] = fetched
                negativeUntil.remove(id)
                saveDisk()
                YLog.info("$TAG: $id -> $fetched")
                return fetched
            }
            negativeUntil[id] = System.currentTimeMillis() + NEGATIVE_TTL_MS
            YLog.warn("$TAG: no result for $id")
        }
        return null
    }

    private fun queryFor(id: String): String =
        """SELECT (CONCAT(?countryLabel, "-", ?stateLabel, "-", ?countyLabel) AS ?place)
WHERE {
{
SELECT ?countryLabel ?stateLabel ?countyLabel
WHERE {
?county wdt:P1566 "$id" .
OPTIONAL { ?county wdt:P17 ?country . }
OPTIONAL { ?county wdt:P131 ?state . }
SERVICE wikibase:label {
bd:serviceParam wikibase:language "zh-hans,zh,en".
}
}
}
}""".trimIndent()

    private fun fetchAwait(id: String): String? {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            result.set(fetch(id))
        }, "dy-foreign-region")
        worker.isDaemon = true
        worker.start()
        worker.join(JOIN_TIMEOUT_MS)
        return if (worker.isAlive) null else result.get()
    }

    private fun fetch(id: String): String? = runCatching {
        val url = URL("$ENDPOINT?format=json&query=" + URLEncoder.encode(queryFor(id), "UTF-8"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/sparql-results+json")
            setRequestProperty("api-user-agent", API_USER_AGENT)
            setRequestProperty("User-Agent", USER_AGENT)
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                YLog.warn("$TAG: HTTP $code for $id")
                return@runCatching null
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val binding = JSONObject(body)
                .optJSONObject("results")
                ?.optJSONArray("bindings")
                ?.optJSONObject(0)
            binding?.optJSONObject("place")?.optString("value")?.takeIf { it.isNotBlank() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun ensureDiskLoaded() {
        if (diskLoaded) return
        synchronized(this) {
            if (diskLoaded) return
            runCatching {
                if (CACHE_FILE in YukiHook.Module.sharedFiles.list()) {
                    val text = YukiHook.Module.sharedFiles.readText(CACHE_FILE, Charsets.UTF_8)
                    val json = JSONObject(text)
                    for (key in json.keys()) {
                        val value = json.optString(key)
                        if (key.isNotBlank() && value.isNotBlank()) {
                            cache[key] = value
                        }
                    }
                }
            }.onFailure { YLog.warn("$TAG: load cache failed: ${it.message}") }
            diskLoaded = true
        }
    }

    private fun saveDisk() {
        runCatching {
            val json = JSONObject()
            cache.forEach { (key, value) -> json.put(key, value) }
            YukiHook.Module.sharedFiles.writeBytes(
                CACHE_FILE,
                json.toString().toByteArray(Charsets.UTF_8)
            )
        }.onFailure { YLog.warn("$TAG: save cache failed: ${it.message}") }
    }
}
