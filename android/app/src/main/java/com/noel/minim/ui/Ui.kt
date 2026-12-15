package com.noel.minim.ui

import android.webkit.CookieManager
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.media3.common.C as MC
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.noel.minim.PhoneAccount
import com.noel.minim.Downloads
import com.noel.minim.Item
import com.noel.minim.Kind
import com.noel.minim.MinimApp
import com.noel.minim.Page
import com.noel.minim.Style
import com.noel.minim.toItem
import com.noel.minim.toMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class View {
    data object Home : View()
    data object Library : View()
    data class Search(val q: String) : View()
    data class Playlist(val id: String, val title: String) : View()
    data class Album(val id: String) : View()
    data class Artist(val id: String) : View()
    data object Downloads : View()
}

enum class Tab { Home, Search, Library }

private var gens = 0L

class PageState(val view: View) {
    var page by mutableStateOf<Page?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** bumps when items are appended in place (long playlists come in parts) */
    var rev by mutableIntStateOf(0)
    val list = LazyListState()
    val gen = ++gens
    var loadingMore = false
}

class Menu(val title: String, val sub: String = "", val thumb: String? = null, val entries: List<Pair<String, () -> Unit>>)

/** All of the app's state and actions, the counterpart of the PC version's App struct. */
object Ui {
    private val app get() = MinimApp.app
    private val api get() = app.api
    val scope = MainScope()

    var tab by mutableStateOf(Tab.Home)
    val stacks: Map<Tab, SnapshotStateList<PageState>> = Tab.entries.associateWith { mutableStateListOf() }
    var searchText by mutableStateOf("")

    var signedIn by mutableStateOf(false)
    var account by mutableStateOf<String?>(null)
    var status by mutableStateOf("")
    private var statusJob: Job? = null
    var menu by mutableStateOf<Menu?>(null)
    var signInOpen by mutableStateOf(false)
    var nowOpen by mutableStateOf(false)
    var queueOpen by mutableStateOf(false)
    val liked = mutableStateMapOf<String, Boolean>()
    private var playlists: List<Item>? = null
    /** gen of the page whose songs are playing in order, so its later parts join the queue */
    private var queueSrc: Long? = null

    // ---- player mirror (filled from the MediaController's events)
    var controller: MediaController? = null
        private set
    var isPlaying by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var current by mutableStateOf<Item?>(null)
    var index by mutableIntStateOf(-1)
    var queue by mutableStateOf<List<Item>>(emptyList())
    var repeat by mutableIntStateOf(0)
    var shuffle by mutableStateOf(false)
    var autoplay by mutableStateOf(true)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)

    /** bumps when downloads change, so download marks redraw */
    var dlVersion by mutableIntStateOf(0)

    private var inited = false

    fun init() {
        if (inited) return
        inited = true
        signedIn = api.signedIn
        account = app.prefs.account
        shuffle = app.prefs.shuffle
        autoplay = app.prefs.autoplay
        repeat = app.prefs.repeat
        for (t in Tab.entries) if (stacks[t]!!.isEmpty()) reset(t)
        scope.launch { MinimApp.status.collect { if (it.isNotEmpty()) say(it); MinimApp.status.value = "" } }
        scope.launch {
            Downloads.version.collect {
                dlVersion++
                for (st in stacks.values) for (ps in st) if (ps.view == View.Downloads) {
                    ps.page = withContext(Dispatchers.IO) { Downloads.page() }
                    ps.rev++
                }
            }
        }
        if (signedIn) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.check() } }
            r.onSuccess { (ok, name) ->
                if (!ok) {
                    app.prefs.signOut()
                    signedIn = false
                    account = null
                    say("Signed out by Google")
                    resetAll()
                } else if (name != null && account == null) {
                    account = name
                    app.prefs.account = name
                }
            }
        }
    }

    fun say(t: String) {
        status = t
        statusJob?.cancel()
        statusJob = scope.launch {
            delay(3500)
            status = ""
        }
    }

    // ------------------------------------------------------------ navigation
    private fun rootView(t: Tab): View? = when (t) {
        Tab.Home -> View.Home
        Tab.Library -> View.Library
        Tab.Search -> null
    }

    private fun reset(t: Tab) {
        val s = stacks[t]!!
        s.clear()
        rootView(t)?.let { v -> s.add(PageState(v).also { if (t != Tab.Library || signedIn) load(it) }) }
    }

    fun resetAll() {
        playlists = null
        Tab.entries.forEach { reset(it) }
    }

    fun selectTab(t: Tab) {
        if (tab == t) {
            val s = stacks[t]!!
            if (s.size > 1) {
                val root = s.first()
                s.clear()
                s.add(root)
            } else s.firstOrNull()?.let { scope.launch { it.list.animateScrollToItem(0) } }
        }
        tab = t
        nowOpen = false
    }

    val stack get() = stacks[tab]!!

    fun open(v: View) {
        nowOpen = false
        queueOpen = false
        val ps = PageState(v)
        stack.add(ps)
        load(ps)
    }

    fun back(): Boolean {
        when {
            menu != null -> menu = null
            signInOpen -> signInOpen = false
            queueOpen -> queueOpen = false
            nowOpen -> nowOpen = false
            stack.size > 1 -> stack.removeAt(stack.size - 1)
            tab == Tab.Search && stack.isNotEmpty() -> stack.clear()
            tab != Tab.Home -> tab = Tab.Home
            else -> return false
        }
        return true
    }

    fun search(q: String) {
        val t = q.trim()
        if (t.isEmpty()) return
        tab = Tab.Search
        val s = stacks[Tab.Search]!!
        s.clear()
        val ps = PageState(View.Search(t))
        s.add(ps)
        load(ps)
    }

    fun reload(ps: PageState) = load(ps)

    private fun load(ps: PageState) {
        ps.loading = true
        ps.error = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { fetch(ps.view) } }
            ps.loading = false
            r.onSuccess { p ->
                ps.page = p
                noteLikes(p.sections.flatMap { it.items })
                if (ps.view is View.Playlist) moreTracks(ps)
            }.onFailure { ps.error = it.message ?: it.toString() }
        }
    }

    private fun fetch(v: View): Page = when (v) {
        View.Home -> api.home()
        View.Library -> api.library()
        is View.Search -> api.search(v.q)
        is View.Playlist -> api.browse(v.id)
        is View.Album -> api.album(v.id)
        is View.Artist -> api.browse(v.id)
        View.Downloads -> Downloads.page()
    }

    private fun noteLikes(items: List<Item>) {
        for (it in items) it.like?.let { l -> liked[it.id] = l }
    }

    /** Long playlists come in parts: append them as they arrive. */
    private fun moreTracks(ps: PageState) {
        if (ps.loadingMore) return
        val p = ps.page ?: return
        val si = p.sections.indexOfLast { it.style == Style.List && it.items.isNotEmpty() }
        if (si < 0) return
        val c = p.sections[si].cont ?: return
        p.sections[si].cont = null
        ps.loadingMore = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.more(c) } }
            ps.loadingMore = false
            val more = r.getOrNull() ?: return@launch
            val items = more.sections.flatMap { it.items }
            if (items.isEmpty()) return@launch
            noteLikes(items)
            p.sections[si].items.addAll(items)
            p.sections[si].cont = more.sections.lastOrNull { it.cont != null }?.cont
            ps.rev++
            // extend the queue too when it is playing this playlist in order
            if (queueSrc == ps.gen && !shuffle) controller?.addMediaItems(items.filter { it.kind == Kind.Song && it.ok }.map { it.toMedia() })
            moreTracks(ps)
        }
    }

    fun openItem(it: Item) {
        when (it.kind) {
            Kind.Playlist -> open(View.Playlist(if (it.id.startsWith("VL")) it.id else "VL${it.id}", it.title))
            Kind.Album -> open(View.Album(it.id))
            Kind.Artist -> open(View.Artist(it.id))
            Kind.Song -> playList(listOf(it), 0, null)
        }
    }

    // ------------------------------------------------------------ player
    fun attach(c: MediaController) {
        controller = c
        c.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = refresh(events.contains(Player.EVENT_TIMELINE_CHANGED))
        })
        refresh(true)
    }

    fun detach() {
        controller = null
    }

    private fun refresh(timeline: Boolean) {
        val c = controller ?: return
        isPlaying = c.isPlaying
        buffering = c.playbackState == Player.STATE_BUFFERING
        repeat = c.repeatMode
        if (timeline) queue = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).toItem() }
        index = c.currentMediaItemIndex
        val cur = c.currentMediaItem?.toItem()
        if (cur?.id != current?.id) {
            current = cur
            cur?.let { fetchLike(it.id) }
        } else if (cur == null) current = null
        tickPosition()
    }

    fun tickPosition() {
        val c = controller ?: return
        position = c.currentPosition.coerceAtLeast(0)
        val d = c.duration
        duration = if (d == MC.TIME_UNSET || d <= 0) (current?.secs ?: 0) * 1000L else d
    }

    private fun fetchLike(vid: String) {
        if (!signedIn || liked.containsKey(vid)) return
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { api.likeStatus(vid) }.getOrNull() }?.let { liked[vid] = it }
        }
    }

    private fun play(items: List<Item>, idx: Int) {
        val c = controller ?: return say("Player not ready")
        c.setMediaItems(items.map { it.toMedia() }, idx, 0)
        c.prepare()
        c.play()
    }

    fun playList(songs: List<Item>, idx: Int, shuffleReq: Boolean?, src: PageState? = null) {
        val q = songs.filter { it.ok && it.kind == Kind.Song }.toMutableList()
        if (q.isEmpty()) return
        queueSrc = src?.gen
        if (shuffleReq != null && shuffleReq != shuffle) {
            shuffle = shuffleReq
            app.prefs.shuffle = shuffleReq
        }
        var i = idx.coerceIn(0, q.size - 1)
        if (shuffle) {
            val first = if (shuffleReq == true) q.removeAt(q.indices.random()) else q.removeAt(i)
            q.shuffle()
            q.add(0, first)
            i = 0
        }
        play(q, i)
    }

    fun enqueue(songs: List<Item>, next: Boolean) {
        val c = controller ?: return
        val media = songs.filter { it.ok && it.kind == Kind.Song }.map { it.toMedia() }
        if (media.isEmpty()) return
        if (c.mediaItemCount == 0) {
            c.setMediaItems(media)
            c.prepare()
            c.play()
        } else if (next) c.addMediaItems(c.currentMediaItemIndex + 1, media) else c.addMediaItems(media)
        say("${media.size} added to queue")
    }

    fun startRadio(song: Item) {
        say("Starting radio…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.radio(song.id) } }
            r.onSuccess { t ->
                val tracks = t.toMutableList()
                if (tracks.firstOrNull()?.id != song.id) tracks.add(0, song)
                queueSrc = null
                play(tracks, 0)
                say("Radio")
            }.onFailure { say("Radio failed: ${it.message}") }
        }
    }

    fun playWatch(vid: String?, playlist: String?, label: String) {
        say("Starting radio…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.watch(vid, playlist) } }
            val tracks = r.getOrNull()
            if (tracks.isNullOrEmpty()) return@launch say("Nothing to play")
            queueSrc = null
            play(tracks, 0)
            say(label)
        }
    }

    fun playContainer(it: Item, shuffleReq: Boolean, add: Boolean) {
        say("Loading…")
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    when (it.kind) {
                        Kind.Album -> api.album(it.id)
                        else -> api.browse(if (it.kind == Kind.Playlist && !it.id.startsWith("VL")) "VL${it.id}" else it.id)
                    }.songs()
                }
            }
            r.onSuccess { tracks ->
                status = ""
                if (add) enqueue(tracks, false) else playList(tracks, 0, shuffleReq)
            }.onFailure { e -> say("Couldn't load: ${e.message}") }
        }
    }

    fun toggle() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekTo(0)
            c.play()
        }
    }

    fun next() = controller?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }

    fun prev() {
        val c = controller ?: return
        if (c.currentPosition > 4000 || !c.hasPreviousMediaItem()) c.seekTo(0) else c.seekToPreviousMediaItem()
    }

    fun seek(ms: Long) = controller?.seekTo(ms)

    fun jump(i: Int) = controller?.let {
        it.seekTo(i, 0)
        it.prepare()
        it.play()
    }

    fun toggleShuffle() {
        val on = !shuffle
        shuffle = on
        app.prefs.shuffle = on
        if (on) {
            val c = controller ?: return
            val from = c.currentMediaItemIndex + 1
            if (from < c.mediaItemCount) {
                val rest = (from until c.mediaItemCount).map { c.getMediaItemAt(it) }.shuffled()
                c.replaceMediaItems(from, c.mediaItemCount, rest)
            }
            queueSrc = null
        }
    }

    fun cycleRepeat() {
        val c = controller ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun toggleAutoplay() {
        autoplay = !autoplay
        app.prefs.autoplay = autoplay
    }

    fun unqueue(i: Int) {
        val c = controller ?: return
        if (i != c.currentMediaItemIndex && i < c.mediaItemCount) c.removeMediaItem(i)
    }

    fun clearQueue() {
        val c = controller ?: return
        val from = c.currentMediaItemIndex + 1
        if (from < c.mediaItemCount) c.removeMediaItems(from, c.mediaItemCount)
    }

    // ------------------------------------------------------------ likes / playlists
    fun isLiked(id: String) = liked[id] == true

    fun rate(song: Item, like: Boolean) {
        if (!signedIn) return say("Sign in to like songs")
        liked[song.id] = like
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.rate(song.id, like) } }
            r.onSuccess { say(if (like) "Added to Liked music" else "Removed from Liked music") }
                .onFailure {
                    liked[song.id] = !like
                    say("Couldn't save: ${it.message}")
                }
        }
    }

    fun toggleLike() = current?.let { rate(it, !isLiked(it.id)) }

    private fun playlistMenu(songs: List<Item>) {
        val pls = playlists
        if (pls == null) {
            say("Loading your playlists…")
            scope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { api.myPlaylists() } }
                r.onSuccess {
                    playlists = it
                    status = ""
                    playlistMenu(songs)
                }.onFailure { say("Couldn't load playlists: ${it.message}") }
            }
            return
        }
        if (pls.isEmpty()) return say("No playlists to add to")
        menu = Menu("Add to playlist", entries = pls.map { p ->
            p.title to {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { api.addToPlaylist(p.id, songs.map { it.id }) } }
                    r.onSuccess { say("Added ${songs.size} to ${p.title}") }.onFailure { say("Couldn't add: ${it.message}") }
                }
                Unit
            }
        })
    }

    // ------------------------------------------------------------ downloads
    fun download(songs: List<Item>) {
        val n = Downloads.add(songs)
        say(
            when {
                n == 0 -> "Already downloaded"
                n == 1 -> "Downloading 1 song"
                else -> "Downloading $n songs"
            }
        )
    }

    fun downloadContainer(it: Item) {
        say("Loading…")
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    when (it.kind) {
                        Kind.Album -> api.album(it.id)
                        else -> api.browse(if (it.kind == Kind.Playlist && !it.id.startsWith("VL")) "VL${it.id}" else it.id)
                    }.let { p ->
                        // long playlists come in parts: fetch them all before queueing the download
                        val songs = p.songs().toMutableList()
                        var c = p.sections.lastOrNull { s -> s.style == Style.List && s.cont != null }?.cont
                        var parts = 0
                        while (c != null && parts++ < 50) {
                            val more = api.more(c)
                            songs += more.songs().ifEmpty { more.sections.flatMap { s -> s.items }.filter { x -> x.kind == Kind.Song && x.ok } }
                            c = more.sections.lastOrNull { s -> s.cont != null }?.cont
                        }
                        songs
                    }
                }
            }
            r.onSuccess { download(it) }.onFailure { e -> say("Couldn't load: ${e.message}") }
        }
    }

    fun removeDownloadsMenu() {
        menu = Menu("Remove all downloads?", "The songs stay in your library; only the copies on this phone go", entries = listOf("Remove all" to {
            Downloads.removeAll()
            say("Downloads removed")
        }))
    }

    // ------------------------------------------------------------ menus
    fun songMenu(it: Item, queueIdx: Int? = null) {
        val e = mutableListOf<Pair<String, () -> Unit>>(
            "Play next" to { enqueue(listOf(it), true) },
            "Add to queue" to { enqueue(listOf(it), false) },
            "Start radio" to { startRadio(it) },
        )
        it.albumId?.let { a -> e.add("Go to album" to { open(View.Album(a)) }) }
        it.artistId?.let { a -> e.add("Go to artist" to { open(View.Artist(a)) }) }
        if (signedIn) {
            val l = isLiked(it.id)
            e.add((if (l) "Remove from Liked music" else "Like") to { rate(it, !l) })
            e.add("Add to playlist…" to { playlistMenu(listOf(it)) })
        }
        when (Downloads.state(it.id)) {
            Downloads.State.None -> e.add("Download" to { download(listOf(it)) })
            Downloads.State.Pending -> e.add("Downloading… (tap to cancel)" to { Downloads.remove(it.id) })
            Downloads.State.Done -> e.add("Remove download" to {
                Downloads.remove(it.id)
                say("Download removed")
            })
        }
        queueIdx?.let { q -> if (q != index) e.add("Remove from queue" to { unqueue(q) }) }
        menu = Menu(it.title, it.artists.ifEmpty { it.sub }, it.thumb, e)
    }

    fun containerMenu(it: Item) {
        val e = mutableListOf<Pair<String, () -> Unit>>("Open" to { openItem(it) })
        if (it.kind != Kind.Artist) {
            e.add("Play" to { playContainer(it, false, false) })
            e.add("Shuffle" to { playContainer(it, true, false) })
            e.add("Add to queue" to { playContainer(it, false, true) })
            e.add("Download" to { downloadContainer(it) })
        }
        menu = Menu(it.title, it.sub, it.thumb, e)
    }

    fun itemMenu(it: Item, queueIdx: Int? = null) = if (it.kind == Kind.Song) songMenu(it, queueIdx) else containerMenu(it)

    // ------------------------------------------------------------ account
    fun accountMenu() {
        if (!signedIn) {
            menu = Menu("Not signed in", "Sign in to see your library and keep your history", entries = listOf("Sign in with Google" to { signInOpen = true }))
            return
        }
        say("Loading channels…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.accounts() } }
            status = ""
            val chans = r.getOrNull().orEmpty()
            val cur = app.prefs.pageId
            val e = chans.map { a ->
                val mark = if (a.pageId == cur) "✓  " else ""
                "$mark${a.name}${if (a.handle.isNotEmpty()) "  ${a.handle}" else ""}" to { switchAccount(a.pageId, a.name) }
            } + listOf("Sign out" to { signOut() })
            menu = Menu(account ?: "Signed in", if (chans.size > 1) "Pick the channel to listen as" else "", entries = e)
        }
    }

    private fun switchAccount(pageId: String?, name: String) {
        app.prefs.pageId = pageId
        app.prefs.account = name
        account = name
        liked.clear()
        resetAll()
        say("Listening as $name")
    }

    fun signOut() {
        PhoneAccount.forget()
        app.prefs.signOut()
        signedIn = false
        account = null
        liked.clear()
        resetAll()
        say("Signed out")
    }

    /** The sign-in WebView reached music.youtube.com with a session. */
    fun signedInWith(cookie: String, ua: String) {
        PhoneAccount.forget()
        app.prefs.phoneAccount = null
        app.prefs.cookie = cookie
        app.prefs.ua = ua
        // only Minim keeps the session from here on (two clients rotating one session looks like theft)
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        afterSignIn()
    }

    /** Google gave a YouTube token for an account on the phone (PhoneAccount). */
    fun signedInWithPhone(name: String) {
        app.prefs.cookie = null
        app.prefs.ua = null
        app.prefs.phoneAccount = name
        afterSignIn()
    }

    private fun afterSignIn() {
        app.prefs.pageId = null
        signInOpen = false
        signedIn = true
        say("Signed in")
        scope.launch {
            val chk = withContext(Dispatchers.IO) { runCatching { api.check() } }.getOrNull()
            if (chk?.first == false) {
                app.prefs.signOut()
                signedIn = false
                return@launch say("Sign-in didn't take, try again")
            }
            account = chk?.second
            app.prefs.account = account
            resetAll()
            val chans = withContext(Dispatchers.IO) { runCatching { api.accounts() } }.getOrNull().orEmpty()
            if (chans.size > 1) menu = Menu("Pick a channel", "You can change it later from the account button", entries = chans.map { a ->
                "${a.name}${if (a.handle.isNotEmpty()) "  ${a.handle}" else ""}" to { switchAccount(a.pageId, a.name) }
            })
        }
    }
}
