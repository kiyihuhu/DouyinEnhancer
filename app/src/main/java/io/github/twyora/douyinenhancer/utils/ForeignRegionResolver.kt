package io.github.twyora.douyinenhancer.utils

import com.highcapable.yukihookapi.YukiHook
import com.highcapable.yukihookapi.hook.log.YLog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves a GeoNames id (stored in `Aweme.city` for overseas videos) into a place string
 * such as "美国-加利福尼亚州-克恩县" using the Wikidata Query Service (property P1566).
 *
 * Like the iOS DYYY tweak, lookups never block the UI thread: the hook only reads the
 * cache ([cached]) and fires a background prefetch ([prefetch]) on a cache miss. Once the
 * background fetch completes, the result is served from cache on the next bind.
 *
 * Results are cached in memory and persisted to sharedFiles so each id is requested at most
 * once per process; failed lookups are negatively cached for a short time to avoid
 * hammering the API while scrolling.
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
    private const val NEGATIVE_TTL_MS = 2 * 60 * 1000L

    private val cache = ConcurrentHashMap<String, String>()
    private val negativeUntil = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var diskLoaded = false

    /** Non-blocking cache lookup; returns the resolved place string or null on miss. */
    fun cached(language: String?, geonameId: String?): String? {
        val id = geonameId?.trim().orEmpty()
        if (id.isEmpty() || id.any { !it.isDigit() }) return null
        val lang = ForeignRegionLanguages.sanitize(language)
        val key = "$lang|$id"

        cache[key]?.let { return it }
        // 兼容旧版本只按 id 缓存的条目
        if (lang == ForeignRegionLanguages.DEFAULT) {
            cache[id]?.let { return it }
        }
        ensureDiskLoaded()
        cache[key]?.let { return it }
        if (lang == ForeignRegionLanguages.DEFAULT) {
            cache[id]?.let { return it }
        }
        return null
    }

    /**
     * Fire-and-forget background prefetch. Safe to call on every bind: in-flight requests,
     * cached results and the negative cache all deduplicate the actual network call.
     */
    fun prefetch(language: String?, geonameId: String?) {
        val id = geonameId?.trim().orEmpty()
        if (id.isEmpty() || id.any { !it.isDigit() }) return
        val lang = ForeignRegionLanguages.sanitize(language)
        val key = "$lang|$id"

        if (cache.containsKey(key)) return
        if (lang == ForeignRegionLanguages.DEFAULT && cache.containsKey(id)) return
        val now = System.currentTimeMillis()
        val until = negativeUntil[key]
        if (until != null && until > now) return
        if (!inFlight.add(key)) return

        Thread({
            try {
                val fetched = fetch(id, lang)
                if (fetched != null) {
                    cache[key] = fetched
                    negativeUntil.remove(key)
                    saveDisk()
                    YLog.info("$TAG: $key -> $fetched")
                } else {
                    negativeUntil[key] = System.currentTimeMillis() + NEGATIVE_TTL_MS
                    YLog.warn("$TAG: no result for $key")
                }
            } finally {
                inFlight.remove(key)
            }
        }, "dy-foreign-region").apply {
            isDaemon = true
            start()
        }
    }

    private fun queryFor(id: String, language: String): String =
        """SELECT (CONCAT(?countryLabel, "-", ?stateLabel, "-", ?countyLabel) AS ?place)
WHERE {
{
SELECT ?countryLabel ?stateLabel ?countyLabel
WHERE {
?county wdt:P1566 "$id" .
OPTIONAL { ?county wdt:P17 ?country . }
OPTIONAL { ?county wdt:P131 ?state . }
SERVICE wikibase:label {
bd:serviceParam wikibase:language "$language".
}
}
}
}""".trimIndent()

    private fun fetch(id: String, language: String): String? = runCatching {
        val url = URL("$ENDPOINT?format=json&query=" + URLEncoder.encode(queryFor(id, language), "UTF-8"))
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
