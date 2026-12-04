/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.metrolist.android.R
import com.metrolist.android.data.PlayHistoryRepository
import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Spotify-style DJ: every few songs a voice introduces the song that is starting, ducking the music while it speaks.
 * Lines come from localized templates, or from the lyrics AI provider when "DJ with AI" is on (templates stay the fallback).
 */
internal class DjAnnouncer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val currentSong: StateFlow<SongItem?>,
    private val history: PlayHistoryRepository,
    private val aiClient: LyricsTranslationClient,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val speechAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    private val focusRequest =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAttributes)
                .build()
        } else {
            null
        }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var songsSinceLine = SONGS_PER_BLOCK
    private var previousSong: SongItem? = null
    private var spokeOnce = false

    fun start() {
        scope.launch {
            currentSong.filterNotNull().distinctUntilChangedBy { it.id }.collectLatest { song ->
                val previous = previousSong
                previousSong = song
                if (!Settings.shared.djEnabled) {
                    songsSinceLine = SONGS_PER_BLOCK
                    return@collectLatest
                }
                if (++songsSinceLine < SONGS_PER_BLOCK) return@collectLatest
                songsSinceLine = 0
                speak(line(song, previous))
            }
        }
    }

    fun release() {
        tts?.shutdown()
        tts = null
        abandonFocus()
    }

    private suspend fun line(
        song: SongItem,
        previous: SongItem?,
    ): String {
        val artist = song.artists.joinToString { it.name }
        val favorites =
            runCatching { history.getArtistStats(limit = 3, sinceMs = System.currentTimeMillis() - FAVORITES_WINDOW_MS) }
                .getOrDefault(emptyList())
                .map { it.name }
        if (Settings.shared.djUseAi) {
            val settings = Settings.shared
            val provider = settings.lyricsAiProvider
            val (apiKey, baseUrl) = settings.lyricsAiCredentials(provider)
            val aiLine =
                withTimeoutOrNull(AI_TIMEOUT_MS) {
                    aiClient
                        .writeDjLine(
                            provider = provider,
                            apiKey = apiKey,
                            baseUrl = baseUrl,
                            model = settings.lyricsAiModel,
                            languageTag = Locale.getDefault().toLanguageTag(),
                            currentSong = "${song.title} - $artist",
                            previousSong = previous?.let { p -> "${p.title} - ${p.artists.joinToString { it.name }}" },
                            favoriteArtists = favorites,
                        ).getOrNull()
                }
            if (aiLine != null) return aiLine
        }
        val favorite = favorites.firstOrNull { fav -> song.artists.any { it.name == fav } }
        return when {
            !spokeOnce || previous == null -> context.getString(R.string.dj_line_first, song.title, artist)
            favorite != null -> context.getString(R.string.dj_line_favorite, favorite, song.title, artist)
            (0..1).random() == 0 -> context.getString(R.string.dj_line_next, previous.title, song.title, artist)
            else -> context.getString(R.string.dj_line_switch, song.title, artist)
        }.also { spokeOnce = true }
    }

    private fun speak(text: String) {
        val engine = tts
        if (engine == null) {
            // First use: the engine initialises asynchronously, so speak once it is ready.
            tts =
                TextToSpeech(context) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) speak(text)
                }.apply {
                    setAudioAttributes(speechAttributes)
                    setOnUtteranceProgressListener(
                        object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) = abandonFocus()

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) = abandonFocus()
                        },
                    )
                }
            return
        }
        if (!ttsReady) return
        engine.language = Locale.getDefault()
        requestFocus()
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
    }

    // ponytail: API 24-25 has no AudioFocusRequest; there the voice plays over the music without ducking.
    private fun requestFocus() {
        focusRequest?.let { audioManager.requestAudioFocus(it) }
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    }

    private companion object {
        const val SONGS_PER_BLOCK = 4
        const val AI_TIMEOUT_MS = 8_000L
        val FAVORITES_WINDOW_MS = TimeUnit.DAYS.toMillis(30)
    }
}
