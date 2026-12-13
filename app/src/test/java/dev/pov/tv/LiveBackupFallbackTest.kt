package dev.pov.tv

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveBackupFallbackTest {
    private val broken = BackupLink("http://fixture.invalid/dead.m3u8", name = "Local Live Backup · 1")
    private val working = BackupLink("http://fixture.invalid/good.m3u8",
        headers = mapOf("User-Agent" to "Nabrio"), name = "Local Live Backup · 2", sizeBytes = 42L)
    private val third = BackupLink("http://fixture.invalid/third.m3u8")

    @Test fun `dead first live link falls back to the working spare`() {
        // The fixture behind PR #14: link 1 answers 503, link 2 is a working copy.
        assertEquals(working, PlaybackFallback.nextBackup(listOf(working, third), broken.url, setOf(broken.url)))
    }

    @Test fun `the playing link itself is never picked again`() {
        assertEquals(third, PlaybackFallback.nextBackup(listOf(broken, third), broken.url, emptySet()))
        assertNull(PlaybackFallback.nextBackup(listOf(broken), broken.url, emptySet()))
    }

    @Test fun `links already found dead this session are skipped`() {
        assertEquals(third, PlaybackFallback.nextBackup(listOf(working, third), broken.url,
            setOf(broken.url, working.url)))
        assertNull(PlaybackFallback.nextBackup(listOf(working), broken.url, setOf(working.url)))
    }

    @Test fun `no spare means no fallback`() {
        assertNull(PlaybackFallback.nextBackup(emptyList(), broken.url, emptySet()))
        assertNull(PlaybackFallback.nextBackup(listOf(BackupLink("")), broken.url, emptySet()))
    }

    @Test fun `spares survive the intent round trip`() {
        val spares = listOf(working, third)
        assertEquals(spares, PlaybackFallback.decodeBackups(PlaybackFallback.encodeBackups(spares)))
    }

    @Test fun `missing or broken spare data decodes to nothing`() {
        assertEquals(emptyList<BackupLink>(), PlaybackFallback.decodeBackups(null))
        assertEquals(emptyList<BackupLink>(), PlaybackFallback.decodeBackups(""))
        assertEquals(emptyList<BackupLink>(), PlaybackFallback.decodeBackups("not json"))
        assertEquals(emptyList<BackupLink>(), PlaybackFallback.decodeBackups("[]"))
    }
}
