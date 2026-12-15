package com.noel.minim

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

private const val TAG = "Minim"
private const val BASE = "https://music.youtube.com/youtubei/v1/"
private const val KEY = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30"
const val ORIGIN = "https://music.youtube.com"
const val UA_ANON = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0"
private val JSON_TYPE = "application/json".toMediaType()

fun nowSecs(): Long = System.currentTimeMillis() / 1000
fun nowF(): Double = System.currentTimeMillis() / 1000.0

class HttpError(val code: Int, msg: String) : Exception(msg)

/** What one track reports to YouTube: the stats URLs from its player response and the client
 *  playback nonce (cpn) that every ping for the track must carry, playback and watchtime alike. */
class Play(val vid: String, val cpn: String, val playback: String, val watchtime: String?, val len: Double, val at: Double) {
    @Volatile var started = false
}

private val rng = SecureRandom()
private const val CPNA = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
fun newCpn(): String = String(CharArray(16) { CPNA[rng.nextInt(64)] })

private fun f3(x: Double) = String.format(Locale.US, "%.3f", x)

/** The watchtime params: the spans heard (st/et), the position reached (cmt) and how long the
 *  track has been open (rt). */
fun watchtimeQuery(p: Play, segs: List<Pair<Double, Double>>, state: String, last: Boolean): String {
    fun cap(t: Double) = if (p.len > 0) t.coerceIn(0.0, p.len) else t.coerceAtLeast(0.0)
    val st = segs.joinToString(",") { f3(cap(it.first)) }
    val et = segs.joinToString(",") { f3(cap(it.second)) }
    val cmt = cap(segs.lastOrNull()?.second ?: 0.0)
    val rt = String.format(Locale.US, "%.1f", nowF() - p.at)
    var q = "ver=2&c=WEB_REMIX&cpn=${p.cpn}&cmt=${f3(cmt)}&st=$st&et=$et&state=$state&rt=$rt&volume=100&muted=0"
    if (last) q += "&final=1"
    return q
}

fun withQuery(base: String, q: String): String = base + (if (base.contains('?')) "&" else "?") + q

fun cookieGet(cookie: String, name: String): String? =
    cookie.split(';').map { it.trim() }.firstNotNullOfOrNull { p -> if (p.startsWith("$name=")) p.substring(name.length + 1) else null }

/** Apply Set-Cookie lines to a cookie header. Returns the new header and the names that changed. */
fun mergeSetCookies(cookie: String, lines: List<String>): Pair<String, List<String>> {
    val jar = cookie.split(';').mapNotNull { p ->
        val i = p.indexOf('=')
        if (i <= 0) null else p.substring(0, i).trim() to p.substring(i + 1).trim()
    }.toMutableList()
    val changed = mutableListOf<String>()
    val thisYear = LocalDate.now(ZoneOffset.UTC).year
    for (line in lines) {
        val parts = line.split(';')
        val first = parts.first()
        val eq = first.indexOf('=')
        if (eq <= 0) continue
        val name = first.substring(0, eq).trim()
        val v = first.substring(eq + 1).trim()
        var gone = false
        var domainOk = true
        for (a in parts.drop(1)) {
            val i = a.indexOf('=')
            val k = (if (i < 0) a else a.substring(0, i)).trim().lowercase()
            val av = if (i < 0) "" else a.substring(i + 1).trim()
            when (k) {
                "domain" -> domainOk = av.trimStart('.').lowercase().endsWith("youtube.com")
                "max-age" -> gone = gone || (av.toLongOrNull()?.let { it <= 0 } ?: false)
                // deletions use a date in the past (usually 1970)
                "expires" -> av.split(Regex("[^0-9]+")).firstOrNull { it.length == 4 }?.toIntOrNull()?.let { y -> gone = gone || y < thisYear }
            }
        }
        if (!domainOk) continue
        val pos = jar.indexOfFirst { it.first == name }
        if (gone) {
            if (pos >= 0) {
                jar.removeAt(pos)
                changed.add("-$name")
            }
        } else if (pos >= 0) {
            if (jar[pos].second != v) {
                jar[pos] = name to v
                changed.add(name)
            }
        } else {
            jar.add(name to v)
            changed.add(name)
        }
    }
    return jar.joinToString("; ") { "${it.first}=${it.second}" } to changed
}

private fun clientVersion(): String {
    val d = LocalDate.now(ZoneOffset.UTC)
    return String.format(Locale.US, "1.%04d%02d%02d.01.00", d.year, d.monthValue, d.dayOfMonth)
}

private fun sha1Hex(s: String): String = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/** YouTube Music (InnerTube WEB_REMIX) client: the same requests the PC version makes. */
class Api(private val ctx: Context, private val http: OkHttpClient, private val prefs: Prefs) {
    @Volatile private var visitor: String? = null
    private val cookieLock = Any()

    val signedIn: Boolean get() = prefs.phoneAccount != null || prefs.cookie?.let { cookieGet(it, "__Secure-3PAPISID") } != null

    private fun headers(b: Request.Builder) {
        val phone = prefs.phoneAccount
        val cookie = prefs.cookie
        val sapisid = cookie?.let { cookieGet(it, "__Secure-3PAPISID") }
        if (phone != null) {
            // a Google account on the phone: an OAuth token instead of cookies (see PhoneAccount)
            val t = PhoneAccount.token(ctx, phone) ?: throw HttpError(401, "Google wants you to sign in again")
            b.header("User-Agent", UA_ANON)
            b.header("Accept", "*/*")
            b.header("Accept-Language", "en-US,en;q=0.5")
            b.header("X-Origin", ORIGIN)
            b.header("Origin", ORIGIN)
            b.header("Authorization", "Bearer $t")
            b.header("X-Goog-Request-Time", nowSecs().toString())
            prefs.pageId?.let { b.header("X-Goog-PageId", it) }
        } else if (cookie != null && sapisid != null) {
            b.header("User-Agent", prefs.ua ?: UA_ANON)
            b.header("Accept", "*/*")
            b.header("Accept-Language", "en-US,en;q=0.5")
            b.header("X-Goog-AuthUser", "0")
            b.header("X-Origin", ORIGIN)
            b.header("Origin", ORIGIN)
            b.header("Cookie", cookie)
            val ts = nowSecs()
            b.header("Authorization", "SAPISIDHASH ${ts}_${sha1Hex("$ts $sapisid $ORIGIN")}")
            prefs.pageId?.let { b.header("X-Goog-PageId", it) }
        } else {
            b.header("User-Agent", UA_ANON)
            b.header("Accept", "*/*")
            b.header("Origin", ORIGIN)
        }
        visitor?.takeIf { it.isNotEmpty() }?.let { b.header("X-Goog-Visitor-Id", it) }
    }

    /** ytcfg VISITOR_DATA, fetched once (anonymous page load, no cookies) */
    private fun ensureVisitor() {
        if (visitor != null) return
        var v = ""
        try {
            http.newCall(Request.Builder().url(ORIGIN).header("User-Agent", UA_ANON).header("Accept", "*/*").build()).execute().use { r ->
                val t = r.body.string()
                val i = t.indexOf("\"VISITOR_DATA\":\"")
                if (i >= 0) {
                    val rest = t.substring(i + 16)
                    val j = rest.indexOf('"')
                    if (j >= 0) v = rest.substring(0, j)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "visitor: $e")
        }
        visitor = v
    }

    private fun takeCookies(url: String, lines: List<String>) {
        if (lines.isEmpty() || !Regex("^https://[^/]*youtube\\.com/").containsMatchIn(url)) return
        synchronized(cookieLock) {
            val cur = prefs.cookie ?: return
            val (c, changed) = mergeSetCookies(cur, lines)
            if (changed.isEmpty()) return
            Log.i(TAG, "cookies rotated ${changed.joinToString(" ")}")
            prefs.cookie = c
        }
    }

    fun post(endpoint: String, body: JSONObject, extra: String = ""): JSONObject {
        ensureVisitor()
        val user = JSONObject()
        prefs.pageId?.let { user.put("onBehalfOfUser", it) }
        body.put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", clientVersion()).put("hl", "en")).put("user", user))
        // the API key goes with cookie sessions only (an OAuth token carries its own project)
        val key = if (prefs.phoneAccount == null && signedIn) "&key=$KEY" else ""
        val url = BASE + endpoint + "?alt=json&prettyPrint=false" + key + extra
        return retryingToken {
            val b = Request.Builder().url(url).post(body.toString().toRequestBody(JSON_TYPE))
            headers(b)
            http.newCall(b.build()).execute().use { r ->
                takeCookies(url, r.headers("Set-Cookie"))
                val text = r.body.string()
                val v = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                if (r.code >= 400) throw HttpError(r.code, "HTTP ${r.code}: ${v.str("error", "message") ?: ""}")
                v
            }
        }
    }

    private fun getAuth(url: String): Int = retryingToken {
        val b = Request.Builder().url(url).get()
        headers(b)
        http.newCall(b.build()).execute().use { r ->
            takeCookies(url, r.headers("Set-Cookie"))
            if (r.code == 401 && prefs.phoneAccount != null) throw HttpError(401, "HTTP 401")
            r.code
        }
    }

    /** A phone-account token Google refuses (expired early, revoked) is dropped and asked for once more. */
    private fun <T> retryingToken(call: () -> T): T {
        try {
            return call()
        } catch (e: HttpError) {
            if (e.code != 401 || prefs.phoneAccount == null) throw e
            Log.w(TAG, "token refused, getting a new one")
            PhoneAccount.invalidate(ctx)
            return call()
        }
    }

    // ------------------------------------------------------------ endpoints
    fun browse(id: String): Page = parsePage(post("browse", JSONObject().put("browseId", id)))

    /** Next part of a long list. */
    fun more(c: Cont): Page = parsePage(
        when (c) {
            is Cont.Token -> post("browse", JSONObject().put("continuation", c.t))
            is Cont.CToken -> post("browse", JSONObject(), "&ctoken=${c.t}&continuation=${c.t}&type=next")
        }
    )

    fun home(): Page {
        val page = browse("FEmusic_home")
        repeat(3) {
            val c = page.moreSections ?: return page
            page.moreSections = null
            try {
                val p = more(c)
                page.sections.addAll(p.sections)
                page.moreSections = p.moreSections
            } catch (e: Exception) {
                Log.w(TAG, "home continuation $e")
                return page
            }
        }
        return page
    }

    fun search(q: String): Page = parsePage(post("search", JSONObject().put("query", q)))

    fun album(id: String): Page = browse(id).also { fillAlbum(it, id) }

    fun library(): Page {
        val page = Page()
        for ((bid, title) in listOf("FEmusic_liked_playlists" to "Playlists", "FEmusic_liked_albums" to "Albums", "FEmusic_library_corpus_artists" to "Artists")) {
            try {
                val items = browse(bid).sections.flatMap { it.items }.toMutableList()
                if (title == "Playlists" && items.none { it.id == "VLLM" })
                    items.add(0, Item(kind = Kind.Playlist, id = "VLLM", title = "Liked music", sub = "Auto playlist"))
                page.sections.add(Section(title, items, Style.Grid))
            } catch (e: Exception) {
                if (title == "Playlists") throw e
                Log.w(TAG, "library $bid: $e")
            }
        }
        return page
    }

    /** The "next" endpoint: a radio / mix as a list of songs. */
    fun watch(vid: String?, playlist: String?): List<Item> {
        val body = JSONObject().put("enablePersistentPlaylistPanel", true).put("isAudioOnly", true)
            .put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL").put("params", "wAEB")
        vid?.let { body.put("videoId", it) }
        playlist?.let { body.put("playlistId", it) }
        return parsePage(post("next", body)).sections.flatMap { it.items }.filter { it.kind == Kind.Song && it.ok }
    }

    fun radio(vid: String): List<Item> = watch(vid, "RDAMVM$vid")

    /** Like state of one song (the web player asks the same "next" endpoint). */
    fun likeStatus(vid: String): Boolean? {
        val v = post(
            "next",
            JSONObject().put("videoId", vid).put("enablePersistentPlaylistPanel", true).put("isAudioOnly", true)
                .put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
                .put("watchEndpointMusicSupportedConfigs", JSONObject().put("watchEndpointMusicConfig", JSONObject().put("hasPersistentPlaylistPanel", true).put("musicVideoType", "MUSIC_VIDEO_TYPE_ATV")))
        )
        return (v.at("playerOverlays", "playerOverlayRenderer", "actions")?.let { find(it, "likeStatus", 8) } as? String)?.let { it == "LIKE" }
    }

    fun rate(vid: String, like: Boolean) {
        post(if (like) "like/like" else "like/removelike", JSONObject().put("target", JSONObject().put("videoId", vid)))
    }

    fun addToPlaylist(pid: String, vids: List<String>) {
        val actions = JSONArray()
        vids.forEach { actions.put(JSONObject().put("action", "ACTION_ADD_VIDEO").put("addedVideoId", it).put("dedupeOption", "DEDUPE_OPTION_SKIP")) }
        val r = post("browse/edit_playlist", JSONObject().put("playlistId", pid.removePrefix("VL")).put("actions", actions))
        val s = r.str("status")
        if (s != null && !s.contains("SUCCEEDED")) throw Exception(s)
    }

    /** Playlists the account can add songs to. */
    fun myPlaylists(): List<Item> = browse("FEmusic_liked_playlists").sections.flatMap { it.items }
        .filter { it.kind == Kind.Playlist && it.id != "VLLM" && !it.id.startsWith("VLRD") && !it.id.startsWith("VLSE") }

    /** One `player` call per track: the two stats URLs plus a fresh cpn. Reports nothing yet. */
    fun playTracking(vid: String): Play {
        val sts = nowSecs() / 86400 - 1
        val v = post("player", JSONObject().put("video_id", vid).put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("signatureTimestamp", sts))))
        val playback = v.str("playbackTracking", "videostatsPlaybackUrl", "baseUrl") ?: throw Exception("no tracking url")
        val watchtime = v.str("playbackTracking", "videostatsWatchtimeUrl", "baseUrl")
        val len = v.str("videoDetails", "lengthSeconds")?.toDoubleOrNull() ?: 0.0
        return Play(vid, newCpn(), playback, watchtime, len, nowF())
    }

    /** The "it was played" ping: this is what creates the history entry. Sent once per track. */
    @Synchronized
    fun reportPlay(p: Play) {
        if (p.started) return
        val st = getAuth(withQuery(p.playback, "ver=2&c=WEB_REMIX&cpn=${p.cpn}"))
        if (st >= 400) throw HttpError(st, "HTTP $st")
        p.started = true
        Log.i(TAG, "history reported ${p.vid}")
    }

    /** How much of the track was really heard: YouTube only credits listening time it is told about. */
    fun reportWatchtime(p: Play, segs: List<Pair<Double, Double>>, state: String, last: Boolean) {
        reportPlay(p)
        val base = p.watchtime ?: throw Exception("no watchtime url")
        if (segs.isEmpty()) return
        val code = getAuth(withQuery(base, watchtimeQuery(p, segs, state, last)))
        if (code >= 400) throw HttpError(code, "HTTP $code")
    }

    /** (logged in, account name). A revoked session answers 401 (brand channel) or logged_in=0. */
    fun check(): Pair<Boolean, String?> {
        val r = try {
            post("account/account_menu", JSONObject())
        } catch (e: HttpError) {
            if (e.code == 401) return false to null
            throw e
        }
        var li: String? = null
        for (s in r.arr("responseContext", "serviceTrackingParams").list())
            for (p in s.arr("params").list()) if (p.str("key") == "logged_in") li = p.str("value")
        if (li == "0") return false to null
        val name = r.at("actions", 0, "openPopupAction", "popup", "multiPageMenuRenderer", "header", "activeAccountHeaderRenderer", "accountName")?.let { text(it) }
        return true to name
    }

    data class Account(val name: String, val handle: String, val pageId: String?)

    /** Channels this login can switch to. */
    fun accounts(): List<Account> {
        val r = post("account/accounts_list", JSONObject())
        val items = mutableListOf<Any>()
        collectKey(r, "accountItem", items)
        return items.map { it ->
            val page = it.arr("serviceEndpoint", "selectActiveIdentityEndpoint", "supportedTokens").list()
                .firstNotNullOfOrNull { t -> t.str("pageIdToken", "pageId") }
            Account(text(it.at("accountName")), text(it.at("channelHandle")), page)
        }
    }
}
