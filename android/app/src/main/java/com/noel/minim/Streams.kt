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
    /** [availableAt]: epoch seconds before which the URL answers 403 (the length of the pre-roll
     *  ad YouTube would have shown; the PC version's yt-dlp calls it available_at). */
    class Stream(val url: String, val mime: String, val bitrate: Int, val secs: Int?, val expires: Long, val availableAt: Long = 0)

    private val cache = ConcurrentHashMap<String, Stream>()

    fun cached(vid: String): Stream? = cache[vid]?.takeIf { it.expires - nowSecs() > 120 }

    fun forget(vid: String) {
        cache.remove(vid)
    }

    /** Visitor id of an anonymous www.youtube.com page load. Without it many songs answer
     *  "Sign in to confirm you're not a bot" (yt-dlp sends one too). */
    @Volatile private var visitor: String? = null

    @Synchronized
    private fun visitorId(renew: Boolean): String? {
        if (!renew) visitor?.let { return it }
        val v = fromEndpoint() ?: fromHomePage()
        if (v != null) visitor = v else Log.w("Minim", "no visitor id")
        return v ?: visitor
    }

    /** InnerTube's own visitor_id call: a tiny JSON answer, no consent pages in the way. */
    private fun fromEndpoint(): String? = try {
        val body = JSONObject().put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", "2.20261210.01.00").put("hl", "en")))
        http.newCall(
            Request.Builder().url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .post(body.toString().toRequestBody("application/json".toMediaType())).header("User-Agent", WEB_UA).build()
        ).execute().use { r -> if (r.isSuccessful) JSONObject(r.body.string()).str("responseContext", "visitorData") else null }
    } catch (e: Exception) {
        Log.w("Minim", "visitor_id: $e")
        null
    }

    /** Fallback: the visitor id embedded in the www.youtube.com page. */
    private fun fromHomePage(): String? {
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
        return try {
            http.newBuilder().cookieJar(jar).build().newCall(Request.Builder().url("https://www.youtube.com/").header("User-Agent", WEB_UA)
                .header("Accept-Language", "en-us,en;q=0.5").build()).execute().use { r ->
                Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(r.body.string())?.groupValues?.get(1)
            }
        } catch (e: Exception) {
            Log.w("Minim", "visitor page: $e")
            null
        }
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

    /**
     * Blocking; call it off the main thread. [newVisitor]: start a new anonymous visitor first.
     * YouTube sometimes flags a visitor id, and then every stream URL it gets answers 403 until
     * the app restarts (seen 16-12-2026); the 403 retries ask for this, and the stream cache
     * (URLs of the old visitor) and idle connections go too.
     */
    fun resolve(vid: String, fresh: Boolean = false, newVisitor: Boolean = false): Stream {
        if (newVisitor) {
            Log.i("Minim", "403s on $vid: new visitor id")
            cache.clear()
            http.connectionPool.evictAll()
        }
        if (!fresh && !newVisitor) cached(vid)?.let { return it }
        var v = player(vid, visitorId(newVisitor))
        var tries = 0
        while (v.str("playabilityStatus", "status") == "LOGIN_REQUIRED" && tries++ < 3) {
            // "confirm you're not a bot": comes and goes; start a new visitor and ask again
            Log.i("Minim", "bot check for $vid, new visitor id ($tries)")
            Thread.sleep(400L * tries)
            v = player(vid, visitorId(true))
        }
        val status = v.str("playabilityStatus", "status")
        if (status != "OK") throw Exception(v.str("playabilityStatus", "reason") ?: status ?: "unplayable")
        var wait = adWait(v)
        if (wait > 0) {
            // this visitor gets a pre-roll ad, so the audio stays locked for its length: a fresh
            // visitor often gets none
            val v2 = runCatching { player(vid, visitorId(true)) }.getOrNull()
            if (v2 != null && v2.str("playabilityStatus", "status") == "OK" && adWait(v2) < wait) {
                v = v2
                wait = adWait(v2)
            }
            Log.i("Minim", "ad slot for $vid: audio opens in ${wait}s")
        }
        val formats = v.arr("streamingData", "adaptiveFormats").list().filter {
            (it.str("mimeType") ?: "").startsWith("audio/") && it.str("url") != null
        }
        // the original audio track when a song has dubbed ones
        val orig = formats.filter { it.obj("audioTrack")?.let { t -> t.optBoolean("audioIsDefault", false) } ?: true }
        val best = (orig.ifEmpty { formats }).maxByOrNull { (it.at("bitrate") as? Number)?.toInt() ?: 0 } ?: throw Exception("no audio stream")
        val url = best.str("url")!!
        val expires = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull() ?: (nowSecs() + 5 * 3600)
        val secs = v.str("videoDetails", "lengthSeconds")?.toIntOrNull()
        val s = Stream(url, best.str("mimeType") ?: "", (best.at("bitrate") as? Number)?.toInt() ?: 0, secs, expires, if (wait > 0) nowSecs() + wait + 1 else 0)
        cache[vid] = s
        if (cache.size > 200) cache.entries.filter { it.value.expires < nowSecs() }.forEach { cache.remove(it.key) }
        Log.i("Minim", "resolved $vid ${s.mime} ${s.bitrate / 1000} kbps")
        return s
    }

    /** Seconds of pre-roll ads in a player answer (adPlacements / adSlots before the content),
     *  using the skip offset when an ad can be skipped. Same rule as yt-dlp. */
    private fun adWait(v: JSONObject): Int {
        val ads = mutableListOf<JSONObject>()
        v.optJSONArray("adPlacements")?.let { a ->
            for (i in 0 until a.length()) {
                val r = a.optJSONObject(i)?.optJSONObject("adPlacementRenderer") ?: continue
                if (r.optJSONObject("config")?.optJSONObject("adPlacementConfig")?.optString("kind") != "AD_PLACEMENT_KIND_START") continue
                r.optJSONObject("renderer")?.optJSONObject("instreamVideoAdRenderer")?.let { ads.add(it) }
            }
        }
        v.optJSONArray("adSlots")?.let { a ->
            for (i in 0 until a.length()) {
                val r = a.optJSONObject(i)?.optJSONObject("adSlotRenderer") ?: continue
                if (r.optJSONObject("adSlotMetadata")?.optString("triggerEvent") != "SLOT_TRIGGER_EVENT_BEFORE_CONTENT") continue
                val rc = r.optJSONObject("fulfillmentContent")?.optJSONObject("fulfilledLayout")
                    ?.optJSONObject("playerBytesAdLayoutRenderer")?.optJSONObject("renderingContent") ?: continue
                rc.optJSONObject("instreamVideoAdRenderer")?.let { ads.add(it) }
                rc.optJSONObject("playerBytesSequentialLayoutRenderer")?.optJSONArray("sequentialLayouts")?.let { seq ->
                    for (j in 0 until seq.length()) seq.optJSONObject(j)?.optJSONObject("playerBytesAdLayoutRenderer")
                        ?.optJSONObject("renderingContent")?.optJSONObject("instreamVideoAdRenderer")?.let { ads.add(it) }
                }
            }
        }
        var total = 0
        for (ad in ads) {
            val skip = if (ad.has("skipOffsetMilliseconds")) ad.optDouble("skipOffsetMilliseconds") / 1000 else null
            val len = Uri.parse("x://a/?" + ad.optString("playerVars")).getQueryParameter("length_seconds")?.toIntOrNull()
            total += kotlin.math.ceil(skip ?: len?.toDouble() ?: 0.0).toInt()
        }
        return total
    }

    companion object {
        /** Sleep until an epoch second (a stream's availableAt); interruptible like an I/O wait. */
        fun waitUntil(at: Long) {
            val ms = at * 1000 - System.currentTimeMillis()
            if (ms <= 0) return
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                throw java.io.InterruptedIOException()
            }
        }

        const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36"
        private const val VERSION = "1.02"
        private const val OS_VERSION = "26.5.23O471"
    }
}
