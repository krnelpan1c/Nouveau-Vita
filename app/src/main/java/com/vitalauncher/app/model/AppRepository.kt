package com.vitalauncher.app.model

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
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

    /** Apps already in [known] (by [AppInfo.key]) are reused rather than having their icons decoded
     * into a second copy. */
    suspend fun loadLaunchableApps(
        context: Context,
        known: Map<String, AppInfo> = emptyMap(),
    ): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val ownPackage = context.packageName

        val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        resolveInfos
            .filter { it.activityInfo.packageName != ownPackage }
            .map { resolveInfo ->
                val activityInfo = resolveInfo.activityInfo
                known["${activityInfo.packageName}/${activityInfo.name}"]?.let { return@map it }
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
            .plus(loadPinnedShortcuts(context, known))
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
        canvas.orient(orientation)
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
        return out.frozen()
    }

    /** Turns the canvas around its origin so that an image with this EXIF [orientation] is upright. */
    internal fun Canvas.orient(orientation: Int) {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> scale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> scale(1f, -1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> rotate(180f)
            ExifInterface.ORIENTATION_ROTATE_90 -> rotate(90f)
            ExifInterface.ORIENTATION_ROTATE_270 -> rotate(270f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { rotate(90f); scale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { rotate(90f); scale(-1f, 1f) }
        }
    }

    /** An immutable copy, replacing this bitmap. While drawing, the system has to check and pin every
     * mutable bitmap on screen each frame in case its pixels have changed; it can skip these. */
    internal fun Bitmap.frozen(): Bitmap {
        val copy: Bitmap? = copy(Bitmap.Config.ARGB_8888, false)
        if (copy != null) recycle()
        return (copy ?: this).apply { prepareToDraw() }
    }

    /** A cheap fingerprint of what's installed/pinned right now (no icon decoding), so callers can
     * tell whether a [loadLaunchableApps] reload is needed at all, and for which apps. Maps each
     * [AppInfo.key] to something that changes when that app or shortcut is updated. */
    suspend fun installedSignature(context: Context): Map<String, String> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val keys = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.packageName != context.packageName }
            .associateTo(mutableMapOf()) {
                // Every update installs to a new path.
                "${it.activityInfo.packageName}/${it.activityInfo.name}" to
                    it.activityInfo.applicationInfo?.sourceDir.orEmpty()
            }
        if (hasShortcutHostPermission(context)) {
            try {
                val launcherApps = context.getSystemService(LauncherApps::class.java)
                val query = LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
                launcherApps?.getShortcuts(query, Process.myUserHandle())?.forEach {
                    if (it.isEnabled) keys["shortcut:${it.`package`}/${it.id}"] = it.lastChangedTimestamp.toString()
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

    /** Keys of every pinned shortcut, even disabled ones, or null if Android won't tell us. */
    fun pinnedShortcutKeys(context: Context): Set<String>? {
        if (!hasShortcutHostPermission(context)) return null
        return try {
            val query = LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            context.getSystemService(LauncherApps::class.java)
                ?.getShortcuts(query, Process.myUserHandle())
                ?.mapTo(mutableSetOf()) { "shortcut:${it.`package`}/${it.id}" }
        } catch (e: Exception) {
            null
        }
    }

    /** Whether the app or shortcut behind an [AppInfo.key] still exists, even if it can't be opened
     * right now (disabled, or on storage that isn't mounted). When in doubt, it does.
     * [pinnedShortcuts] comes from [pinnedShortcutKeys]. */
    fun stillExists(context: Context, key: String, pinnedShortcuts: Set<String>?): Boolean {
        val isShortcut = key.startsWith("shortcut:")
        if (isShortcut && pinnedShortcuts != null) return key in pinnedShortcuts
        val pm = context.packageManager
        val packageName = key.removePrefix("shortcut:").substringBefore('/')
        fun found(lookUp: () -> Unit): Boolean = try {
            lookUp()
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            true
        }
        if (!isShortcut && found { pm.getPackageInfo(packageName, 0) }) {
            // An update can rename the activity, which then shows up as a new app.
            val activity = ComponentName(packageName, key.substringAfter('/'))
            return found { pm.getActivityInfo(activity, PackageManager.MATCH_DISABLED_COMPONENTS) }
        }
        return found { pm.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES) }
    }

    /** Shortcuts other apps asked us to pin (see PinShortcutActivity). Empty if we aren't the
     * default launcher or the query fails. */
    private fun loadPinnedShortcuts(context: Context, known: Map<String, AppInfo>): List<AppInfo> {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
        if (!hasShortcutHostPermission(context)) return emptyList()
        return try {
            val query = LauncherApps.ShortcutQuery().setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            val shortcuts = launcherApps.getShortcuts(query, Process.myUserHandle()) ?: return emptyList()
            shortcuts
                .filter { it.isEnabled }
                .mapNotNull { info ->
                    known["shortcut:${info.`package`}/${info.id}"]?.let { return@mapNotNull it }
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

    /** Loads what [app]'s LiveArea card shows, or refreshes [loaded], which is returned as is when
     * nothing has changed. A pinned shortcut's card has no shortcuts itself. */
    suspend fun loadLiveArea(
        context: Context,
        app: AppInfo,
        loaded: LiveAreaContent?,
        maxShortcuts: Int,
    ): LiveAreaContent = withContext(Dispatchers.IO) {
        val previous = loaded?.takeIf { it.source == app }
        val hasStore = storeIntent(context, app.packageName) != null
        if (app.isShortcut) {
            return@withContext previous?.takeIf { it.hasStore == hasStore }
                ?: LiveAreaContent(null, emptyList(), source = app, hasStore = hasStore)
        }
        val infos = queryAppShortcuts(context, app, maxShortcuts)
        val versions = infos.associate { it.id to it.lastChangedTimestamp }
        if (previous != null && previous.hasStore == hasStore && previous.shortcutVersions == versions &&
            previous.shortcutVersions.keys.toList() == versions.keys.toList()
        ) {
            return@withContext previous
        }
        val icon = previous?.icon ?: runCatching {
            val component = ComponentName(app.packageName, app.activityClassName)
            toCircularImageBitmap(context.packageManager.getActivityIcon(component), CARD_ICON_SIZE_PX)
        }.getOrNull()
        val shortcuts = infos.mapNotNull { info ->
            previous?.shortcuts
                ?.find { it.shortcutId == info.id && previous.shortcutVersions[info.id] == versions[info.id] }
                ?: loadAppShortcut(context, app, info)
        }
        LiveAreaContent(icon, shortcuts, versions, app, hasStore)
    }

    /** The shortcuts [app] publishes for its long-press menu, in the order launchers list them.
     * Android only reveals these to the default home app, so this is empty otherwise. */
    private fun queryAppShortcuts(context: Context, app: AppInfo, max: Int): List<ShortcutInfo> {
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
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun loadAppShortcut(context: Context, app: AppInfo, info: ShortcutInfo): AppInfo? {
        val label = (info.shortLabel ?: info.longLabel)?.toString() ?: return null
        val icon = runCatching {
            context.getSystemService(LauncherApps::class.java)?.getShortcutIconDrawable(info, 0)
        }.getOrNull()
        return AppInfo(
            packageName = app.packageName,
            activityClassName = "",
            label = label,
            icon = icon?.let { toCircularImageBitmap(it) } ?: app.icon,
            shortcutId = info.id,
        )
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

    /** Opens [packageName]'s page in whichever store installed it. Null if it wasn't installed by a
     * store (built in, or from an APK file), or by one that can't be asked to show a page. */
    private fun storeIntent(context: Context, packageName: String): Intent? {
        val pm = context.packageManager
        val installer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.getInstallSourceInfo(packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                pm.getInstallerPackageName(packageName)
            }
        } catch (e: Exception) {
            null
        } ?: return null
        return listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")),
            Intent(Intent.ACTION_SHOW_APP_INFO).putExtra(Intent.EXTRA_PACKAGE_NAME, packageName),
        ).firstOrNull { intent ->
            intent.setPackage(installer).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            activity != null && activity.exported && activity.permission == null
        }
    }

    fun openStore(context: Context, app: AppInfo): Boolean = try {
        storeIntent(context, app.packageName)?.let { context.startActivity(it) } != null
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun openAppInfo(context: Context, app: AppInfo) {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", app.packageName, null)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
    }
}
