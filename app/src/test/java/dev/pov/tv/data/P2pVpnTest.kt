package dev.pov.tv.data

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class P2pVpnTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    // Throwaway keys (not from any real account).
    private val conf = """
        [Interface]
        PrivateKey = oK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=
        Address = 10.8.0.2/32
        DNS = 10.8.0.1

        [Peer]
        PublicKey = GtL7fZc/bLnqZldpVofMCD6hDjrK28SsdLxevJ+qtKU=
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = vpn.example.net:51820
    """.trimIndent()

    @Test fun acceptsProviderConfig() {
        assertEquals("vpn.example.net", WireGuardConf.parse(conf).endpointHost)
        assertEquals("1.2.3.4", WireGuardConf.parse(conf.replace("vpn.example.net", "1.2.3.4")).endpointHost)
    }

    @Test fun namesWhatIsMissing() {
        fun problem(text: String) = runCatching { WireGuardConf.parse(text) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(problem(conf.substringBefore("[Peer]")).contains("no [Peer]"))
        assertTrue(problem(conf + "\n[Peer]\nPublicKey = x\n").contains("2 [Peer]"))
        assertTrue(problem(conf.replace("Endpoint = vpn.example.net:51820", "")).contains("Endpoint"))
        assertTrue(problem(conf.replace("oK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=", "short")).contains("PrivateKey"))
        assertTrue(problem("hello").isNotEmpty())
    }

    @Test fun configIsBackedUpOnlyAsSecret() {
        // The config holds a private key: it must go to the backup's secrets layer, never the plain settings layer.
        for (key in listOf("p2p.vpn.wg", "p2p.vpn.socks", "p2p.vpn.kind")) assertFalse(key, BackupSnapshot.isSetting(key))
        assertEquals(P2pVpn.Kind.NONE, P2pVpn.kind(SecureStore(context)))
        assertEquals("vpn none", P2pVpn.engineLine(SecureStore(context)))
    }
}

class PhoneLinkCheckNumberTest {
    /** Must equal the phone page: SHA-256 of the key, first 4 bytes big-endian, mod 10000 (node gives 3211). */
    @Test fun matchesThePhonePage() {
        assertEquals("3211", checkNumber(ByteArray(65) { it.toByte() }))
    }
}
