package com.noel.minim.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import kotlinx.coroutines.delay

@Composable
fun AppRoot() {
    MinimTheme {
        Box(Modifier.fillMaxSize().background(C.bg)) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) { TabContent() }
                StatusStrip()
                MiniPlayer()
                BottomBar()
            }
            AnimatedVisibility(Ui.nowOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) { NowPlaying() }
            AnimatedVisibility(Ui.queueOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) { QueueView() }
            if (Ui.signInOpen) SignInScreen()
            Ui.menu?.let { MenuSheet(it) }
        }
        val canBack = Ui.menu != null || Ui.signInOpen || Ui.nowOpen || Ui.queueOpen || Ui.stack.size > 1 || Ui.tab != Tab.Home ||
            (Ui.tab == Tab.Search && Ui.stack.isNotEmpty())
        BackHandler(enabled = canBack) { Ui.back() }
        // the position ticks only matter while something is on screen to show them
        LaunchedEffect(Unit) {
            while (true) {
                Ui.tickPosition()
                delay(500)
            }
        }
    }
}

@Composable
private fun StatusStrip() {
    val s = Ui.status
    if (s.isEmpty()) return
    Text(
        s, color = C.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().background(C.raised).padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun MiniPlayer() {
    val cur = Ui.current ?: return
    val frac = if (Ui.duration > 0) (Ui.position.toFloat() / Ui.duration).coerceIn(0f, 1f) else 0f
    Column(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(C.accent.copy(alpha = 0.22f), Color(0xFF141418), Color(0xFF141418))))) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(Color(0x1AFFFFFF))) {
            Box(Modifier.fillMaxWidth(frac).height(2.dp).background(C.accent))
        }
        Row(Modifier.fillMaxWidth().clickable { Ui.nowOpen = true }.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(cur.thumb, 120, Modifier.size(44.dp), RoundedCornerShape(4.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(cur.title, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(cur.artists.ifEmpty { cur.sub }, color = C.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { Ui.toggle() }) {
                if (Ui.buffering && !Ui.isPlaying) CircularProgressIndicator(color = C.text, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                else Icon(if (Ui.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play/pause", tint = C.text, modifier = Modifier.size(30.dp))
            }
            IconButton(onClick = { Ui.next() }) { Icon(Icons.Rounded.SkipNext, "Next", tint = C.text) }
        }
    }
}

@Composable
private fun BottomBar() {
    Row(Modifier.fillMaxWidth().background(C.side).navigationBarsPadding().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
        NavItem(Tab.Home, Icons.Rounded.Home, "Home")
        NavItem(Tab.Search, Icons.Rounded.Search, "Search")
        NavItem(Tab.Library, Icons.Rounded.LibraryMusic, "Library")
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.NavItem(t: Tab, icon: ImageVector, label: String) {
    val on = Ui.tab == t
    Column(
        Modifier.weight(1f).clickable { Ui.selectTab(t) }.padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = if (on) Color.White else C.dim)
        Text(label, color = if (on) Color.White else C.dim, fontSize = 11.sp)
    }
}

@Composable
private fun NowPlaying() {
    val cur = Ui.current
    Column(
        Modifier.fillMaxSize().background(C.bg).background(Brush.verticalGradient(listOf(C.accent.copy(alpha = 0.18f), C.bg, C.bg))).clickable(enabled = false) {}
            .statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Ui.nowOpen = false }) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", tint = C.text, modifier = Modifier.size(30.dp)) }
            Text("Now playing", color = C.dim, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
            IconButton(onClick = { Ui.queueOpen = true }) { Icon(Icons.AutoMirrored.Rounded.QueueMusic, "Queue", tint = C.text) }
        }
        if (cur == null) {
            Spacer(Modifier.weight(1f))
            Text("Nothing playing", color = C.dim)
            Spacer(Modifier.weight(1f))
            return@Column
        }
        Spacer(Modifier.weight(0.5f))
        Art(cur.thumb, 1080, Modifier.fillMaxWidth().widthIn(max = 420.dp).aspectRatio(1f), RoundedCornerShape(10.dp))
        Spacer(Modifier.weight(0.5f))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(cur.title, color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    cur.artists.ifEmpty { cur.sub }, color = C.dim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = cur.artistId != null) { cur.artistId?.let { Ui.open(View.Artist(it)) } },
                )
                if (cur.album.isNotEmpty()) Text(
                    cur.album, color = C.faint, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = cur.albumId != null) { cur.albumId?.let { Ui.open(View.Album(it)) } },
                )
            }
            if (Ui.signedIn) IconButton(onClick = { Ui.toggleLike() }) {
                val l = Ui.isLiked(cur.id)
                Icon(if (l) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, "Like", tint = if (l) C.accent else C.text)
            }
        }
        Spacer(Modifier.height(10.dp))
        Seek()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Ui.toggleShuffle() }) { Icon(Icons.Rounded.Shuffle, "Shuffle", tint = if (Ui.shuffle) C.accent else C.dim) }
            IconButton(onClick = { Ui.prev() }, modifier = Modifier.size(56.dp)) { Icon(Icons.Rounded.SkipPrevious, "Previous", tint = C.text, modifier = Modifier.size(36.dp)) }
            Box(Modifier.size(72.dp).clip(CircleShape).background(C.pill).clickable { Ui.toggle() }, contentAlignment = Alignment.Center) {
                if (Ui.buffering && !Ui.isPlaying) CircularProgressIndicator(color = Color(0xFF101014), strokeWidth = 3.dp, modifier = Modifier.size(30.dp))
                else Icon(if (Ui.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play/pause", tint = Color(0xFF101014), modifier = Modifier.size(40.dp))
            }
            IconButton(onClick = { Ui.next() }, modifier = Modifier.size(56.dp)) { Icon(Icons.Rounded.SkipNext, "Next", tint = C.text, modifier = Modifier.size(36.dp)) }
            IconButton(onClick = { Ui.cycleRepeat() }) {
                Icon(if (Ui.repeat == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat, "Repeat", tint = if (Ui.repeat != Player.REPEAT_MODE_OFF) C.accent else C.dim)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("Radio", icon = Icons.Rounded.Radio) { Ui.startRadio(cur) }
            Toggle("Autoplay", Ui.autoplay) { Ui.toggleAutoplay() }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(Color(0x14FFFFFF)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(30.dp, 18.dp).clip(RoundedCornerShape(9.dp)).background(if (on) C.accent else Color(0xFF3A3A44)), contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.padding(2.dp).size(14.dp).clip(CircleShape).background(Color.White))
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun Seek() {
    var dragging by remember { mutableStateOf(false) }
    var drag by remember { mutableFloatStateOf(0f) }
    val dur = Ui.duration
    val frac = if (dur > 0) (Ui.position.toFloat() / dur).coerceIn(0f, 1f) else 0f
    Slider(
        value = if (dragging) drag else frac,
        onValueChange = { dragging = true; drag = it },
        onValueChangeFinished = { Ui.seek((drag * dur).toLong()); dragging = false },
        enabled = dur > 0,
        modifier = Modifier.fillMaxWidth().height(28.dp),
        thumb = { Box(Modifier.size(14.dp).clip(CircleShape).background(Color.White)) },
        track = { st ->
            val f = if (st.valueRange.endInclusive > st.valueRange.start) (st.value - st.valueRange.start) / (st.valueRange.endInclusive - st.valueRange.start) else 0f
            Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).fillMaxHeight().background(Color.White))
            }
        },
    )
    Row(Modifier.fillMaxWidth()) {
        Text(fmtTime(if (dragging) (drag * dur).toLong() else Ui.position), color = C.dim, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(fmtTime(dur), color = C.dim, fontSize = 12.sp)
    }
}

@Composable
private fun QueueView() {
    val q = Ui.queue
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (Ui.index - 2).coerceAtLeast(0))
    Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Ui.queueOpen = false }) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", tint = C.text, modifier = Modifier.size(30.dp)) }
            Text("Queue · ${q.size}", color = C.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (Ui.index + 1 < q.size) Text("Clear", color = C.dim, fontSize = 14.sp, modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { Ui.clearQueue() }.padding(12.dp, 6.dp))
        }
        LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
            itemsIndexed(q) { i, it ->
                ItemRow(it, i == Ui.index, queueIdx = i) { Ui.jump(i) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MenuSheet(m: Menu) {
    val st = rememberModalBottomSheetState(skipPartiallyExpanded = m.entries.size <= 8)
    ModalBottomSheet(onDismissRequest = { Ui.menu = null }, sheetState = st, containerColor = C.raised) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (m.thumb != null) {
                Art(m.thumb, 120, Modifier.size(44.dp), RoundedCornerShape(4.dp))
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(m.title, color = C.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (m.sub.isNotEmpty()) Text(m.sub, color = C.dim, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        HorizontalDivider(color = Color(0x14FFFFFF), modifier = Modifier.padding(top = 10.dp))
        LazyColumn(Modifier.navigationBarsPadding()) {
            itemsIndexed(m.entries) { _, (label, act) ->
                Text(
                    label, color = C.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable { Ui.menu = null; act() }.padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }
}
