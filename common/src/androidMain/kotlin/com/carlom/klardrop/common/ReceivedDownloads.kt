package com.carlom.klardrop.common

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.carlom.klardrop.common.utils.log
import com.carlom.klardrop.common.utils.logLocal
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Where a received file is published on Android: the public Downloads/klardrop folder.
 *
 * There is no Downloads subfolder name elsewhere in the project (gallery saves use
 * Pictures/Klardrop and Movies/Klardrop, which are a different location). The public
 * folder name is therefore `klardrop`.
 *
 * MediaStore's [RELATIVE_PATH] is `Download/klardrop/` — volume-relative, with the
 * trailing slash the platform contract requires. The Files app shows that as
 * Downloads/klardrop (`/storage/emulated/0/Download/klardrop`). API 28 and below use
 * the same folder via [legacyDirectory].
 */
internal object ReceivedDownloads {
  internal const val FOLDER: String = "klardrop"

  /** MediaStore volume-relative form of public Downloads/klardrop. */
  internal const val RELATIVE_PATH: String = "Download/klardrop/"

  internal fun legacyDirectory(publicDownloads: File): File = File(publicDownloads, FOLDER)

  /**
   * Same collision rule as [getAvailableFilePath]: `notes.txt` then `notes-1.txt`.
   * [sanitizeFileName] strips any directory prefix so a hostile name cannot escape the folder.
   */
  internal fun allocateDisplayName(requested: String, taken: Set<String>): String {
    val safe = sanitizeFileName(requested)
    if (safe !in taken) return safe
    val extension = safe.substringAfterLast('.', missingDelimiterValue = "").let { ext ->
      if (ext.isEmpty()) "" else ".$ext"
    }
    val baseName = safe.substring(0, safe.length - extension.length)
    var counter = 1
    var candidate = "$baseName-$counter$extension"
    while (candidate in taken) {
      counter++
      candidate = "$baseName-$counter$extension"
    }
    return candidate
  }
}

/**
 * Publish [tempPath] into public Downloads/klardrop.
 *
 * API 29+ inserts through [MediaStore.Downloads] with [ReceivedDownloads.RELATIVE_PATH],
 * which creates the `klardrop` folder if it is missing and does not need a storage
 * permission. Older APIs write the legacy public directory when
 * [Manifest.permission.WRITE_EXTERNAL_STORAGE] is granted. A missing permission, or a
 * MediaStore rejection, throws [IOException] with a message the receive pipeline already
 * surfaces. Nothing here is written to app cache or app-specific storage as a successful save.
 */
internal suspend fun publishToPublicKlardropDownloads(
  context: Context,
  tempPath: Path,
  mimeType: String,
  displayName: String,
): String = withContext(Dispatchers.IO) {
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    try {
      return@withContext insertIntoDownloads(context, tempPath, mimeType, displayName)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Throwable) {
      logLocal("ReceivedDownloads", "MediaStore save to Downloads/klardrop failed", error)
      if (error is IOException) throw error
      val detail = error.message ?: error::class.simpleName ?: "MediaStore rejected the file"
      throw IOException("Couldn't save to Downloads/klardrop: $detail", error)
    }
  }
  saveToLegacyPublicDownloads(context, tempPath, displayName)
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun insertIntoDownloads(
  context: Context,
  tempPath: Path,
  mimeType: String,
  displayName: String,
): String {
  val resolver = context.contentResolver
  val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
  val safeName = ReceivedDownloads.allocateDisplayName(displayName, existingDownloadNames(resolver))
  val mime = mimeType.ifBlank { "application/octet-stream" }
  val values = ContentValues().apply {
    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
    put(MediaStore.MediaColumns.MIME_TYPE, mime)
    // Creates Download/klardrop when the folder is not already there.
    put(MediaStore.MediaColumns.RELATIVE_PATH, ReceivedDownloads.RELATIVE_PATH)
    put(MediaStore.MediaColumns.IS_PENDING, 1)
  }
  val uri = try {
    resolver.insert(collection, values)
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Throwable) {
    logLocal("ReceivedDownloads", "MediaStore insert into Downloads/klardrop failed", error)
    null
  } ?: throw IOException("MediaStore could not create Downloads/klardrop/$safeName")

  val wrote = try {
    resolver.openOutputStream(uri)?.use { out ->
      File(tempPath.toString()).inputStream().use { input -> input.copyTo(out) }
      true
    } ?: false
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Throwable) {
    logLocal("ReceivedDownloads", "MediaStore write failed for $uri", error)
    false
  }
  if (!wrote) {
    bestEffort { resolver.delete(uri, null, null) }
    throw IOException("Couldn't write Downloads/klardrop/$safeName")
  }

  val finish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
  val updated = try {
    resolver.update(uri, finish, null, null)
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Throwable) {
    bestEffort { resolver.delete(uri, null, null) }
    throw IOException("Couldn't publish Downloads/klardrop/$safeName: ${error.message}", error)
  }
  if (updated == 0) {
    bestEffort { resolver.delete(uri, null, null) }
    throw IOException("Couldn't publish Downloads/klardrop/$safeName")
  }

  bestEffort { SystemFileSystem.delete(tempPath) }
  log("ReceivedDownloads", "Saved $safeName to Downloads/klardrop ($uri)")
  return uri.toString()
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun existingDownloadNames(resolver: ContentResolver): Set<String> {
  val names = mutableSetOf<String>()
  try {
    resolver.query(
      MediaStore.Downloads.EXTERNAL_CONTENT_URI,
      arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
      "${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
      arrayOf(ReceivedDownloads.RELATIVE_PATH, "Download/klardrop"),
      null,
    )?.use { cursor ->
      val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
      if (index < 0) return names
      while (cursor.moveToNext()) {
        cursor.getString(index)?.let { names += it }
      }
    }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Throwable) {
    // Listing is only for de-duplication. A failure here must not hide the file we can still insert.
    logLocal("ReceivedDownloads", "Could not list Downloads/klardrop", error)
  }
  return names
}

private fun saveToLegacyPublicDownloads(
  context: Context,
  tempPath: Path,
  displayName: String,
): String {
  if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    != PackageManager.PERMISSION_GRANTED
  ) {
    throw IOException("Storage permission is required to save received files to Downloads/klardrop")
  }

  val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
  if (publicDownloads == null) {
    throw IOException("Public Downloads is not available on this device")
  }
  val dir = ReceivedDownloads.legacyDirectory(publicDownloads)
  if (!dir.isDirectory && !dir.mkdirs()) {
    throw IOException("Couldn't create Downloads/klardrop (${dir.absolutePath})")
  }

  val destination = try {
    getAvailableFilePath(Path(dir.absolutePath), displayName, SystemFileSystem)
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Throwable) {
    throw IOException("Couldn't choose a name in Downloads/klardrop: ${error.message}", error)
  }
  val destFile = File(destination.toString())
  try {
    File(tempPath.toString()).inputStream().use { input ->
      destFile.outputStream().use { output -> input.copyTo(output) }
    }
  } catch (cancelled: CancellationException) {
    bestEffort { destFile.delete() }
    throw cancelled
  } catch (error: Throwable) {
    bestEffort { destFile.delete() }
    throw IOException("Couldn't save to Downloads/klardrop: ${error.message ?: "write failed"}", error)
  }

  bestEffort { SystemFileSystem.delete(tempPath) }
  log("ReceivedDownloads", "Saved ${destFile.name} to ${destFile.absolutePath}")
  return destFile.absolutePath
}

private fun bestEffort(block: () -> Unit) {
  try {
    block()
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Throwable) {
  }
}
