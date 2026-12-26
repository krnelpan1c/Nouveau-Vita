package com.vitalauncher.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.AppInfo
import com.vitalauncher.app.model.AppRepository
import com.vitalauncher.app.model.ArtworkFinder
import com.vitalauncher.app.model.ArtworkKind
import com.vitalauncher.app.model.ArtworkResult
import com.vitalauncher.app.model.BackgroundMode
import com.vitalauncher.app.model.ButtonGlyphs
import com.vitalauncher.app.model.CustomImageStore
import com.vitalauncher.app.model.FolderInfo
import com.vitalauncher.app.model.GridItem
import com.vitalauncher.app.model.LauncherStateStore
import com.vitalauncher.app.model.LiveAreaContent
import com.vitalauncher.app.model.MAX_FOLDER_ITEMS
import com.vitalauncher.app.model.NavDirection
import com.vitalauncher.app.model.Page
import com.vitalauncher.app.model.PendingDrop
import com.vitalauncher.app.model.ROW_SLOT_COUNTS
import com.vitalauncher.app.model.SLOTS_PER_PAGE
import com.vitalauncher.app.model.SlotLocation
import com.vitalauncher.app.model.shiftsToMakeRoom
import com.vitalauncher.app.recents.ShizukuRecentsClient
import com.vitalauncher.app.ui.components.CardTab
import com.vitalauncher.app.ui.components.LiveAreaGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val MAX_RECENT_APPS = 6
private const val DROP_SAFETY_TIMEOUT_MS = 450L

/** Cleanup only has to run once each time the launcher's process starts. */
private var cleanedUp = false

@Stable
class LauncherViewModel(application: Application) : AndroidViewModel(application) {

    /** Home screen pages. Always has at least one page. */
    val pages: SnapshotStateList<Page> = mutableStateListOf(Page())

    /** Up to 6 most recently opened apps, ordered most recent (index 0) to oldest. */
    val recentApps: SnapshotStateList<AppInfo> = mutableStateListOf()

    private var appsByPackage: Map<String, AppInfo> = emptyMap()
    private var appsByKey: Map<String, AppInfo> = emptyMap()

    private val iconStore = CustomImageStore.icons(application)
    private val iconLock = Mutex()
    private val iconOverrides = mutableStateMapOf<String, ImageBitmap>()
    val customIcons: Map<String, ImageBitmap> get() = iconOverrides

    // These are screen-sized, so unlike icons they're only in memory while their card is open.
    private val cardImageStore = CustomImageStore.cards(application)
    private val cardImageLock = Mutex()
    private val loadedCardImages = mutableStateMapOf<String, ImageBitmap>()
    private var openCardKeys: Set<String> = emptySet()
    val cardImages: Map<String, ImageBitmap> get() = loadedCardImages

    internal var artworkFinder = ArtworkFinder(application)
    private val artworkJobs = mutableMapOf<String, Job>()

    /** The user's SteamGridDB key, or empty if there is none. */
    var artworkApiKey by mutableStateOf(artworkFinder.apiKey)
        private set

    /** Whether the user asked to see or change [artworkApiKey]. */
    var editingArtworkApiKey by mutableStateOf(false)
        private set

    /** The card and artwork that couldn't be found without a working SteamGridDB key. */
    var artworkNeedingKey by mutableStateOf<Pair<String, ArtworkKind>?>(null)
        private set

    /** The card whose menu is open. */
    var cardMenuKey by mutableStateOf<String?>(null)
        private set

    var currentPageIndex by mutableStateOf(0)
        private set

    var isLoading by mutableStateOf(true)
        private set

    // --- Folder viewer state ---
    var openFolder by mutableStateOf<FolderInfo?>(null)
        private set

    /** Home-grid slot index (0..9) of [openFolder], used by FolderZoomLayer to compute exact pixel
     * start/end coordinates for both normal Home mode and Edit mode. */
    var folderOriginSlotIndex by mutableStateOf(4)
        private set

    /** True while a folder's name is being typed, when keys belong to the text field. */
    var isRenamingFolder = false

    // --- Edit mode state ---
    var isEditMode by mutableStateOf(false)
        private set
    var grabbed by mutableStateOf<SlotLocation?>(null)
        private set
    var grabSessionId by mutableStateOf(0L)
        private set
    var pendingDrop by mutableStateOf<PendingDrop?>(null)
        private set
    var contextMenuFor by mutableStateOf<SlotLocation?>(null)
        private set
    var toast by mutableStateOf<String?>(null)
        private set

    private var dropSeq = 0L
    private var dropSafetyJob: Job? = null
    private var recentsRefreshJob: Job? = null

    /** Cards the user has opened but not started, which Android's own recents can't know about. */
    private val unstartedCards = mutableSetOf<String>()

    /** Packages whose card was closed while Android may still list them. The value turns true once
     * the user has been away, when finding one on top means they opened it again elsewhere. */
    private val closedPackages = mutableMapOf<String, Boolean>()

    /** Packages in Android's own recents, or null while Shizuku isn't available to tell us. */
    private var livePackages by mutableStateOf<Set<String>?>(null)

    /** Whether starting [app] would return to it where it was left. Always false without Shizuku, and
     * for pinned shortcuts, which open their own page rather than resuming the app. */
    fun canContinue(app: AppInfo): Boolean =
        !app.isShortcut && livePackages?.contains(app.packageName) == true

    // --- Customize ---
    var launchAnimationEnabled by mutableStateOf(LauncherStateStore.launchAnimationEnabled(application))
        private set

    fun toggleLaunchAnimation() {
        launchAnimationEnabled = !launchAnimationEnabled
        LauncherStateStore.setLaunchAnimationEnabled(getApplication(), launchAnimationEnabled)
    }

    var buttonGlyphs by mutableStateOf(LauncherStateStore.buttonGlyphs(application))
        private set

    fun selectButtonGlyphs(glyphs: ButtonGlyphs) {
        buttonGlyphs = glyphs
        LauncherStateStore.setButtonGlyphs(getApplication(), glyphs)
    }

    var wallpaperPickerOpen by mutableStateOf(false)
        private set
    var backgroundMode by mutableStateOf(BackgroundMode.GRADIENT)
        private set
    var colorThemeIndex by mutableStateOf(0)
        private set

    fun openWallpaperPicker() {
        wallpaperPickerOpen = true
    }

    fun closeWallpaperPicker() {
        wallpaperPickerOpen = false
    }

    /** Switches the home background to a solid gradient theme (see [com.vitalauncher.app.ui.theme.VitaColorThemes]). */
    fun setColorTheme(index: Int) {
        colorThemeIndex = index
        backgroundMode = BackgroundMode.GRADIENT
    }

    /** Switches the home background to whatever the system wallpaper is (static image or live),
     * drawn by the OS itself behind our window rather than by us. */
    fun useSystemWallpaper() {
        backgroundMode = BackgroundMode.SYSTEM_WALLPAPER
    }

    // --- Gamepad / D-pad focus navigation ---
    var focusedSlot by mutableStateOf<SlotLocation?>(null)
        private set
    var showFocusRing by mutableStateOf(false)
        private set
    var pendingPageScrollTo by mutableStateOf<Int?>(null)
        private set

    /** False right after entering edit mode until the finger that triggered it (if any) lifts —
     * otherwise that same still-held touch gets picked up as an instant drag by the edit-mode
     * grid, which sits at a different scale/layout than the home screen it was long-pressed on. */
    var dragArmed by mutableStateOf(true)
        private set

    fun armDrag() {
        if (!dragArmed) dragArmed = true
    }

    init {
        viewModelScope.launch {
            // Taken first so that the first return from another app doesn't reload everything.
            lastSyncSignature = AppRepository.installedSignature(application)
            val apps = AppRepository.loadLaunchableApps(application)
            indexLoadedApps(apps)
            val restored = LauncherStateStore.load(application, apps)
            if (restored != null) applyRestoredState(restored, apps) else populatePages(apps)
            isLoading = false
            refreshRecentApps()
            observeStateForPersistence()
            if (!cleanedUp) {
                cleanedUp = true
                removeOrphans()
            }
        }
    }

    /** Deletes saved images and other files that no longer belong to anything. The layout needs no
     * such step: whatever is gone was dropped while restoring it, and the result is saved again. */
    private suspend fun removeOrphans() {
        val app = getApplication<Application>()
        val installed = appsByKey.keys
        // Nothing at all being installed means the query failed.
        if (installed.isEmpty()) return
        try {
            withContext(Dispatchers.IO) {
                SoundManager.removeLeftovers(app)
                val pinned = AppRepository.pinnedShortcutKeys(app)
                val stillExists = { key: String -> AppRepository.stillExists(app, key, pinned) }
                iconLock.withLock { iconStore.prune(installed, stillExists) }
                cardImageLock.withLock { cardImageStore.prune(installed, stillExists) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Tried again on the next start.
        }
    }

    override fun onCleared() {
        super.onCleared()
        ShizukuRecentsClient.release()
    }

    fun showPickerUnavailable() {
        toast = "Image picker unavailable"
    }

    fun setCustomIcon(key: String, uri: Uri?) {
        viewModelScope.launch {
            iconLock.withLock {
                try {
                    val icon = iconStore.update(key, uri)
                    if (icon == null) iconOverrides.remove(key) else iconOverrides[key] = icon
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    toast = "Couldn't update icon"
                }
            }
        }
    }

    fun setCardImage(key: String, uri: Uri?) {
        // A slow download mustn't replace what was chosen after it.
        artworkJobs.remove(key)?.cancel()
        viewModelScope.launch { updateCardImage(key, uri) }
    }

    /** Returns whether it worked, after telling the user if it didn't. */
    private suspend fun updateCardImage(key: String, uri: Uri?): Boolean = cardImageLock.withLock {
        try {
            val image = cardImageStore.update(key, uri)
            if (image == null || key !in openCardKeys) loadedCardImages.remove(key) else loadedCardImages[key] = image
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            toast = "Couldn't update card image"
            false
        }
    }

    /** Looks up artwork for the game on the card [key] and makes it the card's image. */
    fun findCardArtwork(key: String, kind: ArtworkKind) {
        val title = (appsByKey[key] ?: recentApps.find { it.key == key })?.label ?: return
        artworkJobs.remove(key)?.cancel()
        toast = "Looking for artwork…"
        artworkJobs[key] = viewModelScope.launch {
            try {
                when (val result = artworkFinder.find(title, kind)) {
                    is ArtworkResult.Found -> try {
                        if (updateCardImage(key, Uri.fromFile(result.file))) {
                            toast = "${if (result.official) "Official Steam" else "SteamGridDB"} artwork: ${result.game}"
                        }
                    } finally {
                        result.file.delete()
                    }
                    ArtworkResult.NotFound -> toast = "No ${kind.label.lowercase()} image found for $title"
                    is ArtworkResult.NeedsKey -> {
                        toast = if (result.rejected) "SteamGridDB didn't accept the API key" else "No official artwork found"
                        artworkNeedingKey = key to kind
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast = "Couldn't download artwork"
            }
        }
    }

    fun editArtworkApiKey() {
        editingArtworkApiKey = true
    }

    fun saveArtworkApiKey(value: String) {
        artworkFinder.apiKey = value
        artworkApiKey = artworkFinder.apiKey
    }

    fun closeArtworkApiKey() {
        editingArtworkApiKey = false
        artworkNeedingKey = null
    }

    fun showBrowserUnavailable() {
        toast = "Can't open the website"
    }

    /** Loads the images of the cards in [keys] and lets go of all others. */
    suspend fun showCardImages(keys: Set<String>) {
        openCardKeys = keys
        cardImageLock.withLock {
            (loadedCardImages.keys - keys).forEach { loadedCardImages.remove(it) }
            for (key in keys - loadedCardImages.keys) {
                cardImageStore.load(key)?.let { loadedCardImages[key] = it }
            }
        }
    }

    fun closeCardMenu() {
        cardMenuKey = null
    }

    fun onCardTab(card: AppInfo, tab: CardTab) {
        SoundManager.playItemTap()
        when (tab) {
            CardTab.MENU -> cardMenuKey = card.key
            CardTab.APP_INFO -> AppRepository.openAppInfo(getApplication(), card)
            CardTab.STORE -> if (!AppRepository.openStore(getApplication(), card)) toast = "Can't open the store"
        }
    }

    private suspend fun indexLoadedApps(apps: List<AppInfo>) {
        iconLock.withLock {
            iconOverrides.putAll(iconStore.loadAll(apps.filter { it.key !in iconOverrides }))
        }
        val byPkg = LinkedHashMap<String, AppInfo>(apps.size)
        for (app in apps) {
            if (!app.isShortcut && app.packageName !in byPkg) {
                byPkg[app.packageName] = app
            }
        }
        appsByPackage = byPkg
        appsByKey = apps.associateBy { it.key }
    }

    /** Launches [app], plays the launch sound, and bumps it to the front of [recentApps]. */
    fun launchApp(app: AppInfo): Boolean {
        if (!AppRepository.launch(getApplication(), app)) {
            toast = if (app.isShortcut) "Can't open this shortcut" else "Can't open ${app.label}"
            return false
        }
        SoundManager.notifyAppLaunched()
        unstartedCards.remove(app.key)
        closedPackages.remove(app.packageName)
        livePackages = livePackages?.plus(app.packageName)
        recordRecentApp(app)
        return true
    }

    /** Launches one of the shortcut bubbles on [card], which counts as having started [card]. */
    fun launchCardShortcut(card: AppInfo, shortcut: AppInfo) {
        if (!AppRepository.launch(getApplication(), shortcut)) {
            toast = "Can't open this shortcut"
            return
        }
        SoundManager.notifyAppLaunched()
        unstartedCards.remove(card.key)
        closedPackages.remove(card.packageName)
        livePackages = livePackages?.plus(card.packageName)
        recordRecentApp(card)
    }

    /** Adds [app]'s LiveArea card to the front of [recentApps] without starting the app. */
    fun openCard(app: AppInfo) {
        if (recentApps.none { it.key == app.key }) unstartedCards.add(app.key)
        recordRecentApp(app)
    }

    /** Drops a peeled-away card and, if Shizuku access was granted, swipes the app out of Android's
     * recents too. */
    fun closeCard(app: AppInfo) {
        recentApps.removeAll { it.key == app.key }
        // Nothing to clear from recents if the card was only ever looked at.
        if (unstartedCards.remove(app.key)) return
        closedPackages[app.packageName] = false
        livePackages = livePackages?.minus(app.packageName)
        viewModelScope.launch {
            ShizukuRecentsClient.closeApp(getApplication(), app.packageName)
        }
    }

    suspend fun loadLiveArea(app: AppInfo, previous: LiveAreaContent?): LiveAreaContent =
        AppRepository.loadLiveArea(getApplication(), app, previous, LiveAreaGrid.MAX_SHORTCUTS)

    /** Another app may have been in front since the last call. */
    fun onReturnedToLauncher() {
        for (entry in closedPackages) entry.setValue(true)
    }

    private fun recordRecentApp(app: AppInfo) {
        recentApps.removeAll { it.key == app.key }
        recentApps.add(0, app)
        while (recentApps.size > MAX_RECENT_APPS) {
            unstartedCards.remove(recentApps.removeAt(recentApps.lastIndex).key)
        }
    }

    /**
     * When Shizuku is running and already authorized by the user (without ever prompting), syncs
     * [recentApps] with Android's live Recents stack so cleared apps disappear from the status bar.
     * Silently keeps the launcher-tracked MRU list when Shizuku is unavailable or unauthorized.
     *
     * When [followUp] is true (returning to Home or regaining window focus), checks again shortly
     * afterwards to catch Android Quickstep's asynchronous `removeTask()` IPC, which often
     * finishes 200–800 ms *after* `MainActivity.onResume()` fires when the last recent app is
     * swiped away or "Clear All" is tapped.
     */
    fun refreshRecentApps(followUp: Boolean = false) {
        if (isLoading) return
        recentsRefreshJob?.cancel()
        recentsRefreshJob = viewModelScope.launch {
            // Resuming and regaining focus both ask for this, moments apart. Only query once.
            if (followUp) delay(250)
            if (!syncRecentAppsOnce() || !followUp) return@launch
            delay(800)
            syncRecentAppsOnce()
        }
    }

    fun cancelPendingRecentsRefresh() {
        recentsRefreshJob?.cancel()
        recentsRefreshJob = null
    }

    private suspend fun syncRecentAppsOnce(): Boolean {
        val listed = ShizukuRecentsClient.queryRecentPackages(getApplication(), maxCount = 24)
        if (listed == null) {
            livePackages = null
            return false
        }
        val ownPkg = getApplication<Application>().packageName
        val byPkg = appsByPackage
        val top = listed.firstOrNull { it != ownPkg }
        closedPackages.entries.removeAll { (pkg, wasAway) ->
            pkg !in listed || (wasAway && pkg == top)
        }
        val live = listed.filter { it != ownPkg && it !in closedPackages }
        livePackages = live.toSet()
        // Android lists a pinned shortcut under its app, so keep showing the shortcut's own card.
        val shortcutPackages = recentApps.filter { it.isShortcut }.mapTo(mutableSetOf()) { it.packageName }
        val openKeys = recentApps.mapTo(mutableSetOf()) { it.key }
        val resolved = live
            .mapNotNull { byPkg[it] }
            .filter { it.packageName !in shortcutPackages || it.key in openKeys }
            .distinctBy { it.key }
            .toMutableList()
        recentApps.forEachIndexed { index, app ->
            val keep = app.key in unstartedCards || (app.isShortcut && app.packageName in live)
            if (keep && resolved.none { it.key == app.key }) {
                resolved.add(index.coerceAtMost(resolved.size), app)
            }
        }
        while (resolved.size > MAX_RECENT_APPS) resolved.removeAt(resolved.lastIndex)
        if (recentApps.size != resolved.size ||
            recentApps.indices.any { recentApps[it].key != resolved[it].key }
        ) {
            recentApps.clear()
            recentApps.addAll(resolved)
        }
        return true
    }

    private fun populatePages(apps: List<AppInfo>) {
        pages.clear()
        if (apps.isEmpty()) {
            pages.add(Page())
            return
        }
        apps.chunked(SLOTS_PER_PAGE).forEach { chunk ->
            val page = Page()
            chunk.forEachIndexed { i, app -> page.slots[i] = GridItem.Entry(app) }
            pages.add(page)
        }
    }

    private fun applyRestoredState(restored: LauncherStateStore.Restored, apps: List<AppInfo>) {
        pages.clear()
        for (slots in restored.pages) {
            val page = Page()
            slots.forEachIndexed { i, item -> page.slots[i] = item }
            pages.add(page)
        }
        if (pages.isEmpty()) pages.add(Page())
        backgroundMode = restored.backgroundMode
        colorThemeIndex = restored.colorThemeIndex

        // Apps installed since the layout was last saved aren't referenced anywhere in it —
        // append them to the first free slot instead of letting them silently disappear.
        placeNewlyInstalledApps(apps)
    }

    /** Re-queries the package manager and reconciles the grid against whatever's actually
     * installed right now: slots (and folder entries) for apps uninstalled since the last check
     * are cleared out — a folder emptied by this is pruned exactly like [pruneFolderIfEmpty] does
     * for a manual removal — and any newly installed app is appended to the home screen. Called
     * from [MainActivity.onResume], since returning from the system "app info"/uninstall screen
     * (reached via [onInformationRequested]) or from an install flow (e.g. the Play Store) both
     * land back here — this is the only reliable point to notice either change. */
    private var lastSyncSignature: Map<String, String> = emptyMap()

    fun syncInstalledApps() {
        if (isLoading) return
        viewModelScope.launch {
            // Returning home from another app is the most common trigger, and decoding every app's
            // icon on each return competes with the UI for CPU/memory while the home screen is
            // animating back in. Only load what was installed or updated since last time.
            val signature = AppRepository.installedSignature(getApplication())
            if (signature == lastSyncSignature) return@launch
            val unchanged = appsByKey.filterKeys { it in signature && signature[it] == lastSyncSignature[it] }
            lastSyncSignature = signature
            val apps = AppRepository.loadLaunchableApps(getApplication(), known = unchanged)
            indexLoadedApps(apps)
            val appsByKey = appsByKey
            val installedKeys = appsByKey.keys
            // Shortcuts can only be read while we're the default launcher; otherwise keep the
            // ones already placed rather than mistaking "can't read" for "was removed".
            val keepShortcuts = !AppRepository.hasShortcutHostPermission(getApplication())
            fun isGone(app: AppInfo) = app.key !in installedKeys && !(app.isShortcut && keepShortcuts)

            for (idx in recentApps.indices.reversed()) {
                val existing = recentApps[idx]
                if (isGone(existing)) {
                    recentApps.removeAt(idx)
                } else {
                    appsByKey[existing.key]?.let { recentApps[idx] = it }
                }
            }

            for (page in pages) {
                for (i in page.slots.indices) {
                    when (val slot = page.slots[i]) {
                        is GridItem.Entry -> if (isGone(slot.app)) {
                            page.slots[i] = null
                        } else {
                            val current = appsByKey[slot.app.key]
                            if (current != null && current != slot.app) page.slots[i] = GridItem.Entry(current)
                        }
                        is GridItem.FolderEntry -> {
                            val folder = slot.folder
                            for (j in folder.items.indices) {
                                val app = folder.items[j]
                                if (app == null) continue
                                if (isGone(app)) {
                                    folder.items[j] = null
                                } else {
                                    val current = appsByKey[app.key]
                                    if (current != null && current != app) folder.items[j] = current
                                }
                            }
                            if (folder.isEmpty()) {
                                if (openFolder?.id == folder.id) closeFolder()
                                page.slots[i] = null
                            }
                        }
                        null -> {}
                    }
                }
            }

            placeNewlyInstalledApps(apps)
            refreshRecentApps()
        }
    }

    /** Adds every app in [apps] that isn't already placed anywhere in the grid (home pages or
     * folders) to the first free home slot. */
    private fun placeNewlyInstalledApps(apps: List<AppInfo>) {
        val placedKeys = mutableSetOf<String>()
        for (page in pages) {
            for (slot in page.slots) {
                when (slot) {
                    is GridItem.Entry -> placedKeys.add(slot.app.key)
                    is GridItem.FolderEntry -> slot.folder.items.forEach { it?.let { app -> placedKeys.add(app.key) } }
                    null -> {}
                }
            }
        }
        apps.filter { it.key !in placedKeys }.forEach { placeOnHome(it) }
    }

    /** Watches every bit of state that defines the persisted layout (slot contents, folder
     * names/items, background choice) and writes it to disk shortly after it settles — so manual
     * save calls aren't needed at each of the many places that can mutate it. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeStateForPersistence() {
        viewModelScope.launch {
            snapshotFlow { LauncherStateStore.serialize(pages.toList(), backgroundMode, colorThemeIndex) }
                .debounce(400)
                .distinctUntilChanged()
                .collect { json ->
                    withContext(Dispatchers.IO) { LauncherStateStore.save(getApplication(), json) }
                    lastSavedJson = json
                }
        }
    }

    /** Synchronously flushes the current layout to disk, bypassing the debounce — called when the
     * activity is about to go into the background, since the process may be killed shortly after
     * without the debounced write ever getting a chance to run. */
    @Volatile private var lastSavedJson: String? = null

    fun persistImmediately() {
        if (isLoading) return
        val json = LauncherStateStore.serialize(pages.toList(), backgroundMode, colorThemeIndex)
        // This runs in onPause, i.e. right as another app is launching, so skip the disk write
        // when nothing changed and otherwise keep the (fsync-ing) commit off the main thread.
        if (json == lastSavedJson) return
        lastSavedJson = json
        val app = getApplication<Application>()
        Thread { LauncherStateStore.save(app, json) }.start()
    }

    // ---------- Navigation ----------

    fun showFolder(folder: FolderInfo, originSlotIndex: Int? = null) {
        finalizePendingDrop()
        openFolder = folder
        focusedSlot = null
        folderOriginSlotIndex = originSlotIndex ?: findFolderSlotIndex(folder.id) ?: 4
    }

    private fun findFolderSlotIndex(folderId: String): Int? {
        for (page in pages) {
            val idx = page.slots.indexOfFirst { it is GridItem.FolderEntry && it.folder.id == folderId }
            if (idx >= 0) return idx
        }
        return null
    }

    fun closeFolder() {
        finalizePendingDrop()
        openFolder?.let { folder ->
            findFolderSlotIndex(folder.id)?.let { folderOriginSlotIndex = it }
        }
        openFolder = null
        focusedSlot = null
    }

    /** Resets all transient UI state back to the plain home screen (used on Home-key re-press). */
    fun resetToHome() {
        exitEditMode()
        closeFolder()
        focusedSlot = null
        showFocusRing = false
        wallpaperPickerOpen = false
    }

    // ---------- Edit mode ----------

    /** Commits any in-flight drop animation immediately so rapid inputs are never lost or delayed. */
    fun finalizePendingDrop(id: Long? = null) {
        val drop = pendingDrop ?: return
        if (id != null && drop.id != id) return
        dropSafetyJob?.cancel()
        dropSafetyJob = null
        pendingDrop = null
        if (!drop.isCancel && drop.source != drop.target) {
            performMove(drop.source, drop.target)
        }
    }

    private fun startPendingDrop(
        item: GridItem,
        source: SlotLocation,
        visualStart: SlotLocation,
        target: SlotLocation,
        isCancel: Boolean,
    ) {
        val id = ++dropSeq
        val drop = PendingDrop(
            id = id,
            sessionId = grabSessionId,
            item = item,
            source = source,
            visualStart = visualStart,
            target = target,
            isCancel = isCancel,
        )
        pendingDrop = drop
        dropSafetyJob?.cancel()
        dropSafetyJob = viewModelScope.launch {
            delay(DROP_SAFETY_TIMEOUT_MS)
            finalizePendingDrop(id)
        }
    }

    fun enterEditModeAndGrab(location: SlotLocation) {
        finalizePendingDrop()
        isEditMode = true
        grabSessionId++
        grabbed = location
        focusedSlot = location
        contextMenuFor = null
        dragArmed = false
        SoundManager.playEditMode()
    }

    fun enterEditMode() {
        finalizePendingDrop()
        isEditMode = true
        grabbed = null
        contextMenuFor = null
        dragArmed = false
        SoundManager.playEditMode()
    }

    fun exitEditMode() {
        finalizePendingDrop()
        if (isEditMode) SoundManager.playExitEditMode()
        isEditMode = false
        grabbed = null
        contextMenuFor = null
    }

    /** Triangle/Y: outside edit mode this is the entry point into it (same as a long-press);
     * inside edit mode it instead opens the context menu for whatever the cursor is currently
     * highlighting, the gamepad equivalent of tapping a bubble's "..." badge. */
    fun onYButtonPressed() {
        finalizePendingDrop()
        if (!isEditMode) {
            enterEditMode()
            return
        }
        val location = focusedSlot ?: return
        if (slotAt(location) != null) openContextMenu(location)
    }

    /** The Square/X "lift" button: grabs whatever the cursor is on, or drops a held item
     * at the cursor's current position — the gamepad equivalent of tapping a slot twice. */
    fun toggleLiftAtFocus() {
        if (!isEditMode) return
        val location = focusedSlot ?: return
        onSlotTapped(location)
    }

    /** Handles a tap on a slot while in edit mode: lifts an item, or glides/drops a held one. */
    fun onSlotTapped(location: SlotLocation) {
        finalizePendingDrop()
        val current = grabbed
        if (current == null) {
            if (slotAt(location) != null) {
                grabSessionId++
                grabbed = location
                // Keep focusedSlot synced (without turning on the cyan D-pad ring) so switching to
                // D-pad mid-grab smoothly continues moving from this lifted slot.
                focusedSlot = location
            }
            return
        }
        val item = slotAt(current)
        if (item == null) {
            grabbed = null
            return
        }
        val visualStart = focusedSlot ?: current
        grabbed = null
        startPendingDrop(
            item = item,
            source = current,
            visualStart = visualStart,
            target = location,
            isCancel = (current == location),
        )
    }

    /** Starts a touch press-and-hold drag on [location] (a no-op if it's empty). */
    fun grabForDrag(location: SlotLocation) {
        finalizePendingDrop()
        if (slotAt(location) == null) return
        grabSessionId++
        grabbed = location
        focusedSlot = location
    }

    /** Moves the cursor to follow a live touch drag, which only shows how the
     * other items would make room. Nothing is moved until the drop. */
    fun updateDragHover(location: SlotLocation) {
        // A drag that began on an empty slot carries nothing.
        if (grabbed == null) return
        focusedSlot = location
    }

    /** Ends a touch drag: drops the held item at the cursor's current position. */
    fun endDrag() {
        if (grabbed == null) return
        val location = focusedSlot ?: run { grabbed = null; return }
        onSlotTapped(location)
    }

    /** Ends a touch drag that was released outside the folder's bounds — hands the held item off
     * to the home overview still grabbed (see [pullFromFolderKeepGrabbed]) rather than finalizing
     * a drop, so it doesn't just vanish if this is the only signal the gesture ever sends. */
    fun endDragWithEscape() {
        if (grabbed == null) return
        finalizePendingDrop()
        if (!pullFromFolderKeepGrabbed()) {
            grabbed = null
            focusedSlot = null
            closeFolder()
        }
    }

    /** The Circle/B "back" button and the hardware back gesture both funnel through here, in
     * order of what's currently "innermost": dismiss a context menu, release whatever's grabbed,
     * back out of an open folder (to the home overview, staying in edit mode if it was already
     * active), and only then actually exit edit mode. */
    fun cancelGrabOrExit() {
        finalizePendingDrop()
        val current = grabbed
        when {
            contextMenuFor != null -> contextMenuFor = null
            current != null -> {
                val item = slotAt(current)
                val visualStart = focusedSlot ?: current
                grabbed = null
                val targetVisible = when (current) {
                    is SlotLocation.Home -> openFolder == null && current.pageIndex == currentPageIndex
                    is SlotLocation.InFolder -> openFolder?.id == current.folderId
                }
                if (item != null && targetVisible) {
                    startPendingDrop(
                        item = item,
                        source = current,
                        visualStart = visualStart,
                        target = current,
                        isCancel = true,
                    )
                }
            }
            openFolder != null -> closeFolder()
            else -> exitEditMode()
        }
    }

    fun openContextMenu(location: SlotLocation) {
        finalizePendingDrop()
        contextMenuFor = location
    }

    fun dismissContextMenu() {
        contextMenuFor = null
    }

    /** Wraps the tapped app in a brand-new folder, in place, immediately — no second tap needed.
     * More apps can be dropped onto the resulting folder afterwards the usual way. */
    fun onCreateFolderRequested(location: SlotLocation) {
        finalizePendingDrop()
        contextMenuFor = null
        // Folders can't nest: a folder's own slots only hold apps.
        if (location !is SlotLocation.Home) return
        val app = (slotAt(location) as? GridItem.Entry)?.app ?: return
        val folder = FolderInfo().apply { items[0] = app }
        setSlot(location, GridItem.FolderEntry(folder))
        grabbed = null
    }

    fun onInformationRequested(location: SlotLocation) {
        finalizePendingDrop()
        contextMenuFor = null
        val item = slotAt(location)
        val app = (item as? GridItem.Entry)?.app ?: return
        if (app.isShortcut) {
            // Shortcuts have no app-info screen; this row is "Remove" for them instead.
            AppRepository.unpinShortcut(getApplication(), app)
            clearSlot(location)
            grabbed = null
            return
        }
        AppRepository.openAppInfo(getApplication(), app)
    }

    /** Adds an empty page right below [pageIndex] and goes to it, along with any held item. */
    fun addPageBelow(pageIndex: Int) {
        finalizePendingDrop()
        val newIndex = (pageIndex + 1).coerceIn(0, pages.size)
        pages.add(newIndex, Page())
        grabbed = (grabbed as? SlotLocation.Home)?.let {
            if (it.pageIndex >= newIndex) it.copy(pageIndex = it.pageIndex + 1) else it
        }
        showPage(newIndex)
    }

    /** Scrolls to a page, taking the cursor and any held item along. */
    fun showPage(pageIndex: Int) {
        if (pageIndex !in pages.indices) return
        currentPageIndex = pageIndex
        pendingPageScrollTo = pageIndex
        focusedSlot = (focusedSlot as? SlotLocation.Home)?.copy(pageIndex = pageIndex)
    }

    fun consumeToast() {
        toast = null
    }

    // ---------- Gamepad / D-pad focus navigation ----------

    // Keep the logical focus for dragging and switching back to buttons, even with the ring hidden.
    fun onTouchInteraction() {
        showFocusRing = false
    }

    fun onButtonInteraction() {
        showFocusRing = true
    }

    fun clearPendingPageScroll(target: Int? = null) {
        if (target == null || pendingPageScrollTo == target) {
            pendingPageScrollTo = null
        }
    }

    /** Called whenever the home pager's visible page changes from a manual user swipe. Keeps the
     * D-pad cursor's page in lock-step with whatever page is actually on screen — otherwise
     * swiping away from the cursor's page (without touching the cursor itself) leaves it stranded
     * there, and the next D-pad press yanks the view back to that stale page instead of continuing
     * from the one the user is currently looking at.
     *
     * Ignored when [isProgrammatic] is true, because D-pad/drag page transitions already set
     * [currentPageIndex] and [focusedSlot] to the exact destination and must not be clobbered by
     * intermediate pages crossed during rapid multi-page navigation. */
    fun onCurrentPageChanged(pageIndex: Int, isProgrammatic: Boolean = false) {
        if (isProgrammatic) return
        currentPageIndex = pageIndex
        val current = focusedSlot
        if (current is SlotLocation.Home && current.pageIndex != pageIndex) {
            focusedSlot = current.copy(pageIndex = pageIndex)
        }
    }

    /** Moves the D-pad/stick cursor one step, crossing onto the next/previous page when it runs
     * off the top or bottom row (home grids only; a folder has just the one page).
     *
     * With nothing grabbed, blank slots are transparent to navigation — the cursor skips over
     * them to the next actual icon instead of stopping on empty space or treating a gap as a dead
     * end. While carrying something, though, that skipping is turned off: the whole point of
     * picking an item up is often to place it into a *specific* blank slot for a custom layout,
     * so the cursor (and the item riding it) needs to be able to land on every cell freely.
     *
     * Returns false when there was nowhere further to go sideways, so the caller can turn to the
     * LiveArea cards beyond the right edge instead. */
    fun moveFocus(direction: NavDirection): Boolean {
        finalizePendingDrop()
        val current = focusedSlot ?: run {
            focusedSlot = defaultFocusSlot()
            return true
        }
        val skipBlanks = grabbed == null

        when (direction) {
            NavDirection.LEFT, NavDirection.RIGHT -> {
                val delta = if (direction == NavDirection.RIGHT) 1 else -1
                val row = rowOf(current.slotIndexInGrid)
                val start = rowStart(row)
                val count = ROW_SLOT_COUNTS[row]
                var pos = (current.slotIndexInGrid - start) + delta
                if (skipBlanks) {
                    while (pos in 0 until count && slotAt(current.withSlotIndex(start + pos)) == null) {
                        pos += delta
                    }
                }
                if (pos !in 0 until count) {
                    if (grabbed != null && current is SlotLocation.InFolder) tryEjectFromFolder()
                    return grabbed != null
                }
                focusedSlot = current.withSlotIndex(start + pos)
            }
            NavDirection.UP, NavDirection.DOWN -> {
                val rowDelta = if (direction == NavDirection.DOWN) 1 else -1
                val row = rowOf(current.slotIndexInGrid)
                val fraction = colFractionOf(current.slotIndexInGrid)
                val newRow = row + rowDelta

                val landingSlot: Int? = if (!skipBlanks) {
                    if (newRow in ROW_SLOT_COUNTS.indices) slotAtRowAndFraction(newRow, fraction) else null
                } else {
                    var searchRow = newRow
                    var found: Int? = null
                    while (searchRow in ROW_SLOT_COUNTS.indices) {
                        found = nearestOccupiedInRow(current, searchRow, fraction)
                        if (found != null) break
                        searchRow += rowDelta
                    }
                    found
                }

                if (landingSlot != null) {
                    focusedSlot = current.withSlotIndex(landingSlot)
                } else if (current is SlotLocation.Home) {
                    val targetPage = current.pageIndex + rowDelta
                    if (targetPage in pages.indices) {
                        val startRow = if (rowDelta > 0) 0 else ROW_SLOT_COUNTS.lastIndex
                        val newSlotIndex = if (!skipBlanks) {
                            slotAtRowAndFraction(startRow, fraction)
                        } else {
                            val probe = SlotLocation.Home(targetPage, 0)
                            var searchRow = startRow
                            var found: Int? = null
                            while (searchRow in ROW_SLOT_COUNTS.indices) {
                                found = nearestOccupiedInRow(probe, searchRow, fraction)
                                if (found != null) break
                                searchRow += rowDelta
                            }
                            found ?: slotAtRowAndFraction(startRow, fraction)
                        }
                        focusedSlot = SlotLocation.Home(targetPage, newSlotIndex)
                        currentPageIndex = targetPage
                        pendingPageScrollTo = targetPage
                    }
                } else if (grabbed != null && current is SlotLocation.InFolder) {
                    // A folder has just the one page/row-set: running off the top or bottom row
                    // while carrying something means "carry it out of the folder".
                    tryEjectFromFolder()
                }
            }
        }
        return true
    }

    /** The occupied slot in [row] closest to [fraction] (column position, 0f..1f, within a row),
     * or null if that whole row is blank. Checked at the exact fractional column first, then
     * outward in both directions, so the cursor lands on whichever icon is nearest to where it
     * "should" be rather than always snapping to one side. [probe] only supplies which page/folder
     * to look in — its own slot index is ignored. */
    private fun nearestOccupiedInRow(probe: SlotLocation, row: Int, fraction: Float): Int? {
        val start = rowStart(row)
        val count = ROW_SLOT_COUNTS[row]
        val preferred = slotAtRowAndFraction(row, fraction)
        if (slotAt(probe.withSlotIndex(preferred)) != null) return preferred
        for (dist in 1 until count) {
            val right = preferred + dist
            if (right < start + count && slotAt(probe.withSlotIndex(right)) != null) return right
            val left = preferred - dist
            if (left >= start && slotAt(probe.withSlotIndex(left)) != null) return left
        }
        return null
    }

    /** Pulls whatever's currently held out of its folder and onto the home overview, still
     * grabbed there — the "drag or D-pad past the rim" escape. Rather than searching every page
     * for open space and finalizing the drop immediately (which could land it somewhere distant,
     * or force it onto an already-full page), it's relocated to a real home slot but left grabbed
     * exactly as if picked up from the home screen directly, so the user keeps full control of
     * where it finally ends up — including carrying it to a different page — before dropping it
     * themselves as usual. */
    private fun tryEjectFromFolder() {
        pullFromFolderKeepGrabbed()
    }

    private fun pullFromFolderKeepGrabbed(): Boolean {
        val heldLocation = grabbed as? SlotLocation.InFolder ?: return false
        val folder = findFolder(heldLocation.folderId) ?: return false
        val app = folder.items.getOrNull(heldLocation.slotIndex) ?: return false

        // Where the folder itself sits on the home screen — if pulling this out empties it, that
        // slot is exactly where the item should land, rather than the folder sitting there empty
        // (still taking up the space) while the item goes off looking for somewhere else to go.
        var folderPageIndex = -1
        var folderSlotIndex = -1
        for ((pIdx, page) in pages.withIndex()) {
            val sIdx = page.slots.indexOfFirst { it is GridItem.FolderEntry && it.folder.id == folder.id }
            if (sIdx >= 0) {
                folderPageIndex = pIdx
                folderSlotIndex = sIdx
                break
            }
        }

        folder.items[heldLocation.slotIndex] = null
        val folderNowEmpty = folder.isEmpty()
        if (folderNowEmpty && folderPageIndex >= 0) {
            pages[folderPageIndex].slots[folderSlotIndex] = null
        }

        val (targetPage, targetSlot) = when {
            folderNowEmpty && folderPageIndex >= 0 -> folderPageIndex to folderSlotIndex
            else -> {
                val currentPageIdx = currentPageIndex.coerceIn(pages.indices)
                val freeOnCurrent = pages[currentPageIdx].firstEmptySlot()
                when {
                    freeOnCurrent >= 0 -> currentPageIdx to freeOnCurrent
                    // Current page is full and the folder still has other items in it (so its
                    // slot didn't just free up): fall back to any page with room rather than
                    // overwriting whatever already occupies a full page's slots.
                    else -> {
                        val fallbackPage = pages.indexOfFirst { it.firstEmptySlot() >= 0 }
                        if (fallbackPage >= 0) {
                            fallbackPage to pages[fallbackPage].firstEmptySlot()
                        } else {
                            pages.add(Page())
                            (pages.size - 1) to 0
                        }
                    }
                }
            }
        }

        pages[targetPage].slots[targetSlot] = GridItem.Entry(app)
        grabSessionId++
        grabbed = SlotLocation.Home(targetPage, targetSlot)
        // Clears the focus, so the cursor has to be put on the held item afterwards.
        closeFolder()
        focusedSlot = grabbed
        if (targetPage != currentPageIndex) {
            currentPageIndex = targetPage
            pendingPageScrollTo = targetPage
        }
        return true
    }

    private fun placeOnHome(app: AppInfo) {
        val pageIndex = pages.indexOfFirst { it.firstEmptySlot() >= 0 }
        if (pageIndex >= 0) {
            val page = pages[pageIndex]
            page.slots[page.firstEmptySlot()] = GridItem.Entry(app)
        } else {
            val page = Page()
            page.slots[0] = GridItem.Entry(app)
            pages.add(page)
        }
    }

    /** Activates whatever the D-pad/stick cursor is currently sitting on (a face-button press). */
    fun confirmFocused(onLaunch: (AppInfo) -> Unit) {
        finalizePendingDrop()
        val location = focusedSlot ?: return
        if (isEditMode) {
            // Mirrors the touch behavior: with nothing currently grabbed, confirming on a folder
            // opens it (its own edit view, since edit mode is still active) rather than grabbing
            // it to reposition — that's still available via the Move button or a drag.
            val item = slotAt(location)
            if (grabbed == null && item is GridItem.FolderEntry) {
                showFolder(item.folder, location.slotIndexInGrid)
            } else {
                onSlotTapped(location)
            }
            return
        }
        when (val item = slotAt(location)) {
            is GridItem.Entry -> onLaunch(item.app)
            is GridItem.FolderEntry -> showFolder(item.folder, location.slotIndexInGrid)
            null -> {}
        }
    }

    private fun defaultFocusSlot(): SlotLocation {
        openFolder?.let { folder ->
            val firstItem = (0 until MAX_FOLDER_ITEMS).firstOrNull { folder.items.getOrNull(it) != null } ?: 0
            return SlotLocation.InFolder(folder.id, firstItem)
        }
        val pageIndex = currentPageIndex.coerceIn(pages.indices)
        val page = pages[pageIndex]
        val firstOccupied = page.slots.indexOfFirst { it != null }
        return SlotLocation.Home(pageIndex, if (firstOccupied >= 0) firstOccupied else 0)
    }

    private val SlotLocation.slotIndexInGrid: Int
        get() = when (this) {
            is SlotLocation.Home -> slotIndex
            is SlotLocation.InFolder -> slotIndex
        }

    private fun SlotLocation.withSlotIndex(newIndex: Int): SlotLocation = when (this) {
        is SlotLocation.Home -> copy(slotIndex = newIndex)
        is SlotLocation.InFolder -> copy(slotIndex = newIndex)
    }

    private fun rowOf(slotIndex: Int): Int {
        var remaining = slotIndex
        ROW_SLOT_COUNTS.forEachIndexed { row, count ->
            if (remaining < count) return row
            remaining -= count
        }
        return ROW_SLOT_COUNTS.lastIndex
    }

    private fun rowStart(row: Int): Int = ROW_SLOT_COUNTS.take(row).sum()

    private fun colFractionOf(slotIndex: Int): Float {
        val row = rowOf(slotIndex)
        val count = ROW_SLOT_COUNTS[row]
        if (count <= 1) return 0.5f
        val posInRow = slotIndex - rowStart(row)
        return posInRow.toFloat() / (count - 1).toFloat()
    }

    private fun slotAtRowAndFraction(row: Int, fraction: Float): Int {
        val count = ROW_SLOT_COUNTS[row]
        val posInRow = if (count <= 1) 0 else (fraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
        return rowStart(row) + posInRow
    }

    // ---------- Slot access helpers ----------

    /** Public counterpart to [slotAt] for UI code — needed because [grabbed] can reference a
     * location from a different context than the one currently on screen (a folder item pulled
     * out onto the home overview, still not dropped anywhere), so the "what's lifted" preview
     * can't rely on whichever container's own slot lookup happens to be active. */
    fun itemAt(location: SlotLocation): GridItem? = slotAt(location)

    private fun slotAt(location: SlotLocation): GridItem? = when (location) {
        is SlotLocation.Home -> pages.getOrNull(location.pageIndex)?.slots?.getOrNull(location.slotIndex)
        is SlotLocation.InFolder -> {
            val folder = findFolder(location.folderId)
            folder?.items?.getOrNull(location.slotIndex)?.let { GridItem.Entry(it) }
        }
    }

    private fun setSlot(location: SlotLocation, item: GridItem?) {
        when (location) {
            is SlotLocation.Home -> {
                pages.getOrNull(location.pageIndex)?.slots?.set(location.slotIndex, item)
            }
            is SlotLocation.InFolder -> {
                val folder = findFolder(location.folderId) ?: return
                folder.items[location.slotIndex] = (item as? GridItem.Entry)?.app
            }
        }
    }

    private fun findFolder(folderId: String): FolderInfo? {
        if (openFolder?.id == folderId) return openFolder
        for (page in pages) {
            for (slot in page.slots) {
                if (slot is GridItem.FolderEntry && slot.folder.id == folderId) return slot.folder
            }
        }
        return null
    }

    // ---------- Moving ----------

    private fun SlotLocation.sharesGridWith(other: SlotLocation): Boolean = withSlotIndex(0) == other.withSlotIndex(0)

    /** Whether dropping what's at [source] on [dest] puts it inside the folder there. A full folder
     * makes room like anything else. */
    private fun entersFolder(source: SlotLocation, dest: SlotLocation): Boolean {
        val folder = (slotAt(dest) as? GridItem.FolderEntry)?.folder ?: return false
        return slotAt(source) is GridItem.Entry && folder.firstEmptySlot() >= 0
    }

    /** How the items around [dest] move aside for the one at [source], by slot index in [dest]'s
     * grid. Null if that grid is full. */
    private fun shiftsFor(source: SlotLocation, dest: SlotLocation): Map<Int, Int>? {
        if (source == dest || entersFolder(source, dest)) return emptyMap()
        return shiftsToMakeRoom(
            occupied = List(SLOTS_PER_PAGE) { slotAt(dest.withSlotIndex(it)) != null },
            target = dest.slotIndexInGrid,
            vacated = source.slotIndexInGrid.takeIf { source.sharesGridWith(dest) },
        )
    }

    /** Where a held or landing item is about to go, and what is making room for it there. */
    private val makingRoom: Pair<SlotLocation, Map<Int, Int>>? by derivedStateOf {
        val drop = pendingDrop
        val source = drop?.source ?: grabbed
        val dest = if (drop != null) drop.target else focusedSlot
        if (source == null || dest == null || slotAt(source) == null) null
        else shiftsFor(source, dest)?.let { dest to it }
    }

    /** The slot where the item at [location] is shown: its own, unless it's making room. */
    fun shownSlotIndex(location: SlotLocation): Int {
        val own = location.slotIndexInGrid
        val (dest, shifts) = makingRoom ?: return own
        return if (location.sharesGridWith(dest)) shifts[own] ?: own else own
    }

    /** Whether something making room is being shown in the slot at [location]. */
    fun isShiftedInto(location: SlotLocation): Boolean {
        val (dest, shifts) = makingRoom ?: return false
        return location.sharesGridWith(dest) && location.slotIndexInGrid in shifts.values
    }

    /** Puts the item at [source] in [dest], with the items there moving aside, or into the folder
     * that's there. */
    private fun performMove(source: SlotLocation, dest: SlotLocation) {
        val item = slotAt(source) ?: return
        if (entersFolder(source, dest)) {
            val folder = (slotAt(dest) as GridItem.FolderEntry).folder
            folder.items[folder.firstEmptySlot()] = (item as GridItem.Entry).app
            clearSlot(source)
            return
        }
        val shifts = shiftsFor(source, dest)
        if (shifts == null) {
            // Only another page can be completely full. Trade places with the item there.
            setSlot(source, slotAt(dest))
            setSlot(dest, item)
            return
        }
        val moved = shifts.map { (from, to) -> to to slotAt(dest.withSlotIndex(from)) }
        setSlot(source, null)
        for ((to, shifted) in moved) setSlot(dest.withSlotIndex(to), shifted)
        setSlot(dest, item)
    }

    private fun clearSlot(location: SlotLocation) {
        when (location) {
            is SlotLocation.Home -> pages.getOrNull(location.pageIndex)?.slots?.set(location.slotIndex, null)
            is SlotLocation.InFolder -> {
                val folder = findFolder(location.folderId) ?: return
                folder.items[location.slotIndex] = null
                pruneFolderIfEmpty(folder)
            }
        }
    }

    /** A folder that's been emptied out (its last app moved/dragged elsewhere) disappears
     * entirely rather than sitting around as an empty bubble. */
    private fun pruneFolderIfEmpty(folder: FolderInfo) {
        if (!folder.isEmpty()) return
        if (openFolder?.id == folder.id) closeFolder()
        for (page in pages) {
            val idx = page.slots.indexOfFirst { it is GridItem.FolderEntry && it.folder.id == folder.id }
            if (idx >= 0) {
                page.slots[idx] = null
                return
            }
        }
    }

    fun renameFolder(folder: FolderInfo, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty()) folder.name = trimmed
    }

    /** Removes the given page if it's empty (and it isn't the last page). Pages with any apps or
     * folders on them are left alone — clear it out first. */
    fun removePage(pageIndex: Int) {
        finalizePendingDrop()
        if (pages.size <= 1) {
            toast = "Can't remove the only page"
            return
        }
        val page = pages.getOrNull(pageIndex) ?: return
        if (!page.isEmpty()) {
            toast = "Remove all apps from this page first"
            return
        }
        pages.removeAt(pageIndex)
        if (currentPageIndex >= pages.size) currentPageIndex = pages.size - 1
        // Later pages have moved up by one, including the one a held item came from. Keep that item
        // in hand on the page now showing.
        val held = (grabbed as? SlotLocation.Home)?.let {
            if (it.pageIndex > pageIndex) it.copy(pageIndex = it.pageIndex - 1) else it
        }
        grabbed = held
        focusedSlot = held?.copy(pageIndex = currentPageIndex)
    }

    /** Touch-drag doesn't hover across pages (each page is its own grid instance), so dragging a
     * held item off the top/bottom edge of the current page carries it onto the adjacent page's
     * first free slot instead, then hops the view there so the result is visible immediately. */
    fun movePageAcrossViaDrag(pageDelta: Int) {
        finalizePendingDrop()
        val source = grabbed as? SlotLocation.Home ?: run {
            grabbed = null
            return
        }
        val targetPage = source.pageIndex + pageDelta
        if (targetPage !in pages.indices) {
            grabbed = null
            return
        }
        val sourceItem = slotAt(source) ?: run {
            grabbed = null
            return
        }
        val targetPageObj = pages[targetPage]
        val destSlotIndex = targetPageObj.firstEmptySlot()
        if (destSlotIndex < 0) {
            toast = "That page is full"
            grabbed = null
            return
        }
        targetPageObj.slots[destSlotIndex] = sourceItem
        clearSlot(source)
        grabbed = null
        focusedSlot = SlotLocation.Home(targetPage, destSlotIndex)
        currentPageIndex = targetPage
        pendingPageScrollTo = targetPage
    }
}
