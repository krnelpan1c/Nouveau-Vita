package com.vitalauncher.app.model

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Queries the Android package manager for launchable apps, excluding this launcher itself. */
object AppRepository {

    internal const val ICON_SIZE_PX = 192
    private const val CARD_ICON_SIZE_PX = 512

    suspend fun loadLaunchableApps(context: Context): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val ownPackage = context.packageName

        val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        resolveInfos
            .filter { it.activityInfo.packageName != ownPackage }
            .map { resolveInfo ->
                val activityInfo = resolveInfo.activityInfo
                val label = resolveInfo.loadLabel(pm).toString()
                val iconDrawable = resolveInfo.loadIcon(pm)
                val bitmap = toCircularImageBitmap(iconDrawable)
                AppInfo(
                    packageName = activityInfo.packageName,
                    activityClassName = activityInfo.name,
                    label = label,
                    icon = bitmap,
                )
            }
            .distinctBy { it.key }
            .sortedBy { it.label.lowercase() }
            .plus(loadPinnedShortcuts(context))
    }

    /** Renders [drawable] into a pre-clipped anti-aliased circular [ImageBitmap] once on a worker
     * thread, eliminating per-bubble GPU stencil/path clip operations during 120 Hz scrolling. */
    private fun toCircularImageBitmap(drawable: Drawable, sizePx: Int = ICON_SIZE_PX): ImageBitmap {
        val src = drawable.toBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        return circularIcon(src, sizePx = sizePx).asImageBitmap()
    }

    /** Scale both axes equally until the shorter edge fills the circle, then crop around center. */
    internal fun circularIcon(
        src: Bitmap,
        orientation: Int = ExifInterface.ORIENTATION_NORMAL,
        sizePx: Int = ICON_SIZE_PX,
    ): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val radius = sizePx / 2f
        canvas.translate(radius, radius)
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> canvas.scale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> canvas.scale(1f, -1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> canvas.rotate(180f)
            ExifInterface.ORIENTATION_ROTATE_90 -> canvas.rotate(90f)
            ExifInterface.ORIENTATION_ROTATE_270 -> canvas.rotate(270f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { canvas.rotate(90f); canvas.scale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { canvas.rotate(90f); canvas.scale(-1f, 1f) }
        }
        val scale = sizePx.toFloat() / minOf(src.width, src.height)
        val transform = Matrix().apply {
            setTranslate(-src.width / 2f, -src.height / 2f)
            postScale(scale, scale)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(transform)
            }
        }
        canvas.drawCircle(0f, 0f, radius, paint)
        out.prepareToDraw()
        return out
    }

    /** A cheap fingerprint of what's installed/pinned right now (no icon decoding), so callers can
     * tell whether a full [loadLaunchableApps] reload is needed at all. */
    suspend fun installedSignature(context: Context): Set<String> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val keys = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.packageName != context.packageName }
            .mapTo(mutableSetOf()) { "${it.activityInfo.packageName}/${it.activityInfo.name}" }
        if (hasShortcutHostPermission(context)) {
            try {
                val launcherApps = context.getSystemService(LauncherApps::class.java)
                val query = LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
                launcherApps?.getShortcuts(query, Process.myUserHandle())?.forEach {
                    if (it.isEnabled) keys.add("shortcut:${it.`package`}/${it.id}")
                }
            } catch (e: Exception) {
            }
        }
        keys
    }

    /** True while we're the default home app, the only state in which Android lets us read,
     * launch or unpin shortcuts. */
    fun hasShortcutHostPermission(context: Context): Boolean = try {
        context.getSystemService(LauncherApps::class.java)?.hasShortcutHostPermission() == true
    } catch (e: Exception) {
        false
    }

    /** Shortcuts other apps asked us to pin (see PinShortcutActivity). Empty if we aren't the
     * default launcher or the query fails. */
    private fun loadPinnedShortcuts(context: Context): List<AppInfo> {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
        if (!hasShortcutHostPermission(context)) return emptyList()
        return try {
            val query = LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            val shortcuts = launcherApps.getShortcuts(query, Process.myUserHandle()) ?: return emptyList()
            shortcuts
                .filter { it.isEnabled }
                .mapNotNull { info ->
                    val label = (info.shortLabel ?: info.longLabel)?.toString() ?: return@mapNotNull null
                    val drawable = launcherApps.getShortcutIconDrawable(info, 0)
                        ?: runCatching { context.packageManager.getApplicationIcon(info.`package`) }.getOrNull()
                        ?: return@mapNotNull null
                    AppInfo(
                        packageName = info.`package`,
                        activityClassName = "",
                        label = label,
                        icon = toCircularImageBitmap(drawable),
                        shortcutId = info.id,
                    )
                }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Loads what [app]'s LiveArea card shows. A pinned shortcut's card has no shortcuts itself. */
    suspend fun loadLiveArea(context: Context, app: AppInfo, maxShortcuts: Int): LiveAreaContent =
        withContext(Dispatchers.IO) {
            if (app.isShortcut) return@withContext LiveAreaContent(null, emptyList())
            val icon = runCatching {
                val component = ComponentName(app.packageName, app.activityClassName)
                toCircularImageBitmap(context.packageManager.getActivityIcon(component), CARD_ICON_SIZE_PX)
            }.getOrNull()
            LiveAreaContent(icon, loadAppShortcuts(context, app, maxShortcuts))
        }

    /** The shortcuts [app] publishes for its long-press menu, in the order launchers list them.
     * Android only reveals these to the default home app, so this is empty otherwise. */
    private fun loadAppShortcuts(context: Context, app: AppInfo, max: Int): List<AppInfo> {
        if (!hasShortcutHostPermission(context)) return emptyList()
        return try {
            val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
            val query = LauncherApps.ShortcutQuery()
                .setActivity(ComponentName(app.packageName, app.activityClassName))
                .setQueryFlags(
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC,
                )
            launcherApps.getShortcuts(query, Process.myUserHandle()).orEmpty()
                .filter { it.isEnabled }
                .distinctBy { it.id }
                .sortedWith(compareBy({ !it.isDeclaredInManifest }, { it.rank }))
                .take(max)
                .mapNotNull { info ->
                    val label = (info.shortLabel ?: info.longLabel)?.toString() ?: return@mapNotNull null
                    val icon = runCatching { launcherApps.getShortcutIconDrawable(info, 0) }.getOrNull()
                    AppInfo(
                        packageName = app.packageName,
                        activityClassName = "",
                        label = label,
                        icon = icon?.let { toCircularImageBitmap(it) } ?: app.icon,
                        shortcutId = info.id,
                    )
                }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Releases a pinned shortcut so it no longer comes back after being removed from the grid. */
    fun unpinShortcut(context: Context, app: AppInfo) {
        val id = app.shortcutId ?: return
        try {
            val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return
            val user = Process.myUserHandle()
            val query = LauncherApps.ShortcutQuery()
                .setPackage(app.packageName)
                .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            val remaining = launcherApps.getShortcuts(query, user).orEmpty().map { it.id }.filter { it != id }
            launcherApps.pinShortcuts(app.packageName, remaining, user)
        } catch (e: Exception) {
            // Not the default launcher (or shortcut already gone) — nothing to release.
        }
    }

    fun launch(context: Context, app: AppInfo): Boolean {
        if (app.shortcutId != null) {
            return try {
                val launcher = context.getSystemService(LauncherApps::class.java) ?: return false
                launcher.startShortcut(app.packageName, app.shortcutId, null, null, Process.myUserHandle())
                true
            } catch (e: Exception) {
                false
            }
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(app.packageName, app.activityClassName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun openAppInfo(context: Context, app: AppInfo) {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.fromParts("package", app.packageName, null)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
    }
}
