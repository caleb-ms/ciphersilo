package com.calebms.ciphersilo.feature.vault

import android.content.Context
import coil.ImageLoader
import coil.decode.VideoFrameDecoder

/**
 * Shared Coil [ImageLoader] configured with [VideoFrameDecoder] so local images and local video
 * poster frames decode smoothly from `localUri` or app-private preview files without wasting RAM.
 */
object VaultImageLoaderHolder {
    @Volatile
    private var instance: ImageLoader? = null

    fun get(context: Context): ImageLoader {
        val existing = instance
        if (existing != null) return existing
        return synchronized(this) {
            instance ?: ImageLoader.Builder(context.applicationContext)
                .components {
                    add(VideoFrameDecoder.Factory())
                }
                .crossfade(true)
                .build()
                .also { instance = it }
        }
    }
}
