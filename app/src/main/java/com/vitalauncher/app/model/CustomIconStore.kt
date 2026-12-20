package com.vitalauncher.app.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.util.AtomicFile
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.util.tryWrite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** Keep only the finished bubble in private storage. Picker grants can expire immediately. */
class CustomIconStore(private val context: Context) {
    private val directory = File(context.filesDir, "custom_icons")

    // Shortcut IDs can contain slashes or be longer than a filesystem component.
    private fun file(key: String): AtomicFile {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val name = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return AtomicFile(File(directory, "$name.png"))
    }

    suspend fun load(apps: List<AppInfo>): Map<String, ImageBitmap> = withContext(Dispatchers.IO) {
        if (!directory.isDirectory) return@withContext emptyMap()
        buildMap {
            for (app in apps) {
                val icon = file(app.key)
                if (!icon.baseFile.exists()) continue
                try {
                    val bitmap = icon.openRead().use { BitmapFactory.decodeStream(it) } ?: continue
                    put(app.key, bitmap.asImageBitmap())
                } catch (_: IOException) {
                    // Leave the original icon in place if a saved file is unreadable.
                }
            }
        }
    }

    suspend fun update(key: String, uri: Uri?): ImageBitmap? = withContext(Dispatchers.IO) {
        val icon = file(key)
        if (uri == null) {
            icon.delete()
            check(!icon.baseFile.exists())
            return@withContext null
        }
        val bitmap = decode(uri)
        icon.tryWrite { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.asImageBitmap()
    }

    private fun decode(uri: Uri): Bitmap {
        fun open() = context.contentResolver.openInputStream(uri) ?: throw IOException("No image stream")

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        val shorter = minOf(options.outWidth, options.outHeight)
        val longer = maxOf(options.outWidth, options.outHeight)
        require(shorter > 0)
        // Sample before allocating pixels, bounding even unusually wide panoramas.
        options.inJustDecodeBounds = false
        var sample = 1
        while (shorter / sample >= 2 * AppRepository.ICON_SIZE_PX || longer / sample > 4096) {
            sample *= 2
        }
        options.inSampleSize = sample
        val orientation = try {
            open().use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val src = open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Invalid image")
        return AppRepository.circularIcon(src, orientation)
    }
}
