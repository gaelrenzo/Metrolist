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
import com.metrolist.android.data.PlayHistoryRepository
import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.DjSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/** Speaks [DjSession] lines with Android text-to-speech, ducking the music through transient audio focus. */
internal class DjAnnouncer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val currentSong: StateFlow<SongItem?>,
    history: PlayHistoryRepository,
    aiClient: LyricsTranslationClient,
) {
    private val session =
        DjSession(aiClient) {
            history
                .getArtistStats(limit = 3, sinceMs = System.currentTimeMillis() - DjSession.FAVORITES_WINDOW_MS)
                .map { it.name }
        }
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

    fun start() {
        scope.launch {
            currentSong.filterNotNull().collectLatest { song ->
                session.onSongStarted(song, Locale.getDefault().toLanguageTag())?.let(::speak)
            }
        }
    }

    fun release() {
        tts?.shutdown()
        tts = null
        abandonFocus()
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
}
