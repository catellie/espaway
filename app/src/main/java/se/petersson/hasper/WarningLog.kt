package se.petersson.hasper

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ring buffer of recent warning/info messages shown in snackbars.
 * Long-press the title bar to view history.
 */
object WarningLog {
    private const val MAX_SIZE = 50

    data class Entry(val timestamp: String, val message: String) {
        override fun toString() = "[$timestamp] $message"
    }

    private val entries = ArrayDeque<Entry>(MAX_SIZE)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun add(message: String) {
        val entry = Entry(fmt.format(Date()), message)
        entries.addLast(entry)
        if (entries.size > MAX_SIZE) entries.removeFirst()
    }

    @Synchronized
    fun getAll(): List<Entry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()
}
