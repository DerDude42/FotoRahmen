package com.example.fotorahmen

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Ein Foto oder Video im Bilderrahmen. */
data class FrameItem(val uri: Uri, val takenAt: Long, val isVideo: Boolean)

/**
 * Findet alle Fotos und Videos in den freigegebenen Ordnern (rekursiv) und ermittelt ihr Aufnahmedatum:
 * Metadaten (EXIF bzw. Video-Metadaten) → Datum im Dateinamen (z. B. 20231205_090102.jpg) → Änderungsdatum.
 * Ermittelte Daten werden zwischengespeichert, damit spätere Scans schnell sind.
 */
object MediaRepository {

    private const val CACHE_FILE = "photo_dates.tsv"
    /** Daten vor 1990 sind Platzhalter (z. B. 1904-01-01 bei Videos ohne Datum). */
    private const val MIN_PLAUSIBLE = 631_152_000_000L

    private val nameDate = Regex(
        """((?:19|20)\d{2})[-_]?(\d{2})[-_]?(\d{2})(?:[-_ T]?(\d{2})[-_.:]?(\d{2})[-_.:]?(\d{2}))?"""
    )

    fun scan(context: Context, folders: List<Uri>): List<FrameItem> {
        val resolver = context.contentResolver
        val cacheFile = File(context.filesDir, CACHE_FILE)
        val cache = readCache(cacheFile)
        val newCache = HashMap<String, Pair<Long, Long>>()
        val result = LinkedHashMap<Uri, FrameItem>()

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        for (tree in folders) {
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: continue
            val pending = ArrayDeque<String>().apply { add(rootId) }
            while (pending.isNotEmpty()) {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, pending.removeFirst())
                runCatching { resolver.query(children, projection, null, null, null) }.getOrNull()?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val mime = c.getString(1) ?: continue
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            pending.add(id)
                            continue
                        }
                        val isVideo = mime.startsWith("video/")
                        if (!isVideo && !mime.startsWith("image/")) continue
                        val name = c.getString(2).orEmpty()
                        if (name.startsWith(".")) continue // versteckte Dateien / .trashed-…
                        val lastModified = if (c.isNull(3)) 0L else c.getLong(3)
                        // Gleiche Datei über überlappende Ordner nur einmal aufnehmen.
                        val uri = DocumentsContract.buildDocumentUri(tree.authority, id)
                        if (uri in result) continue
                        val treeUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

                        val cached = cache[id]
                        val takenAt = if (cached != null && cached.first == lastModified) cached.second
                        else (if (isVideo) dateFromVideo(context, treeUri) else dateFromExif(resolver, treeUri))
                            ?: dateFromName(name) ?: lastModified
                        newCache[id] = lastModified to takenAt
                        result[uri] = FrameItem(treeUri, takenAt, isVideo)
                    }
                }
            }
        }
        if (newCache != cache) runCatching { writeCache(cacheFile, newCache) }
        return result.values.toList()
    }

    private fun dateFromExif(resolver: ContentResolver, uri: Uri): Long? = runCatching {
        resolver.openInputStream(uri)?.use { stream ->
            val exif = ExifInterface(stream)
            val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                ?: return@use null
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(raw.trim())?.time
        }
    }.getOrNull()?.takeIf { plausible(it) }

    /** Video-Metadaten, z. B. "20231205T090102.000Z" (UTC). */
    private fun dateFromVideo(context: Context, uri: Uri): Long? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) ?: return@runCatching null
            val digits = raw.trim().replace(Regex("""\.\d+"""), "")
            val utc = TimeZone.getTimeZone("UTC")
            listOf("yyyyMMdd'T'HHmmss'Z'", "yyyyMMdd'T'HHmmss").firstNotNullOfOrNull { pattern ->
                runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply { timeZone = utc }.parse(digits)?.time
                }.getOrNull()
            }
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()?.takeIf { plausible(it) }

    private fun dateFromName(name: String): Long? {
        for (m in nameDate.findAll(name)) {
            val (y, mo, d) = m.destructured.toList().take(3).map { it.toInt() }
            if (mo !in 1..12 || d !in 1..31) continue
            val h = m.groupValues[4].toIntOrNull() ?: 12
            val mi = m.groupValues[5].toIntOrNull() ?: 0
            val s = m.groupValues[6].toIntOrNull() ?: 0
            if (h > 23 || mi > 59 || s > 59) continue
            val millis = Calendar.getInstance().apply {
                clear()
                set(y, mo - 1, d, h, mi, s)
            }.timeInMillis
            if (plausible(millis)) return millis
        }
        return null
    }

    private fun plausible(millis: Long): Boolean =
        millis > MIN_PLAUSIBLE && millis < System.currentTimeMillis() + FrameSettings.DAY_MS

    private fun readCache(file: File): Map<String, Pair<Long, Long>> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            file.readLines().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size != 3) return@mapNotNull null
                val mod = parts[1].toLongOrNull() ?: return@mapNotNull null
                val taken = parts[2].toLongOrNull() ?: return@mapNotNull null
                parts[0] to (mod to taken)
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun writeCache(file: File, cache: Map<String, Pair<Long, Long>>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.bufferedWriter().use { w ->
            for ((id, v) in cache) {
                if ('\t' in id || '\n' in id) continue
                w.write("$id\t${v.first}\t${v.second}\n")
            }
        }
        tmp.renameTo(file)
    }
}
