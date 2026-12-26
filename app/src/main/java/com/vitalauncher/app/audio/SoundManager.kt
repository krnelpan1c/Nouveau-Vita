package com.vitalauncher.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaPlayer
import android.media.SoundPool
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.vitalauncher.app.R
import java.io.File
import java.util.concurrent.Executors

/**
 * All of the launcher's sound effects and background music, as one process-wide singleton — a
 * [SoundPool] for the short one-shot UI sounds (low-latency, several can overlap) and a looping
 * [MediaPlayer] for the menu music bed. [onActivityResume]/[onActivityPause] tie the music to the
 * activity lifecycle: it pauses whenever another app comes to the foreground and picks back up
 * when the user returns. It also stays silent while another app is playing media, such as a music
 * player in the background; sound effects always play. [notifyAppLaunched] both plays the launch chime and arms the one-shot
 * "returned home" chime for the next resume.
 */
object SoundManager {

    private var soundPool: SoundPool? = null
    private var menuMusic: MediaPlayer? = null

    /** The activity instance currently relying on the players; see [release]. */
    private var owner: Any? = null

    /** Dedicated daemon worker for SoundPool.play() so AudioFlinger/JNI lock contention never
     * stalls a 120 Hz UI frame when crossing page boundaries mid-swipe. */
    private val sfxExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VitaSfxDispatch").apply { isDaemon = true }
    }

    private var editModeId = 0
    private var exitEditModeId = 0
    private var itemTapId = 0
    private var iconSpinId = 0
    private var iconSpinStreamId = 0 // Only accessed on sfxExecutor.
    private var launchAppId = 0
    private var returnHomeId = 0
    private var pageSwipeId = 0

    private const val MUSIC_RETURN_DELAY_MS = 1000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null

    // Only accessed on the main thread.
    private var inForeground = false
    private var otherMediaPlaying = false

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            val playing = hasOtherMedia(configs)
            if (playing == otherMediaPlaying) return
            otherMediaPlaying = playing
            mainHandler.removeCallbacks(updateMusic)
            // Wait a moment before coming back, so the gap between two songs stays quiet.
            if (playing) updateMusic.run() else mainHandler.postDelayed(updateMusic, MUSIC_RETURN_DELAY_MS)
        }
    }

    /** Starts or pauses the menu music to match whether it should be heard right now. */
    private val updateMusic = Runnable {
        menuMusic?.let {
            val wanted = inForeground && !otherMediaPlaying
            if (wanted && !it.isPlaying) it.start() else if (!wanted && it.isPlaying) it.pause()
        }
    }

    /** Android hides which app each entry belongs to, but everything of ours is tagged USAGE_GAME
     * (see [launcherAudioAttributes]). Apps that don't tag their audio at all count as media. */
    private fun hasOtherMedia(configs: List<AudioPlaybackConfiguration>): Boolean = configs.any {
        val usage = it.audioAttributes.usage
        usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN
    }

    /** Set right before an app is launched; consumed on the next [onActivityResume] so the "back
     * home" chime plays only when actually returning from that launch, not on cold start. */
    private var awaitingReturnHome = false

    /** Both default to full volume — the source recordings themselves are mixed so SFX already
     * cut through the music clearly. The user can rebalance them from Customize > Audio Mix. */
    private var sfxVolume = 1f
    private var musicVolume = 1f

    /**
     * Shared attributes for both [SoundPool] and [MediaPlayer]:
     * - [AudioAttributes.USAGE_GAME] routes both through the media volume stream (`STREAM_MUSIC`)
     *   rather than the quieter system-sounds stream `ASSISTANCE_SONIFICATION` maps to.
     * - Giving [MediaPlayer] explicit [AudioAttributes.USAGE_GAME] (instead of `MediaPlayer.create`'s
     *   default `USAGE_UNKNOWN` deep-buffer stream) keeps music and UI SFX on the same primary
     *   AudioFlinger output thread, preventing Qualcomm `volume_listener` (`music_helper`) effect
     *   collisions, blocking ALSA/ACDB DSP recalibrations on [playPageSwipe], and Bluetooth AVRCP
     *   active-player churn on app pause/resume.
     */
    private val launcherAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    /** Call from every activity onCreate. Makes [owner] the current user of the players, and
     * builds them if they don't already exist. */
    fun init(context: Context, owner: Any) {
        this.owner = owner
        if (soundPool != null) return
        val appContext = context.applicationContext
        audioManager = appContext.getSystemService(AudioManager::class.java)

        val pool = SoundPool.Builder()
            .setMaxStreams(4)
            .setAudioAttributes(launcherAudioAttributes)
            .build()
        soundPool = pool
        editModeId = pool.load(appContext, R.raw.edit_mode, 1)
        exitEditModeId = pool.load(appContext, R.raw.exit_edit_mode, 1)
        itemTapId = pool.load(appContext, R.raw.item_tap, 1)
        iconSpinId = pool.load(appContext, R.raw.icon_spin, 1)
        launchAppId = pool.load(appContext, R.raw.launch_app, 1)
        returnHomeId = pool.load(appContext, R.raw.return_home, 1)
        pageSwipeId = pool.load(appContext, R.raw.page_swipe, 1)

        sfxVolume = prefs(appContext).getFloat("sfx_volume", 1f)
        musicVolume = prefs(appContext).getFloat("music_volume", 1f)
        menuMusic = buildMusicPlayer(appContext)
    }


    private fun customMusicFile(context: Context) = File(context.filesDir, "custom_music")

    /** Clears what an interrupted [setCustomMusic] or a missing custom track left behind. */
    fun removeLeftovers(context: Context) {
        File(context.filesDir, "custom_music.tmp").delete()
        if (!customMusicFile(context).exists()) {
            prefs(context).edit().remove("use_custom_music").remove("custom_music_name").apply()
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("sound_prefs", Context.MODE_PRIVATE)

    fun getMusicVolume(): Float = musicVolume
    fun getSfxVolume(): Float = sfxVolume

    fun setMusicVolume(context: Context, value: Float) {
        musicVolume = value.coerceIn(0f, 1f)
        menuMusic?.setVolume(musicVolume, musicVolume)
        prefs(context).edit().putFloat("music_volume", musicVolume).apply()
    }

    fun setSfxVolume(context: Context, value: Float) {
        sfxVolume = value.coerceIn(0f, 1f)
        prefs(context).edit().putFloat("sfx_volume", sfxVolume).apply()
    }

    /** Plays a sample effect so the user can hear the SFX level while adjusting it. */
    fun playSfxPreview() = play(itemTapId)

    /** True when the user has chosen their own audio file for the menu music. */
    fun isCustomMusic(context: Context): Boolean =
        prefs(context).getBoolean("use_custom_music", false) && customMusicFile(context).exists()

    /** Display name of the custom track, or null when none is set. */
    fun customMusicName(context: Context): String? =
        if (customMusicFile(context).exists()) prefs(context).getString("custom_music_name", null) else null

    private fun createBundledMusicPlayer(context: Context): MediaPlayer? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val sessionId = audioManager?.generateAudioSessionId() ?: AudioManager.AUDIO_SESSION_ID_GENERATE
        return MediaPlayer.create(context, R.raw.menu_music, launcherAudioAttributes, sessionId)
    }

    private fun buildMusicPlayer(context: Context): MediaPlayer? {
        val player = if (isCustomMusic(context)) {
            try {
                MediaPlayer().apply {
                    setAudioAttributes(launcherAudioAttributes)
                    setDataSource(customMusicFile(context).absolutePath)
                    prepare()
                }
            } catch (e: Exception) {
                createBundledMusicPlayer(context)
            }
        } else {
            createBundledMusicPlayer(context)
        }
        return player?.apply {
            isLooping = true
            setVolume(musicVolume, musicVolume)
        }
    }

    private fun swapPlayer(context: Context) {
        // Can be called from a worker thread, but only the main thread may touch the current player.
        val player = buildMusicPlayer(context)
        mainHandler.post {
            if (owner == null) {
                player?.release()
                return@post
            }
            menuMusic?.release()
            menuMusic = player
            player?.setVolume(musicVolume, musicVolume)
            updateMusic.run()
        }
    }

    /** Switches to the previously added custom track, if one exists. */
    fun useCustomMusic(context: Context) {
        if (!customMusicFile(context).exists()) return
        prefs(context).edit().putBoolean("use_custom_music", true).apply()
        swapPlayer(context.applicationContext)
    }

    /** Switches back to the bundled menu music. */
    fun useDefaultMusic(context: Context) {
        prefs(context).edit().putBoolean("use_custom_music", false).apply()
        swapPlayer(context.applicationContext)
    }

    /** Copies the chosen audio [uri] into app storage and makes it the menu music.
     * Returns false, keeping any earlier custom track, if the file couldn't be read or played. */
    fun setCustomMusic(context: Context, uri: Uri, displayName: String): Boolean {
        val appContext = context.applicationContext
        val incoming = File(appContext.filesDir, "custom_music.tmp")
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                incoming.outputStream().use { input.copyTo(it) }
            } ?: return false
            // Validate that it is actually playable before committing.
            val probe = MediaPlayer()
            try {
                probe.setAudioAttributes(launcherAudioAttributes)
                probe.setDataSource(incoming.absolutePath)
                probe.prepare()
            } finally {
                probe.release()
            }
            if (!incoming.renameTo(customMusicFile(appContext))) return false
            prefs(appContext).edit()
                .putBoolean("use_custom_music", true)
                .putString("custom_music_name", displayName)
                .apply()
            swapPlayer(appContext)
            true
        } catch (e: Exception) {
            false
        } finally {
            incoming.delete()
        }
    }

    fun playEditMode() = play(editModeId)
    fun playExitEditMode() = play(exitEditModeId)
    fun playItemTap() = play(itemTapId)
    fun playIconSpin() = play(iconSpinId) { iconSpinStreamId = it }
    fun playPageSwipe() = play(pageSwipeId)

    fun stopIconSpin() {
        val pool = soundPool ?: return
        sfxExecutor.execute {
            if (iconSpinStreamId != 0) {
                runCatching { pool.stop(iconSpinStreamId) }
                iconSpinStreamId = 0
            }
        }
    }

    /** Call at the moment an app is actually launched (not when a folder opens). */
    fun notifyAppLaunched() {
        play(launchAppId)
        awaitingReturnHome = true
    }

    /** Resumes the menu music (unless other media is playing) and, if the user is returning from a launched app rather than just
     * cold-starting, plays the "back home" chime. */
    fun onActivityResume() {
        if (awaitingReturnHome) {
            awaitingReturnHome = false
            play(returnHomeId)
        }
        audioManager?.let {
            if (!inForeground) it.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            otherMediaPlaying = hasOtherMedia(it.activePlaybackConfigurations)
        }
        inForeground = true
        updateMusic.run()
    }

    fun onActivityPause() {
        if (inForeground) audioManager?.unregisterAudioPlaybackCallback(playbackCallback)
        inForeground = false
        mainHandler.removeCallbacks(updateMusic)
        updateMusic.run()
    }

    /** Frees the players, unless a newer activity has since taken them over: Android can deliver
     * an old instance's onDestroy after its replacement has already been created. */
    fun release(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null
        soundPool?.release()
        soundPool = null
        menuMusic?.release()
        menuMusic = null
    }

    private fun play(soundId: Int, onStarted: ((Int) -> Unit)? = null) {
        if (soundId == 0) return
        val pool = soundPool ?: return
        val vol = sfxVolume
        sfxExecutor.execute {
            val stream = runCatching { pool.play(soundId, vol, vol, 1, 0, 1f) }.getOrDefault(0)
            onStarted?.invoke(stream)
        }
    }
}
