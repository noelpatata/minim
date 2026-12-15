package com.noel.minim

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import java.util.concurrent.TimeUnit

class MinimApp : Application(), SingletonImageLoader.Factory {
    lateinit var http: OkHttpClient
    lateinit var prefs: Prefs
    lateinit var api: Api
    lateinit var streams: Streams

    override fun onCreate() {
        super.onCreate()
        app = this
        http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        prefs = Prefs(this)
        api = Api(this, http, prefs)
        streams = Streams(http)
        Downloads.resume()
    }

    override fun newImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { http })) }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.12).build() }
        .diskCache { DiskCache.Builder().directory(context.cacheDir.resolve("img").toOkioPath()).maxSizeBytes(48L shl 20).build() }
        .build()

    companion object {
        lateinit var app: MinimApp

        /** One-line messages for the status strip ("Can't play …, skipping"). */
        val status = MutableStateFlow("")
    }
}

/** Bigger art from a YouTube thumbnail URL (googleusercontent ones carry their size). */
fun big(url: String?, px: Int): String? {
    url ?: return null
    if (url.contains("googleusercontent.com") || url.contains("ggpht.com")) {
        val r = Regex("=w\\d+-h\\d+")
        if (r.containsMatchIn(url)) return url.replace(r, "=w$px-h$px")
        val s = Regex("=s\\d+")
        if (s.containsMatchIn(url)) return url.replace(s, "=s$px")
    }
    return url
}

fun Item.toMedia(): MediaItem {
    val x = Bundle().apply {
        putString("artistId", artistId)
        putString("albumId", albumId)
        putString("thumb", thumb)
        putString("sub", sub)
        putInt("secs", secs ?: -1)
    }
    val md = MediaMetadata.Builder()
        .setTitle(title)
        .setArtist(artists.ifEmpty { sub })
        .setAlbumTitle(album.ifEmpty { null })
        .setArtworkUri((Downloads.art(id) ?: big(thumb, 544))?.let { Uri.parse(it) })
        .setIsPlayable(true)
        .setIsBrowsable(false)
        .setExtras(x)
    secs?.let { md.setDurationMs(it * 1000L) }
    return MediaItem.Builder().setMediaId(id).setUri("minim:$id").setMediaMetadata(md.build()).build()
}

fun MediaItem.toItem(): Item {
    val m = mediaMetadata
    val x = m.extras
    return Item(
        kind = Kind.Song,
        id = mediaId,
        title = m.title?.toString() ?: "",
        artists = m.artist?.toString() ?: "",
        artistId = x?.getString("artistId"),
        album = m.albumTitle?.toString() ?: "",
        albumId = x?.getString("albumId"),
        sub = x?.getString("sub") ?: m.artist?.toString() ?: "",
        secs = x?.getInt("secs", -1)?.takeIf { it >= 0 },
        thumb = Downloads.art(mediaId) ?: x?.getString("thumb"),
    )
}
