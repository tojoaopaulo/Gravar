package com.example.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedVideoClip(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long
)

/**
 * Salva arquivos MP4 na galeria pública do aparelho (MediaStore.Video / Movies/OkCamera)
 * usando API compatível do Android 7 (API 24) ao Android 16 (API 36), sem exigir permissões
 * amplas de leitura de mídia para listar os clipes gravados pelo próprio aplicativo.
 */
object MediaStoreVideoSaver {

    private const val RELATIVE_SUBDIR = "OkCamera"

    suspend fun saveTempVideoToGallery(
        context: Context,
        tempFile: File,
        durationMs: Long
    ): Result<SavedVideoClip> = withContext(Dispatchers.IO) {
        runCatching {
            require(tempFile.exists() && tempFile.length() > 0L) {
                "Arquivo temporário de vídeo inválido ou vazio"
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val displayName = "OKCAM_$timestamp.mp4"
            val resolver = context.contentResolver

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/$RELATIVE_SUBDIR"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                } else {
                    @Suppress("DEPRECATION")
                    val moviesDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                        RELATIVE_SUBDIR
                    )
                    if (!moviesDir.exists()) moviesDir.mkdirs()
                    @Suppress("DEPRECATION")
                    put(
                        MediaStore.Video.Media.DATA,
                        File(moviesDir, displayName).absolutePath
                    )
                }
                if (durationMs > 0L) {
                    put(MediaStore.Video.Media.DURATION, durationMs)
                }
            }

            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }

            val itemUri = resolver.insert(collection, values)
                ?: error("Não foi possível registrar o vídeo na Galeria")

            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    tempFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                } ?: error("Falha ao abrir fluxo de gravação na Galeria")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val finalizeValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, finalizeValues, null, null)
                }

                SavedVideoClip(
                    uri = itemUri,
                    displayName = displayName,
                    durationMs = durationMs,
                    sizeBytes = tempFile.length(),
                    dateAddedSec = System.currentTimeMillis() / 1000L
                )
            } catch (t: Throwable) {
                resolver.delete(itemUri, null, null)
                throw t
            } finally {
                tempFile.delete()
            }
        }
    }

    /**
     * Lista os vídeos salvos por este aplicativo na Galeria sem precisar de READ_MEDIA_VIDEO
     * (no Android 10+ o MediaStore retorna automaticamente os itens cujo proprietário é o próprio app).
     */
    suspend fun loadAppSavedClips(context: Context): List<SavedVideoClip> = withContext(Dispatchers.IO) {
        val clips = mutableListOf<SavedVideoClip>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED
        )
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("OKCAM_%")
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        runCatching {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "OKCAM.mp4"
                    val dur = cursor.getLong(durCol)
                    val size = cursor.getLong(sizeCol)
                    val date = cursor.getLong(dateCol)
                    clips.add(
                        SavedVideoClip(
                            uri = ContentUris.withAppendedId(collection, id),
                            displayName = name,
                            durationMs = dur,
                            sizeBytes = size,
                            dateAddedSec = date
                        )
                    )
                }
            }
        }
        clips
    }
}
