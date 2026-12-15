package dev.pov.tv.data

import android.util.Base64
import org.json.JSONObject

/**
 * VPN for P2P: the viewer's own VPN, used by the P2P engine only. WireGuard (a .conf from the VPN's website or app) runs
 * inside the engine; SOCKS5 (host + login, as many Usenet deals' VPNs give) is the weaker fallback: TCP only, so fewer
 * peers and no live seeder counts. With a VPN set, P2P never falls back to the device's own connection.
 *
 * The config holds a private key: it stays in the encrypted store, goes to the engine on stdin, is never logged, and
 * is backed up only in the account's secrets layer (keys not listed as settings in [BackupSnapshot] are secrets).
 */
object P2pVpn {
    private const val KIND = "p2p.vpn.kind"
    private const val WG = "p2p.vpn.wg"
    private const val SOCKS = "p2p.vpn.socks"

    enum class Kind(val id: String) { NONE("none"), WIREGUARD("wg"), SOCKS5("socks5") }

    data class Socks(val host: String, val port: Int, val user: String, val pass: String) {
        fun json(): JSONObject = JSONObject().put("host", host).put("port", port).put("user", user).put("pass", pass)
    }

    /** The VPN in use; NONE also when one is turned on but can't be read (then [broken] is true and P2P won't start). */
    fun kind(store: SecureStore): Kind = runCatching {
        when (store.get(KIND)) {
            Kind.WIREGUARD.id -> if (store.get(WG).isNotBlank()) Kind.WIREGUARD else Kind.NONE
            Kind.SOCKS5.id -> if (socks(store) != null) Kind.SOCKS5 else Kind.NONE
            else -> Kind.NONE
        }
    }.getOrDefault(Kind.NONE)

    /** A VPN is turned on but its config is missing or unreadable: P2P refuses to play until it is set up again. */
    fun broken(store: SecureStore): Boolean = engineLine(store) == "vpn missing"

    fun wireGuard(store: SecureStore): String = store.get(WG)
    fun socks(store: SecureStore): Socks? = runCatching {
        val json = JSONObject(store.get(SOCKS))
        Socks(json.getString("host"), json.getInt("port"), json.optString("user"), json.optString("pass")).takeIf { it.host.isNotBlank() && it.port in 1..65535 }
    }.getOrNull()

    /** Saves a checked WireGuard config and turns it on. */
    fun setWireGuard(store: SecureStore, conf: String) {
        val checked = WireGuardConf.parse(conf)
        store.put(WG, checked.text); store.put(KIND, Kind.WIREGUARD.id)
    }

    fun setSocks(store: SecureStore, socks: Socks) {
        require(socks.host.isNotBlank() && socks.port in 1..65535) { "Enter the SOCKS5 server and port." }
        store.put(SOCKS, socks.json().toString()); store.put(KIND, Kind.SOCKS5.id)
    }

    /** Off, and the saved config and login are removed from this device. */
    fun clear(store: SecureStore) { store.put(KIND, Kind.NONE.id); store.remove(WG); store.remove(SOCKS) }

    /**
     * The engine's second stdin line. Fails closed: a VPN that is turned on but whose config is missing or unreadable
     * (a partial restore, a broken key store) becomes "vpn missing", which the engine refuses to start with, instead
     * of quietly playing P2P over the device's own connection. Only a VPN never set up, or turned off, gives "none".
     */
    fun engineLine(store: SecureStore): String {
        val chosen = runCatching { store.get(KIND) }.getOrElse { return "vpn missing" }
        if (chosen.isBlank() || chosen == Kind.NONE.id) return "vpn none"
        return runCatching {
            when (kind(store)) {
                Kind.WIREGUARD -> "vpn wg " + b64(wireGuard(store))
                Kind.SOCKS5 -> "vpn socks5 " + b64(socks(store)!!.json().toString())
                Kind.NONE -> "vpn missing"
            }
        }.getOrDefault("vpn missing")
    }

    /** What the settings row shows: the server only, never keys or passwords. */
    fun summary(store: SecureStore): String = if (broken(store)) "Set it up again (P2P is paused)" else when (kind(store)) {
        Kind.WIREGUARD -> "WireGuard · " + runCatching { WireGuardConf.parse(wireGuard(store)).endpointHost }.getOrDefault("")
        Kind.SOCKS5 -> "SOCKS5 · " + socks(store)!!.host
        Kind.NONE -> "Off"
    }

    private fun b64(text: String) = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
}

/**
 * The checks a WireGuard .conf must pass before it is saved (the engine checks it again): one [Interface] with a
 * PrivateKey and Address, exactly one [Peer] with a PublicKey and an Endpoint. Errors name what is missing.
 */
object WireGuardConf {
    class Checked(val text: String, val endpointHost: String)

    private val KEY = Regex("^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=$")

    fun parse(raw: String): Checked {
        val text = raw.replace("\r", "").trim()
        require(text.length in 20..16_000) { "That doesn't look like a WireGuard config." }
        var section = ""
        var peers = 0
        var interfaces = 0
        val values = mutableMapOf<String, String>()
        for (rawLine in text.lines()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[")) {
                section = line.trim('[', ']', ' ').lowercase()
                if (section == "peer") peers++
                if (section == "interface") interfaces++
                continue
            }
            val key = line.substringBefore('=', "").trim().lowercase().ifEmpty { continue }
            values["$section.$key"] = line.substringAfter('=').trim()
        }
        require(interfaces == 1) { "The config needs one [Interface] section." }
        require(peers == 1) { if (peers == 0) "The config has no [Peer] section." else "The config has $peers [Peer] sections; Nabrio needs exactly one." }
        val privateKey = values["interface.privatekey"].orEmpty()
        require(KEY.matches(privateKey)) { "The config has no valid PrivateKey." }
        require(values["interface.address"].orEmpty().isNotBlank()) { "The config has no Address." }
        require(KEY.matches(values["peer.publickey"].orEmpty())) { "The config has no valid server PublicKey." }
        val endpoint = values["peer.endpoint"].orEmpty()
        val host = endpoint.substringBeforeLast(':', "").trim('[', ']')
        require(host.isNotBlank() && endpoint.substringAfterLast(':').toIntOrNull() in 1..65535) { "The config has no Endpoint (server:port)." }
        return Checked(text + "\n", host)
    }
}
