package com.vitalauncher.app.model

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Queries the Android package manager for launchable apps, excluding this launcher itself. */
object AppRepository {

    private const val ICON_SIZE_PX = 192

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
        val src = drawable.toBitmap(width = sizePx, height = sizePx, config = Bitmap.Config.ARGB_8888)
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val radius = sizePx / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        src.recycle()
        out.prepareToDraw()
        return out.asImageBitmap()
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
            component = android.content.ComponentName(app.packageName, app.activityClassName)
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
