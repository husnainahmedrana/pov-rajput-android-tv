package dev.pov.tv.usenet

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UsenetStatsTest {
    @get:Rule val folder = TemporaryFolder()
    private var clock = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun fresh(name: String = "stats.json") {
        UsenetStats.now = { clock }
        UsenetStats.file = java.io.File(folder.root, name)
        UsenetStats.reset()
    }

    @After fun done() { UsenetStats.file = null; UsenetStats.now = System::currentTimeMillis }

    @Test fun `each release counts once by its latest play, and one that broke partway no longer counts as played`() {
        fresh()
        UsenetStats.release("a", "geek", "NZBgeek", UsenetStats.Outcome.PLAYED)
        UsenetStats.release("a", "geek", "NZBgeek", UsenetStats.Outcome.PLAYED)       // resumed: still one release
        UsenetStats.release("b", "geek", "NZBgeek", UsenetStats.Outcome.MISSING)
        UsenetStats.release("c", "geek", "NZBgeek", UsenetStats.Outcome.PLAYED)
        UsenetStats.brokeDuringPlay("c")
        UsenetStats.brokeDuringPlay("unknown")                                           // never started here: ignored
        UsenetStats.release("d", "hydra", "Hydra", UsenetStats.Outcome.GRAB_FAILED)
        val (geek, hydra) = UsenetStats.indexers()
        assertEquals(listOf("NZBgeek", 3, 1, 1, 1, 33), listOf(geek.name, geek.total, geek.played, geek.missing, geek.broke, geek.worked))
        assertEquals(listOf("Hydra", 1, 1, 0), listOf(hydra.name, hydra.total, hydra.grabFailed, hydra.worked))
    }

    @Test fun `providers add up per day, keep the best speed, survive a restart and drop out after 30 days`() {
        fresh()
        UsenetStats.provider("Easynews", 1000, 4, 0, 700_000_000, 9_000_000)
        UsenetStats.provider("Easynews", 996, 0, 0, 690_000_000, 12_000_000)
        UsenetStats.provider("Backup", 0, 0, 0, 0, 0)                                    // nothing happened: not listed
        UsenetStats.provider("Backup", 4, 0, 4, 2_800_000, 1_000_000)
        UsenetStats.release("a", "geek", "NZBgeek", UsenetStats.Outcome.PLAYED)
        // Read back from the file, as after the app restarts.
        UsenetStats.file = java.io.File(folder.root, "other.json"); UsenetStats.file = java.io.File(folder.root, "stats.json")
        val (main, backup) = UsenetStats.providers()
        assertEquals(listOf("Easynews", 1996L, 4L, 1_390_000_000L, 12_000_000L, 2L), listOf(main.name, main.articles, main.missing, main.bytes, main.bestRate, main.missingPerMille))
        assertEquals(listOf("Backup", 4L), listOf(backup.name, backup.rescued))
        clock += 31 * day
        assertEquals(0, UsenetStats.providers().size)
        assertEquals(0, UsenetStats.indexers().size)
    }

    @Test fun `daily figures run oldest to today with empty days as zero, for the graphs`() {
        fresh()
        UsenetStats.provider("Easynews", 990, 10, 0, 700_000_000, 9_000_000)
        clock -= 2 * day
        UsenetStats.provider("Easynews", 100, 0, 0, 70_000_000, 9_000_000)
        clock += 2 * day
        val daily = UsenetStats.daily("Easynews")
        assertEquals(30, daily.size)
        assertEquals(listOf(700_000_000L, 0L, 70_000_000L), daily.takeLast(3).map { it.bytes }.reversed())
        assertEquals(1f, daily.last().missingPercent, 0.001f)
        assertEquals(0f, daily[0].missingPercent, 0.001f)
    }

    @Test fun `sample figures fill every part of the page`() {
        fresh()
        UsenetStats.fillSample()
        assertEquals(4, UsenetStats.indexers().size)
        assertEquals(3, UsenetStats.providers().size)
        assertEquals(true, UsenetStats.providers().any { it.rescued > 0 })
    }

    @Test fun `periods count today, the last days or all time, and old releases stay in all time after a restart`() {
        fresh()
        UsenetStats.release("old", "geek", "NZBgeek", UsenetStats.Outcome.PLAYED)
        UsenetStats.provider("Easynews", 1000, 0, 0, 1, 1)
        clock += 40 * day
        UsenetStats.release("new", "geek", "NZBgeek", UsenetStats.Outcome.MISSING)
        UsenetStats.provider("Easynews", 500, 5, 0, 1, 1)
        UsenetStats.file = java.io.File(folder.root, "other.json"); UsenetStats.file = java.io.File(folder.root, "stats.json")
        assertEquals(listOf(0, 1), UsenetStats.indexers(1).single().let { listOf(it.played, it.missing) })
        assertEquals(listOf(1, 1), UsenetStats.indexers(null).single().let { listOf(it.played, it.missing) })
        assertEquals(505L, UsenetStats.providers(7).single().articles + UsenetStats.providers(7).single().missing)
        assertEquals(1505L, UsenetStats.providers(null).single().let { it.articles + it.missing })
    }
}
