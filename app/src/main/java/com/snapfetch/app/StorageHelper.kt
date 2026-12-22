package com.snapfetch.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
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

    fun getFolderUri(context: Context, isAudio: Boolean): Uri? {
        val str = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(if (isAudio) KEY_AUDIO_URI else KEY_VIDEO_URI, null)
        return str?.let { Uri.parse(it) }
    }

    fun getFolderDisplayName(context: Context, isAudio: Boolean): String {
        val uri = getFolderUri(context, isAudio)
            ?: return if (isAudio) "Music/SnapFetch" else "Movies/SnapFetch"
        return DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected Folder"
    }

    fun moveTempToTarget(context: Context, tempFile: File, isAudio: Boolean): Boolean {
        val ext = tempFile.extension.lowercase()
        val mime = when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus", "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "webm" -> if (isAudio) "audio/webm" else "video/webm"
            "mkv" -> "video/x-matroska"
            else -> if (isAudio) "audio/*" else "video/mp4"
        }

        val customUri = getFolderUri(context, isAudio)
        return try {
            if (customUri != null) {
                val tree = DocumentFile.fromTreeUri(context, customUri) ?: return false
                val target = tree.createFile(mime, tempFile.nameWithoutExtension) ?: return false
                context.contentResolver.openOutputStream(target.uri)?.use { out ->
                    tempFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                true
            } else {
                saveToMediaStore(context, tempFile, mime, isAudio)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            tempFile.delete()
        }
    }

    private fun saveToMediaStore(context: Context, file: File, mime: String, isAudio: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val subDir = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$subDir/SnapFetch")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(itemUri)?.use { out ->
                file.inputStream().use { inp -> inp.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(itemUri, values, null, null)
            return true
        } else {
            val dir = context.getExternalFilesDir(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            ) ?: return false
            dir.mkdirs()
            file.copyTo(File(dir, file.name), overwrite = true)
            return true
        }
    }
}
