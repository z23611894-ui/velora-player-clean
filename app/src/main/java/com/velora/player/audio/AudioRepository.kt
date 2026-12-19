package com.velora.player.audio

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.coroutineContext

class AudioRepository(private val context: Context, private val dao: AudioDao) {
    val active: Flow<List<AudioTrack>> = dao.observeActive()
    val trash: Flow<List<AudioTrack>> = dao.observeTrash()

    suspend fun activeOnce(): List<AudioTrack> = dao.allOnce().filterNot { it.isTrashed }
    suspend fun allOnce(): List<AudioTrack> = dao.allOnce()

    /** Scans Android's shared audio collection. There is intentionally no file-import picker. */
    suspend fun scanDevice(): Int = withContext(Dispatchers.IO) {
        val previousRecords = dao.allOnce()
        val previous = previousRecords.associateBy { it.uri }
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.MIME_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection += MediaStore.Audio.Media.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            projection += MediaStore.Audio.Media.DATA
        }

        val results = ArrayList<AudioTrack>(256)
        // A null cursor is a scan failure, not an empty library. Never prune saved
        // playback positions/favorites after a provider or permission error.
        val cursor = context.contentResolver.query(
            collection,
            projection.toTypedArray(),
            "${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DURATION} > 0",
            null,
            "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        ) ?: error("تعذر فتح فهرس ملفات الصوت من Android")
        cursor.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
            val pathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
            }

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id).toString()
                val old = previous[uri]
                val originalName = cursor.getString(nameCol) ?: "Audio"
                val title = originalName.substringBeforeLast('.', originalName).ifBlank { originalName }
                val rawPath = if (pathCol >= 0) cursor.getString(pathCol).orEmpty() else ""
                val relativePath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    rawPath
                } else {
                    rawPath.substringBeforeLast('/', "")
                }
                results += AudioTrack(
                    uri = uri,
                    title = title,
                    durationMs = cursor.getLong(durationCol).coerceAtLeast(0L),
                    sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                    dateAddedSec = cursor.getLong(addedCol),
                    dateModifiedSec = cursor.getLong(modifiedCol),
                    relativePath = relativePath,
                    mimeType = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else "audio/*",
                    lastPositionMs = old?.lastPositionMs ?: 0L,
                    isFavorite = old?.isFavorite ?: false,
                    isTrashed = old?.isTrashed ?: false,
                    trashReason = old?.trashReason.orEmpty(),
                    metadataDateMs = old?.metadataDateMs,
                    metadataChecked = old?.metadataChecked ?: false
                )
            }
        }
        if (results.isNotEmpty()) dao.upsertAll(results)
        val foundUris = results.asSequence().map { it.uri }.toHashSet()
        previousRecords.asSequence()
            .filter { !it.isTrashed && it.uri !in foundUris }
            .forEach { dao.deleteRecord(it.uri) }
        results.size
    }

    suspend fun savePosition(uri: String, positionMs: Long) {
        dao.updatePosition(uri, positionMs.coerceAtLeast(0L))
    }

    suspend fun toggleFavorite(uri: String): Boolean {
        val item = dao.byUri(uri) ?: return false
        val next = !item.isFavorite
        dao.updateFavorite(uri, next)
        return next
    }

    suspend fun trash(uri: String, reason: String = "نُقل إلى سلة التطبيق") {
        dao.moveToTrash(uri, reason)
    }

    suspend fun restore(uri: String) = dao.restore(uri)
    suspend fun removeDatabaseRecord(uri: String) = dao.deleteRecord(uri)
    suspend fun updateTitle(uri: String, title: String) = dao.updateTitle(uri, title)

    suspend fun fillMissingMetadataDates(): Int = withContext(Dispatchers.IO) {
        val pending = dao.allOnce().filter { !it.isTrashed && !it.metadataChecked }
        var count = 0
        for (item in pending) {
            coroutineContext.ensureActive()
            dao.updateMetadataDate(item.uri, readMetadataDate(item.uri))
            count++
            if (count % 8 == 0) yield()
        }
        count
    }

    private fun readMetadataDate(uri: String): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(uri))
            parseDate(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Only byte-for-byte identical files are classified as duplicates.
     * Same title, duration, or file size alone is never enough to move a file.
     * Duplicates are moved to the app trash; no original file is permanently deleted here.
     */
    suspend fun removeExactDuplicates(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int = withContext(Dispatchers.IO) {
        val active = dao.allOnce().filterNot { it.isTrashed }
        val candidates = active.filter { it.sizeBytes > 0L }
            .groupBy { it.sizeBytes }
            .values.filter { it.size > 1 }
            .flatten()
            .sortedWith(compareBy<AudioTrack> { it.dateAddedSec }.thenBy { it.uri })

        val digestOwners = HashMap<String, String>()
        val duplicateUris = LinkedHashSet<String>()
        candidates.forEachIndexed { index, track ->
            coroutineContext.ensureActive()
            val digest = sha256(track.uri)
            if (digest != null) {
                val owner = digestOwners.putIfAbsent(digest, track.uri)
                if (owner != null) duplicateUris.add(track.uri)
            }
            if (index % 3 == 0 || index == candidates.lastIndex) onProgress(index + 1, candidates.size)
            if (index % 4 == 0) yield()
        }

        duplicateUris.forEach { uri ->
            coroutineContext.ensureActive()
            dao.moveToTrash(uri, "نسخة مطابقة تماماً ببصمة SHA-256")
        }
        duplicateUris.size
    }

    private suspend fun sha256(uriString: String): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(Uri.parse(uriString)) ?: return null
            input.buffered(64 * 1024).use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun parseDate(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val formats = listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd", "yyyyMMdd'T'HHmmss", "yyyy")
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                    .parse(raw.take(pattern.length))?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }
}
