/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.desktop.state.playback

import com.metrolist.desktop.history.HistoryRepository
import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.DjSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.Locale

/**
 * Speaks [DjSession] lines with the operating system's own speech engine and lowers the music while it talks:
 * Windows System.Speech through PowerShell, macOS `say` and `espeak-ng` on Linux.
 */
internal class DesktopDjAnnouncer(
    private val scope: CoroutineScope,
    private val currentSong: StateFlow<SongItem?>,
    private val isPlaying: StateFlow<Boolean>,
    aiClient: () -> LyricsTranslationClient?,
    private val duck: (Boolean) -> Unit,
) {
    private val session =
        DjSession(aiClient) {
            HistoryRepository
                .getArtistStats(limit = 3, sinceMs = System.currentTimeMillis() - DjSession.FAVORITES_WINDOW_MS)
                .map { it.name }
        }

    fun start() {
        scope.launch {
            session.run(currentSong, isPlaying, { Locale.getDefault().toLanguageTag() }) { text ->
                duck(true)
                try {
                    runInterruptible(Dispatchers.IO) { speak(text) }
                } finally {
                    duck(false)
                }
            }
        }
    }

    // The text goes through stdin, never the command line, so song titles cannot inject shell syntax.
    private fun speak(text: String) {
        val os = System.getProperty("os.name").lowercase()
        val command =
            when {
                os.startsWith("windows") -> {
                    listOf(
                        "powershell.exe",
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        "Add-Type -AssemblyName System.Speech; " +
                            "\$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; " +
                            "\$lang = ([Globalization.CultureInfo]\$env:METROLIST_DJ_LANG).TwoLetterISOLanguageName; " +
                            "\$v = \$s.GetInstalledVoices() | " +
                            "Where-Object { \$_.VoiceInfo.Culture.TwoLetterISOLanguageName -eq \$lang } | " +
                            "Select-Object -First 1; if (\$v) { \$s.SelectVoice(\$v.VoiceInfo.Name) }; " +
                            "[Console]::InputEncoding = [Text.Encoding]::UTF8; \$s.Speak([Console]::In.ReadToEnd())",
                    )
                }

                os.contains("mac") -> {
                    listOf("say", "-f", "-")
                }

                else -> {
                    listOf("espeak-ng", "--stdin", "-v", Locale.getDefault().language)
                }
            }
        val process =
            runCatching {
                ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .apply { environment()["METROLIST_DJ_LANG"] = Locale.getDefault().toLanguageTag() }
                    .start()
            }.getOrNull() ?: return
        try {
            process.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            process.waitFor()
        } finally {
            process.destroy()
        }
    }
}
