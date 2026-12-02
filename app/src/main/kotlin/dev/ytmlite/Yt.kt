package dev.ytmlite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val duration: String,
    val thumb: String?,
)

/**
 * Gọi InnerTube của YouTube Music giống ytm-rs (src/ytmapi.rs, src/ytm.rs, src/innertube.rs):
 * - Tìm kiếm: client WEB_REMIX, bộ lọc "Songs".
 * - Lấy link nhạc: client VISIONOS, ưu tiên AAC itag 140; nếu bị cắt (PO token) thì HLS itag 234.
 */
object Yt {
    const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
    private const val ORIGIN = "https://music.youtube.com"
    private const val FALLBACK_VERSION = "1.20261006.10.00"
    private const val CONSENT = "SOCS=CAISAiAD"
    private const val SONGS_FILTER = "EgWKAQIIAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // ---------------------------------------------------------------- phiên (version + visitor)

    private class Web(val version: String, val visitor: String, val at: Long)

    private var web: Web? = null
    private val lock = Mutex()

    private suspend fun web(fresh: Boolean = false): Web = lock.withLock {
        val cached = web
        if (!fresh && cached != null && System.currentTimeMillis() - cached.at < 24 * 3600_000L) {
            return cached
        }
        val next = withContext(Dispatchers.IO) { readWeb() }
        web = next
        next
    }

    private fun readWeb(): Web {
        val req = Request.Builder().url(ORIGIN)
            .header("User-Agent", UA)
            .header("Cookie", CONSENT)
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val cookie = r.headers("Set-Cookie")
                .firstOrNull { it.startsWith("__Secure-YEC=") }
                ?.substringAfter('=')?.substringBefore(';')
                ?.takeIf { it.isNotEmpty() }
            val html = r.body?.string().orEmpty()
            val visitor = cookie
                ?: between(html, "\"VISITOR_DATA\":\"", "\"")
                ?: throw IOException("Không lấy được visitor ID")
            val version = between(html, "\"INNERTUBE_CLIENT_VERSION\":\"", "\"") ?: FALLBACK_VERSION
            return Web(version, visitor, System.currentTimeMillis())
        }
    }

    private fun between(s: String, a: String, b: String): String? {
        val i = s.indexOf(a).takeIf { it >= 0 }?.plus(a.length) ?: return null
        val j = s.indexOf(b, i).takeIf { it >= 0 } ?: return null
        return s.substring(i, j).takeIf { it.isNotEmpty() }
    }

    private fun gl(): String = Locale.getDefault().country.ifEmpty { "US" }

    private fun post(url: String, body: JSONObject, vararg headers: Pair<String, String>): JSONObject {
        val b = Request.Builder().url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        headers.forEach { b.header(it.first, it.second) }
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return JSONObject(r.body?.string().orEmpty())
        }
    }

    // ---------------------------------------------------------------- tìm kiếm

    suspend fun search(query: String): List<Track> = withContext(Dispatchers.IO) {
        val resp = try {
            searchOnce(query, web())
        } catch (e: IOException) {
            searchOnce(query, web(fresh = true))
        }
        parseSearch(resp)
    }

    private fun searchOnce(query: String, w: Web): JSONObject {
        val tz = TimeZone.getDefault()
        val client = JSONObject()
            .put("clientName", "WEB_REMIX")
            .put("clientVersion", w.version)
            .put("platform", "DESKTOP")
            .put("originalUrl", ORIGIN)
            .put("visitorData", w.visitor)
            .put("hl", "en")
            .put("gl", gl())
            .put("timeZone", tz.id)
            .put("utcOffsetMinutes", tz.rawOffset / 60_000)
        val body = JSONObject()
            .put(
                "context", JSONObject()
                    .put("client", client)
                    .put("request", JSONObject().put("useSsl", true))
                    .put("user", JSONObject().put("lockedSafetyMode", false))
            )
            .put("query", query)
            .put("params", SONGS_FILTER)
        return post(
            "$ORIGIN/youtubei/v1/search?prettyPrint=false", body,
            "User-Agent" to UA,
            "Origin" to ORIGIN,
            "X-Origin" to ORIGIN,
            "Referer" to ORIGIN,
            "X-YouTube-Client-Name" to "67",
            "X-YouTube-Client-Version" to w.version,
            "X-Goog-Visitor-Id" to w.visitor,
            "Cookie" to CONSENT,
        )
    }

    private fun Any?.at(vararg keys: Any): Any? {
        var cur: Any? = this
        for (k in keys) {
            cur = when {
                cur is JSONObject && k is String -> cur.opt(k)
                cur is JSONArray && k is Int -> cur.opt(k)
                else -> return null
            }
        }
        return cur
    }

    private fun parseSearch(root: JSONObject): List<Track> {
        val sections = root.at(
            "contents", "tabbedSearchResultsRenderer", "tabs", 0, "tabRenderer",
            "content", "sectionListRenderer", "contents"
        ) as? JSONArray ?: return emptyList()
        val out = LinkedHashMap<String, Track>()
        for (i in 0 until sections.length()) {
            val rows = sections.at(i, "musicShelfRenderer", "contents") as? JSONArray ?: continue
            for (j in 0 until rows.length()) {
                val r = rows.at(j, "musicResponsiveListItemRenderer") as? JSONObject ?: continue
                val id = r.at("playlistItemData", "videoId") as? String ?: continue
                val flex = "musicResponsiveListItemFlexColumnRenderer"
                val title = r.at("flexColumns", 0, flex, "text", "runs", 0, "text") as? String ?: continue
                val runs = r.at("flexColumns", 1, flex, "text", "runs") as? JSONArray
                val artist = StringBuilder()
                var duration = ""
                if (runs != null) {
                    var inArtists = true
                    for (k in 0 until runs.length()) {
                        val t = runs.optJSONObject(k)?.optString("text").orEmpty()
                        if (t.trim() == "•") inArtists = false
                        else if (inArtists) artist.append(t)
                        if (DURATION.matches(t.trim())) duration = t.trim()
                    }
                }
                val thumbs = r.at("thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails") as? JSONArray
                val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")?.takeIf { it.isNotEmpty() }
                out.putIfAbsent(id, Track(id, title, artist.toString().trim(), duration, thumb))
            }
        }
        return out.values.toList()
    }

    private val DURATION = Regex("\\d+:\\d{2}(:\\d{2})?")

    // ---------------------------------------------------------------- link phát

    private class Cached(val url: String, val until: Long)

    private val urls = ConcurrentHashMap<String, Cached>()

    /** Link âm thanh của [id]: AAC trực tiếp, hoặc (hls = true) playlist HLS âm thanh itag 234. */
    suspend fun resolve(id: String, hls: Boolean): String = withContext(Dispatchers.IO) {
        val key = "$id/$hls"
        urls[key]?.takeIf { it.until > System.currentTimeMillis() }?.let { return@withContext it.url }
        val url = try {
            resolveOnce(id, hls, web())
        } catch (e: IOException) {
            resolveOnce(id, hls, web(fresh = true))
        }
        urls[key] = Cached(url, System.currentTimeMillis() + 20 * 60_000L)
        url
    }

    private fun resolveOnce(id: String, hls: Boolean, w: Web): String {
        val client = JSONObject()
            .put("clientName", "VISIONOS")
            .put("clientVersion", "1.02")
            .put("deviceMake", "Apple")
            .put("deviceModel", "RealityDevice17,1")
            .put("userAgent", UA)
            .put("osName", "visionOS")
            .put("osVersion", "26.5.23O471")
            .put("hl", "en")
            .put("gl", gl())
            .put("visitorData", w.visitor)
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val resp = post(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body,
            "User-Agent" to UA,
            "X-YouTube-Client-Name" to "101",
            "X-YouTube-Client-Version" to "1.02",
            "X-Goog-Visitor-Id" to w.visitor,
            "Origin" to "https://www.youtube.com",
        )
        val status = resp.optJSONObject("playabilityStatus")
        if (status?.optString("status") != "OK") {
            throw IOException(status?.optString("reason")?.ifEmpty { null } ?: "Bài không phát được")
        }
        val sd = resp.optJSONObject("streamingData") ?: throw IOException("Không có dữ liệu phát")
        if (!hls) {
            val formats = sd.optJSONArray("adaptiveFormats") ?: JSONArray()
            for (itag in intArrayOf(140, 139)) {
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    if (f.optInt("itag") == itag) {
                        f.optString("url").takeIf { it.isNotEmpty() }?.let { return it }
                    }
                }
            }
            throw IOException("Không có luồng AAC")
        }
        val manifest = sd.optString("hlsManifestUrl").takeIf { it.isNotEmpty() }
            ?: throw IOException("Không có HLS")
        val master = http.newCall(Request.Builder().url(manifest).header("User-Agent", UA).build())
            .execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                r.body?.string().orEmpty()
            }
        val line = master.lineSequence().firstOrNull {
            it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("GROUP-ID=\"234\"")
        } ?: throw IOException("Không có audio HLS 234")
        return between(line, "URI=\"", "\"") ?: throw IOException("HLS thiếu URI")
    }
}
