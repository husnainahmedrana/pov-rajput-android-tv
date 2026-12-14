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
}
