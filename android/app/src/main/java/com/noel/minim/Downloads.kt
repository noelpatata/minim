package com.noel.minim

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Songs kept on the phone for listening without internet. Each one is the same audio stream the
 * player would fetch (`<id>.audio`, opus/m4a as YouTube serves it) plus its cover (`<id>.jpg`),
 * in the app's private files. `index.json` lists what is complete; `pending.json` what is still
 * to fetch, so a download left halfway carries on at the next start.
 */
object Downloads {
    enum class State { None, Pending, Done }

    private const val CHUNK = 4L shl 20

    private val app get() = MinimApp.app
    private val dir by lazy { File(app.filesDir, "offline").apply { mkdirs() } }
    private val done = LinkedHashMap<String, Item>()
    private val pending = ArrayDeque<Item>()
    private var loaded = false

    /** bumps on every change, for the UI */
    val version = MutableStateFlow(0)

    /** "3 of 12" while downloading, "" when idle */
    val progress = MutableStateFlow("")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** no piece may take longer than a minute, so a stalled one fails and is retried */
    private val http by lazy { app.http.newBuilder().callTimeout(60, TimeUnit.SECONDS).build() }
    private var worker: Job? = null
    private var batchOk = 0
    private var batchFailed = 0
    private var batchTotal = 0
    private val tries = HashMap<String, Int>()

    // ------------------------------------------------------------ queries
    @Synchronized
    fun state(vid: String): State {
        load()
        return when {
            done.containsKey(vid) -> State.Done
            pending.any { it.id == vid } -> State.Pending
            else -> State.None
        }
    }

    /** The audio file of a downloaded song, or null. */
    @Synchronized
    fun audio(vid: String): File? {
        load()
        if (!done.containsKey(vid)) return null
        return File(dir, "$vid.audio").takeIf { it.isFile }
    }

    /** A file:// URI of the saved cover, or null. */
    @Synchronized
    fun art(vid: String): String? {
        load()
        if (!done.containsKey(vid)) return null
        return File(dir, "$vid.jpg").takeIf { it.isFile }?.let { Uri.fromFile(it).toString() }
    }

    /** Downloaded songs in the order they came (so an album keeps its track order), with their
     *  covers pointing at the saved files. */
    @Synchronized
    fun list(): List<Item> {
        load()
        return done.values.map { it.copy(thumb = art(it.id) ?: it.thumb) }
    }

    @Synchronized
    fun bytes(): Long {
        load()
        return done.keys.sumOf { File(dir, "$it.audio").length() + File(dir, "$it.jpg").length() }
    }

    /** The Downloads page, shaped like a playlist so the usual page view shows it. */
    fun page(): Page {
        val items = list()
        val mb = bytes() / (1 shl 20)
        val p = progress.value
        val sub = buildString {
            append(if (items.size == 1) "1 song" else "${items.size} songs")
            if (items.isNotEmpty()) append(" · $mb MB")
            if (p.isNotEmpty()) append(" · downloading $p")
        }
        return Page(
            header = Header(title = "Downloads", sub = sub, kindLine = "On this phone", thumb = items.firstOrNull()?.thumb),
            sections = mutableListOf(Section("", items.toMutableList(), Style.List)),
        )
    }

    // ------------------------------------------------------------ changes
    /** Queue songs for download; returns how many were new. */
    fun add(items: List<Item>): Int {
        val n = synchronized(this) {
            load()
            val fresh = items.filter { it.kind == Kind.Song && it.ok && !done.containsKey(it.id) && pending.none { p -> p.id == it.id } }
                .distinctBy { it.id }
            pending.addAll(fresh.map { it.copy() })
            batchTotal += fresh.size
            savePending()
            fresh.size
        }
        if (n > 0) {
            version.value++
            start()
        }
        return n
    }

    fun remove(vid: String) {
        synchronized(this) {
            load()
            done.remove(vid)
            pending.removeAll { it.id == vid }
            File(dir, "$vid.audio").delete()
            File(dir, "$vid.jpg").delete()
            saveIndex()
            savePending()
        }
        version.value++
    }

    fun removeAll() {
        synchronized(this) {
            load()
            pending.clear()
            done.clear()
            dir.listFiles()?.forEach { it.delete() }
            saveIndex()
            savePending()
        }
        version.value++
    }

    /** Carry on with downloads left from the last run. */
    fun resume() {
        val any = synchronized(this) {
            load()
            batchTotal = pending.size
            pending.isNotEmpty()
        }
        if (any) start()
    }

    // ------------------------------------------------------------ worker
    private fun start() {
        synchronized(this) {
            if (worker?.isActive == true) return
            worker = scope.launch { run() }
        }
    }

    private fun run() {
        while (true) {
            val it = synchronized(this) { pending.firstOrNull() } ?: break
            // ask for the next song's link now, so an ad-slot wait runs while this one downloads
            synchronized(this) { pending.elementAtOrNull(1) }?.let { nx ->
                if (app.streams.cached(nx.id) == null) scope.launch { runCatching { app.streams.resolve(nx.id) } }
            }
            progress.value = "${batchOk + batchFailed + 1} of ${batchTotal.coerceAtLeast(1)}"
            version.value++
            val ok = try {
                fetch(it)
                true
            } catch (e: Exception) {
                Log.w("Minim", "download ${it.id} failed: $e")
                false
            }
            // a failed song goes to the back of the line once more (YouTube's checks come and go)
            val retry = !ok && (tries[it.id] ?: 0) < 1
            synchronized(this) {
                pending.removeAll { p -> p.id == it.id }
                if (ok) {
                    done[it.id] = it
                    saveIndex()
                } else if (retry) {
                    tries[it.id] = (tries[it.id] ?: 0) + 1
                    pending.addLast(it)
                }
                savePending()
            }
            if (ok) batchOk++ else if (!retry) batchFailed++
            version.value++
        }
        val msg = when {
            batchFailed == 0 -> if (batchOk == 1) "Downloaded 1 song" else "Downloaded $batchOk songs"
            batchOk == 0 -> "Couldn't download ($batchFailed failed). No internet?"
            else -> "Downloaded $batchOk songs, $batchFailed failed"
        }
        if (batchOk + batchFailed > 0) MinimApp.status.value = msg
        synchronized(this) {
            batchOk = 0
            batchFailed = 0
            batchTotal = 0
            tries.clear()
        }
        progress.value = ""
        version.value++
    }

    private fun fetch(song: Item) {
        val tmp = File(dir, "${song.id}.part")
        var attempt = 0
        while (true) {
            val s = app.streams.resolve(song.id, fresh = attempt >= 2, newVisitor = attempt == 2)
            Streams.waitUntil(s.availableAt)
            // in 4 MB pieces: one long open-ended request can be slowed to playback speed
            var forbidden = false
            tmp.outputStream().use { out ->
                var from = 0L
                var total = Long.MAX_VALUE
                while (from < total) {
                    val req = Request.Builder().url(s.url).header("User-Agent", Streams.UA)
                        .header("Range", "bytes=$from-${from + CHUNK - 1}").build()
                    val got = http.newCall(req).execute().use { r ->
                        if (r.code == 403 && from == 0L && attempt < 3) {
                            forbidden = true
                            return@use -1L
                        }
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        // Content-Range: bytes 0-4194303/7891234
                        total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                            ?: (if (r.code == 200) r.body.contentLength().takeIf { it > 0 } else null) ?: total
                        r.body.byteStream().use { inp -> inp.copyTo(out, 64 * 1024) }
                    }
                    if (got < 0) break
                    if (got == 0L) {
                        if (total == Long.MAX_VALUE) break
                        throw IOException("no data at $from of $total")
                    }
                    from += got
                    if (total == Long.MAX_VALUE && got < CHUNK) break
                }
                if (!forbidden && total != Long.MAX_VALUE && from != total) throw IOException("cut short: $from of $total bytes")
            }
            if (!forbidden) break
            attempt++
            Thread.sleep(2000)
        }
        val audio = File(dir, "${song.id}.audio")
        if (!tmp.renameTo(audio)) throw IOException("can't save")
        song.thumb?.let { url ->
            runCatching {
                app.http.newCall(Request.Builder().url(big(url, 544)!!).build()).execute().use { r ->
                    if (r.isSuccessful) r.body.byteStream().use { inp -> File(dir, "${song.id}.jpg").outputStream().use { out -> inp.copyTo(out) } }
                }
            }
        }
        Log.i("Minim", "downloaded ${song.id} ${audio.length() / 1024} KB")
    }

    // ------------------------------------------------------------ files
    private fun load() {
        if (loaded) return
        loaded = true
        readList(File(dir, "index.json")).forEach { done[it.id] = it }
        pending.addAll(readList(File(dir, "pending.json")).filter { !done.containsKey(it.id) })
    }

    private fun saveIndex() = writeList(File(dir, "index.json"), done.values.toList())

    private fun savePending() = writeList(File(dir, "pending.json"), pending.toList())

    private fun readList(f: File): List<Item> = try {
        if (!f.isFile) emptyList() else JSONArray(f.readText()).let { a ->
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Item(
                    kind = Kind.Song,
                    id = o.getString("id"),
                    title = o.optString("title"),
                    artists = o.optString("artists"),
                    artistId = o.optString("artistId").ifEmpty { null },
                    album = o.optString("album"),
                    albumId = o.optString("albumId").ifEmpty { null },
                    sub = o.optString("sub"),
                    secs = o.optInt("secs", -1).takeIf { it >= 0 },
                    thumb = o.optString("thumb").ifEmpty { null },
                )
            }
        }
    } catch (e: Exception) {
        Log.w("Minim", "can't read ${f.name}: $e")
        emptyList()
    }

    private fun writeList(f: File, items: List<Item>) {
        val a = JSONArray()
        for (it in items) a.put(
            JSONObject().put("id", it.id).put("title", it.title).put("artists", it.artists).put("artistId", it.artistId ?: "")
                .put("album", it.album).put("albumId", it.albumId ?: "").put("sub", it.sub).put("secs", it.secs ?: -1)
                .put("thumb", it.thumb ?: "")
        )
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(f)
    }
}
