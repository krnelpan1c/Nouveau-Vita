package com.vitalauncher.app.model

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.graphics.ImageBitmap
import java.util.UUID

/** Number of slots in each row of a page/folder, top to bottom. Sum must equal [SLOTS_PER_PAGE]. */
val ROW_SLOT_COUNTS = listOf(3, 4, 3)
val SLOTS_PER_PAGE = ROW_SLOT_COUNTS.sum()
const val MAX_FOLDER_ITEMS = 10

/** A launchable thing on the home screen: a regular app, or — when [shortcutId] is set — a pinned
 * shortcut (e.g. a website or a specific chat) published by [packageName] and accepted by us. */
@Immutable
data class AppInfo(
    val packageName: String,
    val activityClassName: String,
    val label: String,
    val icon: ImageBitmap,
    val shortcutId: String? = null,
) {
    val isShortcut: Boolean get() = shortcutId != null
    val key: String get() = if (shortcutId != null) "shortcut:$packageName/$shortcutId" else "$packageName/$activityClassName"
}

/** What a LiveArea card shows beyond its [AppInfo]: a large version of the app's icon (null if it
 * can't be loaded) and the shortcuts a launcher would list on a long-press. [shortcutVersions] maps
 * each shortcut's ID to when it last changed, and [source] is the app as it was when this was loaded,
 * so that refreshing can skip whatever hasn't changed. [hasStore] is whether the app store it was
 * installed from can show its page. */
@Immutable
data class LiveAreaContent(
    val icon: ImageBitmap?,
    val shortcuts: List<AppInfo>,
    val shortcutVersions: Map<String, Long> = emptyMap(),
    val source: AppInfo? = null,
    val hasStore: Boolean = false,
)

/** A folder's contents are a fixed-size grid of slots, exactly like [Page] — not a compact list —
 * so an app can sit in any specific slot with real gaps around it. A compact list would silently
 * re-pack around whichever slot an app was dropped on, snapping it back next to the others. */
@Stable
class FolderInfo(
    val id: String = UUID.randomUUID().toString(),
    name: String = "Folder",
) {
    var name: String by mutableStateOf(name)
    val items: SnapshotStateList<AppInfo?> = mutableStateListOf<AppInfo?>().apply {
        repeat(MAX_FOLDER_ITEMS) { add(null) }
    }

    fun isEmpty(): Boolean = items.all { it == null }
    fun firstEmptySlot(): Int = items.indexOfFirst { it == null }
}

@Stable
sealed class GridItem {
    @Immutable
    data class Entry(val app: AppInfo) : GridItem()
    @Stable
    data class FolderEntry(val folder: FolderInfo) : GridItem()
}

/** One page of the home screen (or the single page of a folder): a fixed-size list of slots. */
@Stable
class Page(
    val id: String = UUID.randomUUID().toString(),
) {
    val slots: SnapshotStateList<GridItem?> = mutableStateListOf<GridItem?>().apply {
        repeat(SLOTS_PER_PAGE) { add(null) }
    }

    fun isEmpty(): Boolean = slots.all { it == null }
    fun firstEmptySlot(): Int = slots.indexOfFirst { it == null }
}

/** Identifies a single slot, either on a home page or inside an open folder. */
@Immutable
sealed class SlotLocation {
    @Immutable
    data class Home(val pageIndex: Int, val slotIndex: Int) : SlotLocation()
    @Immutable
    data class InFolder(val folderId: String, val slotIndex: Int) : SlotLocation()
}

/** A gamepad/D-pad navigation direction. */
enum class NavDirection { UP, DOWN, LEFT, RIGHT }

/** What's drawn behind the home icons: one of [VitaColorThemes][com.vitalauncher.app.ui.theme.VitaColorThemes],
 * or the device's own system wallpaper (static image or live) drawn behind the window itself. */
enum class BackgroundMode { GRADIENT, SYSTEM_WALLPAPER }

/**
 * An in-flight edit-mode drop or cancel animation: [item] glides from [visualStart] to [target]
 * while scaling back down from lifted scale to resting 1.0f. Once it lands (or is interrupted by
 * another input), the ViewModel commits the move/merge (unless [isCancel] is true) and clears this.
 */
@Immutable
data class PendingDrop(
    val id: Long,
    val sessionId: Long,
    val item: GridItem,
    val source: SlotLocation,
    val visualStart: SlotLocation,
    val target: SlotLocation,
    val isCancel: Boolean,
)

/** Which controller's symbols the on-screen button hints show. Never changes what a button does. */
enum class ButtonGlyphs { PLAYSTATION, XBOX }
