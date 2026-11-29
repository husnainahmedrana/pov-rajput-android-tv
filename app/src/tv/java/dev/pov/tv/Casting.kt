package dev.pov.tv

import android.app.Activity
import android.content.Context

/** The TV app is what gets cast to, so it has no Cast sender: every call here does nothing. */
internal object Casting {
    fun init(context: Context) = Unit
    fun available(): Boolean = false
    fun connected(): Boolean = false
    fun deviceName(): String? = null
    fun nowPlaying(): String? = null
    fun paused(): Boolean = false
    fun addListener(listener: () -> Unit) = Unit
    fun removeListener(listener: () -> Unit) = Unit
    fun scan(context: Context, onChange: (List<Pair<String, String>>) -> Unit): AutoCloseable = AutoCloseable { }
    fun connect(context: Context, id: String) = Unit
    fun disconnect() = Unit
    fun togglePause() = Unit
    fun stopVideo() = Unit
    fun seekBy(deltaMs: Long) = Unit
    fun positionMs(): Long = 0L
    fun durationMs(): Long = 0L
    fun seekTo(positionMs: Long) = Unit
    fun speed(): Double = 1.0
    fun setSpeed(rate: Double) = Unit
    fun volume(): Double = 0.0
    fun supportsSpeed(): Boolean = false
    fun supportsVolume(): Boolean = false
    fun setVolume(level: Double) = Unit
    data class Track(val id: Long, val label: String, val active: Boolean)
    fun tracks(kind: String): List<Track> = emptyList()
    fun selectTrack(kind: String, id: Long?) = Unit
    fun play(activity: Activity, request: CastRequest, status: (String, Int) -> Unit, cancelled: () -> Boolean,
             failed: (Exception) -> Unit): Boolean = false
}
