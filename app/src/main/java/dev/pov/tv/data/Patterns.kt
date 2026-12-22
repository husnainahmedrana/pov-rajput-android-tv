package dev.pov.tv.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Text patterns compiled once and kept. Compiling one is slow on a TV (and leaves native memory to clean up), and the
 * link list asks for the same few dozen for each of hundreds of links. Only for fixed patterns: they are never dropped.
 */
internal object Patterns {
    private val compiled = ConcurrentHashMap<String, Regex>()
    fun of(pattern: String): Regex = compiled[pattern] ?: Regex(pattern).also { compiled[pattern] = it }
}
