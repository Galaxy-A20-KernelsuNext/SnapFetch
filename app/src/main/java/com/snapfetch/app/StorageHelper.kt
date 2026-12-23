package com.snapfetch.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import java.io.File

object StorageHelper {
    private const val PREF = "snapfetch_storage"
    private const val KEY_VIDEO_URI = "video_folder_uri"
    private const val KEY_AUDIO_URI = "audio_folder_uri"

    fun saveFolderUri(context: Context, uri: Uri, isAudio: Boolean) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {}
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(if (isAudio) KEY_AUDIO_URI else KEY_VIDEO_URI, uri.toString())
            .apply()
    }

    fun resetFolderUris(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_VIDEO_URI)
            .remove(KEY_AUDIO_URI)
            .apply()
    }

    fun getFolderUri(context: Context, isAudio: Boolean): Uri? {
        val str = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(if (isAudio) KEY_AUDIO_URI else KEY_VIDEO_URI, null)
        return str?.let { Uri.parse(it) }
    }

    fun getFolderDisplayName(context: Context, isAudio: Boolean): String {
        val uri = getFolderUri(context, isAudio)
            ?: return if (isAudio) "Music/SnapFetch" else "Movies/SnapFetch"
        return DocumentFile.fromTreeUri(context, uri)?.name ?: "Custom Folder"
    }

    fun getMime(ext: String, isAudio: Boolean): String = when (ext.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "opus", "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "webm" -> if (isAudio) "audio/ogg" else "video/webm"
        "mkv" -> "video/x-matroska"
        else -> if (isAudio) "audio/mp4" else "video/mp4"
    }

    fun sanitizeSubdir(raw: String?): String? {
        val clean = raw.orEmpty().replace(Regex("[\\\\/:*?\"<>|]"), "").trim().take(40)
        return clean.ifBlank { null }
    }

    fun moveTempToTarget(context: Context, tempFile: File, isAudio: Boolean, subDirName: String? = null): Uri? {
        val mime = getMime(tempFile.extension, isAudio)
        val safeSub = if (SettingsStore.saveToSubdir.value) sanitizeSubdir(subDirName) else null
        val customUri = getFolderUri(context, isAudio)
        return try {
            if (customUri != null) {
                var targetDir = DocumentFile.fromTreeUri(context, customUri) ?: return null
                if (safeSub != null) {
                    targetDir = targetDir.findFile(safeSub)?.takeIf { it.isDirectory }
                        ?: targetDir.createDirectory(safeSub)
                        ?: targetDir
                }
                val target = targetDir.createFile(mime, tempFile.nameWithoutExtension) ?: return null
                context.contentResolver.openOutputStream(target.uri)?.use { out ->
                    tempFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                target.uri
            } else {
                saveToMediaStore(context, tempFile, mime, isAudio, safeSub)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun saveToMediaStore(
        context: Context,
        file: File,
        mime: String,
        isAudio: Boolean,
        subDirName: String?
    ): Uri? {
        val baseDir = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val relPath = if (subDirName != null) "$baseDir/SnapFetch/$subDirName" else "$baseDir/SnapFetch"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }

            fun insertInto(uriCollection: Uri, relative: String, mimeStr: String): Uri? {
                return try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeStr)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val itemUri = resolver.insert(uriCollection, values) ?: return null
                    resolver.openOutputStream(itemUri)?.use { out ->
                        file.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                    itemUri
                } catch (_: Exception) {
                    null
                }
            }

            return insertInto(collection, relPath, mime)
                ?: insertInto(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    if (subDirName != null) "${Environment.DIRECTORY_DOWNLOADS}/SnapFetch/$subDirName"
                    else "${Environment.DIRECTORY_DOWNLOADS}/SnapFetch",
                    mime
                )
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(baseDir)
            val targetDir = File(dir, if (subDirName != null) "SnapFetch/$subDirName" else "SnapFetch").apply { mkdirs() }
            val dest = File(targetDir, file.name)
            file.copyTo(dest, overwrite = true)
            return Uri.fromFile(dest)
        }
    }

    fun openMedia(context: Context, uri: Uri?, mime: String) {
        if (uri == null) {
            Toast.makeText(context, "File not available", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Play with"))
        } catch (e: Exception) {
            Toast.makeText(context, "No player found", Toast.LENGTH_SHORT).show()
        }
    }

    fun getCacheSizeMb(context: Context): String {
        val bytes = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    fun clearUnusedCache(context: Context, activeTaskIds: Set<String>) {
        context.cacheDir.listFiles()?.forEach { f ->
            val keep = activeTaskIds.any { f.name == "dl_$it" }
            if (!keep) f.deleteRecursively()
        }
    }
}
