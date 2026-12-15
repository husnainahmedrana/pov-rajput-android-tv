package main

// P2P through the viewer's VPN. The app sends one more stdin line after the token:
//
//	vpn none
//	vpn wg <base64 of a WireGuard .conf>
//	vpn socks5 <base64 of {"host":…,"port":…,"user":…,"pass":…}>
//
// WireGuard runs inside this program (wireguard-go over a userspace TCP/IP stack), so only the engine's traffic goes
// through it and nothing else on the device changes. With a VPN set, every peer, tracker, DHT and DNS socket is made
// through it; nothing falls back to the device's own network (the kill switch). The only sockets on the real network
// are the player's 127.0.0.1 listener and the WireGuard packets to the VPN server (or the TCP link to the SOCKS5 server).

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/dialer"
	"golang.org/x/net/proxy"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

var errNoVPN = errors.New("the VPN for P2P is not connected")

// How the engine reaches the internet: directly, or through the viewer's VPN.
type netPath struct {
	kind     string // "", "wg" or "socks5"
	endpoint string // the VPN server, for the status (never the keys)
	dial     func(ctx context.Context, network, addr string) (net.Conn, error)
	packet   func(network, addr string) (net.PacketConn, error) // nil: no UDP (SOCKS5)
	listen   func() (net.Listener, error)                       // incoming peer TCP; nil: none
	wg       *device.Device
	mu       sync.Mutex
	upAt     time.Time // last time a request through the VPN worked
	exitIP   string
	lastErr  string
}

func (p *netPath) vpn() bool { return p.kind != "" }

// Reads the "vpn …" line. Anything malformed stops the engine: starting without the VPN the viewer asked for would
// put their own address in the swarm.
func readNetPath(in *bufio.Reader, deviceDNS []string) (*netPath, error) {
	line, err := in.ReadString('\n')
	if err != nil {
		return nil, fmt.Errorf("no vpn line on stdin: %w", err)
	}
	fields := strings.Fields(line)
	if len(fields) < 2 || fields[0] != "vpn" {
		return nil, errors.New("bad vpn line")
	}
	direct := &net.Dialer{}
	switch fields[1] {
	case "none":
		useDNS(deviceDNS)
		return &netPath{dial: direct.DialContext, packet: net.ListenPacket}, nil
	case "wg":
		if len(fields) != 3 {
			return nil, errors.New("bad vpn line")
		}
		raw, err := base64.StdEncoding.DecodeString(fields[2])
		if err != nil {
			return nil, errors.New("bad WireGuard config encoding")
		}
		useDNS(deviceDNS) // only to find the VPN server's address; replaced below
		return startWireGuard(string(raw))
	case "socks5":
		if len(fields) != 3 {
			return nil, errors.New("bad vpn line")
		}
		raw, err := base64.StdEncoding.DecodeString(fields[2])
		if err != nil {
			return nil, errors.New("bad SOCKS5 settings encoding")
		}
		useDNS(deviceDNS)
		return startSocks5(raw)
	case "missing":
		// The app has a VPN turned on but its config can't be read: never start without it.
		return nil, errors.New("the saved VPN settings can't be read; set the VPN up again")
	}
	return nil, errors.New("unknown vpn kind")
}

// ---------- WireGuard ----------

type wgConfig struct {
	privateKey, publicKey, presharedKey string // hex
	addresses                           []netip.Prefix
	dns                                 []netip.Addr
	mtu                                 int
	endpoint                            string // host:port as written
	allowed                             []netip.Prefix
	keepalive                           int
}

func wgKey(value, name string) (string, error) {
	b, err := base64.StdEncoding.DecodeString(strings.TrimSpace(value))
	if err != nil || len(b) != 32 {
		return "", fmt.Errorf("the %s is not a WireGuard key", name)
	}
	return hex.EncodeToString(b), nil
}

func splitList(v string) []string {
	var out []string
	for _, s := range strings.Split(v, ",") {
		if s = strings.TrimSpace(s); s != "" {
			out = append(out, s)
		}
	}
	return out
}

// Parses a WireGuard .conf as providers hand them out: one [Interface] and one [Peer].
func parseWireGuard(text string) (*wgConfig, error) {
	c := &wgConfig{mtu: 1280} // safe on every path; configs rarely set it, and 1420 broke larger packets (TLS, fast pieces) on a test line
	section := ""
	peers := 0
	for _, raw := range strings.Split(strings.ReplaceAll(text, "\r", ""), "\n") {
		line := strings.TrimSpace(raw)
		if i := strings.IndexAny(line, "#;"); i >= 0 {
			line = strings.TrimSpace(line[:i])
		}
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "[") {
			section = strings.ToLower(strings.Trim(line, "[] "))
			if section == "peer" {
				peers++
			}
			continue
		}
		key, value, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		key, value = strings.ToLower(strings.TrimSpace(key)), strings.TrimSpace(value)
		var err error
		switch section + "." + key {
		case "interface.privatekey":
			c.privateKey, err = wgKey(value, "private key")
		case "interface.address":
			for _, s := range splitList(value) {
				p, e := netip.ParsePrefix(s)
				if e != nil {
					a, e2 := netip.ParseAddr(s)
					if e2 != nil {
						return nil, fmt.Errorf("Address %q is not an IP address", s)
					}
					p = netip.PrefixFrom(a, a.BitLen())
				}
				c.addresses = append(c.addresses, p)
			}
		case "interface.dns":
			for _, s := range splitList(value) {
				if a, e := netip.ParseAddr(s); e == nil {
					c.dns = append(c.dns, a) // search domains are ignored
				}
			}
		case "interface.mtu":
			if n, e := strconv.Atoi(value); e == nil && n >= 1280 && n <= 1500 {
				c.mtu = n
			}
		case "peer.publickey":
			c.publicKey, err = wgKey(value, "server's public key")
		case "peer.presharedkey":
			c.presharedKey, err = wgKey(value, "preshared key")
		case "peer.endpoint":
			c.endpoint = value
		case "peer.allowedips":
			for _, s := range splitList(value) {
				p, e := netip.ParsePrefix(s)
				if e != nil {
					return nil, fmt.Errorf("AllowedIPs %q is not an address range", s)
				}
				c.allowed = append(c.allowed, p)
			}
		case "peer.persistentkeepalive":
			c.keepalive, _ = strconv.Atoi(value)
		}
		if err != nil {
			return nil, err
		}
	}
	switch {
	case peers != 1:
		return nil, errors.New("the config needs exactly one [Peer] section")
	case c.privateKey == "":
		return nil, errors.New("the config has no PrivateKey")
	case c.publicKey == "":
		return nil, errors.New("the config has no server PublicKey")
	case c.endpoint == "":
		return nil, errors.New("the config has no Endpoint")
	case len(c.addresses) == 0:
		return nil, errors.New("the config has no Address")
	}
	if len(c.allowed) == 0 {
		c.allowed = []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0")}
	}
	if c.keepalive <= 0 {
		c.keepalive = 25 // keeps the tunnel fresh, so the first request after a pause doesn't wait for a handshake
	}
	return c, nil
}

func (c *wgConfig) addr(v6 bool) (netip.Addr, bool) {
	for _, p := range c.addresses {
		if p.Addr().Is6() == v6 {
			return p.Addr(), true
		}
	}
	return netip.Addr{}, false
}

func startWireGuard(text string) (*netPath, error) {
	c, err := parseWireGuard(text)
	if err != nil {
		return nil, err
	}
	// The VPN server's own address comes from the device's network (the only lookup that does).
	host, port, err := net.SplitHostPort(c.endpoint)
	if err != nil {
		return nil, fmt.Errorf("Endpoint %q needs a host and a port", c.endpoint)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	cancel()
	if err != nil || len(ips) == 0 {
		return nil, fmt.Errorf("couldn't find the VPN server %s", host)
	}
	server := ips[0]
	for _, ip := range ips { // IPv4 first: many home lines have no IPv6
		if ip.Unmap().Is4() {
			server = ip.Unmap()
			break
		}
	}
	local := make([]netip.Addr, 0, len(c.addresses))
	for _, p := range c.addresses {
		local = append(local, p.Addr())
	}
	dns := c.dns
	if len(dns) == 0 {
		dns = []netip.Addr{netip.MustParseAddr("1.1.1.1"), netip.MustParseAddr("8.8.8.8")}
	}
	tunDev, tnet, err := netstack.CreateNetTUN(local, dns, c.mtu)
	if err != nil {
		return nil, fmt.Errorf("tunnel: %w", err)
	}
	dev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "wg: "))
	var uapi strings.Builder
	fmt.Fprintf(&uapi, "private_key=%s\nreplace_peers=true\npublic_key=%s\n", c.privateKey, c.publicKey)
	if c.presharedKey != "" {
		fmt.Fprintf(&uapi, "preshared_key=%s\n", c.presharedKey)
	}
	fmt.Fprintf(&uapi, "endpoint=%s\npersistent_keepalive_interval=%d\nreplace_allowed_ips=true\n",
		netip.AddrPortFrom(server, mustPort(port)), c.keepalive)
	for _, p := range c.allowed {
		fmt.Fprintf(&uapi, "allowed_ip=%s\n", p)
	}
	if err := dev.IpcSet(uapi.String()); err != nil {
		dev.Close()
		return nil, fmt.Errorf("WireGuard rejected the config: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("WireGuard: %w", err)
	}

	// Every name lookup from here on goes through the tunnel, to the config's DNS servers.
	servers := make([]string, len(dns))
	for i, a := range dns {
		servers[i] = netip.AddrPortFrom(a, 53).String()
	}
	var next atomic.Uint32
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		var last error
		start := int(next.Add(1))
		for i := range servers {
			c, err := tnet.DialContext(ctx, network, servers[(start+i)%len(servers)])
			if err == nil {
				return c, nil
			}
			last = err
		}
		return nil, last
	}}

	p := &netPath{kind: "wg", endpoint: host, wg: dev}
	p.dial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		if strings.HasPrefix(network, "tcp") {
			network = "tcp" // tcp4/tcp6 → the stack picks from the address
		}
		return tnet.DialContext(ctx, network, addr)
	}
	p.packet = func(network, addr string) (net.PacketConn, error) {
		a, ok := c.addr(strings.HasSuffix(network, "6"))
		if !ok {
			return nil, fmt.Errorf("the VPN gives no address for %s", network)
		}
		var port uint16
		if _, ps, err := net.SplitHostPort(addr); err == nil {
			port = mustPort(ps)
		}
		return tnet.ListenUDPAddrPort(netip.AddrPortFrom(a, port))
	}
	p.listen = func() (net.Listener, error) {
		a, _ := c.addr(false)
		return tnet.ListenTCPAddrPort(netip.AddrPortFrom(a, 0))
	}
	return p, nil
}

func mustPort(s string) uint16 {
	n, _ := strconv.Atoi(s)
	if n < 0 || n > 65535 {
		return 0
	}
	return uint16(n)
}

// Seconds since the last WireGuard handshake; -1 when there was none.
func (p *netPath) handshakeAge() int64 {
	if p.wg == nil {
		return -1
	}
	state, err := p.wg.IpcGet()
	if err != nil {
		return -1
	}
	for _, line := range strings.Split(state, "\n") {
		if v, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok {
			sec, _ := strconv.ParseInt(v, 10, 64)
			if sec == 0 {
				return -1
			}
			return max(0, time.Now().Unix()-sec)
		}
	}
	return -1
}

// ---------- SOCKS5 ----------

type socksSettings struct {
	Host string `json:"host"`
	Port int    `json:"port"`
	User string `json:"user"`
	Pass string `json:"pass"`
}

// SOCKS5 as VPN providers offer it carries TCP only, so DHT, uTP and UDP trackers are off (fewer peers).
func startSocks5(raw []byte) (*netPath, error) {
	var s socksSettings
	if err := json.Unmarshal(raw, &s); err != nil || strings.TrimSpace(s.Host) == "" || s.Port <= 0 || s.Port > 65535 {
		return nil, errors.New("the SOCKS5 settings need a host and a port")
	}
	var auth *proxy.Auth
	if s.User != "" || s.Pass != "" {
		auth = &proxy.Auth{User: s.User, Password: s.Pass}
	}
	// The proxy's own address comes from the device's network, before lookups move behind the proxy (else the proxy
	// would be needed to find the proxy).
	host := strings.TrimSpace(s.Host)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip4", host)
	cancel()
	if err != nil || len(ips) == 0 {
		return nil, fmt.Errorf("couldn't find the SOCKS5 server %s", host)
	}
	server := net.JoinHostPort(ips[0].Unmap().String(), strconv.Itoa(s.Port))
	socks := dialer.NewSocks5(server, auth)
	p := &netPath{kind: "socks5", endpoint: host}
	p.dial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		if !strings.HasPrefix(network, "tcp") {
			return nil, errors.New("SOCKS5 carries TCP only")
		}
		return socks.Dial(ctx, addr) // host names go to the proxy as names, so it does the lookup
	}
	// Name lookups that do happen (UDP tracker hosts are skipped) ask 1.1.1.1 over TCP through the proxy; Go's resolver
	// uses TCP framing on a stream connection.
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return socks.Dial(ctx, "1.1.1.1:53")
	}}
	return p, nil
}

// ---------- engine wiring ----------

// Points the torrent client's sockets at the path. Called before torrent.NewClient.
func (p *netPath) configure(cfg *torrent.ClientConfig) {
	if !p.vpn() {
		return
	}
	cfg.NoDefaultPortForwarding = true // UPnP/NAT-PMP would tell the home router, and peers, the real address
	cfg.DisableTCP = true              // no TCP listener on the device's network; peers are dialled through the VPN below
	cfg.HTTPProxy = nil
	cfg.HTTPDialContext = p.dial
	cfg.TrackerDialContext = p.dial
	cfg.DisableIPv6 = true
	// WebRTC peers (wss:// trackers) gather the device's own addresses and ask STUN servers outside the VPN: off.
	// (Release builds leave WebRTC out entirely with the nowebtorrent tag; this covers other builds.)
	cfg.DisableWebtorrent = true
	// The client's name and version stay out of the peer ID, handshakes and tracker requests.
	cfg.AnonymousMode = true
	if p.packet != nil {
		cfg.ListenPacket = p.packet // uTP and DHT share this socket, inside the tunnel
		cfg.TrackerListenPacket = p.packet
	} else {
		cfg.NoDHT = true
		cfg.DisableUTP = true
		// SOCKS5 isn't encrypted: the internet provider sees every byte between the device and the proxy. Requiring
		// BitTorrent's own encryption hides the torrent handshake (what is being fetched) from it; peers that can't
		// encrypt are skipped, a few fewer peers for not showing the provider what is played.
		cfg.HeaderObfuscationPolicy = torrent.HeaderObfuscationPolicy{Preferred: true, RequirePreferred: true}
		cfg.TrackerListenPacket = func(string, string) (net.PacketConn, error) { return nil, errors.New("no UDP through SOCKS5") }
	}
}

type pathDialer struct{ p *netPath }

func (d pathDialer) Dial(ctx context.Context, addr string) (net.Conn, error) {
	return d.p.dial(ctx, "tcp", addr)
}
func (d pathDialer) DialerNetwork() string { return "tcp" }

// Adds the VPN's TCP dialer (and listener, for WireGuard) once the client exists.
func (p *netPath) attach(client *torrent.Client) {
	if !p.vpn() {
		return
	}
	client.AddDialer(pathDialer{p})
	if p.listen != nil {
		if l, err := p.listen(); err == nil {
			client.AddListener(l)
		}
	}
}

// Whether trackers of this scheme can be used.
func (p *netPath) trackerOK(url string) bool {
	return p.packet != nil || !strings.HasPrefix(url, "udp://")
}

// Asks a public page through the path which address the internet sees. Also wakes the tunnel.
func (p *netPath) check(ctx context.Context) (string, error) {
	client := &http.Client{Transport: &http.Transport{DialContext: p.dial, Proxy: nil}, Timeout: 10 * time.Second}
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://1.1.1.1/cdn-cgi/trace", nil)
	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	for _, line := range strings.Split(string(body), "\n") {
		if ip, ok := strings.CutPrefix(line, "ip="); ok {
			return strings.TrimSpace(ip), nil
		}
	}
	return "", errors.New("no address in the answer")
}

// Waits until the VPN works (up to the context's deadline). Recent success or a fresh handshake counts at once.
func (p *netPath) ready(ctx context.Context) error {
	if !p.vpn() {
		return nil
	}
	p.mu.Lock()
	recent := time.Since(p.upAt) < 2*time.Minute
	p.mu.Unlock()
	if recent {
		return nil
	}
	if age := p.handshakeAge(); age >= 0 && age < 150 {
		return nil
	}
	for {
		if _, err := p.refresh(ctx); err == nil {
			return nil
		}
		select {
		case <-ctx.Done():
			return errNoVPN
		case <-time.After(time.Second):
		}
	}
}

func (p *netPath) refresh(ctx context.Context) (string, error) {
	c, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	ip, err := p.check(c)
	p.mu.Lock()
	defer p.mu.Unlock()
	if err != nil {
		p.lastErr = err.Error()
		return "", err
	}
	p.upAt, p.exitIP, p.lastErr = time.Now(), ip, ""
	return ip, nil
}

// GET /vpn: whether P2P goes through a VPN and which address peers see. ?check=1 asks again now.
func (e *engine) vpnStatus(w http.ResponseWriter, r *http.Request) {
	p := e.path
	if !p.vpn() {
		reply(w, 200, map[string]any{"kind": "none"})
		return
	}
	if r.URL.Query().Get("check") == "1" {
		// Right after the engine starts, the first handshake can take a few seconds (a lost first packet waits 5 s
		// for WireGuard's retry): keep asking for up to 20 s before saying it doesn't work.
		ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
		for {
			if _, err := p.refresh(ctx); err == nil || ctx.Err() != nil {
				break
			}
			select {
			case <-ctx.Done():
			case <-time.After(time.Second):
			}
		}
		cancel()
	}
	p.mu.Lock()
	up := !p.upAt.IsZero() && time.Since(p.upAt) < 3*time.Minute
	out := map[string]any{"kind": p.kind, "endpoint": p.endpoint, "exit_ip": p.exitIP, "error": p.lastErr}
	p.mu.Unlock()
	if age := p.handshakeAge(); age >= 0 {
		out["handshake_age_s"] = age
		up = up || age < 150
	}
	out["up"] = up
	reply(w, 200, out)
}
