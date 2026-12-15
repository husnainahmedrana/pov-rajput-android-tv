# P2P over a VPN — plan

Status: **built, not committed, no preview yet** (2026-12-15). Builds on the P2P engine released in 0.4.35.

PC results with a real Privado WireGuard config (Debian netinst, legal):

| | Direct | Through the VPN |
|---|---|---|
| Torrent details | 7.6 s | 4.6 s |
| 40 MB streamed | 1.22 MB/s | 1.08 MB/s |
| Check my IP | home IP | VPN IP (91.148.x) |
| Live seeder counts | yes | yes (UDP through the tunnel) |
| Sockets mid-stream | | only 127.0.0.1 + the WireGuard UDP socket |

SOCKS5 (Privado, Amsterdam server): Check my IP = VPN IP in 2.2 s, torrent details 4.9 s, 40 MB at 2.24 MB/s with
25 peers (TCP only), no live seeder counts (as designed), the only outside connection was the proxy. Frankfurt's
SOCKS5 server accepted TCP but never answered, also from the VPS: a provider-side problem, not ours.
Bug found and fixed: the proxy's own name was looked up through the proxy (a loop); it is now resolved first.

Kill switch (unreachable VPN server): `/add` → 503 `vpn` after 12 s, no peer sockets, scrape returns nothing.
**MTU:** with WireGuard's usual 1420, small packets worked but TLS and fast pieces stalled (Check my IP timed out,
0.6 MB/s). Default is now **1280** when the config sets none; a config's own `MTU =` is still used.

Still to do: onn device test (preview build on request), TCL CPU check, deploy the
backup worker (phone page `?m=vpn`), mobile build before release.

## Goal

Let users route P2P streaming through a VPN they already have. Many Usenet deals bundle one, and plenty of
people pay for one anyway. With the VPN on, peers and trackers see the VPN's address, not the home IP.

Scope is **P2P only**. Usenet (TLS to the provider), debrid, add-ons, posters, Trakt and so on stay direct:
they are already encrypted, and a VPN would only slow them down.

## What the user sees

Settings → Sources → P2P streaming → **VPN for P2P** (only shown while P2P is on):

- **Off** (default)
- **WireGuard**: import a `.conf` file (TV: file picker or *Use your phone*; phone: file picker, paste or
  QR scan). Shows the server it connects to (the `Endpoint` host) and a **Check my IP** button.
- **SOCKS5**: host, port, username, password. Marked as the weaker option: fewer peers, no live seeder counts,
  not encrypted between the device and the VPN server.

Behaviour:

- **Kill switch, always on.** VPN set but not connected → P2P makes no connections at all. The link list keeps
  the torrents, and playing one shows "VPN for P2P is not connected" with a retry. Never a silent fallback to
  the home IP.
- Player badge `p2p · VPN` next to the existing peers/speed stats.
- The P2P warning dialog (typed phrase) mentions that a VPN hides the IP from peers.
- No provider names anywhere in the app or release notes. Wording: "your VPN".

## How it works

### WireGuard: tunnel inside the engine

The Go engine (`p2p-engine/`) gets a userspace WireGuard tunnel:
`golang.zx2c4.com/wireguard` (wireguard-go) + `wireguard/tun/netstack` (gVisor TCP/IP stack). No Android
`VpnService`, no system VPN icon, no root, and other apps and the rest of Nabrio are untouched.

anacrolix/torrent v1.66 already has a hook for every socket it opens (checked in `config.go` / `client.go`):

| Traffic | Hook | Through the tunnel |
|---|---|---|
| uTP + DHT (shared UDP socket) | `ClientConfig.ListenPacket` | `netstack.ListenUDP` |
| Outgoing TCP peers | `ClientConfig.DisableTCP = true` + `Client.AddDialer` | `netstack.DialContext` |
| Incoming TCP peers | `Client.AddListener` | `netstack.ListenTCP` (rarely reached: most VPNs give no port forward) |
| HTTP trackers | `TrackerDialContext` | `netstack.DialContext` |
| UDP trackers | `TrackerListenPacket` | `netstack.ListenUDP` |
| Web seeds, metainfo over HTTP | `HTTPDialContext` | `netstack.DialContext` |
| Live seeder scrape (`scrape.go`) | `udp.NewConnClientOpts.ListenPacket` | `netstack.ListenUDP` |
| DNS | `net.DefaultResolver` (`useDNS` in `main.go`) | the `.conf`'s `DNS =` servers, dialled through the tunnel; fall back to 1.1.1.1 inside the tunnel |

Also set when the VPN is on:

- `NoDefaultPortForwarding = true`: UPnP/NAT-PMP would talk to the home router and announce the real IP.
- `DisableIPv6 = true` unless the `.conf` gives the interface an IPv6 address (stops v6 going out of the
  tunnel).
- `PublicIp4` = the tunnel's exit IP, once known, so the client does not announce a guessed address.
- The engine's own local HTTP server stays on real `127.0.0.1` (the player talks to it). Only that, and the
  WireGuard UDP packets to the `Endpoint`, use the real network.

Kill switch in the engine: with `P2P_VPN` set, the torrent client is only created after the first WireGuard
handshake succeeds (wait up to ~8 s). If it fails, the engine still prints `listening …`, but `/add` returns
`503 {"error":"vpn"}` and every dial function returns an error. No code path falls back to `net.Dial`.
If the tunnel stops getting handshakes mid-stream, wireguard-go keeps retrying and traffic simply stalls.
That is the kill switch working, not a leak.

New engine endpoint: `GET /vpn` → `{"up":true,"handshake_age_s":12,"exit_ip":"…","endpoint":"…"}`.
`exit_ip` comes from fetching `https://1.1.1.1/cdn-cgi/trace` through the tunnel once after connecting.
That feeds *Check my IP* and the player badge.

### SOCKS5 fallback

anacrolix can dial peers through a SOCKS5 proxy (`AddDialer` with a `golang.org/x/net/proxy` dialer). SOCKS5
(as most VPN providers offer it) has no UDP, so with SOCKS5 we must set:
`NoDHT = true`, `DisableUTP = true`, no UDP trackers, no live seeder scrape. Fewer peers, slower starts,
only HTTP trackers. Same kill switch: no proxy reachable → no P2P.

OpenVPN: **not supported.** It would need a big native library and has no clean in-process/netstack path.
Many providers offer WireGuard configs, so users with OpenVPN-only plans can use SOCKS5 or a different provider.

### Passing the config to the engine

The `.conf` holds a private key. It goes to the engine on **stdin**, after the existing token line
(`vpn <base64 of the conf>` or `socks5 <json>`), never in an env var or command-line argument. The engine
parses the INI itself (`[Interface] PrivateKey/Address/DNS/MTU`,
`[Peer] PublicKey/PresharedKey/Endpoint/AllowedIPs/PersistentKeepalive`), resolves the Endpoint once through
the real network, then converts it to wireguard-go's UAPI form.

Validation in the app before saving: exactly one `[Peer]`, has `PrivateKey`, `PublicKey`, `Endpoint`,
`Address`. Clear error messages ("This file has no [Peer] section").

### Storage and backup

- Kept in the app's private prefs with the other secrets (same treatment as debrid keys / Usenet passwords).
  `backup_exclusions.xml` already keeps prefs out of Android backup.
- POV account backup: goes in the **secrets** layer (end-to-end encrypted, `CloudAccount` / `BackupSnapshot`),
  like other passwords. Restoring onto a second device carries the warning below.
- *Use your phone*: reuse `AccountDialogs.phoneDialog` with a new mode `vpn` (the relay is already end-to-end
  encrypted and the backup server cannot read it). The phone page gets a file picker + paste box.
- Never logged. Engine logs print the endpoint host only.

## Things users should know (help text)

- Make a **separate WireGuard config per device** in the provider's account. Two devices using the same key at
  the same time kick each other off.
- Most VPNs give no incoming port, so some torrents connect slower than on the home line. Normal.
- VPN servers far away add latency: pick a nearby server for faster starts.

## Code map (planned)

| Area | File | Change |
|---|---|---|
| Engine | `p2p-engine/vpn.go` (new) | parse conf, bring up wireguard-go + netstack, `/vpn` endpoint, dial/listen funcs |
| Engine | `p2p-engine/socks.go` (new) | SOCKS5 dialer + the UDP-off config |
| Engine | `p2p-engine/main.go` | read the stdin line, set ClientConfig hooks, kill-switch gate on `/add`, DNS through tunnel |
| Engine | `p2p-engine/scrape.go` | `ListenPacket` from the tunnel; skip scrape under SOCKS5 |
| Engine | `go.mod` | + `golang.zx2c4.com/wireguard`, `gvisor.dev/gvisor` (netstack), `golang.org/x/net/proxy` |
| App | `data/P2pVpn.kt` (new) | settings model, conf validation, stdin line, `/vpn` status |
| App | `data/P2p.kt` | send the VPN line on start; restart the engine when VPN settings change; show `vpn` error |
| App | Settings → Sources → P2P | VPN row, import / phone / paste, Check my IP |
| App | Player stats line | `· VPN` badge |
| App | `AccountDialogs.kt` + backup site phone page | `vpn` phone mode |
| App | `BackupSnapshot.kt` | VPN config in the secrets layer |

APK cost: about +3–5 MB per ABI (wireguard-go + netstack, stripped).

## Testing

Use a **separate test config**, kept outside the repo (e.g. `C:\src\_secrets\wg-test.conf`). Never commit,
screenshot or paste it.

1. **PC first.** Build the engine for Windows, feed the conf on stdin, add the Debian netinst torrent.
   Check: `/vpn` exit IP = VPN IP; `netstat -ano` for the engine process shows **only** 127.0.0.1 listeners
   and UDP to the WireGuard endpoint. Any other remote address = leak = fail.
2. **Kill switch.** Wrong `Endpoint` / blocked port → `/add` returns 503, no peer sockets in netstat. Then
   kill the tunnel mid-download (firewall-block the endpoint) → download stalls, no new non-tunnel sockets.
3. **Device (onn 4K).** Run the engine from `/data/local/tmp` as in the P2P recipe; `adb shell ss -tunap`
   for the same "only endpoint + localhost" check. Then a preview build: play a torrent, check badge, Check my
   IP, seeder counts still live.
4. **Speed.** Debian netinst with and without the VPN, nearby server: note start time and MB/s. Expect a
   small drop. A large one points to MTU (try `MTU = 1280`).
5. **SOCKS5.** Provider SOCKS5 host + login: peers connect over TCP, DHT/uTP off, list shows add-on seeder
   counts only.
6. **CPU on TCL** (weak box): WireGuard crypto in Go at ~5 MB/s. Watch engine CPU in `top`.
7. Mobile build + phone test before release (not for previews).

## Order of work

1. Engine: `vpn.go` + hooks + `/vpn` + kill switch → PC leak test (steps 1–2).
2. App: settings, import, stdin, badge → preview build (only when asked).
3. SOCKS5 fallback.
4. Phone mode + backup secrets layer.
5. Release notes: one line, e.g. "P2P can now run through your VPN (WireGuard or SOCKS5)".

## Leak review (2026-12-15)

Reviewed twice, line by line, because a leak can bring a viewer a copyright notice.

- **Fail closed.** A VPN that is on but whose config is missing or unreadable now sends `vpn missing`; the engine
  refuses to start (exit 5, "set the VPN up again") instead of playing over the device's own connection. Settings shows
  "Set it up again (P2P is paused)".
- **No WebRTC.** Release engines are built with `-tags nowebtorrent` (WebRTC gathers local addresses and asks STUN
  servers outside the VPN); VPN modes also set `DisableWebtorrent`. `wss://` trackers were already filtered out.
- **AnonymousMode** in VPN modes: no client name or version in the peer ID, handshakes or tracker requests.
- **SOCKS5 is not encrypted.** The provider sees the link to the proxy and the proxy login. SOCKS5 mode now requires
  BitTorrent encryption (`HeaderObfuscationPolicy{Preferred, RequirePreferred}`), so the provider doesn't see the
  torrent handshake; the dialog says WireGuard is the choice where torrenting is watched.
- Checked in anacrolix v1.66: `PublicIp4/6` unset (never announced); the only listener in WireGuard mode is inside the
  tunnel, none in SOCKS5 mode; UPnP/NAT-PMP off; HTTP trackers, web seeds and metainfo use the VPN dialer; UDP trackers
  and DHT use the tunnel's sockets (SOCKS5: off); DNS goes through the tunnel/proxy; every app call that can start the
  engine (`add`, `scrape`, `vpnStatus`) restarts it when the VPN setting changed, and changing the VPN stops it.

Tests after the fixes (PC, Debian netinst torrent):

| Mode | Result | Sockets outside loopback |
|---|---|---|
| WireGuard (Privado SG) | exit 91.148.248.219, add 2.4 s, 36 peers | the WireGuard UDP socket only |
| SOCKS5 Amsterdam, encryption required | exit 91.148.236.113, add 3.3 s, 23 peers, 2.8 MB/s | the proxy only |
| Dead WireGuard server | `/add` 503 after 20 s | the WireGuard UDP socket only |
| `vpn missing` | engine refuses, exit 5 | none |

Not covered: the WireGuard server's name is looked up on the device's own DNS (the provider sees which VPN is used),
and SOCKS5 lets the provider see that a proxy is used and its login.
