package se.petersson.hasper

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Simulates media player behavior when not connected to Home Assistant.
 * Handles play/pause/prev/next actions and updates entity states + progress bar.
 */
class DemoMediaController {

    companion object {
        private const val TAG = "ESPAway-DemoMedia"
        private const val TICK_MS = 1000L
        private const val SONG_DURATION = 180 // seconds

        private val PLAYLIST = listOf(
            "Bohemian Rhapsody - Queen",
            "Hotel California - Eagles",
            "Stairway to Heaven - Led Zeppelin",
            "Imagine - John Lennon",
            "Smells Like Teen Spirit - Nirvana",
            "Sweet Child O' Mine - Guns N' Roses",
            "Billie Jean - Michael Jackson",
            "Like a Rolling Stone - Bob Dylan",
            "Hey Jude - The Beatles",
            "Waterloo - ABBA",
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var trackIndex = 0
    private var positionSec = 0
    private var isPlaying = false
    private var volume = 70 // 0-100

    // Track which entity IDs are media players we're simulating
    private val activeEntities = mutableSetOf<String>()
    private var extMediaShown = false

    /** Seed with all media player entity IDs from a layout so demo data covers them all. */
    fun seedEntities(allEntityIds: Set<String>) {
        for (id in allEntityIds) {
            if (id.startsWith("media_player.")) {
                activeEntities.add(id)
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isPlaying) return
            positionSec++
            if (positionSec >= SONG_DURATION) {
                // Auto-advance to next track
                trackIndex = (trackIndex + 1) % PLAYLIST.size
                positionSec = 0
            }
            pushState()
            handler.postDelayed(this, TICK_MS)
        }
    }

    /**
     * Handle a media_player service call in demo mode.
     * Returns true if handled.
     */
    fun handleAction(domain: String, service: String, entityId: String): Boolean {
        if (domain != "media_player") return false

        activeEntities.add(entityId)

        when (service) {
            "media_play_pause", "toggle" -> {
                isPlaying = !isPlaying
                if (isPlaying) startTicking()
                Log.i(TAG, "Play/pause → ${if (isPlaying) "playing" else "paused"}")
            }
            "media_play" -> {
                isPlaying = true
                startTicking()
            }
            "media_pause", "media_stop" -> {
                isPlaying = false
                handler.removeCallbacks(tickRunnable)
            }
            "media_next_track" -> {
                trackIndex = (trackIndex + 1) % PLAYLIST.size
                positionSec = 0
                if (!isPlaying) {
                    isPlaying = true
                    startTicking()
                }
                Log.i(TAG, "Next → ${PLAYLIST[trackIndex]}")
            }
            "media_previous_track" -> {
                // If more than 3 seconds in, restart current track; otherwise go to previous
                if (positionSec > 3) {
                    positionSec = 0
                } else {
                    trackIndex = (trackIndex - 1 + PLAYLIST.size) % PLAYLIST.size
                    positionSec = 0
                }
                if (!isPlaying) {
                    isPlaying = true
                    startTicking()
                }
                Log.i(TAG, "Prev → ${PLAYLIST[trackIndex]}")
            }
            "volume_up" -> {
                volume = (volume + 10).coerceAtMost(100)
                Log.i(TAG, "Volume up → $volume")
            }
            "volume_down" -> {
                volume = (volume - 10).coerceAtLeast(0)
                Log.i(TAG, "Volume down → $volume")
            }
            "volume_set" -> {
                // handled externally via set_value, but accept here too
            }
            else -> return false
        }

        pushState()
        return true
    }

    private fun startTicking() {
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun pushState() {
        val state = if (isPlaying) "playing" else "paused"
        val song = PLAYLIST[trackIndex]
        val parts = song.split(" - ", limit = 2)
        val title = parts[0]
        val artist = if (parts.size > 1) parts[1] else ""
        val displayText = if (isPlaying) "$artist - $title" else ""

        for (entityId in activeEntities) {
            NativeBridge.updateEntityState(entityId, state)
            // Push display text so any layout's entity bindings pick it up
            if (displayText.isNotEmpty()) {
                NativeBridge.updateEntityDisplayText(entityId, displayText)
            }
        }

        // Layout-specific widget IDs (Wall Panel etc.)
        NativeBridge.updateWidgetText("media_title", title)
        NativeBridge.updateWidgetText("media_artist", artist)
        val statusText = if (isPlaying) "$title - $artist" else "Nothing Playing"
        NativeBridge.updateWidgetText("lbl_media_playing", statusText)
        NativeBridge.updateWidgetText("lbl_ext_media_playing", statusText)

        if (isPlaying && !extMediaShown) {
            NativeBridge.layoutShowWidget("obj_ext_media")
            NativeBridge.layoutShowWidget("lbl_ext_media_playing")
            extMediaShown = true
        }

        NativeBridge.updateWidgetValue("bar_volume", volume)
        val pct = if (SONG_DURATION > 0) (positionSec * 100) / SONG_DURATION else 0
        NativeBridge.updateWidgetText("media_progress", "$pct")
        NativeBridge.updateWidgetText("media_position", formatTime(positionSec))
        NativeBridge.updateWidgetText("media_duration", formatTime(SONG_DURATION))
    }

    private fun formatTime(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return "%d:%02d".format(m, s)
    }

    fun stop() {
        isPlaying = false
        handler.removeCallbacks(tickRunnable)
    }
}
