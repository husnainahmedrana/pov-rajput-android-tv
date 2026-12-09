package dev.pov.tv.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LinkRulesTest {
    @Test fun `release group is read only from the release tag`() {
        assertEquals("FLUX", LinkRules.releaseGroup("Movie.2024.1080p.WEB-DL.DDP5.1.H.264-FLUX.mkv"))
        assertEquals("PSA", LinkRules.releaseGroup("Movie.2024.1080p.x265-PSA[TGx]"))
        assertEquals("SubsPlease", LinkRules.releaseGroup("[SubsPlease] Show - 01 (1080p) [ABCD1234].mkv"))
        assertEquals("Tigole", LinkRules.releaseGroup("Movie (2020) (1080p BluRay x265 10bit Tigole)"))
        // WEB-DL in the middle of a name is not a group.
        assertNull(LinkRules.releaseGroup("Movie 2024 1080p WEB-DL x264"))
        assertEquals("Papaya", LinkRules.releaseGroup("How I Met Your Mother - S02E10 - Single Stamina 1080p AMZN Multi WEB-DL x265 - Papaya.mkv"))
        // A spaced dash before the quality is the title's, not a group.
        assertNull(LinkRules.releaseGroup("Show - S01E01 - Pilot"))
    }

    @Test fun `own words rank first in their order, then switches, then trusted groups, then the pattern`() {
        val rules = LinkRules.Rules(preferWords = listOf("PSA", "FLUX"), preferPresets = setOf("remux", LinkRules.GROUPS), preferPattern = "x265.*10bit")
        val psa = rules.rank("Movie.2024.1080p.x265-PSA.mkv")
        val flux = rules.rank("Movie.2024.2160p.WEB-DL-FLUX.mkv")
        val remux = rules.rank("Movie.2024.2160p.BluRay.REMUX-XYZ.mkv")
        val group = rules.rank("Movie.2024.1080p.WEB-DL-NTb.mkv")
        val pattern = rules.rank("Movie.2024.1080p.x265.10bit-ABC.mkv")
        val none = rules.rank("Movie.2024.720p.HDTV-XYZ.mkv")
        assertTrue(psa < flux && flux < remux && remux < group && group < pattern && pattern < none)
        assertEquals(Int.MAX_VALUE, none)
    }

    @Test fun `words match whole words in any case, and group sets switch off`() {
        val rules = LinkRules.Rules(preferWords = listOf("psa"))
        assertTrue(rules.preferred("Movie-PSA.mkv"))
        assertFalse(rules.preferred("PSALM.2024.1080p.mkv"))
        val noWeb = LinkRules.Rules(preferPresets = setOf(LinkRules.GROUPS), groupSets = setOf("hevc"))
        assertFalse(noWeb.preferred("Movie.WEB-DL-FLUX.mkv"))
        assertTrue(noWeb.preferred("Movie.x265-PSA.mkv"))
        // A group name that is an ordinary word only counts as the release tag.
        val bluray = LinkRules.Rules(preferPresets = setOf(LinkRules.GROUPS), groupSets = setOf("bluray"))
        assertFalse(bluray.preferred("Don.2006.1080p.WEB-DL-XYZ.mkv"))
        assertTrue(bluray.preferred("Movie.2006.1080p.BluRay.x264-DON.mkv"))
    }

    @Test fun `filters hide by switch, word and pattern`() {
        val rules = LinkRules.Rules(hidePresets = setOf("threed", "sample"), hideWords = listOf("YIFY"), hidePattern = "hindi.*dub")
        assertTrue(rules.hides("Movie.2024.3D.HSBS.1080p.mkv"))
        assertTrue(rules.hides("Movie.2024.1080p.Sample.mkv"))
        assertTrue(rules.hides("Movie.2024.1080p.WEBRip.YIFY.mp4"))
        assertTrue(rules.hides("Movie 2024 Hindi Dubbed 720p"))
        assertFalse(rules.hides("Movie.2024.1080p.WEB-DL-FLUX.mkv"))
        assertTrue(rules.hideActive)
        // Samples and trailers are hidden by default.
        assertTrue(LinkRules.Rules().hideActive)
        assertFalse(LinkRules.Rules(hidePresets = emptySet()).hideActive)
    }

    @Test fun `hidden release groups only count when switched on and only as the release tag`() {
        val off = LinkRules.Rules()
        assertFalse(off.hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
        // The switch alone hides nothing: every group in the list starts off until the viewer picks it.
        assertFalse(LinkRules.Rules(hidePresets = setOf(LinkRules.HIDE_GROUPS)).hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
        val on = LinkRules.Rules(hidePresets = setOf(LinkRules.HIDE_GROUPS), enabledHideGroups = mapOf("lq" to setOf("yify")))
        assertTrue(on.hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
        assertFalse(on.hides("Movie.2024.1080p.WEBRip.x264-GalaxyRG.mkv"))
        assertFalse(on.hides("Evo.Morales.2024.1080p.WEB-DL-FLUX.mkv"))
        assertFalse(on.copy(hideGroupSets = emptySet()).hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
        assertEquals(on, LinkRules.Rules.fromJson(on.toJson()))
        assertTrue(LinkRules.Rules(hidePresets = setOf("remux")).hides("Movie.2024.2160p.BluRay.REMUX-FraMeSToR.mkv"))
        // Saved before the change by a viewer already hiding groups: the ones on then stay on.
        val old = """{"hidePresets":["hidegroups"],"disabledGroups":{"lq":["yts"]},"v":2}"""
        val migrated = LinkRules.Rules.fromJson(old)
        assertTrue(migrated.hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
        assertFalse(migrated.hides("Movie.2024.1080p.WEBRip.x264-YTS.mp4"))
        assertFalse(LinkRules.Rules.fromJson("""{"hidePresets":["sample"],"v":2}""").hides("Movie.2024.1080p.WEBRip.x264-YIFY.mp4"))
    }

    @Test fun `movie links naming another year are another film with the same name`() {
        assertTrue(LinkRules.otherYear("Street.Fighter.1994.1080p.BluRay.x264-GROUP.mkv", "Street Fighter", 2026))
        assertTrue(LinkRules.otherYear("Street Fighter (1994) 720p", "Street Fighter", 2026))
        assertFalse(LinkRules.otherYear("Street.Fighter.2026.HDCAM.x264", "Street Fighter", 2026))
        assertFalse(LinkRules.otherYear("Street.Fighter.2025.1080p.WEB-DL", "Street Fighter", 2026))
        assertFalse(LinkRules.otherYear("Street Fighter 1080p WEB-DL", "Street Fighter", 2026))
        assertFalse(LinkRules.otherYear("1917.2019.2160p.UHD.BluRay.mkv", "1917", 2019))
        assertFalse(LinkRules.otherYear("Blade.Runner.2049.2017.1080p.mkv", "Blade Runner 2049", 2017))
        assertTrue(LinkRules.otherYear("Blade.Runner.1982.Final.Cut.1080p.mkv", "Blade Runner 2049", 2017))
        assertTrue(LinkRules.Rules().hideOtherYears)
        assertFalse(LinkRules.Rules.fromJson(LinkRules.Rules(hideOtherYears = false).toJson()).hideOtherYears)
    }

    @Test fun `a switched-off group stays in its list but no longer counts`() {
        val on = LinkRules.Rules(preferPresets = setOf(LinkRules.GROUPS), groupSets = setOf("web1"))
        assertTrue(on.preferred("Movie.WEB-DL-FLUX.mkv"))
        val off = on.copy(disabledGroups = mapOf("web1" to setOf("flux")))
        assertFalse(off.preferred("Movie.WEB-DL-FLUX.mkv"))
        assertTrue(off.preferred("Movie.WEB-DL-NTb.mkv"))
        assertEquals(off.groups(LinkRules.GROUP_SETS.first { it.id == "web1" }).size, on.groups(LinkRules.GROUP_SETS.first { it.id == "web1" }).size)
        assertEquals(off, LinkRules.Rules.fromJson(off.toJson()))
        assertTrue(off.matchesOwnWord("x") == false)
    }

    @Test fun `qualities can be switched off and the old 720p switch carries over`() {
        val rules = LinkRules.Rules(hiddenQualities = setOf("720", "sd"))
        assertTrue(rules.hidesQuality(720)); assertTrue(rules.hidesQuality(480)); assertFalse(rules.hidesQuality(1080)); assertFalse(rules.hidesQuality(null))
        assertEquals(rules, LinkRules.Rules.fromJson(rules.toJson()))
        val old = LinkRules.Rules.fromJson("""{"hidePresets":["lowres","threed"]}""")
        assertEquals(setOf("720", "sd"), old.hiddenQualities); assertEquals(setOf("threed", "sample"), old.hidePresets)
    }

    @Test fun `older rules get samples hidden and the split prefer switches`() {
        val old = LinkRules.Rules.fromJson("""{"preferPresets":["hdr","lossless"],"hidePresets":["threed"]}""")
        assertEquals(setOf("hdr", "dv", "lossless", "atmos"), old.preferPresets)
        assertTrue("sample" in old.hidePresets)
        // Saved by this version with samples switched off by the viewer: stays off.
        val chosen = LinkRules.Rules(hidePresets = emptySet(), touched = setOf("hide:sample"))
        assertEquals(chosen, LinkRules.Rules.fromJson(chosen.toJson()))
        assertFalse("sample" in LinkRules.Rules.fromJson(chosen.toJson()).hidePresets)
        // An HDR-only preference no longer turns into Dolby Vision once saved again.
        val hdrOnly = LinkRules.Rules(preferPresets = setOf("hdr"))
        assertEquals(setOf("hdr"), LinkRules.Rules.fromJson(hdrOnly.toJson()).preferPresets)
    }

    @Test fun `dolby vision and hdr prefer separately and a switch this device cannot use is ignored`() {
        val dv = LinkRules.Rules(preferPresets = setOf("dv"))
        assertTrue(dv.preferred("Movie.2024.2160p.DV.HEVC-FLUX.mkv"))
        assertFalse(dv.preferred("Movie.2024.2160p.HDR10.HEVC-FLUX.mkv"))
        val hdr = LinkRules.Rules(preferPresets = setOf("hdr"))
        assertTrue(hdr.preferred("Movie.2024.2160p.HDR10.HEVC-FLUX.mkv"))
        val atmos = LinkRules.Rules(preferPresets = setOf("atmos"))
        assertTrue(atmos.preferred("Movie.2024.1080p.DDP5.1.Atmos-FLUX.mkv"))
        try {
            LinkRules.unsupportedPrefer = setOf("dv")
            assertFalse(dv.preferred("Movie.2024.2160p.DV.HEVC-FLUX.mkv"))
        } finally { LinkRules.unsupportedPrefer = emptySet() }
    }

    @Test fun `bad patterns are refused with a reason and rules survive saving`() {
        assertTrue(LinkRules.pattern("x265(").isFailure)
        assertTrue(LinkRules.pattern("a".repeat(LinkRules.MAX_PATTERN + 1)).isFailure)
        assertNull(LinkRules.pattern("  ").getOrThrow())
        val rules = LinkRules.Rules(preferWords = listOf("PSA"), preferPresets = setOf("hevc"), groupSets = setOf("web1"),
            customGroups = mapOf("web1" to listOf("FLUX", "NTb")), preferPattern = "x265", hidePresets = setOf("dubbed"), hideWords = listOf("YIFY"), hidePattern = "cam")
        assertEquals(rules, LinkRules.Rules.fromJson(rules.toJson()))
        assertEquals(LinkRules.Rules(), LinkRules.Rules.fromJson("not json"))
        // A broken saved pattern never matches instead of breaking the list.
        assertFalse(LinkRules.Rules(hidePattern = "x265(").hides("x265("))
    }

    @Test fun `the Preferred row sorts within its place in Link sorting`() {
        fun item(title: String, height: Int) = SourceItem(title = title, provider = "p", directUrl = "https://x.example/$title", qualityHeight = height)
        val rules = LinkRules.Rules(preferWords = listOf("PSA"))
        val rank: (SourceItem) -> Int = { rules.rank(it.title) }
        val links = listOf(item("Movie.2160p-ABC", 2160), item("Movie.1080p-PSA", 1080), item("Movie.1080p-XYZ", 1080))
        // Default order: quality first, so 4K leads, then the PSA 1080p before the other 1080p.
        assertEquals(listOf("Movie.2160p-ABC", "Movie.1080p-PSA", "Movie.1080p-XYZ"), SourceSortOrder(preferredRank = rank).sorted(links).map { it.title })
        // Preferred above Quality: PSA wins whatever the quality.
        assertEquals("Movie.1080p-PSA", SourceSortOrder(priority = listOf("preferred", "quality", "size"), preferredRank = rank).sorted(links).first().title)
    }

    @Test fun `Prefer switches count together, the top one weighing most`() {
        val rules = LinkRules.Rules(preferPresets = setOf("hdr", "atmos", "hevc"), presetOrder = listOf("hdr", "atmos", "hevc"))
        val all = rules.rank("Movie.2024.2160p.HDR.Atmos.x265-ABC.mkv")
        val hdrAtmos = rules.rank("Movie.2024.2160p.HDR.Atmos.x264-ABC.mkv")
        val hdrHevc = rules.rank("Movie.2024.2160p.HDR.DDP5.1.x265-ABC.mkv")
        val hdr = rules.rank("Movie.2024.2160p.HDR.DDP5.1.x264-ABC.mkv")
        val atmosHevc = rules.rank("Movie.2024.1080p.Atmos.x265-ABC.mkv")
        val hevc = rules.rank("Movie.2024.1080p.DDP5.1.x265-ABC.mkv")
        assertTrue(all < hdrAtmos && hdrAtmos < hdrHevc && hdrHevc < hdr && hdr < atmosHevc && atmosHevc < hevc)
        assertTrue(hevc < Int.MAX_VALUE)
    }

    @Test fun `the default Prefer order puts picture and sound before codec, and a saved order is repaired`() {
        val rules = LinkRules.Rules(preferPresets = setOf("hdr", "atmos", "hevc"))
        // The reported case: HEVC alone no longer beats HDR + Atmos.
        assertTrue(rules.rank("Movie.2160p.HDR.Atmos.x264-ABC") < rules.rank("Movie.1080p.DDP5.1.x265-ABC"))
        assertEquals(LinkRules.DEFAULT_PREFER_ORDER, LinkRules.Rules().preferOrder.take(LinkRules.DEFAULT_PREFER_ORDER.size))
        val repaired = LinkRules.Rules(presetOrder = listOf("hevc", "bogus", "hevc", "atmos")).preferOrder
        assertEquals(listOf("hevc", "atmos"), repaired.take(2))
        assertEquals(LinkRules.PREFER.map { it.id }.toSet(), repaired.toSet())
        assertEquals(LinkRules.PREFER.size, repaired.size)
    }

    @Test fun `the Prefer order is saved with the rules`() {
        val rules = LinkRules.Rules(preferPresets = setOf("hevc", "hdr"), presetOrder = listOf("hevc", "hdr"))
        assertEquals(listOf("hevc", "hdr"), LinkRules.Rules.fromJson(rules.toJson()).presetOrder)
        assertEquals(emptyList<String>(), LinkRules.Rules.fromJson(LinkRules.Rules().toJson()).presetOrder)
    }
}
