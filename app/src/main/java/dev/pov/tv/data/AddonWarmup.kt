package dev.pov.tv.data

import dev.pov.tv.DiagLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Opening a title's page asks each link add-on that is on for its manifest: that wakes one whose host put it to sleep
 * and leaves a connection ready, so the first link search doesn't wait for either. Never a search, at most once per
 * [EVERY_MS] for each add-on, and nothing waits for the answers.
 */
internal object AddonWarmup {
    /** Shorter than the five minutes an idle connection is kept. */
    private const val EVERY_MS = 4 * 60 * 1000L
    private val asked = ConcurrentHashMap<String, Long>()

    fun run(providers: () -> List<SourceProvider>, fetch: (String) -> org.json.JSONObject = { Net.json(it) }) {
        thread {
            runCatching { due(providers(), System.currentTimeMillis()) }.getOrDefault(emptyList()).forEach { (name, base) -> thread {
                val began = System.nanoTime()
                val answer = runCatching { AddonManifests.remember(base, fetch("$base/manifest.json")) }
                DiagLog.i("PovAddonSearch") { "warm-up $name: ${if (answer.isSuccess) "ready" else "no answer"} after ${(System.nanoTime() - began) / 1_000_000} ms" }
            } }
        }
    }

    /** The add-ons to ask now (name to address), noted as asked: on, giving links as far as known, and not asked lately. */
    internal fun due(providers: List<SourceProvider>, now: Long): List<Pair<String, String>> = providers
        .filter { it.enabled && IptvAccounts.idOf(it.address) == null }
        .mapNotNull { provider -> runCatching { provider.name to SourceProviders.endpoint(provider.address) }.getOrNull() }
        .distinctBy { it.second }
        .filter { (_, base) -> AddonManifests.peek(base)?.offers("stream") != false }
        .filter { (_, base) -> now - (asked[base] ?: 0L) >= EVERY_MS }
        .onEach { (_, base) -> asked[base] = now }

    private fun thread(block: () -> Unit) { Thread({ block() }, "addon-warmup").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start() }
    internal fun clearForTest() = asked.clear()
}
