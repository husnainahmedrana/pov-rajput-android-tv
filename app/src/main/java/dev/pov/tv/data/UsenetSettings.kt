package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.net.URI
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** A Usenet news server account. [backup] ones are asked only for articles the main ones don't have. */
data class NewsProvider(
    val id: String, val name: String, val host: String, val port: Int, val tls: Boolean,
    val user: String, val password: String, val connections: Int, val backup: Boolean = false, val enabled: Boolean = true, val pipelineDepth: Int = NewsProviders.DEFAULT_PIPELINE_DEPTH,
    /** The viewer agreed that auto-tune may pick a port without SSL (login and downloads then travel unencrypted). */
    val allowPlain: Boolean = false
)

/** The viewer's news providers, in the order they are tried. Logins stay in [SecureStore]. */
class NewsProviders(private val get: (String) -> String, private val put: (String, String) -> Unit) {
    constructor(store: SecureStore) : this({ store.get(it) }, store::put)

    class Preset(val name: String, val host: String, val maxConnections: Int, val port: Int = 563)

    fun load(): List<NewsProvider> {
        val saved = get(KEY)
        if (saved.isBlank()) return emptyList()
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                NewsProvider(item.getString("id"), item.getString("name"), item.getString("host"), item.getInt("port"), item.optBoolean("tls", true),
                    // Kept in range on the way in too: a restored or hand-edited value outside it used to stop playback
                    // with "Failed requirement." from the connection pool.
                    item.getString("user"), item.getString("password"), item.optInt("connections", DEFAULT_CONNECTIONS).coerceIn(1, MAX_CONNECTIONS), item.optBoolean("backup"), item.optBoolean("enabled", true), item.optInt("pipelineDepth", DEFAULT_PIPELINE_DEPTH).coerceIn(1, MAX_PIPELINE_DEPTH),
                    item.optBoolean("allowPlain", false))
            }
        } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_saved_news_providers_could_not_be, "Saved news providers could not be read. Check Settings → Usenet.")) }
    }

    fun save(providers: List<NewsProvider>) {
        providers.forEach(::validate)
        require(providers.map { it.id }.distinct().size == providers.size) { "Invalid news provider identifiers." }
        val array = JSONArray()
        providers.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("host", it.host).put("port", it.port).put("tls", it.tls)
            .put("user", it.user).put("password", it.password).put("connections", it.connections).put("backup", it.backup).put("enabled", it.enabled).put("pipelineDepth", it.pipelineDepth).put("allowPlain", it.allowPlain)) }
        put(KEY, array.toString())
    }

    /** Switched-on providers in the order articles are asked of them: main ones first, then backups. */
    fun active(): List<NewsProvider> = load().filter { it.enabled }.sortedBy { it.backup }

    companion object {
        const val KEY = "usenet.providers"
        const val DEFAULT_CONNECTIONS = 20
        const val MAX_CONNECTIONS = 100
        /** Requests kept in flight per connection. Settings saved before pipelining existed get this too. */
        const val DEFAULT_PIPELINE_DEPTH = 2
        /** Connections to the main provider signed in ahead of time (link list shown) and kept through pauses: 0, 2 or 4. */
        const val WARM_KEY = "usenet.warm"
        const val DEFAULT_WARM = 2
        val WARM_CHOICES = listOf(0, 2, 4)
        fun warm(get: (String) -> String) = get(WARM_KEY).toIntOrNull()?.takeIf { it in WARM_CHOICES } ?: DEFAULT_WARM
        /**
         * With several main providers: the most articles downloading at once across them, 0 = automatic (fitted to the
         * line, see [dev.pov.tv.usenet.ProviderChain]). Three providers' 60 connections crowded a 100 Mbit/s line: the
         * article a seek waited on took 4–5 s instead of 1.2 s with one provider's 20 (2026-12-13).
         */
        const val TOTAL_KEY = "usenet.total"
        val TOTAL_CHOICES = listOf(0, 10, 20, 30, 40, 60, 80)
        fun total(get: (String) -> String) = get(TOTAL_KEY).toIntOrNull()?.takeIf { it in TOTAL_CHOICES } ?: 0
        const val MAX_PIPELINE_DEPTH = dev.pov.tv.usenet.NntpPool.MAX_DEPTH

        /** TorBox's own news server, part of its Pro plan. */
        val TORBOX = Preset("TorBox (Pro plan)", "nntp.torbox.app", 10)

        /**
         * TorBox's newer server, beside [TORBOX]: signed in to with the account's email and API key, where [TORBOX] has a login
         * of its own. It turns an address away for a while after a rejected login.
         */
        val TORBOX_BETA = Preset("TorBox Beta (Pro plan)", "news-beta.torbox.app", 10)

        /** [providers] with the beta's login added or replaced; TorBox's standard server stays as the viewer has it. */
        fun withTorBoxBeta(providers: List<NewsProvider>, email: String, key: String): List<NewsProvider> =
            if (providers.any { it.host == TORBOX_BETA.host }) providers.map { if (it.host == TORBOX_BETA.host) it.copy(user = email, password = key, enabled = true) else it }
            else providers + create("TorBox Beta", TORBOX_BETA.host, TORBOX_BETA.port, true, email, key, TORBOX_BETA.maxConnections, false)

        /** The beta's password is the API key: [providers] with a replaced key, or null when none used the old one. */
        fun withNewTorBoxKey(providers: List<NewsProvider>, old: String, new: String): List<NewsProvider>? =
            if (old.isBlank() || old == new || providers.none { it.host == TORBOX_BETA.host && it.password == old }) null
            else providers.map { if (it.host == TORBOX_BETA.host && it.password == old) it.copy(password = new) else it }

        /** Premiumize's news server, part of its premium: the customer ID and the API key sign in. It took 25 connections at once (2026-12-31). */
        val PREMIUMIZE = Preset("Premiumize", "usenet.premiumize.me", 25)

        /** [providers] with Premiumize's login added, or replaced where that server is already there. */
        fun withPremiumize(providers: List<NewsProvider>, customer: String, key: String): List<NewsProvider> =
            if (providers.any { it.host == PREMIUMIZE.host }) providers.map { if (it.host == PREMIUMIZE.host) it.copy(user = customer, password = key, enabled = true) else it }
            else providers + create("Premiumize", PREMIUMIZE.host, PREMIUMIZE.port, true, customer, key, DEFAULT_CONNECTIONS, false)

        /** Its password is the API key: [providers] with a replaced key, or null when none used the old one. */
        fun withNewPremiumizeKey(providers: List<NewsProvider>, old: String, new: String): List<NewsProvider>? =
            if (old.isBlank() || new.isBlank() || old == new || providers.none { it.host == PREMIUMIZE.host && it.password == old }) null
            else providers.map { if (it.host == PREMIUMIZE.host && it.password == old) it.copy(password = new) else it }

        fun renewPremiumizeKey(store: SecureStore, old: String, new: String) {
            runCatching { val config = NewsProviders(store); withNewPremiumizeKey(config.load(), old, new)?.let(config::save) }
        }

        /** [providers] with the TorBox news server's login added, or replaced where that server is already there. */
        fun withTorBox(providers: List<NewsProvider>, user: String, password: String): List<NewsProvider> =
            if (providers.any { it.host == TORBOX.host }) providers.map { if (it.host == TORBOX.host) it.copy(user = user, password = password) else it }
            else providers + create("TorBox", TORBOX.host, TORBOX.port, true, user, password, TORBOX.maxConnections, false)

        /** Well-known providers' secure servers. Every field stays editable after picking one. */
        val PRESETS = listOf(
            Preset("Newshosting", "news.newshosting.com", 100), Preset("Easynews", "news.easynews.com", 60), Preset("Tweaknews (Newshosting deal)", "newshosting.tweaknews.eu", 40), Preset("Tweaknews (standalone)", "news.tweaknews.eu", 40),
            Preset("Eweka", "news.eweka.nl", 50), Preset("UsenetServer", "news.usenetserver.com", 20), TORBOX, TORBOX_BETA, PREMIUMIZE, Preset("Giganews", "news.giganews.com", 100),
            Preset("Frugal Usenet", "news.frugalusenet.com", 100), Preset("NewsDemon", "news.newsdemon.com", 50), Preset("Usenet.Farm", "news.usenet.farm", 40),
            Preset("UsenetExpress", "news.usenetexpress.com", 50), Preset("NewsgroupDirect", "news.newsgroupdirect.com", 100),
            Preset("Newsgroup Ninja", "news.newsgroup.ninja", 50), Preset("Supernews", "news.supernews.com", 30), Preset("Pure Usenet", "news.pureusenet.nl", 20),
            Preset("Sunny Usenet", "news.sunnyusenet.com", 20), Preset("XS News", "reader.xsnews.nl", 50), Preset("ThunderNews", "news.thundernews.com", 60),
            Preset("Astraweb", "news.astraweb.com", 20), Preset("ViperNews", "news.vipernews.com", 60), Preset("Cheapnews", "news.cheapnews.eu", 30),
            Preset("Fast Usenet", "news.fastusenet.org", 50), Preset("UsenetNow", "news.usenetnow.net", 50), Preset("UsenetPrime", "news.usenetprime.com", 50),
            Preset("Easy Usenet", "news.easyusenet.nl", 20), Preset("Bulknews", "news.bulknews.eu", 30), Preset("XLned", "news.xlned.com", 20),
            Preset("123 Usenet", "news.123usenet.nl", 20), Preset("Hitnews", "news.hitnews.com", 20))

        fun create(name: String, host: String, port: Int, tls: Boolean, user: String, password: String, connections: Int, backup: Boolean, pipelineDepth: Int = DEFAULT_PIPELINE_DEPTH) =
            NewsProvider(UUID.randomUUID().toString(), name.trim(), host.trim().lowercase(Locale.ROOT), port, tls, user.trim(), password, connections, backup, pipelineDepth = pipelineDepth).also(::validate)

        fun validate(provider: NewsProvider) {
            require(provider.name.isNotBlank() && provider.name.length <= 60 && provider.name.none { it.isISOControl() }) { "Give the provider a name." }
            require(provider.host.matches(Regex("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?"))) { "Enter the server address, such as news.example.com." }
            require(provider.port in 1..65535) { "Enter a port from 1 to 65535 (563 for SSL, 119 without)." }
            require(provider.user.isNotEmpty() && provider.user.none { it == '\r' || it == '\n' }) { "Enter the username." }
            require(provider.password.isNotEmpty() && provider.password.none { it == '\r' || it == '\n' }) { "Enter the password." }
            require(provider.pipelineDepth in 1..MAX_PIPELINE_DEPTH) { "Pipeline depth must be from 1 to $MAX_PIPELINE_DEPTH." }
            require(provider.connections in 1..MAX_CONNECTIONS) { "Connections must be from 1 to $MAX_CONNECTIONS." }
        }
    }
}

/** A Newznab indexer (or an aggregator such as NZBHydra2 or Prowlarr, which speak the same API). */
data class NewznabIndexer(val id: String, val name: String, /** The API address, such as https://api.example.com/api. */ val url: String,
                          val apiKey: String, val enabled: Boolean = true,
                          /** Search order, NZBHydra2-style: 1 is searched first; a higher number only when the ones before found too little. */
                          val priority: Int = 1,
                          /** Free tiers and other low-limit indexers: searched only when every other indexer found nothing. */
                          val backupOnly: Boolean = false,
                          /** Searches a day this app may make, NZBHydra2-style (0 = no limit); then it is skipped until tomorrow (UTC). */
                          val dailyLimit: Int = 0,
                          /** NZB downloads (grabs) a day; free tiers often allow fewer grabs than searches (0 = no limit). */
                          val dailyGrabLimit: Int = 0)

/** The viewer's indexers. API keys stay in [SecureStore]. */
class NewznabIndexers(private val get: (String) -> String, private val put: (String, String) -> Unit) {
    constructor(store: SecureStore) : this({ store.get(it) }, store::put)

    class Preset(val name: String, val url: String, val keyOptional: Boolean = false)

    fun load(): List<NewznabIndexer> {
        val saved = get(KEY)
        if (saved.isBlank()) return emptyList()
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                NewznabIndexer(item.getString("id"), item.getString("name"), moved(item.getString("url")), item.optString("apiKey"), item.optBoolean("enabled", true),
                    item.optInt("priority", 1).coerceIn(1, MAX_PRIORITY), item.optBoolean("backupOnly", false),
                    item.optInt("dailyLimit", 0).coerceIn(0, MAX_DAILY_LIMIT), item.optInt("dailyGrabLimit", 0).coerceIn(0, MAX_DAILY_LIMIT))
            }
        } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_saved_indexers_could_not_be_read, "Saved indexers could not be read. Check Settings → Usenet.")) }
    }

    fun save(indexers: List<NewznabIndexer>) {
        indexers.forEach(::validate)
        require(indexers.map { it.id }.distinct().size == indexers.size) { "Invalid indexer identifiers." }
        val array = JSONArray()
        indexers.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("apiKey", it.apiKey).put("enabled", it.enabled)
            .put("priority", it.priority.coerceIn(1, MAX_PRIORITY)).put("backupOnly", it.backupOnly)
            .put("dailyLimit", it.dailyLimit.coerceIn(0, MAX_DAILY_LIMIT)).put("dailyGrabLimit", it.dailyGrabLimit.coerceIn(0, MAX_DAILY_LIMIT))) }
        put(KEY, array.toString())
    }

    /** What an indexer last said about today's allowance ("API 12/100 · grabs 1/50"), shown beside it in Settings. */
    fun usage(id: String): String = get("$USAGE$id")
    fun noteUsage(id: String, usage: String) {
        if (usage.isBlank()) return
        if (usage != get("$USAGE$id")) put("$USAGE$id", usage)
        if (get("$USAGE_DAY$id") != today()) put("$USAGE_DAY$id", today())
    }

    /** Searches this app made with the indexer today (UTC, as most indexers reset). */
    fun searchesToday(id: String): Int = get("$COUNT$id").split(':').let { if (it.size == 2 && it[0] == today()) it[1].toIntOrNull() ?: 0 else 0 }
    fun noteSearch(id: String) = synchronized(COUNT_LOCK) { put("$COUNT$id", "${today()}:${searchesToday(id) + 1}") }

    /** NZB downloads (grabs) this app made from the indexer today; replays from the device's NZB cache don't count. */
    fun grabsToday(id: String): Int = get("$GRABS$id").split(':').let { if (it.size == 2 && it[0] == today()) it[1].toIntOrNull() ?: 0 else 0 }
    fun noteGrab(id: String) = synchronized(COUNT_LOCK) { put("$GRABS$id", "${today()}:${grabsToday(id) + 1}") }

    /** Out of searches for today: the viewer's own daily limit is reached, or the indexer said today's API allowance is used up. */
    fun exhausted(indexer: NewznabIndexer): Boolean {
        if (indexer.dailyLimit > 0 && searchesToday(indexer.id) >= indexer.dailyLimit) return true
        return reportedUsedUp(indexer.id, "API") || grabsExhausted(indexer)
    }

    /** Out of grabs for today: its links couldn't be played, so the indexer is skipped in searches too. */
    fun grabsExhausted(indexer: NewznabIndexer): Boolean =
        (indexer.dailyGrabLimit > 0 && grabsToday(indexer.id) >= indexer.dailyGrabLimit) || reportedUsedUp(indexer.id, "grabs")

    /** The indexer's own count for today ("API 25/25", "grabs 10/10") says nothing is left. */
    private fun reportedUsedUp(id: String, what: String): Boolean {
        if (get("$USAGE_DAY$id") != today()) return false
        val reported = Regex("$what (\\d+)/(\\d+)").find(usage(id)) ?: return false
        val (used, max) = reported.destructured
        return max.toInt() > 0 && used.toInt() >= max.toInt()
    }

    /**
     * The saved indexer a link (an NZB download address) belongs to. Several indexers can share one host (/a/api
     * beside /b/api, or the same address on another port), so the host alone charges a grab to the first of them.
     * The key a link carries, its place at or beside the indexer's api address (grab links sit in the folder above
     * it), and its scheme and port separate them; the first indexer on the host remains the fallback.
     */
    fun forLink(address: String): NewznabIndexer? {
        val link = runCatching { URI(address) }.getOrNull() ?: return null
        val host = link.host?.lowercase(Locale.ROOT) ?: return null
        val linkKey = Regex("[?&](?:r|apikey)=([^&\\s#]+)", RegexOption.IGNORE_CASE).find(address)?.groupValues?.get(1)
        val linkSegments = link.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        fun port(uri: URI): Int = if (uri.port > 0) uri.port else when (uri.scheme?.lowercase(Locale.ROOT)) { "https" -> 443; "http" -> 80; else -> -1 }
        return runCatching { load() }.getOrDefault(emptyList())
            .mapNotNull { indexer ->
                val mine = runCatching { URI(indexer.url) }.getOrNull() ?: return@mapNotNull null
                if (mine.host?.lowercase(Locale.ROOT) != host) return@mapNotNull null
                val segments = mine.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
                val common = segments.zip(linkSegments).takeWhile { (own, theirs) -> own == theirs }.size
                val tier = when {
                    segments.isNotEmpty() && common == segments.size -> 3   // at or under the api address itself
                    segments.size > 1 && common == segments.size - 1 -> 2    // in its folder, where the grab links are
                    segments.size <= 1 -> 1                                  // api at the host root: any path there fits
                    else -> 0
                }
                val keyMatch = !indexer.apiKey.isBlank() && linkKey != null &&
                    (linkKey == indexer.apiKey || runCatching { java.net.URLDecoder.decode(linkKey, "UTF-8") }.getOrNull() == indexer.apiKey)
                val schemePort = mine.scheme.equals(link.scheme, true) && port(mine) == port(link)
                indexer to (if (keyMatch) 10_000 else 0) + tier * 1_000 + common * 10 + if (schemePort) 1 else 0
            }
            .maxByOrNull { it.second }?.first
    }

    /** SceneNZBs became Treasure Maps (December 2026): its old address only shows a "we have moved" page. */
    private fun moved(url: String) = url.replace(MOVED_SCENENZBS, "https://treasure-maps.com")

    private fun today() = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()

    companion object {
        const val KEY = "usenet.indexers"
        private val MOVED_SCENENZBS = Regex("^https?://(?:www\\.|api\\.)?scenenzbs\\.com(?=[:/]|$)", RegexOption.IGNORE_CASE)
        const val MAX_PRIORITY = 20
        const val MAX_DAILY_LIMIT = 1000
        private const val COUNT = "usenet.searches."
        private const val GRABS = "usenet.grabs."
        private const val USAGE_DAY = "usenet.usageDay."
        private val COUNT_LOCK = Any()
        private const val USAGE = "usenet.usage."

        /** Well-known indexers' API addresses; the two aggregators' addresses are examples to edit. */
        val PRESETS = listOf(
            Preset("NZBgeek", "https://api.nzbgeek.info/api"), Preset("NzbNest", "https://nzbnest.com/api"), Preset("DrunkenSlug", "https://drunkenslug.com/api"), Preset("NZBFinder", "https://nzbfinder.ws/api"),
            Preset("NzbPlanet", "https://api.nzbplanet.net/api"), Preset("NinjaCentral", "https://ninjacentral.co.za/api"), Preset("DOGnzb", "https://api.dognzb.cr/api"),
            Preset("Usenet Crawler", "https://www.usenet-crawler.com/api"), Preset("altHUB", "https://api.althub.co.za/api"), Preset("abNZB", "https://abnzb.com/api"),
            Preset("Treasure Maps (was SceneNZBs)", "https://treasure-maps.com/api"), Preset("Tabula Rasa", "https://www.tabula-rasa.pw/api/v1/api"),
            Preset("Nzb.life", "https://api.nzb.life/api"), Preset("NZBStars", "https://nzbstars.com/api"), Preset("NzbNoob", "https://www.nzbnoob.com/api"),
            Preset("GingaDADDY", "https://www.gingadaddy.com/api"), Preset("Miatrix", "https://www.miatrix.com/api"), Preset("NZBRage", "https://nzbrage.com/api"),
            Preset("AnimeTosho (Usenet)", "https://feed.animetosho.net/api", keyOptional = true),
            Preset("aniNZB", "https://aninzb.moe/api", keyOptional = true),
            Preset("NZBHydra2 (your server)", "http://192.168.1.10:5076/api"), Preset("Prowlarr (your server, one indexer)", "http://192.168.1.10:9696/1/api"))

        fun create(name: String, url: String, apiKey: String) = NewznabIndexer(UUID.randomUUID().toString(), name.trim(), address(url), apiKey.trim()).also(::validate)

        /** An http(s) API address without query or login parts; a bare site address gets the usual /api path. */
        fun address(value: String): String {
            val typed = value.trim().trimEnd('/')
            val uri = try { URI(if ("://" in typed) typed else "https://$typed") } catch (_: Exception) { throw IllegalArgumentException(L10n.tr(R.string.t_enter_the_indexer_s_address_such, "Enter the indexer's address, such as https://api.example.com/api.")) }
            require((uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "Enter the indexer's address, such as https://api.example.com/api."
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return "${uri.scheme.lowercase(Locale.ROOT)}://${uri.rawAuthority}${path.ifEmpty { "/api" }}"
        }

        fun validate(indexer: NewznabIndexer) {
            require(indexer.name.isNotBlank() && indexer.name.length <= 60 && indexer.name.none { it.isISOControl() }) { "Give the indexer a name." }
            require(address(indexer.url) == indexer.url) { "Enter the indexer's address, such as https://api.example.com/api." }
            require(indexer.apiKey.length <= 200 && indexer.apiKey.none { it <= ' ' }) { "The API key can't contain spaces." }
        }
    }
}

/**
 * The User-Agent names sent to indexers. Many indexers only answer clients they know, and some check the version, so
 * these name a well-known search tool and download client and are moved to those tools' current versions about once
 * a day (and on request) from the tools' own release pages.
 */
object UsenetHeaders {
    const val QUERY = "usenet.header.query"
    const val GRAB = "usenet.header.grab"
    const val CHECKED = "usenet.header.checked"
    /** Current when this build was made; refreshed from the release pages after that. */
    const val DEFAULT_QUERY = "Prowlarr/2.7.0.5723"
    const val DEFAULT_GRAB = "SABnzbd/5.1.3"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** A tool whose releases are on GitHub: the name it writes in its own User-Agent, and its repository. */
    private val TOOLS = listOf("Prowlarr" to "Prowlarr/Prowlarr", "Sonarr" to "Sonarr/Sonarr", "Radarr" to "Radarr/Radarr",
        "SABnzbd" to "sabnzbd/sabnzbd", "nzbget" to "nzbgetcom/nzbget")
    private val VERSION = Regex("[0-9]+(\\.[0-9]+){1,3}")

    fun query(get: (String) -> String) = clean(get(QUERY)).ifBlank { DEFAULT_QUERY }
    fun grab(get: (String) -> String) = clean(get(GRAB)).ifBlank { DEFAULT_GRAB }
    /** Header text goes on a request line: printable characters only. */
    fun clean(value: String) = value.trim().filter { it in ' '..'~' }.take(120)

    fun due(get: (String) -> String, now: Long = System.currentTimeMillis()) = now - (get(CHECKED).toLongOrNull() ?: 0) >= DAY_MS

    /**
     * Moves each header that names a known tool ("Prowlarr/2.3.0") to that tool's latest stable version. Headers the
     * viewer wrote differently are left alone. Returns what changed, as lines for the viewer; throws when no release
     * page could be read.
     */
    fun refresh(get: (String) -> String, put: (String, String) -> Unit, now: Long = System.currentTimeMillis(),
                latest: (String) -> String = { repo -> JSONObject(Net.raw("https://api.github.com/repos/$repo/releases/latest",
                    headers = mapOf("Accept" to "application/vnd.github+json"))).optString("tag_name") }): List<String> {
        val changes = ArrayList<String>()
        var reached = false
        var failure: Exception? = null
        for ((key, current) in listOf(QUERY to query(get), GRAB to grab(get))) {
            val product = current.substringBefore('/')
            val tool = TOOLS.firstOrNull { it.first.equals(product, ignoreCase = true) } ?: continue
            val version = try { latest(tool.second).trim().removePrefix("v") } catch (error: Exception) { failure = error; continue }
            reached = true
            if (!VERSION.matches(version)) continue
            val updated = "${tool.first}/$version"
            if (updated != current) { put(key, updated); changes += updated }
        }
        if (!reached) failure?.let { throw it }
        put(CHECKED, now.toString())
        return changes
    }
}
