package com.calebms.ciphersilo.feature.vault

import android.content.Context
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.decode.VideoFrameDecoder
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.request.Options
import com.calebms.ciphersilo.core.model.CloudThumbnailSource
import com.calebms.ciphersilo.core.model.VaultFile
import okio.Buffer

/** Coil request wrapper for lazy encrypted cloud WebP thumbnails (`thumbs/<shard>/<blobId>.enc`). */
data class CloudThumbRequest(val file: VaultFile)

private class CloudThumbKeyer : Keyer<CloudThumbRequest> {
    override fun key(data: CloudThumbRequest, options: Options): String =
        "cloud_thumb:${data.file.blobId}"
}

private class CloudThumbFetcher(
    private val request: CloudThumbRequest,
    private val options: Options,
    private val source: CloudThumbnailSource
) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val bytes = source.loadThumbnailBytes(request.file) ?: return null
        val buffer = Buffer().write(bytes)
        return SourceResult(
            source = ImageSource(buffer, options.context),
            mimeType = "image/webp",
            dataSource = DataSource.NETWORK
        )
    }

    class Factory(
        private val source: CloudThumbnailSource
    ) : Fetcher.Factory<CloudThumbRequest> {
        override fun create(
            data: CloudThumbRequest,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = CloudThumbFetcher(data, options, source)
    }
}

/**
 * Shared Coil [ImageLoader] configured with [VideoFrameDecoder] for local media and an optional
 * [CloudThumbFetcher] backed by an encrypted-at-rest LRU disk cache for cloud thumbnails.
 */
object VaultImageLoaderHolder {
    @Volatile
    private var instance: ImageLoader? = null

    @Volatile
    private var boundSource: CloudThumbnailSource? = null

    fun get(context: Context, cloudThumbnailSource: CloudThumbnailSource? = null): ImageLoader {
        val existing = instance
        if (existing != null && boundSource === cloudThumbnailSource) return existing
        return synchronized(this) {
            val current = instance
            if (current != null && boundSource === cloudThumbnailSource) {
                current
            } else {
                ImageLoader.Builder(context.applicationContext)
                    .components {
                        add(VideoFrameDecoder.Factory())
                        if (cloudThumbnailSource != null) {
                            add(CloudThumbKeyer())
                            add(CloudThumbFetcher.Factory(cloudThumbnailSource))
                        }
                    }
                    .crossfade(true)
                    .build()
                    .also {
                        instance = it
                        boundSource = cloudThumbnailSource
                    }
            }
        }
    }
}
