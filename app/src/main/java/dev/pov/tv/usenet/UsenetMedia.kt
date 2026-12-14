package dev.pov.tv.usenet

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.util.Locale

/**
 * Finds the video in an NZB and opens it for streaming: a plain video file as it is, or a video stored (not
 * compressed) in a set of RAR volumes read straight through the volumes. Anything else is refused with the reason.
 */
object UsenetMedia {
    class Opened(val source: ByteSource, val name: String, /** How it is stored, for the log and the on-screen note. */ val kind: String,
                 /** Where the video's seek index starts (MKV Cues, or the tail it is read from); -1 unknown. */ val indexStart: Long = -1)

    private val VIDEO = setOf("mkv", "mp4", "avi", "m2ts", "ts", "wmv", "mov", "mpg", "mpeg", "m4v", "webm")
    private val QUOTED = Regex("\"([^\"]{3,240})\"")
    private val LOOSE = Regex("(?i)([\\w.\\-\\[\\]() ]{1,200}\\.(?:mkv|mp4|avi|m2ts|ts|wmv|mov|mpg|mpeg|m4v|webm|rar|r\\d{2,3}|s\\d{2}|7z|\\d{3}|par2|nfo|sfv|srt))(?![\\w.])")
    /** Plain split parts: "name.mkv.001", "name.7z.002". */
    private val SPLIT = Regex("(?i)^(.*)\\.(\\d{3})$")
    private val PART = Regex("(?i)^(.*)\\.part(\\d{1,4})\\.rar$")
    private val OLD_PART = Regex("(?i)^(.*)\\.([rs])(\\d{2,3})$")

    /** The file name a subject line carries ("name.ext" yEnc (1/70)), if it has one. */
    internal fun subjectName(subject: String): String? =
        (QUOTED.find(subject)?.groupValues?.get(1) ?: LOOSE.find(subject)?.groupValues?.get(1))?.trim()?.takeIf { '.' in it }

    /** A RAR volume's set name and its place in the set (first volume 0), or null when the name isn't a RAR volume's. */
    internal fun rarOrder(name: String): Pair<String, Int>? {
        PART.find(name)?.let { return it.groupValues[1].lowercase(Locale.ROOT) to (it.groupValues[2].toInt() - 1).coerceAtLeast(0) }
        OLD_PART.find(name)?.let {
            val number = it.groupValues[3].toInt()
            return it.groupValues[1].lowercase(Locale.ROOT) to (if (it.groupValues[2].lowercase(Locale.ROOT) == "r") 1 else 101) + number
        }
        return if (name.endsWith(".rar", ignoreCase = true)) name.dropLast(4).lowercase(Locale.ROOT) to 0 else null
    }

    private fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO

    /** A split part's base name and number ("film.mkv.002" → "film.mkv", 2), or null. */
    internal fun splitOrder(name: String): Pair<String, Int>? = SPLIT.find(name)?.let { it.groupValues[1] to it.groupValues[2].toInt() }

    private val SEVEN_ZIP = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    internal fun isSevenZip(head: ByteArray) = head.size >= 6 && (0 until 6).all { head[it] == SEVEN_ZIP[it] }

    /** Whether a file starts like a video the player can read: Matroska/WebM, MP4/MOV, AVI, MPEG-TS (also M2TS), MPEG-PS, FLV. */
    internal fun looksLikeVideo(head: ByteArray): Boolean {
        fun at(index: Int, vararg bytes: Int) = head.size >= index + bytes.size && bytes.indices.all { head[index + it] == bytes[it].toByte() }
        // MPEG-TS (188-byte packets) / M2TS (192): one sync byte alone matches 1 in 256 random heads, so when the head is
        // long enough the next packet's sync byte must be there too.
        fun ts(index: Int, next: Int) = at(index, 0x47) && (head.size <= next || head[next] == 0x47.toByte())
        return at(0, 0x1A, 0x45, 0xDF, 0xA3) || at(4, 'f'.code, 't'.code, 'y'.code, 'p'.code) || at(4, 'm'.code, 'o'.code, 'o'.code, 'v'.code) ||
            at(4, 'm'.code, 'd'.code, 'a'.code, 't'.code) || at(4, 'f'.code, 'r'.code, 'e'.code, 'e'.code) || at(4, 'w'.code, 'i'.code, 'd'.code, 'e'.code) ||
            at(0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) || ts(0, 188) || ts(4, 196) || at(0, 0x00, 0x00, 0x01, 0xBA) || at(0, 'F'.code, 'L'.code, 'V'.code)
    }

    /** 7z sets are opened before this is reached, so anything here is neither a video nor an archive the app plays. */
    @Suppress("UNUSED_PARAMETER")
    private fun refuseArchive(head: ByteArray, name: String): Nothing = throw UnsupportedSetException(
        "This release isn't a video file the app can read${if (name.isNotBlank()) " (${name.take(50)})" else ""}. Choose another link.")

    /**
     * [episode]: a season pack's episode to play. Files named for it are opened as a release of their own (a loose video,
     * its own RAR or split set); otherwise the archive's entry named for it. Never the biggest file of a pack.
     */
    fun open(pool: ArticleSource, nzb: Nzb, cache: java.io.File? = null, log: (String) -> Unit = {}, episode: Pair<Int, Int>? = null): Opened {
        val made = java.util.Collections.synchronizedList(ArrayList<UsenetStream>())
        val subjects = nzb.files.map { subjectName(it.subject) }
        // A season pack whose names are hidden: without them the wrong episode could play, so PAR2 is read first.
        val early = if (episode != null && subjects.size >= 2 && subjects.any(Par2Names::scrambled) &&
            subjects.none { name -> name?.let { dev.pov.tv.data.SeasonPacks.isEpisode(it, episode.first, episode.second) } == true }) {
            log("season pack with hidden file names; reading the real ones from the release's PAR2 index")
            try { Par2Names.recover(pool, nzb.files, log) } catch (error: java.io.IOException) { if (isCancellation(error)) throw error; null }
        } else null
        openingCache = cache; openingPassword = nzb.password
        val opened = try { openNamed(pool, nzb, cache, log, episode, early, made) } catch (error: java.io.IOException) {
            // Scrambled names (some posters hide every file name): the release's PAR2 index still has the real ones.
            if (early != null || !Par2Names.worth(error, subjects)) throw error
            log("opening failed (${error.message}); trying the real file names from the release's PAR2 index")
            val real = try { Par2Names.recover(pool, nzb.files, log) } catch (other: java.io.IOException) { if (isCancellation(other)) throw other; null }
            if (real == null) throw error
            synchronized(made) { made.forEach { it.close() }; made.clear() }
            openNamed(pool, nzb, cache, log, episode, real, made)
        }
        // Opening is done: from now on the video's reads may fill articles lost on every provider.
        if (HoleFilling.enabled && "temporary cache" !in opened.kind) {
            val policy = HolePolicy(log = log)
            synchronized(made) { made.forEach { it.holes = policy } }
        }
        return opened
    }

    /** [known]: file names to use instead of the subjects' (from PAR2), one per NZB file; null entries keep the subject's. */
    private fun openNamed(pool: ArticleSource, nzb: Nzb, cache: java.io.File?, log: (String) -> Unit, episode: Pair<Int, Int>?,
                          known: List<String?>?, made: MutableList<UsenetStream>): Opened {
        val files = nzb.files
        if (files.isEmpty()) throw UnsupportedSetException(L10n.tr(R.string.t_the_article_list_is_empty, "The article list is empty."))
        fun stream(file: NzbFile, pin: Boolean) = UsenetStream(pool, file.segments, pinEnds = pin, log = log).also { made += it }
        val names = files.indices.map { known?.getOrNull(it) ?: subjectName(files[it].subject) }
        if (episode != null) {
            val (season, number) = episode
            val mine = files.indices.filter { names[it]?.let { name -> dev.pov.tv.data.SeasonPacks.isEpisode(name, season, number) } == true }
            if (mine.isNotEmpty()) {
                log("season pack: S${season}E$number is ${mine.size} of ${files.size} files")
                return openNamed(pool, Nzb(mine.map { files[it] }, nzb.password), cache, log, null, known?.let { names -> mine.map { names.getOrNull(it) } }, made)
            }
            // Not in the file names (one archive holding the season, or scrambled subjects): the entry inside is chosen
            // by name below. A pack of several videos with no names can't be played at the right episode.
            val videos = files.indices.count { names[it]?.let(::isVideo) == true }
            if (videos > 1) throw UnsupportedSetException(L10n.tr(R.string.t_season_pack_episode_not_found, "This season pack doesn't name episode %1\$s, so it can't be played. Choose another link.", "S%02dE%02d".format(season, number)))
            wantedEntry = { name -> dev.pov.tv.data.SeasonPacks.isEpisode(name, season, number) }
        } else wantedEntry = null
        // What the NZB holds, biggest first: enough to tell from the log why a link didn't play.
        log("NZB: ${files.size} files · " + files.indices.sortedByDescending { files[it].statedBytes }.take(8).joinToString(" | ") { index ->
            "${names[index] ?: files[index].subject.take(60)} (${files[index].statedBytes / 1_000_000} MB, ${files[index].segments.size} articles)" })

        // Volumes named in the subjects: the biggest RAR set, in volume order.
        val named = files.indices.mapNotNull { index -> names[index]?.let(::rarOrder)?.let { Triple(it.first, it.second, files[index]) } }
            .groupBy { it.first }.values.maxByOrNull { set -> set.sumOf { it.third.statedBytes } }?.sortedBy { it.second }?.map { it.third }
        // Plain split parts ("film.mkv.001", "film.7z.001"): the biggest such set, in part order.
        val splits = files.indices.mapNotNull { index -> names[index]?.let(::splitOrder)?.let { Triple(it.first.lowercase(Locale.ROOT), it.second, files[index]) } }
            .groupBy { it.first }.maxByOrNull { (_, set) -> set.sumOf { it.third.statedBytes } }
        val video = files.indices.filter { names[it]?.let { name -> isVideo(name) || name.endsWith(".7z", true) } == true }
            .maxByOrNull { files[it].statedBytes }?.let { files[it] }
        val sizes = listOf(named?.sumOf { it.statedBytes } ?: 0L, splits?.value?.sumOf { it.third.statedBytes } ?: 0L, video?.statedBytes ?: 0L)
        when (sizes.indices.maxByOrNull { sizes[it] }?.takeIf { sizes[it] > 0 }) {
            0 -> return openSet(named!!, ::stream, log, trusted = true)
            1 -> {
                val ordered = splits!!.value.sortedBy { it.second }
                if (ordered.withIndex().any { (index, part) -> part.second != index + 1 })
                    throw UnsupportedSetException(L10n.tr(R.string.t_the_split_set_has_missing_or, "The split set has missing or duplicate parts."))
                return openSplit(splits.key, ordered.map { it.third }, ::stream, log, cache, nzb.password)
            }
            2 -> return openPlain(video!!, ::stream, log, cache, nzb.password)
        }

        // No usable names (some services scramble subjects): the biggest file decides.
        val biggest = files.maxByOrNull { it.statedBytes }!!
        val first = stream(biggest, true)
        first.prepare()
        val start = head(first)
        if (isSevenZip(start)) return sevenZip(first, cache, nzb.password, log)
        if (!Rar.isRar(start)) {
            log("plain file: ${first.name} · starts ${hex(start)}")
            if (!looksLikeVideo(start)) { first.close(); refuseArchive(start, first.name) }
            return warmIndex(Opened(first, first.name, "single file"), log)
        }
        // A RAR volume: take the listed order from it on, and check it really is where the set starts.
        val listed = files.subList(files.indexOf(biggest), files.size)
        return try { openSet(listed, ::stream, log, trusted = false, ready = first) } catch (_: OutOfOrderException) {
            log("volumes are not listed in order; reading every part's name")
            val streams = files.map { stream(it, false) }
            streams.forEach { it.begin() }
            val ordered = files.indices.mapNotNull { index ->
                val name = try { streams[index].prepare(); streams[index].name } catch (_: java.io.IOException) { "" }
                rarOrder(name)?.let { Triple(it.first, it.second, files[index]) }
            }
            streams.forEach { it.close() }
            val set = ordered.groupBy { it.first }.values.maxByOrNull { group -> group.sumOf { it.third.statedBytes } }?.sortedBy { it.second }?.map { it.third }
                ?: throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_can_t, "The set's parts can't be put in order."))
            openSet(set, ::stream, log, trusted = true)
        }
    }

    private fun sevenZip(source: ByteSource, cache: java.io.File?, password: String?, log: (String) -> Unit): Opened {
        return SevenZipMedia.open(source, cache, password, log, wantedEntry)
    }

    /** While a release opens: where a 7z inside a RAR set may decode to, and the NZB's password ([NestedArchive]). */
    @Volatile private var openingCache: java.io.File? = null
    @Volatile private var openingPassword: String? = null

    /** While a season pack opens: the archive entry to play (named for the episode); null plays the biggest video. */
    @Volatile private var wantedEntry: ((String) -> Boolean)? = null

    private class OutOfOrderException : java.io.IOException(L10n.tr(R.string.t_the_set_s_parts_are_out, "The set's parts are out of order."))

    private const val HEAD_PEEK = 64 * 1024
    /** A file this big without a video extension may still be the video (its first bytes decide). */
    private const val UNNAMED_VIDEO_MIN = 50L * 1024 * 1024
    /** From the Cues' start: two articles' worth. A bigger index (a remux) continues with the player's own read-ahead. */
    private const val CUES_BYTES = 2L * 1024 * 1024
    /** Whether the video starts from its beginning, so [warmStart] fetches the opening; false for a resume. Set by the player. */
    @Volatile var fetchOpening = true
    /** The link's seek index is saved from its last play ([IndexCache]): opening needn't fetch it. Set by the data source. */
    @Volatile var indexSaved = false

    /**
     * The opening fetched beside the seek index ([warmStart]): about 3 s of a 20 Mbit/s film, what the player waits for
     * before the first start (ReadAheadPreferences.USENET_FIRST_START_MS). Kept small so it never delays the index.
     */
    private const val START_BYTES = 8L * 1024 * 1024
    /** An MKV whose SeekHead doesn't list its Cues: they are nearly always at the very end. */
    private const val MKV_TAIL_BYTES = 2L * 1024 * 1024
    /** From each other MKV section the SeekHead lists (tags, chapters, attachments): about one article. */
    private const val SECTION_BYTES = 1L * 1024 * 1024

    /**
     * Starts the video's seek index downloading before the player asks for it: for an MKV exactly where its SeekHead
     * says (a couple of articles), otherwise the file's last [VIDEO_TAIL_BYTES]. Reads only the first article, which
     * opening already fetched, so it adds no wait.
     */
    internal fun warmIndex(opened: Opened, log: (String) -> Unit): Opened {
        val source = opened.source
        val size = source.size
        if (size <= 0) return opened
        val head = ByteArray(HEAD_PEEK)
        val count = try { source.read(0, head, 0, minOf(HEAD_PEEK.toLong(), size).toInt()) } catch (_: java.io.IOException) { return opened }
        var indexStart = -1L
        if (MkvIndex.isMkv(head, count)) {
            // Every section the MKV lists, in the log (to tell what a seek's reads are), and the start of each one past
            // the opening fetched now: some players re-read tags/chapters/attachments on every seek.
            val sections = MkvIndex.sections(head, count, size)
            if (sections.isNotEmpty()) log("MKV sections: " + sections.joinToString(" · ") { (id, at) ->
                "${MkvIndex.sectionName(id)} ${"%.1f".format(Locale.ROOT, at * 100.0 / size)}%" })
            sections.filter { (id, at) -> at > HEAD_PEEK && MkvIndex.sectionName(id) !in setOf("Cues", "Cluster", "Info", "Tracks", "SeekHead") }
                .forEach { (_, at) -> source.prefetch(at, minOf(SECTION_BYTES, size - at), urgent = false) }
            val cues = MkvIndex.cuesPosition(head, count, size)
            if (cues != null) {
                if (!indexSaved) source.prefetch(cues, minOf(CUES_BYTES, size - cues))
                log("MKV seek index at byte $cues (${"%.1f".format(Locale.ROOT, cues * 100.0 / size)}%); " + if (indexSaved) "saved from the last play" else "fetching it now")
                indexStart = cues
            } else {
                log("MKV seek index isn't listed at the start; fetching the file's last ${MKV_TAIL_BYTES / 1_048_576} MB")
                source.prefetch(size - minOf(size, MKV_TAIL_BYTES), minOf(size, MKV_TAIL_BYTES))
                indexStart = IndexCache.LEARN
            }
        } else {
            source.prefetch(size - minOf(size, VIDEO_TAIL_BYTES), minOf(size, VIDEO_TAIL_BYTES))
            // An MP4's moov or a TS's last timestamps: where the player starts reading them is learnt (IndexCache).
            indexStart = IndexCache.LEARN
        }
        warmStart(source, size, log)
        // Where the index starts, for IndexCache (kept between plays).
        return Opened(opened.source, opened.name, opened.kind, indexStart)
    }

    /**
     * The video's opening, asked for right behind its seek index instead of after it: the player reads the index first,
     * then the opening, and until now only started on the opening once the index had arrived (12 s of a 22 GB film's
     * start on a 13 Mbit/s line, while the connections had sat idle). Queued after the index, which stays first.
     */
    private fun warmStart(source: ByteSource, size: Long, log: (String) -> Unit) {
        // A resume plays from further in: the opening would only take the line from where it starts (Continue
        // watching at 20:38 took 23 s instead of 13 s, 2026-11-28).
        if (!fetchOpening) { log("resuming: the video's opening isn't fetched"); return }
        val bytes = minOf(START_BYTES, size)
        if (bytes <= HEAD_PEEK) return
        source.prefetch(0, bytes, urgent = false)
        log("fetching the video's first ${bytes / 1_048_576} MB beside it")
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun head(source: ByteSource): ByteArray {
        val out = ByteArray(16)
        val count = source.read(0, out, 0, 16)
        return if (count == 16) out else out.copyOf(maxOf(count, 0))
    }

    private fun openPlain(file: NzbFile, stream: (NzbFile, Boolean) -> UsenetStream, log: (String) -> Unit, cache: java.io.File?, password: String?): Opened {
        val opened = stream(file, true)
        // The first article alone: asked together with the next three, they shared the line and the first one, which
        // everything waits on, took 4 s on a 13 Mbit/s line (2026-11-28). The seek index (an MKV's Cues, an MP4's moov)
        // and the opening follow as soon as it says where they are ([warmIndex]), ahead of the player.
        opened.prepare()
        val start = head(opened)
        if (isSevenZip(start)) return sevenZip(opened, cache, password, log)
        if (Rar.isRar(start)) { opened.close(); return openSet(listOf(file), stream, log, trusted = true) }
        log("plain file: ${opened.name} · starts ${hex(start)}")
        if (!looksLikeVideo(start)) { opened.close(); refuseArchive(start, opened.name) }
        return warmIndex(Opened(opened, opened.name, "single file"), log)
    }

    /**
     * Plain split parts form one seekable source, used directly for video or passed to the 7z decoder.
     */
    private fun openSplit(base: String, parts: List<NzbFile>, stream: (NzbFile, Boolean) -> UsenetStream, log: (String) -> Unit, cache: java.io.File?, password: String?): Opened {
        val streams = parts.mapIndexed { index, part -> stream(part, index == 0 || index == parts.lastIndex) }
        try {
            val first = streams[0]
            // Ask for everything opening needs at once, instead of one after another: the first part's first article,
            // the first article of every part not the same size as the first (usually just the last part), and the
            // last part's final articles, where a 7z archive keeps its directory. One round trip instead of three.
            // Parts with the same article count are the same size: one of each size is asked (usually the first,
            // the second when the first is a different size, and the last); the rest take its size without a fetch.
            val leaders = HashMap<Int, Int>()
            val leader = IntArray(streams.size) { index ->
                if (index == streams.lastIndex) index else leaders.getOrPut(parts[index].segments.size) { index } }
            streams.forEachIndexed { index, part -> if (leader[index] == index) part.begin() }
            streams.last().beginTail(2)
            // No extra opening articles beside these: they slowed the first one down ([openPlain]); [warmIndex] asks.
            first.prepare()
            streams.forEachIndexed { index, part -> if (leader[index] == index) part.prepare() }
            streams.forEachIndexed { index, part -> if (leader[index] != index) part.assumeLike(streams[leader[index]]) }
            streams.forEach { it.prepare() }
            val set = VolumeSet(streams.sumOf { it.size }, streams.map { VolumeSet.Piece(it, 0, it.size) })
            val start = head(set)
            log("split set: $base · ${parts.size} parts · ${set.size} bytes · starts ${hex(start)}")
            if (isSevenZip(start)) return sevenZip(set, cache, password, log).let { Opened(it.source, it.name, "${it.kind} · ${parts.size} parts", it.indexStart) }
            if (Rar.isRar(start) || !looksLikeVideo(start)) refuseArchive(start, base)
            return warmIndex(Opened(set, base, "split · ${parts.size} parts"), log)
        } catch (error: Exception) {
            streams.forEach { it.close() }
            throw error
        }
    }

    /** [volumes] in order. When the order is only the NZB's listing ([trusted] false), the first two volumes must prove it. */
    private fun openSet(volumes: List<NzbFile>, stream: (NzbFile, Boolean) -> UsenetStream, log: (String) -> Unit, trusted: Boolean,
                        ready: UsenetStream? = null): Opened {
        val first = ready ?: stream(volumes[0], true)
        val opened = ArrayList<UsenetStream>().apply { add(first) }
        // Ask for the second and last volumes' first articles together with the first one's, instead of one after
        // another: the second proves the order, and the last (shorter) one must know its own size before the seek
        // index in it (an MKV's Cues are at the end) can be fetched ahead of the player.
        val early = HashMap<Int, UsenetStream>()
        if (volumes.size >= 2) early[1] = stream(volumes[1], false).also { opened += it; it.begin() }
        if (volumes.size >= 3) early[volumes.lastIndex] = stream(volumes[volumes.lastIndex], true).also { opened += it; it.begin() }
        try {
            first.prepare()
            // Headers only: a header far inside the volume (the next stored file's) was read as a seek with read-ahead.
            val entries = PeekReads.headersOnly { Rar.entries(first) }
            // Every name in full: a set refused for its contents can then be understood from the log.
            log("RAR first volume holds: " + entries.joinToString(" | ") { "${it.name} (${it.unpackedSize} bytes${if (it.stored) "" else ", compressed"})" })
            // RAR volumes or a 7z inside the set instead of a video: the archive inside is opened through it.
            if (NestedArchive.needsLayout(entries, volumes.size)) {
                log("checking the set for a feature or nested archive")
                val ready = HashMap(early).apply { put(0, first) }
                // Scrambled subjects may list unrelated files after the volumes. Retry by article name.
                return try {
                    NestedArchive.open(volumes, ready, stream, log, wantedEntry, openingCache, openingPassword)
                } catch (error: UnsupportedSetException) {
                    if (!trusted) throw OutOfOrderException()
                    throw error
                }
            }
            val wanted = wantedEntry
            val entry = if (wanted != null) ArchiveVideo.best(entries.filter { isVideo(it.name) && wanted(it.name) }, { it.name }, { it.unpackedSize })
                ?: throw UnsupportedSetException(L10n.tr(R.string.t_season_pack_entry_not_found, "This season pack's archive doesn't start with the episode, so it can't be played. Choose another link."))
            else ArchiveVideo.best(entries.filter { isVideo(it.name) }, { it.name }, { it.unpackedSize }) ?: entries.maxByOrNull { it.unpackedSize }
                ?: throw UnsupportedSetException(L10n.tr(R.string.t_the_set_holds_no_file, "The set holds no file."))
            if (entry.splitBefore) { if (!trusted) throw OutOfOrderException(); throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_first_part_is, "The set's first part is missing.")) }
            if (entry.encrypted) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_password_protected, "This set is password-protected."))
            if (!entry.stored) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
            // The biggest file without a video extension (renamed or obfuscated inside the set) is still played when its
            // first bytes are a video's; that is checked below, once its pieces are known.
            val named = isVideo(entry.name)
            if (!named && entry.unpackedSize < UNNAMED_VIDEO_MIN) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_holds_no_video_x, "The set holds no video (%1\$s).", entry.name.takeLast(60)))
            val pieces = ArrayList<VolumeSet.Piece>()
            pieces += VolumeSet.Piece(first, entry.dataOffset, minOf(entry.packedSize, entry.unpackedSize))
            var left = entry.unpackedSize - pieces[0].length
            if (left > 0) {
                if (!entry.splitAfter || volumes.size < 2) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete, "The set is incomplete."))
                val second = early[1] ?: stream(volumes[1], false).also { opened += it }
                second.prepare()
                val next = Rar.entries(second, limit = 1).firstOrNull()
                if (next == null || !next.splitBefore || next.name != entry.name) { if (!trusted) throw OutOfOrderException(); throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_don_t, "The set's parts don't follow one another.")) }
                if (!trusted && rarOrder(second.name)?.second?.let { it != 1 } == true) throw OutOfOrderException()
                if (!next.stored) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
                // A part whose header says it holds no bytes is broken, not compressed.
                if (next.packedSize <= 0) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_are_damaged, "The set's parts are damaged."))
                var index = 1
                while (left > 0) {
                    if (index >= volumes.size) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete_x_parts, "The set is incomplete: %1\$s parts listed, more are needed.", volumes.size))
                    val length = minOf(next.packedSize, left)
                    val lastPiece = left <= next.packedSize
                    val volume = if (index == 1) second else early[index] ?: stream(volumes[index], lastPiece).also { opened += it }
                    // Middle volumes are all alike: knowing one, the rest can be read from anywhere without fetching
                    // their first article. The last (shorter) one, or any that looks different, learns its own size.
                    if (index > 1 && !lastPiece && volumes[index].segments.size == volumes[1].segments.size) volume.assumeLike(second)
                    pieces += VolumeSet.Piece(volume, next.dataOffset, length)
                    left -= length; index++
                }
            }
            // Volumes asked for early but not part of the video (a set listing extra parts) are let go.
            val used = pieces.mapTo(HashSet()) { it.volume }
            early.values.filter { it !in used }.forEach { it.close(); opened -= it }
            // The last piece's volume learns its size beside the opening, not before it: its first article was asked
            // for at the start, but waiting on it held the opening up (1.6 s on a 90-part set). The seek index's
            // prefetch below is queued in it until the size is known; the pieces' lengths come from the RAR headers.
            if (pieces.size > 1) pieces.last().volume.prepareInBackground()
            log("RAR set: ${entry.name} · ${entry.unpackedSize} bytes in ${pieces.size} of ${volumes.size} parts")
            val set = VolumeSet(entry.unpackedSize, pieces)
            if (!named) {
                val start = head(set)
                log("the set's file has no video extension; it starts ${hex(start)}")
                // One unnamed archive inside the set: a 7z, or a single RAR volume.
                if (isSevenZip(start)) return SevenZipMedia.open(set, openingCache, openingPassword, log, wantedEntry)
                    .let { Opened(it.source, it.name, "7z in RAR · ${it.kind}", it.indexStart) }
                if (Rar.isRar(start)) return NestedArchive.openRar(listOf(NestedArchive.Stored(entry.name, entry.unpackedSize, pieces, true, false)), log, wantedEntry)
                if (!looksLikeVideo(start)) throw UnsupportedSetException(
                    if (Rar.isRar(start) || isSevenZip(start)) L10n.tr(R.string.t_the_set_holds_another_archive, "This set holds another archive inside (%1\$s), which can't be streamed.", entry.name.takeLast(60))
                    else L10n.tr(R.string.t_the_set_holds_no_video_x, "The set holds no video (%1\$s).", entry.name.takeLast(60)))
            }
            return warmIndex(Opened(set, entry.name, if (pieces.size == 1) "RAR" else "RAR · ${pieces.size} parts"), log)
        } catch (error: Exception) {
            opened.forEach { it.close() }
            throw error
        }
    }
}
