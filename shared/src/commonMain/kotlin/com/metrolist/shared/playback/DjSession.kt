/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.dj_line_favorite
import com.metrolist.shared.generated.resources.dj_line_first
import com.metrolist.shared.generated.resources.dj_line_next
import com.metrolist.shared.generated.resources.dj_line_switch
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/**
 * Decides when the DJ speaks and what it says. Platforms only feed song changes in and speak the returned line.
 * Lines come from localized templates, or from the lyrics AI provider when "DJ with AI" is on (templates stay the fallback).
 */
class DjSession(
    // Resolved only when "DJ with AI" is on; null keeps the template lines.
    private val aiClient: () -> LyricsTranslationClient?,
    private val favoriteArtists: suspend () -> List<String>,
) {
    private var songsSinceLine = SONGS_PER_BLOCK
    private var previousSong: SongItem? = null
    private var spokeOnce = false

    /**
     * Speaks a line through [speak] when a new song starts playing. Metadata updates of the same song are ignored,
     * and a skip cancels a line that is still being written or spoken.
     */
    suspend fun run(
        currentSong: Flow<SongItem?>,
        isPlaying: Flow<Boolean>,
        languageTag: () -> String,
        speak: suspend (String) -> Unit,
    ) {
        currentSong.filterNotNull().distinctUntilChangedBy { it.id }.collectLatest { song ->
            isPlaying.first { it }
            // One failed line must not silence the DJ for the rest of the session.
            try {
                onSongStarted(song, languageTag())?.let { speak(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w("DJ", "DJ line failed", e)
            }
        }
    }

    /** Returns the line to speak for [song], or null when the DJ stays quiet for this song. */
    private suspend fun onSongStarted(
        song: SongItem,
        languageTag: String,
    ): String? {
        if (previousSong?.id == song.id) return null
        val previous = previousSong
        previousSong = song
        if (!Settings.shared.djEnabled) {
            songsSinceLine = SONGS_PER_BLOCK
            return null
        }
        if (++songsSinceLine < SONGS_PER_BLOCK) return null
        songsSinceLine = 0
        return line(song, previous, languageTag)
    }

    private suspend fun line(
        song: SongItem,
        previous: SongItem?,
        languageTag: String,
    ): String {
        val artist = song.artistNames()
        val favorites = runCatching { favoriteArtists() }.getOrDefault(emptyList())
        val settings = Settings.shared
        if (settings.djUseAi) {
            val provider = settings.lyricsAiProvider
            val (apiKey, baseUrl) = settings.lyricsAiCredentials(provider)
            withTimeoutOrNull(AI_TIMEOUT_MS) {
                aiClient()
                    ?.writeDjLine(
                        provider = provider,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        model = settings.lyricsAiModel,
                        languageTag = languageTag,
                        currentSong = "${song.title} - $artist",
                        previousSong = previous?.let { "${it.title} - ${it.artistNames()}" },
                        favoriteArtists = favorites,
                    )?.getOrNull()
            }?.let {
                spokeOnce = true
                return it
            }
        }
        val favorite = favorites.firstOrNull { fav -> song.artists.any { it.name == fav } }
        return when {
            !spokeOnce || previous == null -> getString(Res.string.dj_line_first, song.title, artist)
            favorite != null -> getString(Res.string.dj_line_favorite, favorite, song.title, artist)
            (0..1).random() == 0 -> getString(Res.string.dj_line_next, previous.title, song.title, artist)
            else -> getString(Res.string.dj_line_switch, song.title, artist)
        }.also { spokeOnce = true }
    }

    private fun SongItem.artistNames() = artists.joinToString { it.name }

    companion object {
        const val SONGS_PER_BLOCK = 1
        const val AI_TIMEOUT_MS = 8_000L
        const val FAVORITES_WINDOW_MS = 30L * 24 * 60 * 60 * 1000

        /** Music volume factor while the DJ speaks, on platforms that duck it themselves. */
        const val DUCK_VOLUME = 0.3f
    }
}
