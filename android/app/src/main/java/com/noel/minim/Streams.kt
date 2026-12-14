package com.noel.minim

import android.net.Uri
import android.util.Log
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Audio stream URLs from InnerTube's visionOS client: it answers with plain https URLs (no
 * signature cipher, no "n" challenge, no PO token), which is what the PC version's yt-dlp helper
 * also leans on. So the phone needs no JavaScript engine and no extractor library.
 */
class Streams(private val http: OkHttpClient) {
    class Stream(val url: String, val mime: String, val bitrate: Int, val secs: Int?, val expires: Long)

    private val cache = ConcurrentHashMap<String, Stream>()

    fun cached(vid: String): Stream? = cache[vid]?.takeIf { it.expires - nowSecs() > 120 }

    fun forget(vid: String) {
        cache.remove(vid)
    }

    /** Visitor id of an anonymous www.youtube.com page load. Without it many songs answer
     *  "Sign in to confirm you're not a bot" (yt-dlp sends one too). */
    @Volatile private var visitor: String? = null

    private fun visitorId(renew: Boolean): String? {
        if (!renew) visitor?.let { return it }
        // the EU consent redirects set cookies and expect them back, so this call gets its own jar
        val jar = object : CookieJar {
            val all = mutableListOf<Cookie>()
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                all.removeAll { c -> cookies.any { it.name == c.name } }
                all.addAll(cookies)
            }
            override fun loadForRequest(url: HttpUrl): List<Cookie> = all.filter { it.matches(url) } +
                Cookie.Builder().name("SOCS").value("CAI").domain("youtube.com").build()
        }
        val v = try {
            http.newBuilder().cookieJar(jar).build().newCall(Request.Builder().url("https://www.youtube.com/").header("User-Agent", WEB_UA)
                .header("Accept-Language", "en-us,en;q=0.5").build()).execute().use { r ->
                Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(r.body.string())?.groupValues?.get(1)
            }
        } catch (e: Exception) {
            Log.w("Minim", "visitor id: $e")
            null
        }
        if (v != null) visitor = v
        return v ?: visitor
    }

    private fun player(vid: String, visitor: String?): JSONObject {
        val client = JSONObject().put("clientName", "VISIONOS").put("clientVersion", VERSION).put("deviceMake", "Apple")
            .put("deviceModel", "RealityDevice17,1").put("userAgent", UA).put("osName", "visionOS").put("osVersion", OS_VERSION)
            .put("hl", "en").put("timeZone", "UTC").put("utcOffsetMinutes", 0)
        visitor?.let { client.put("visitorData", it) }
        val body = JSONObject().put("context", JSONObject().put("client", client)).put("videoId", vid)
            .put("contentCheckOk", true).put("racyCheckOk", true)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS")))
        val req = Request.Builder().url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", UA).header("X-YouTube-Client-Name", "101").header("X-YouTube-Client-Version", VERSION)
            .header("Origin", "https://www.youtube.com")
        visitor?.let { req.header("X-Goog-Visitor-Id", it) }
        return http.newCall(req.build()).execute().use { r ->
            if (r.code >= 400) throw Exception("player HTTP ${r.code}")
            JSONObject(r.body.string())
        }
    }

    /** Blocking; call it off the main thread. */
    fun resolve(vid: String, fresh: Boolean = false): Stream {
        if (!fresh) cached(vid)?.let { return it }
        var v = player(vid, visitorId(false))
        if (v.str("playabilityStatus", "status") == "LOGIN_REQUIRED") {
            // a stale or flagged visitor: start a new one and ask once more
            Log.i("Minim", "bot check for $vid, new visitor id")
            v = player(vid, visitorId(true))
        }
        val status = v.str("playabilityStatus", "status")
        if (status != "OK") throw Exception(v.str("playabilityStatus", "reason") ?: status ?: "unplayable")
        val formats = v.arr("streamingData", "adaptiveFormats").list().filter {
            (it.str("mimeType") ?: "").startsWith("audio/") && it.str("url") != null
        }
        // the original audio track when a song has dubbed ones
        val orig = formats.filter { it.obj("audioTrack")?.let { t -> t.optBoolean("audioIsDefault", false) } ?: true }
        val best = (orig.ifEmpty { formats }).maxByOrNull { (it.at("bitrate") as? Number)?.toInt() ?: 0 } ?: throw Exception("no audio stream")
        val url = best.str("url")!!
        val expires = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull() ?: (nowSecs() + 5 * 3600)
        val secs = v.str("videoDetails", "lengthSeconds")?.toIntOrNull()
        val s = Stream(url, best.str("mimeType") ?: "", (best.at("bitrate") as? Number)?.toInt() ?: 0, secs, expires)
        cache[vid] = s
        if (cache.size > 200) cache.entries.filter { it.value.expires < nowSecs() }.forEach { cache.remove(it.key) }
        Log.i("Minim", "resolved $vid ${s.mime} ${s.bitrate / 1000} kbps")
        return s
    }

    companion object {
        const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36"
        private const val VERSION = "1.02"
        private const val OS_VERSION = "26.5.23O471"
    }
}
