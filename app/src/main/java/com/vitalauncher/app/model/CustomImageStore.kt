package com.vitalauncher.app.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.util.AtomicFile
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.util.tryWrite
import com.vitalauncher.app.model.AppRepository.frozen
import com.vitalauncher.app.model.AppRepository.orient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

private const val KEY_OWNERS = "owners"
private const val MAX_CARD_WIDTH_PX = 1920

/**
 * Images the user picked for apps and shortcuts, one per [AppInfo.key]. Only the finished image is
 * kept, in private storage, since picker grants can expire immediately.
 *
 * Callers must not run [update] and [prune] on the same store at once.
 */
class CustomImageStore private constructor(
    private val context: Context,
    /** Names both the folder of images and the preferences listing who they belong to. */
    private val name: String,
    private val extension: String,
    private val format: Bitmap.CompressFormat,
    private val quality: Int,
    /** The size the finished image has to fill. */
    private val target: Size,
    private val render: (src: Bitmap, orientation: Int, target: Size) -> Bitmap,
) {
    private val directory = File(context.filesDir, name)
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** Keys with an image. File names are hashes, so this is the only way back from a file to an app
     * that isn't in the installed list right now. */
    private var owners: Set<String>
        get() = prefs.getStringSet(KEY_OWNERS, null).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(KEY_OWNERS, value).apply()

    // Shortcut IDs can contain slashes or be longer than a filesystem component.
    private fun fileName(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + ".$extension"
    }

    private fun file(key: String) = AtomicFile(File(directory, fileName(key)))

    /** The image saved for [key], or null if there is none or it's unreadable. */
    suspend fun load(key: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val image = file(key)
        if (!image.baseFile.exists()) return@withContext null
        try {
            image.openRead().use { BitmapFactory.decodeStream(it) }?.apply { prepareToDraw() }?.asImageBitmap()
        } catch (_: IOException) {
            null
        }
    }

    suspend fun loadAll(apps: List<AppInfo>): Map<String, ImageBitmap> = withContext(Dispatchers.IO) {
        if (!directory.isDirectory) return@withContext emptyMap()
        buildMap {
            for (app in apps) load(app.key)?.let { put(app.key, it) }
        }
    }

    /** Saves the image at [uri] for [key], or deletes the current one if [uri] is null. */
    suspend fun update(key: String, uri: Uri?): ImageBitmap? = withContext(Dispatchers.IO) {
        val image = file(key)
        if (uri == null) {
            image.delete()
            check(!image.baseFile.exists())
            owners -= key
            return@withContext null
        }
        val bitmap = decode(uri)
        image.tryWrite { check(bitmap.compress(format, quality, it)) }
        owners += key
        bitmap.asImageBitmap()
    }

    /** Deletes images whose app or shortcut is gone, plus anything left by an interrupted write.
     * [stillExists] is only asked about owners that aren't among the [installed] keys. */
    suspend fun prune(installed: Set<String>, stillExists: (String) -> Boolean) = withContext(Dispatchers.IO) {
        val files = directory.listFiles().orEmpty()
        // Including the installed ones picks up images saved before owners were recorded.
        val kept = (installed + owners.filter { it !in installed && stillExists(it) }).associateBy(::fileName)
        for (file in files) {
            // AtomicFile keeps the last good copy in .bak and an unfinished one in .new.
            val unfinished = file.name.endsWith(".new")
            if (unfinished || file.name.removeSuffix(".bak") !in kept) file.delete()
        }
        val remaining = files.filter { it.exists() }.mapNotNullTo(mutableSetOf()) { kept[it.name.removeSuffix(".bak")] }
        if (remaining != owners) owners = remaining
    }

    private fun decode(uri: Uri): Bitmap {
        fun open() = context.contentResolver.openInputStream(uri) ?: throw IOException("No image stream")

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        require(options.outWidth > 0 && options.outHeight > 0)
        val orientation = try {
            open().use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val needed = if (isSideways(orientation)) Size(target.height, target.width) else target
        // Sample before allocating pixels, bounding even unusually wide panoramas.
        var sample = 1
        while ((options.outWidth / sample >= 2 * needed.width && options.outHeight / sample >= 2 * needed.height) ||
            maxOf(options.outWidth, options.outHeight) / sample > 4096
        ) {
            sample *= 2
        }
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        val src = open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Invalid image")
        return render(src, orientation, target)
    }

    companion object {
        fun icons(context: Context) = CustomImageStore(
            context, "custom_icons", "png", Bitmap.CompressFormat.PNG, 100,
            Size(AppRepository.ICON_SIZE_PX, AppRepository.ICON_SIZE_PX),
        ) { src, orientation, _ -> AppRepository.circularIcon(src, orientation) }

        /** Lossy WebP, which keeps transparency but is far smaller than a PNG of a photo. */
        @Suppress("DEPRECATION")
        fun cards(context: Context): CustomImageStore {
            // The launcher is always landscape, whatever the display happens to be right now.
            val screen = context.resources.displayMetrics
            val width = maxOf(screen.widthPixels, screen.heightPixels)
            val height = minOf(screen.widthPixels, screen.heightPixels)
            val shrink = minOf(1f, MAX_CARD_WIDTH_PX / width.toFloat())
            return CustomImageStore(
                context, "card_images", "webp", Bitmap.CompressFormat.WEBP, 90,
                Size((width * shrink).toInt(), (height * shrink).toInt()), ::croppedToFill,
            )
        }

        /** True if [orientation] swaps the image's width and height. */
        private fun isSideways(orientation: Int) =
            orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270

        /** Crops [src] around its center to the shape of [target], shrinking but never enlarging it. */
        private fun croppedToFill(src: Bitmap, orientation: Int, target: Size): Bitmap {
            val sideways = isSideways(orientation)
            val width = if (sideways) src.height else src.width
            val height = if (sideways) src.width else src.height
            val fill = maxOf(target.width / width.toFloat(), target.height / height.toFloat())
            val scale = minOf(fill, 1f)
            val out = Bitmap.createBitmap(
                (target.width * scale / fill).toInt().coerceAtLeast(1),
                (target.height * scale / fill).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(out)
            canvas.translate(out.width / 2f, out.height / 2f)
            canvas.orient(orientation)
            val transform = Matrix().apply {
                setTranslate(-src.width / 2f, -src.height / 2f)
                postScale(scale, scale)
            }
            canvas.drawBitmap(src, transform, Paint(Paint.FILTER_BITMAP_FLAG))
            out.setHasAlpha(src.hasAlpha())
            return out.frozen()
        }
    }
}
