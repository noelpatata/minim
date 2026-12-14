package com.noel.minim

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Opens `minim:<videoId>` by resolving it to the visionOS stream URL first. A fresh URL can
 * answer 403 for a few seconds (YouTube's stream delay) and an old one 403s once it expires:
 * both are retried here, the second with a newly resolved URL.
 */
@OptIn(UnstableApi::class)
class YtDataSource(private val upstream: HttpDataSource, private val streams: Streams) : DataSource {
    private var uri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        if (dataSpec.uri.scheme != "minim") return upstream.open(dataSpec)
        val vid = dataSpec.uri.schemeSpecificPart
        var attempt = 0
        while (true) {
            val s = try {
                streams.resolve(vid, fresh = attempt >= 2)
            } catch (e: Exception) {
                throw IOException("can't resolve $vid: ${e.message}", e)
            }
            try {
                return upstream.open(dataSpec.withUri(Uri.parse(s.url)))
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                upstream.close()
                if (e.responseCode != 403 || attempt >= 5) throw e
                attempt++
                Log.i("Minim", "stream 403 for $vid, retry $attempt")
                if (attempt >= 2) streams.forget(vid)
                try {
                    Thread.sleep(if (attempt == 1) 2500 else 1500)
                } catch (_: InterruptedException) {
                    throw InterruptedIOException()
                }
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        uri = null
        upstream.close()
    }
}
