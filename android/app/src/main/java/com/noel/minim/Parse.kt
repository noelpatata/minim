package com.noel.minim

import org.json.JSONArray
import org.json.JSONObject

// Generic InnerTube parsers, a port of the PC version's api.rs (same renderers, same rules).

/** Walk a JSON path of keys (String) and indexes (Int); null when any step is missing. */
fun Any?.at(vararg path: Any): Any? {
    var v: Any? = this
    for (p in path) {
        v = when {
            p is String && v is JSONObject -> v.opt(p)
            p is Int && v is JSONArray -> v.opt(p)
            else -> return null
        }
        if (v == JSONObject.NULL) return null
    }
    return v
}

fun Any?.str(vararg path: Any): String? = at(*path) as? String
fun Any?.obj(vararg path: Any): JSONObject? = at(*path) as? JSONObject
fun Any?.arr(vararg path: Any): JSONArray? = at(*path) as? JSONArray

fun JSONArray?.list(): List<Any> = if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it)?.takeIf { x -> x != JSONObject.NULL } }

fun text(v: Any?): String {
    v.str("simpleText")?.let { return it }
    v.arr("runs")?.let { r -> return r.list().joinToString("") { it.str("text") ?: "" } }
    v.str("content")?.let { return it }
    return ""
}

private fun runs(v: Any?): List<Any> = v.arr("runs").list()

private fun pageType(nav: Any?): String =
    nav.str("browseEndpoint", "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType") ?: ""

/** First value stored under [key], depth-first, at most [depth] levels down. */
fun find(v: Any?, key: String, depth: Int): Any? {
    when (v) {
        is JSONObject -> {
            v.opt(key)?.let { if (it != JSONObject.NULL) return it }
            if (depth == 0) return null
            for (k in v.keys()) find(v.opt(k), key, depth - 1)?.let { return it }
        }
        is JSONArray -> if (depth > 0) for (x in v.list()) find(x, key, depth - 1)?.let { return it }
    }
    return null
}

fun collectKey(v: Any?, key: String, out: MutableList<Any>) {
    when (v) {
        is JSONObject -> for (k in v.keys()) {
            val x = v.opt(k) ?: continue
            if (k == key) out.add(x) else collectKey(x, key, out)
        }
        is JSONArray -> v.list().forEach { collectKey(it, key, out) }
    }
}

private fun bestThumb(v: Any?): String? {
    val t = find(v, "thumbnails", 6) as? JSONArray ?: return null
    val best = t.list().filter { it.str("url") != null }.maxByOrNull { (it.at("width") as? Number)?.toInt() ?: 0 } ?: return null
    val u = best.str("url")!!
    return if (u.startsWith("//")) "https:$u" else u
}

fun parseDur(t0: String): Int? {
    val t = t0.trim()
    if (t.isEmpty() || !t.contains(':') || !t.all { it.isDigit() || it == ':' }) return null
    var v = 0
    for (p in t.split(':')) v = v * 60 + (p.toIntOrNull() ?: return null)
    return v
}

private val TYPES = setOf("Song", "Video", "Episode", "Podcast", "Album", "Single", "EP", "Playlist", "Artist", "Profile", "Audiobook")

/** Artists, album and duration from the secondary text runs of a song. */
private fun songMeta(rs: List<Any>, it: Item) {
    val artists = mutableListOf<String>()
    for (r in rs) {
        val nav = r.at("navigationEndpoint")
        val t = r.str("text") ?: ""
        when (pageType(nav)) {
            "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL" -> {
                artists.add(t)
                if (it.artistId == null) it.artistId = nav.str("browseEndpoint", "browseId")
            }
            "MUSIC_PAGE_TYPE_ALBUM" -> {
                it.album = t
                it.albumId = nav.str("browseEndpoint", "browseId")
            }
        }
    }
    val full = rs.joinToString("") { it.str("text") ?: "" }
    var firstPlain: String? = null
    for ((n, seg0) in full.split(" • ").withIndex()) {
        val seg = seg0.trim()
        if (seg.isEmpty()) continue
        val d = parseDur(seg)
        if (d != null) {
            if (it.secs == null) it.secs = d
            continue
        }
        if (n == 0 && seg in TYPES) continue
        val low = seg.lowercase()
        if (low.endsWith(" views") || low.endsWith(" plays") || low.contains("subscribers") || low.endsWith(" likes")) continue
        if (firstPlain == null && seg != it.album) firstPlain = seg
    }
    it.artists = if (artists.isEmpty()) firstPlain ?: "" else artists.joinToString(", ")
}

private fun containerKind(pt: String): Kind? = when (pt) {
    "MUSIC_PAGE_TYPE_ALBUM", "MUSIC_PAGE_TYPE_AUDIOBOOK" -> Kind.Album
    "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL", "MUSIC_PAGE_TYPE_LIBRARY_ARTIST" -> Kind.Artist
    "MUSIC_PAGE_TYPE_PLAYLIST" -> Kind.Playlist
    else -> null
}

private fun normId(kind: Kind, id: String): String = if (kind == Kind.Artist) id.removePrefix("MPLA") else id

private fun likeOf(v: Any?): Boolean? = (find(v, "likeStatus", 10) as? String)?.let { it == "LIKE" }

private val SEP = JSONObject().put("text", " • ")

private fun listItem(r: Any): Item? {
    val cols = r.arr("flexColumns").list().map { it.at("musicResponsiveListItemFlexColumnRenderer", "text") }
    val title = cols.firstOrNull()?.let { text(it) } ?: ""
    val nav = r.at("navigationEndpoint")
    val vid = r.str("playlistItemData", "videoId")
        ?: r.str("overlay", "musicItemThumbnailOverlayRenderer", "content", "musicPlayButtonRenderer", "playNavigationEndpoint", "watchEndpoint", "videoId")
        ?: cols.firstOrNull().str("runs", 0, "navigationEndpoint", "watchEndpoint", "videoId")
    val it = Item(title = title, ok = true, thumb = bestThumb(r.at("thumbnail")))
    val k = containerKind(pageType(nav))
    if (k != null) {
        it.kind = k
        it.id = normId(k, nav.str("browseEndpoint", "browseId") ?: return null)
        it.sub = cols.drop(1).map { c -> text(c) }.filter { t -> t.isNotEmpty() }.joinToString(" • ")
        return it
    }
    vid ?: return null
    it.kind = Kind.Song
    it.id = vid
    val rs = mutableListOf<Any>()
    for ((n, c) in cols.drop(1).withIndex()) {
        if (n > 0) rs.add(SEP)
        rs.addAll(runs(c))
    }
    songMeta(rs, it)
    r.at("fixedColumns", 0, "musicResponsiveListItemFixedColumnRenderer", "text")?.let { f ->
        parseDur(text(f))?.let { d -> it.secs = d }
    }
    it.ok = r.str("musicItemRendererDisplayPolicy") != "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"
    it.like = r.at("menu")?.let { m -> likeOf(m) }
    it.sub = it.artists
    return it
}

private fun twoRow(r: Any): Item? {
    val nav = r.at("navigationEndpoint")
    val it = Item(title = text(r.at("title")), sub = text(r.at("subtitle")), ok = true, thumb = bestThumb(r.at("thumbnailRenderer")))
    containerKind(pageType(nav))?.let { k ->
        it.kind = k
        it.id = normId(k, nav.str("browseEndpoint", "browseId") ?: return null)
        return it
    }
    nav.str("watchEndpoint", "videoId")?.let { v ->
        it.kind = Kind.Song
        it.id = v
        songMeta(runs(r.at("subtitle")), it)
        it.like = r.at("menu")?.let { m -> likeOf(m) }
        return it
    }
    nav.str("watchPlaylistEndpoint", "playlistId")?.let { p ->
        it.kind = Kind.Playlist
        it.id = "VL$p"
        return it
    }
    return null
}

private fun panelVideo(r: Any): Item? {
    val vid = r.str("videoId") ?: return null
    val it = Item(kind = Kind.Song, id = vid, title = text(r.at("title")), ok = r.at("unplayableText") == null, thumb = bestThumb(r.at("thumbnail")))
    songMeta(runs(r.at("longBylineText")), it)
    parseDur(text(r.at("lengthText")))?.let { d -> it.secs = d }
    it.sub = it.artists
    return it
}

private fun cardShelf(r: Any): Section {
    val items = mutableListOf<Item>()
    val nav = r.at("title", "runs", 0, "navigationEndpoint")
    val it = Item(title = text(r.at("title")), sub = text(r.at("subtitle")), ok = true, thumb = bestThumb(r.at("thumbnail")))
    val k = containerKind(pageType(nav))
    if (k != null) {
        nav.str("browseEndpoint", "browseId")?.let { id ->
            it.kind = k
            it.id = normId(k, id)
            items.add(it)
        }
    } else nav.str("watchEndpoint", "videoId")?.let { v ->
        it.kind = Kind.Song
        it.id = v
        val sub = it.sub
        songMeta(runs(r.at("subtitle")), it)
        it.sub = sub
        items.add(it)
    }
    val (more, _) = parseItems(r.at("contents"))
    // the songs under an artist / album card leave the artist out ("Song • 3:20"): it is the card's
    items.firstOrNull()?.let { top ->
        val (name, aid) = if (top.kind == Kind.Artist) top.title to top.id else top.artists to top.artistId
        for (m in more) if (m.kind == Kind.Song && m.artists.isEmpty()) {
            m.artists = name
            m.artistId = aid
            if (top.kind == Kind.Album && m.album.isEmpty()) {
                m.album = top.title
                m.albumId = top.id
            }
        }
    }
    items.addAll(more)
    return Section("Top result", items, Style.Top)
}

private fun contToken(e: Any): String? {
    val c = e.at("continuationItemRenderer") ?: return null
    c.str("continuationEndpoint", "continuationCommand", "token")?.let { return it }
    return find(c, "token", 8) as? String
}

private fun parseItems(arr: Any?): Pair<MutableList<Item>, Cont?> {
    val items = mutableListOf<Item>()
    var cont: Cont? = null
    for (e in (arr as? JSONArray).list()) {
        val it = e.at("musicResponsiveListItemRenderer")?.let { listItem(it) }
            ?: e.at("musicTwoRowItemRenderer")?.let { twoRow(it) }
            ?: e.at("playlistPanelVideoRenderer")?.let { panelVideo(it) }
            ?: e.at("playlistPanelVideoWrapperRenderer", "primaryRenderer", "playlistPanelVideoRenderer")?.let { panelVideo(it) }
        if (it != null) items.add(it) else contToken(e)?.let { t -> cont = Cont.Token(t) }
    }
    return items to cont
}

private fun oldCont(x: Any?): Cont? = x.str("continuations", 0, "nextContinuationData", "continuation")?.let { Cont.CToken(it) }

private fun section(x: Any, title: String, listKey: String, style: Style): Section {
    val (items, cont) = parseItems(x.at(listKey))
    return Section(title, items, style, cont = cont ?: oldCont(x))
}

private fun parseHeader(h: Any): Header {
    val strap = h.at("straplineTextOne")
    val hd = Header(
        title = text(h.at("title")),
        thumb = bestThumb(h.at("thumbnail")) ?: bestThumb(h.at("foregroundThumbnail")),
        author = text(strap),
        authorId = strap.str("runs", 0, "navigationEndpoint", "browseEndpoint", "browseId"),
    )
    val subtitle = text(h.at("subtitle"))
    val second = text(h.at("secondSubtitle"))
    hd.kindLine = subtitle.split(" • ").first()
    val parts = mutableListOf<String>()
    if (hd.author.isNotEmpty()) parts.add(hd.author)
    parts.addAll(subtitle.split(" • ").drop(1))
    if (second.isNotEmpty()) parts.add(second)
    find(h, "subscriberCountText", 6)?.let { sc -> text(sc).takeIf { it.isNotEmpty() }?.let { parts.add("$it subscribers") } }
    hd.sub = parts.filter { it.isNotEmpty() }.joinToString(" • ")
    hd.radio = find(h, "startRadioButton", 4)?.let { b -> find(b, "playlistId", 10) as? String }
    return hd
}

private val SKIP = setOf("responseContext", "frameworkUpdates", "trackingParams", "microformat", "playerOverlays", "menu", "background", "videoReporting")

private fun walk(v: Any?, page: Page) {
    when (v) {
        is JSONObject -> for (k in v.keys()) {
            val x = v.opt(k) ?: continue
            if (x == JSONObject.NULL) continue
            when (k) {
                "musicCarouselShelfRenderer" -> page.sections.add(section(x, x.at("header", "musicCarouselShelfBasicHeaderRenderer", "title")?.let { text(it) } ?: "", "contents", Style.Carousel))
                "musicShelfRenderer" -> {
                    val s = section(x, text(x.at("title")), "contents", Style.List)
                    s.more = x.str("bottomEndpoint", "browseEndpoint", "browseId") ?: x.str("title", "runs", 0, "navigationEndpoint", "browseEndpoint", "browseId")
                    page.sections.add(s)
                }
                "musicPlaylistShelfRenderer", "playlistPanelRenderer" -> page.sections.add(section(x, "", "contents", Style.List))
                "gridRenderer" -> page.sections.add(section(x, x.at("header", "gridHeaderRenderer", "title")?.let { text(it) } ?: "", "items", Style.Grid))
                "musicCardShelfRenderer" -> page.sections.add(cardShelf(x))
                // 2026 search results: a flat list of one-item sections; group them by kind, in YouTube's order
                "itemSectionRenderer" -> {
                    val (items, _) = parseItems(x.at("contents"))
                    if (items.isEmpty()) walk(x, page)
                    for (it in items) {
                        // podcasts and user profiles are not music
                        if (listOf("Episode", "Podcast", "Profile").any { p -> it.sub.startsWith(p) }) continue
                        val (title, style) = when (it.kind) {
                            Kind.Song -> "Songs" to Style.List
                            Kind.Album -> "Albums" to Style.Carousel
                            Kind.Artist -> "Artists" to Style.Carousel
                            Kind.Playlist -> "Playlists" to Style.Carousel
                        }
                        val sec = page.sections.find { s -> s.title == title && s.style == style }
                        if (sec != null) sec.items.add(it) else page.sections.add(Section(title, mutableListOf(it), style))
                    }
                }
                "musicResponsiveHeaderRenderer", "musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer", "musicDetailHeaderRenderer" ->
                    if (page.header == null) page.header = parseHeader(x)
                "sectionListRenderer", "sectionListContinuation" -> {
                    walk(x.at("contents"), page)
                    oldCont(x)?.let { page.moreSections = it }
                }
                "musicShelfContinuation", "musicPlaylistShelfContinuation" -> page.sections.add(section(x, "", "contents", Style.List))
                "gridContinuation" -> page.sections.add(section(x, "", "items", Style.Grid))
                "appendContinuationItemsAction" -> page.sections.add(section(x, "", "continuationItems", Style.List))
                in SKIP -> {}
                else -> walk(x, page)
            }
        }
        is JSONArray -> v.list().forEach { walk(it, page) }
    }
}

fun parsePage(v: Any?): Page = Page().also { walk(v, it) }

/** Album pages leave the art, artist and album out of their rows: they are the header's. */
fun fillAlbum(p: Page, albumId: String?) {
    val h = p.header ?: Header()
    for (s in p.sections) for (it in s.items) {
        if (it.kind != Kind.Song) continue
        if (it.thumb == null) it.thumb = h.thumb
        if (it.artists.isEmpty()) {
            it.artists = h.author
            it.sub = h.author
        }
        if (it.artistId == null) it.artistId = h.authorId
        if (it.album.isEmpty()) it.album = h.title
        if (it.albumId == null && albumId != null) it.albumId = albumId
    }
}
