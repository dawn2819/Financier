package com.financier.app.common

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import com.financier.app.R
import java.util.concurrent.Executors

/** Optional, low-volume ambient music and short UI feedback sounds prepared asynchronously off the main thread. */
object AppAudio {
    private const val PREFS = "audio_preferences"
    private const val MUSIC_ENABLED = "background_music_enabled"
    private const val SFX_ENABLED = "sound_effects_enabled"

    private val audioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "financier-audio").apply { isDaemon = true }
    }

    @Volatile private var player: MediaPlayer? = null
    @Volatile private var preparingMusic = false
    @Volatile private var musicPrepared = false
    @Volatile private var wantMusicPlaying = false

    @Volatile private var soundPool: SoundPool? = null
    @Volatile private var clickSoundId = 0
    @Volatile private var clickLoaded = false
    @Volatile private var loadingClick = false

    fun isMusicEnabled(context: Context) = prefs(context).getBoolean(MUSIC_ENABLED, false)
    fun areSoundEffectsEnabled(context: Context) = prefs(context).getBoolean(SFX_ENABLED, true)
    fun setMusicEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(MUSIC_ENABLED, enabled).apply()
    fun setSoundEffectsEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(SFX_ENABLED, enabled).apply()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun startMusic(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (!isMusicEnabled(appCtx)) return
        wantMusicPlaying = true
        audioExecutor.execute { startMusicInternal(appCtx) }
    }

    @Synchronized
    private fun startMusicInternal(appCtx: Context) {
        if (!wantMusicPlaying || !isMusicEnabled(appCtx)) return
        try {
            val existing = player
            if (existing != null) {
                if (musicPrepared && !existing.isPlaying) existing.start()
                return
            }
            if (preparingMusic) return
            preparingMusic = true
            musicPrepared = false
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            val afd = appCtx.resources.openRawResourceFd(R.raw.anime_ambient) ?: run {
                preparingMusic = false
                mp.release()
                return
            }
            try {
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            } finally {
                runCatching { afd.close() }
            }
            mp.isLooping = true
            mp.setVolume(0.18f, 0.18f)
            mp.setOnPreparedListener { preparedPlayer ->
                synchronized(AppAudio) {
                    preparingMusic = false
                    if (player === preparedPlayer) {
                        musicPrepared = true
                        if (wantMusicPlaying && !preparedPlayer.isPlaying) {
                            runCatching { preparedPlayer.start() }
                        }
                    } else {
                        runCatching { preparedPlayer.release() }
                    }
                }
            }
            mp.setOnErrorListener { failed, _, _ ->
                synchronized(AppAudio) {
                    preparingMusic = false
                    musicPrepared = false
                    if (player === failed) player = null
                    runCatching { failed.release() }
                }
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            releaseMusicLocked()
        }
    }

    fun pauseMusic() {
        wantMusicPlaying = false
        audioExecutor.execute {
            synchronized(AppAudio) {
                try {
                    if (musicPrepared && player?.isPlaying == true) {
                        player?.pause()
                    }
                } catch (_: RuntimeException) {
                    releaseMusicLocked()
                }
            }
        }
    }

    fun stopMusic() {
        wantMusicPlaying = false
        audioExecutor.execute {
            synchronized(AppAudio) {
                releaseMusicLocked()
            }
        }
    }

    private fun releaseMusicLocked() {
        preparingMusic = false
        musicPrepared = false
        runCatching { player?.release() }
        player = null
    }

    fun playClick(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (!areSoundEffectsEnabled(appCtx)) return
        val pool = soundPool
        if (pool != null && clickLoaded && clickSoundId != 0) {
            runCatching { pool.play(clickSoundId, .45f, .45f, 1, 0, 1f) }
            return
        }
        if (!loadingClick) {
            loadingClick = true
            audioExecutor.execute { initClickPoolLocked(appCtx) }
        }
    }

    @Synchronized
    private fun initClickPoolLocked(appCtx: Context) {
        if (soundPool != null) {
            loadingClick = false
            return
        }
        try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val createdPool = SoundPool.Builder().setMaxStreams(3).setAudioAttributes(attributes).build()
            createdPool.setOnLoadCompleteListener { _, sampleId, status ->
                if (sampleId == clickSoundId && status == 0) {
                    clickLoaded = true
                }
            }
            soundPool = createdPool
            clickSoundId = createdPool.load(appCtx, R.raw.ui_click, 1)
        } catch (_: RuntimeException) {
            /* Audio is optional; never block app interaction. */
        } finally {
            loadingClick = false
        }
    }
}
