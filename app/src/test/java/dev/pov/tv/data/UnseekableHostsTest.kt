package dev.pov.tv.data

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnseekableHostsTest {
    private val folder = java.nio.file.Files.createTempDirectory("pov-unseekable").toFile()

    @After fun clean() { UnseekableHosts.file = null; UnseekableHosts.reset(); folder.deleteRecursively() }

    @Test fun `known hosts match, others and non-web links don't`() {
        UnseekableHosts.file = null; UnseekableHosts.reset()
        assertTrue(UnseekableHosts.matches("https://video-downloads.googleusercontent.com/ADGPM2abc"))
        assertFalse(UnseekableHosts.matches("https://pixeldrain.dev/api/file/JR5JoaX2"))
        assertFalse(UnseekableHosts.matches("https://notgoogleusercontent.com/x"))
        assertFalse(UnseekableHosts.matches("nzb://whatever"))
        assertFalse(UnseekableHosts.matches(""))
    }

    @Test fun `learned hosts are kept on disk and forgotten after a month`() {
        val file = java.io.File(folder, "unseekable-hosts.txt")
        UnseekableHosts.file = file; UnseekableHosts.reset()
        val now = 1_800_000_000_000L
        assertFalse(UnseekableHosts.matches("https://slow.example/a.mkv", now))
        UnseekableHosts.learn("https://Slow.Example/b.mkv?token=1", now)
        assertTrue(UnseekableHosts.matches("https://slow.example/a.mkv", now))
        UnseekableHosts.reset()
        assertTrue("read back from the file", UnseekableHosts.matches("http://slow.example/c", now + 1000))
        assertFalse(UnseekableHosts.matches("https://slow.example/a.mkv", now + UnseekableHosts.KEEP_MS + 1))
        assertFalse(UnseekableHosts.matches("https://other.example/a.mkv", now))
    }
}
