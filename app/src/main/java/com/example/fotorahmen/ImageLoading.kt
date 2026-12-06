package com.example.fotorahmen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build

/** Lädt Bilder und Video-Vorschaubilder verkleinert (spart Speicher und Zeit). */
object ImageLoading {

    /** Dekodiert ein Bild so, dass die längere Seite ungefähr [targetPx] groß ist (nie kleiner). */
    fun decodeSampled(context: Context, uri: Uri, targetPx: Int): Bitmap? {
        val resolver = context.contentResolver
        fun sampleSize(w: Int, h: Int): Int {
            var s = 1
            while (maxOf(w, h) / (s * 2) >= targetPx) s *= 2
            return s
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(resolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height))
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight) }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Vorschaubild für Galerie: Foto verkleinert bzw. ein Einzelbild aus dem Video. */
    fun thumbnail(context: Context, item: FrameItem, sizePx: Int): Bitmap? = runCatching {
        if (!item.isVideo) return@runCatching decodeSampled(context, item.uri, sizePx)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, item.uri)
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sizePx * 2, sizePx * 2
                )
            } else {
                retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            frame ?: retriever.frameAtTime
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()
}
