package dev.pov.tv.usenet

import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Real file names for releases posted with scrambled ones. When every subject (and often the yEnc name too) is a random
 * string, a RAR set can't be put in order and the video can't be told from the rest. The release's PAR2 index still
 * lists each file's real name, its exact size and the MD5 of its first 16 KiB, so files are matched by what they hold,
 * never by their place in the NZB. Runs only after a normal opening failed, and costs one article per file (eight
 * at a time) plus the small index file. Names only: nothing is repaired.
 */
object Par2Names {
    internal class FileDescription(val name: String, val size: Long, val hash16k: ByteArray)

    private val MAGIC = "PAR2\u0000PKT".toByteArray(Charsets.ISO_8859_1)
    private val FILE_DESC = "PAR 2.0\u0000FileDesc".toByteArray(Charsets.ISO_8859_1)
    internal const val HASH_BYTES = 16 * 1024
    private const val INDEX_MAX_BYTES = 32L * 1024 * 1024
    private const val MAX_FILES = 1000
    private const val READ_AT_ONCE = 8

    private val KNOWN = setOf("mkv", "mp4", "avi", "m2ts", "ts", "wmv", "mov", "mpg", "mpeg", "m4v", "webm", "rar", "7z", "par2",
        "nfo", "sfv", "srt", "sub", "idx", "ass", "ssa", "jpg", "png", "txt", "srr", "nzb", "zip")

    /** Whether a name says nothing usable: none at all, a random or unknown extension, or "hash.001" with no real name. */
    internal fun scrambled(name: String?): Boolean {
        if (name.isNullOrBlank()) return true
        val lower = name.lowercase(Locale.ROOT)
        UsenetMedia.splitOrder(lower)?.let { (base, _) -> return '.' !in base || base.substringAfterLast('.') !in KNOWN }
        if (UsenetMedia.rarOrder(lower) != null) return false
        val extension = lower.substringAfterLast('.', "")
        return extension.isEmpty() || extension !in KNOWN
    }

    /** Worth reading PAR2 after [error]: the set couldn't be made sense of (not a missing, slow or refused article) and names are hidden. */
    internal fun worth(error: Throwable, names: List<String?>): Boolean {
        if (isCancellation(error) || error is MissingArticleException || error is ReleaseIncompleteException ||
            error is NntpRefusedException || error is SlowArticleException) return false
        if (error.message?.contains("password", ignoreCase = true) == true || error.message?.contains("compressed", ignoreCase = true) == true) return false
        return names.size in 2..MAX_FILES && names.any(::scrambled)
    }

    /** The file descriptions in a PAR2 file. Packets whose own MD5 doesn't match are skipped: a damaged index loses only those. */
    internal fun parse(bytes: ByteArray): List<FileDescription> {
        val out = ArrayList<FileDescription>()
        val seen = HashSet<String>()
        val md5 = MessageDigest.getInstance("MD5")
        var at = 0
        while (at + 64 <= bytes.size) {
            if (!matches(bytes, at, MAGIC)) { at = indexOf(bytes, MAGIC, at + 1).takeIf { it >= 0 } ?: break; continue }
            val length = long(bytes, at + 8)
            if (length < 64 || length % 4 != 0L || length > bytes.size - at) { at += MAGIC.size; continue }
            val end = at + length.toInt()
            md5.reset(); md5.update(bytes, at + 32, end - at - 32)
            if (!md5.digest().contentEquals(bytes.copyOfRange(at + 16, at + 32))) { at += MAGIC.size; continue }
            val body = at + 64
            if (matches(bytes, at + 48, FILE_DESC) && end - body > 56) {
                val id = bytes.copyOfRange(body, body + 16).joinToString("") { "%02x".format(it) }
                if (seen.add(id)) {
                    val raw = String(bytes, body + 56, end - body - 56, Charsets.UTF_8).trimEnd('\u0000')
                    val name = raw.replace('\\', '/').substringAfterLast('/')
                    if (name.isNotBlank() && name != "." && name != "..")
                        out += FileDescription(name, long(bytes, body + 48), bytes.copyOfRange(body + 32, body + 48))
                }
            }
            at = end
        }
        return out
    }

    /**
     * For each file, its real name when its first 16 KiB and exact size match exactly one PAR2 entry; null keeps the
     * name it had. [heads]: each file's first bytes (null when they couldn't be read), [sizes]: exact sizes (-1 unknown).
     */
    internal fun match(descriptions: List<FileDescription>, heads: List<ByteArray?>, sizes: List<Long>): List<String?> {
        val md5 = MessageDigest.getInstance("MD5")
        val byHash = descriptions.groupBy { it.hash16k.joinToString("") { b -> "%02x".format(b) } }
        return heads.indices.map { index ->
            val head = heads[index] ?: return@map null
            val hash = md5.digest(head).joinToString("") { "%02x".format(it) }
            byHash[hash]?.singleOrNull()?.takeIf { it.size == sizes[index] && sizes[index] >= 0 }?.name
        }
    }

    /**
     * Reads the first article of every file, then the PAR2 index, and returns the real names (one per file, null where
     * none was found), or null when nothing could be renamed.
     */
    fun recover(pool: ArticleSource, files: List<NzbFile>, log: (String) -> Unit): List<String?>? {
        if (files.size !in 2..MAX_FILES) return null
        val streams = files.map { UsenetStream(pool, it.segments, pinEnds = false, log = {}) }
        val workers = Executors.newFixedThreadPool(READ_AT_ONCE)
        try {
            val heads: List<ByteArray?> = streams.map { stream -> workers.submit(Callable { stream.head(HASH_BYTES) }) }.map { task ->
                try { task.get() } catch (error: ExecutionException) {
                    val cause = error.cause
                    if (cause != null && isCancellation(cause)) throw (cause as? java.io.IOException ?: java.io.InterruptedIOException("cancelled"))
                    null
                }
            }
            val sizes = streams.map { if (it.prepared) it.size else -1L }
            val subjectNames = files.map { UsenetMedia.subjectName(it.subject) }
            // The index is the smallest PAR2 file; recovery volumes repeat its descriptions, so a couple more are tried.
            val indexes = files.indices.filter { index ->
                heads[index]?.let { matches(it, 0, MAGIC) } == true || subjectNames[index]?.endsWith(".par2", ignoreCase = true) == true
            }.filter { sizes[it] in 1..INDEX_MAX_BYTES }.sortedBy { sizes[it] }.take(3)
            if (indexes.isEmpty()) { log("PAR2: no PAR2 file in this release"); return null }
            var descriptions = emptyList<FileDescription>()
            for (index in indexes) {
                descriptions = try { parse(readAll(streams[index])) } catch (error: java.io.IOException) {
                    if (isCancellation(error)) throw error; emptyList() }
                if (descriptions.isNotEmpty()) break
            }
            if (descriptions.isEmpty()) { log("PAR2: the index lists no files"); return null }
            val names = match(descriptions, heads.mapIndexed { index, head -> head.takeUnless { index in indexes } }, sizes)
            val renamed = names.indices.count { names[it] != null && names[it] != subjectNames[it] }
            log("PAR2: ${descriptions.size} files listed, $renamed of ${files.size} renamed" +
                names.withIndex().filter { it.value != null }.take(4).joinToString("") { " · ${it.value}" })
            return names.takeIf { renamed > 0 }
        } finally {
            workers.shutdownNow()
            streams.forEach { runCatching { it.close() } }
        }
    }

    private fun readAll(stream: UsenetStream): ByteArray {
        stream.prepare()
        val out = ByteArray(stream.size.toInt())
        var at = 0
        while (at < out.size) {
            val count = stream.read(at.toLong(), out, at, out.size - at)
            if (count < 0) throw java.io.EOFException("PAR2 file ended early")
            at += count
        }
        return out
    }

    private fun matches(bytes: ByteArray, at: Int, pattern: ByteArray) =
        at >= 0 && at + pattern.size <= bytes.size && pattern.indices.all { bytes[at + it] == pattern[it] }

    private fun indexOf(bytes: ByteArray, pattern: ByteArray, from: Int): Int {
        for (at in from..bytes.size - pattern.size) if (matches(bytes, at, pattern)) return at
        return -1
    }

    private fun long(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
        return value
    }
}
