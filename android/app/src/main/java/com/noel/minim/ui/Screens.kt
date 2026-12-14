package com.noel.minim.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.noel.minim.Downloads
import com.noel.minim.Header
import com.noel.minim.Item
import com.noel.minim.Kind
import com.noel.minim.Section
import com.noel.minim.Style
import com.noel.minim.big

fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun Art(url: String?, size: Int, modifier: Modifier, shape: Shape = RoundedCornerShape(6.dp)) {
    Box(modifier.clip(shape).background(C.raised), contentAlignment = Alignment.Center) {
        if (url == null) Icon(Icons.Rounded.MusicNote, null, tint = Color(0x30FFFFFF), modifier = Modifier.size(28.dp))
        else AsyncImage(model = big(url, size), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@Composable
fun TopBar(title: String, canBack: Boolean, account: Boolean) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canBack) IconButton(onClick = { Ui.back() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = C.text) }
        else Spacer(Modifier.width(12.dp))
        Text(title, color = C.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (account) IconButton(onClick = { Ui.accountMenu() }) {
            Icon(Icons.Rounded.AccountCircle, "Account", tint = if (Ui.signedIn) C.text else C.dim, modifier = Modifier.size(28.dp))
        }
    }
}

private fun titleOf(ps: PageState): String = when (val v = ps.view) {
    View.Home -> "Home"
    View.Library -> "Library"
    is View.Search -> v.q
    is View.Playlist -> ps.page?.header?.title?.takeIf { it.isNotEmpty() } ?: v.title
    is View.Album, is View.Artist -> ps.page?.header?.title ?: ""
    View.Downloads -> "Downloads"
}

@Composable
fun TabContent() {
    val stack = Ui.stack
    val ps = stack.lastOrNull()
    Column(Modifier.fillMaxSize()) {
        when {
            Ui.tab == Tab.Search && (ps == null || ps.view is View.Search) -> {
                SearchBar()
                if (ps != null) PageView(ps)
            }
            ps == null -> {}
            else -> {
                TopBar(titleOf(ps), stack.size > 1, stack.size == 1)
                if (ps.view == View.Library) {
                    DownloadsEntry()
                    if (!Ui.signedIn) SignInPrompt() else PageView(ps)
                } else PageView(ps)
            }
        }
    }
}

@Composable
fun SearchBar() {
    val focus = remember { FocusRequester() }
    val fm = LocalFocusManager.current
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextField(
            value = Ui.searchText,
            onValueChange = { Ui.searchText = it },
            placeholder = { Text("Songs, albums, artists", color = C.faint) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, tint = C.dim) },
            trailingIcon = {
                if (Ui.searchText.isNotEmpty()) IconButton(onClick = { Ui.searchText = ""; focus.requestFocus() }) { Icon(Icons.Rounded.Close, "Clear", tint = C.dim) }
            },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = C.field, unfocusedContainerColor = C.field,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                focusedTextColor = C.text, unfocusedTextColor = C.text, cursorColor = C.accent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { kb?.hide(); fm.clearFocus(); Ui.search(Ui.searchText) }),
            modifier = Modifier.weight(1f).focusRequester(focus),
        )
    }
    LaunchedEffect(Unit) { if (Ui.stack.isEmpty()) runCatching { focus.requestFocus() } }
}

@Composable
fun SignInPrompt() {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Your library lives in your account", color = C.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("Sign in with Google to see your playlists, liked songs and artists, and to keep your YouTube Music history.", color = C.dim, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
        Pill("Sign in", primary = true) { Ui.signInOpen = true }
    }
}

/** The way into the Downloads page, on top of Library; it works signed out and offline. */
@Composable
fun DownloadsEntry() {
    @Suppress("UNUSED_VARIABLE") val v = Ui.dlVersion
    val n = remember(v) { Downloads.list().size }
    val busy by Downloads.progress.collectAsState()
    Row(
        Modifier.fillMaxWidth().clickable { Ui.open(View.Downloads) }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).background(C.accent.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Icon(if (busy.isNotEmpty()) Icons.Rounded.Downloading else Icons.Rounded.DownloadForOffline, null, tint = C.accent, modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Downloads", color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(
                if (busy.isNotEmpty()) "Downloading $busy" else if (n == 0) "Songs for listening without internet" else if (n == 1) "1 song on this phone" else "$n songs on this phone",
                color = C.dim, fontSize = 13.sp, maxLines = 1,
            )
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = C.dim)
    }
}

@Composable
fun Pill(label: String, primary: Boolean = false, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(if (primary) C.pill else Color(0x14FFFFFF)).clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = if (primary) Color(0xFF101014) else Color.White, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(label, color = if (primary) Color(0xFF101014) else Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun PageView(ps: PageState) {
    val page = ps.page
    if (page == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (ps.loading) CircularProgressIndicator(color = C.accent)
            else ps.error?.let { e ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                    Text("Couldn't load this page", color = C.text, fontSize = 16.sp)
                    Text(e, color = C.dim, fontSize = 13.sp, maxLines = 3)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Pill("Retry") { Ui.reload(ps) }
                        if (ps.view != View.Downloads) Pill("Downloads") {
                            Ui.selectTab(Tab.Library)
                            Ui.open(View.Downloads)
                        }
                    }
                }
            }
        }
        return
    }
    @Suppress("UNUSED_VARIABLE") val rev = ps.rev
    val cols = (LocalConfiguration.current.screenWidthDp / 170).coerceIn(2, 6)
    val nowId = Ui.current?.id
    LazyColumn(state = ps.list, contentPadding = PaddingValues(bottom = 12.dp), modifier = Modifier.fillMaxSize()) {
        page.header?.let { h -> item(key = "hero") { Hero(ps, h) } }
        if (page.sections.all { it.items.isEmpty() }) item { Text("Nothing here", color = C.dim, modifier = Modifier.padding(24.dp)) }
        page.sections.forEachIndexed { si, s ->
            if (s.items.isEmpty()) return@forEachIndexed
            if (s.title.isNotEmpty()) item(key = "t$si") { SectionTitle(ps, s) }
            when (s.style) {
                Style.Carousel -> item(key = "c$si") {
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(s.items) { _, it -> Card(it, Modifier.width(140.dp), it.id == nowId) { cardActivate(ps, s, it) } }
                    }
                }
                Style.Grid -> s.items.chunked(cols).forEachIndexed { r, row ->
                    item(key = "g$si-$r") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { Card(it, Modifier.weight(1f), it.id == nowId) { cardActivate(ps, s, it) } }
                            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
                Style.List, Style.Top -> {
                    val numbered = ps.view is View.Album
                    itemsIndexed(s.items, key = { i, _ -> "r$si-$i" }) { i, it ->
                        if (s.style == Style.Top && i == 0) TopCard(it)
                        else ItemRow(it, it.id == nowId, if (numbered) i + 1 else null) { rowActivate(ps, s, it) }
                    }
                }
            }
        }
    }
}

private fun rowActivate(ps: PageState, s: Section, it: Item) {
    if (it.kind != Kind.Song) return Ui.openItem(it)
    val songs = s.items.filter { x -> x.kind == Kind.Song && x.ok }
    val p = songs.indexOfFirst { x -> x.id == it.id }
    if (p >= 0) Ui.playList(songs, p, null, ps)
}

private fun cardActivate(ps: PageState, s: Section, it: Item) {
    if (it.kind == Kind.Song) {
        val songs = s.items.filter { x -> x.kind == Kind.Song && x.ok }
        Ui.playList(songs, songs.indexOfFirst { x -> x.id == it.id }.coerceAtLeast(0), null)
    } else Ui.openItem(it)
}

@Composable
private fun SectionTitle(ps: PageState, s: Section) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 18.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(s.title, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        s.more?.let { m ->
            Text("More", color = C.dim, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                val name = ps.page?.header?.title ?: ""
                Ui.open(View.Playlist(if (m.startsWith("VL")) m else "VL$m", "$name - songs"))
            }.padding(8.dp, 4.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ItemRow(it: Item, now: Boolean, number: Int? = null, queueIdx: Int? = null, onClick: () -> Unit) {
    val alpha = if (it.ok) 1f else 0.4f
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = { Ui.itemMenu(it, queueIdx) })
            .background(if (now) Color(0x0CFFFFFF) else Color.Transparent).padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (number != null) Text("$number", color = if (now) C.accent else C.dim, fontSize = 14.sp, modifier = Modifier.width(28.dp))
        else Art(it.thumb, 120, Modifier.size(48.dp), if (it.kind == Kind.Artist) CircleShape else RoundedCornerShape(4.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(it.title, color = (if (now) C.accent else C.text).copy(alpha = alpha), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = if (it.kind == Kind.Song) it.artists.ifEmpty { it.sub } else it.sub
            if (sub.isNotEmpty()) Text(sub, color = C.dim.copy(alpha = alpha), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (it.kind == Kind.Song && Ui.isLiked(it.id)) Icon(Icons.Rounded.Favorite, null, tint = C.accent, modifier = Modifier.size(14.dp))
        if (it.kind == Kind.Song) {
            @Suppress("UNUSED_VARIABLE") val v = Ui.dlVersion
            when (Downloads.state(it.id)) {
                Downloads.State.Done -> Icon(Icons.Rounded.DownloadDone, "Downloaded", tint = C.dim, modifier = Modifier.padding(start = 6.dp).size(15.dp))
                Downloads.State.Pending -> Icon(Icons.Rounded.Downloading, "Downloading", tint = C.faint, modifier = Modifier.padding(start = 6.dp).size(15.dp))
                Downloads.State.None -> {}
            }
        }
        it.secs?.let { s -> Text(fmtTime(s * 1000L), color = C.faint, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp)) }
        IconButton(onClick = { Ui.itemMenu(it, queueIdx) }) { Icon(Icons.Rounded.MoreVert, "More", tint = C.dim) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Card(it: Item, modifier: Modifier, now: Boolean, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(8.dp)).combinedClickable(onClick = onClick, onLongClick = { Ui.itemMenu(it) })) {
        Art(it.thumb, 360, Modifier.fillMaxWidth().aspectRatio(1f), if (it.kind == Kind.Artist) CircleShape else RoundedCornerShape(8.dp))
        Spacer(Modifier.height(6.dp))
        Text(it.title, color = if (now) C.accent else C.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (it.sub.isNotEmpty()) Text(it.sub, color = C.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TopCard(it: Item) {
    Row(
        Modifier.fillMaxWidth().padding(16.dp, 6.dp).clip(RoundedCornerShape(10.dp)).background(C.surface)
            .combinedClickable(onClick = { if (it.kind == Kind.Song) Ui.startRadio(it) else Ui.openItem(it) }, onLongClick = { Ui.itemMenu(it) })
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Art(it.thumb, 240, Modifier.size(84.dp), if (it.kind == Kind.Artist) CircleShape else RoundedCornerShape(6.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(it.title, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (it.sub.isNotEmpty()) Text(it.sub, color = C.dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (it.kind != Kind.Artist) IconButton(onClick = { if (it.kind == Kind.Song) Ui.startRadio(it) else Ui.playContainer(it, false, false) }) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(C.pill), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.PlayArrow, "Play", tint = Color(0xFF101014))
            }
        }
    }
}

@Composable
private fun Hero(ps: PageState, h: Header) {
    val artist = ps.view is View.Artist
    val songs by remember(ps.rev, ps.page) { derivedStateOf { pageSongs(ps) } }
    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Art(h.thumb, 720, Modifier.size(if (artist) 180.dp else 220.dp), if (artist) CircleShape else RoundedCornerShape(10.dp))
        Spacer(Modifier.height(14.dp))
        Text(h.title, color = C.text, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (h.kindLine.isNotEmpty() && !artist) Text(h.kindLine, color = C.dim, fontSize = 13.sp)
        if (h.sub.isNotEmpty()) Text(
            h.sub, color = C.dim, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = if (h.authorId != null) Modifier.clickable { Ui.open(View.Artist(h.authorId!!)) } else Modifier,
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (songs.isNotEmpty()) {
                Pill("Play", primary = true, icon = Icons.Rounded.PlayArrow) { Ui.playList(songs, 0, false, ps) }
                Pill("Shuffle") { Ui.playList(songs, 0, true, ps) }
            }
            if (artist && h.radio != null) Pill("Radio") { Ui.playWatch(null, h.radio, "Artist radio") }
            if (ps.view is View.Album && h.authorId != null) Pill("Artist") { Ui.open(View.Artist(h.authorId!!)) }
            if ((ps.view is View.Album || ps.view is View.Playlist) && songs.isNotEmpty()) {
                @Suppress("UNUSED_VARIABLE") val v = Ui.dlVersion
                val all = songs.all { Downloads.state(it.id) == Downloads.State.Done }
                IconPill(if (all) Icons.Rounded.DownloadDone else Icons.Rounded.Download, if (all) "Downloaded" else "Download") {
                    if (all) Ui.say("All downloaded") else Ui.download(songs)
                }
            }
            if (ps.view == View.Downloads && songs.isNotEmpty()) Pill("Remove all") { Ui.removeDownloadsMenu() }
        }
    }
}

@Composable
private fun IconPill(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(38.dp).clip(CircleShape).background(Color(0x14FFFFFF)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(20.dp)) }
}

private fun pageSongs(ps: PageState): List<Item> =
    ps.page?.sections?.firstOrNull { s -> s.style == Style.List && s.items.any { it.kind == Kind.Song } }
        ?.items?.filter { it.kind == Kind.Song && it.ok } ?: emptyList()
