package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class MpvHwdecTest {
    @Test fun phonesAlwaysCopy() {
        assertEquals(MpvHwdec.COPY_ONLY, MpvHwdec.choice(tv = false, sdk = 29))
        assertEquals(MpvHwdec.COPY_ONLY, MpvHwdec.choice(tv = false, sdk = 36))
    }

    @Test fun tvsKeepDirectBelowAndroid15() {
        assertEquals(MpvHwdec.DIRECT_FIRST, MpvHwdec.choice(tv = true, sdk = 34))
        assertEquals(MpvHwdec.COPY_ONLY, MpvHwdec.choice(tv = true, sdk = 35))
    }

    @Test fun smallVideosAreDecodedByMpvItself() {
        assertEquals(MpvHwdec.SOFTWARE, MpvHwdec.forSize(tv = true, sdk = 30, width = 640, height = 480))
        assertEquals(MpvHwdec.DIRECT_FIRST, MpvHwdec.forSize(tv = true, sdk = 30, width = 1280, height = 640))
        assertEquals("a weak box can't copy 1080p in time", MpvHwdec.DIRECT_FIRST, MpvHwdec.forSize(tv = true, sdk = 30, width = 1920, height = 1080))
        assertEquals(MpvHwdec.DIRECT_FIRST, MpvHwdec.forSize(tv = true, sdk = 30, width = 3840, height = 1600))
        assertEquals(MpvHwdec.DIRECT_FIRST, MpvHwdec.forSize(tv = true, sdk = 30, width = 0, height = 0))
    }
}
