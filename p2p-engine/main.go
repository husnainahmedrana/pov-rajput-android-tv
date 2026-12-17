// Nabrio's P2P torrent engine: a small program the app starts from its native library folder. It streams one torrent
// file at a time over HTTP on the loopback interface, keeping at most a fixed amount of video on disk (played pieces
// are dropped first), so it fits Android TV boxes with little free space.
//
// Protocol with the app:
//   - The app writes a random token as the first line of stdin, then keeps stdin open. When stdin closes (the app
//     died or stopped the engine) the program exits.
//   - The second stdin line says whether to go through the viewer's VPN ("vpn none", "vpn wg …", "vpn socks5 …";
//     see vpn.go).
//   - The program prints "listening 127.0.0.1:<port>" as its first stdout line (or "vpn error: …" and exits).
//   - API calls carry "Authorization: Bearer <token>"; stream addresses carry the token in their path, because the
//     player can't add headers to every request.
//
// Settings come from the environment: P2P_DIR (cache folder), P2P_CACHE_MB, P2P_UPLOAD_KBPS (0 = no limit),
// P2P_DNS (comma-separated DNS servers; Android has no /etc/resolv.conf).
package main

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"golang.org/x/time/rate"
)

// Public trackers added to every magnet, so a bare info hash still finds peers quickly (DHT alone is slow to start).
var defaultTrackers = []string{
	"udp://tracker.opentrackr.org:1337/announce",
	"udp://open.stealth.si:80/announce",
	"udp://tracker.torrent.eu.org:451/announce",
	"udp://exodus.desync.com:6969/announce",
	"udp://open.demonii.com:1337/announce",
	"udp://tracker.dler.org:6969/announce",
	"udp://explodie.org:6969/announce",
	"udp://tracker.openbittorrent.com:6969/announce",
	"udp://opentracker.io:6969/announce",
	"http://tracker.opentrackr.org:1337/announce",
}

const idleDrop = 3 * time.Minute

type engine struct {
	token  string
	path   *netPath
	client *torrent.Client
	store  *pieceStore
	mu     sync.Mutex
	active map[metainfo.Hash]*activity
	ahead  int64
}

type activity struct {
	readers  atomic.Int32
	lastUsed atomic.Int64
	lastRead atomic.Int64 // useful bytes read at the last stats call
	lastAt   atomic.Int64
	// Where the player last asked to read from: file index + 1 (0 = none yet) and the offset in that file. The start
	// progress counts the pieces ready from there.
	file atomic.Int32
	from atomic.Int64
}

// A file reader that remembers where each request starts, for the start progress.
type trackedReader struct {
	torrent.Reader
	a     *activity
	index int
}

func (r trackedReader) Seek(offset int64, whence int) (int64, error) {
	pos, err := r.Reader.Seek(offset, whence)
	if err == nil {
		r.a.file.Store(int32(r.index + 1))
		r.a.from.Store(pos)
	}
	return pos, err
}

// How much of the start the player is waiting for is on disk: complete bytes from where it last asked to read, out of a target of about 0.1% of the file (4–24 MB; a few seconds of video at any bitrate).
func startProgress(t *torrent.Torrent, a *activity) (ready, target int64) {
	n := int(a.file.Load()) - 1
	files := t.Files()
	if n < 0 || n >= len(files) || t.Info() == nil {
		return 0, 0
	}
	f := files[n]
	from := a.from.Load()
	target = min(max(f.Length()/1000, 4<<20), 24<<20, f.Length()-from)
	if target <= 0 {
		return 0, 0
	}
	pieceLen := t.Info().PieceLength
	begin := f.Offset() + from
	end := begin + target
	// Pieces arrive out of order: every complete piece in the window counts, so one slow piece doesn't freeze the bar.
	for i := int(begin / pieceLen); int64(i)*pieceLen < end && i < t.NumPieces(); i++ {
		if t.PieceState(i).Complete {
			ready += min(int64(i+1)*pieceLen, end) - max(int64(i)*pieceLen, begin)
		}
	}
	return ready, target
}

func env(name, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(name)); v != "" {
		return v
	}
	return fallback
}

func main() {
	in := bufio.NewReader(os.Stdin)
	token, err := in.ReadString('\n')
	token = strings.TrimSpace(token)
	if err != nil || len(token) < 16 {
		fmt.Fprintln(os.Stderr, "no token on stdin")
		os.Exit(2)
	}
	path, err := readNetPath(in, strings.Split(env("P2P_DNS", ""), ","))
	if err != nil {
		fmt.Printf("vpn error: %v\n", err)
		os.Exit(5)
	}
	// The app went away: nothing else would ever stop this program.
	go func() { _, _ = io.Copy(io.Discard, in); os.Exit(0) }()
	if path.vpn() {
		go func() { _, _ = path.refresh(context.Background()) }() // wake the tunnel before the first play
	}

	dir := env("P2P_DIR", os.TempDir()+"/nabrio-p2p")
	cacheMB, _ := strconv.ParseInt(env("P2P_CACHE_MB", "512"), 10, 64)
	if cacheMB < 128 {
		cacheMB = 128
	}
	_ = os.RemoveAll(dir) // pieces from an earlier run aren't known to be complete; start clean
	_ = os.MkdirAll(dir, 0o700)

	store := newPieceStore(dir+"/pieces", cacheMB<<20)
	cfg := torrent.NewDefaultClientConfig()
	cfg.DataDir = dir
	if os.Getenv("P2P_STORE") != "file" {
		cfg.DefaultStorage = store
	}
	cfg.Seed = false
	cfg.ListenPort = 0
	cfg.EstablishedConnsPerTorrent = 60
	cfg.HalfOpenConnsPerTorrent = 30
	if kbps, _ := strconv.Atoi(env("P2P_UPLOAD_KBPS", "2048")); kbps > 0 {
		cfg.UploadRateLimiter = rate.NewLimiter(rate.Limit(kbps*1024), 256<<10)
	}
	path.configure(cfg)
	client, err := torrent.NewClient(cfg)
	if err != nil {
		fmt.Fprintln(os.Stderr, "client:", err)
		os.Exit(3)
	}
	store.client = client
	path.attach(client)

	// Read ahead a quarter of the cache (8–64 MB): enough to ride out slow peers, never so much it evicts the playhead.
	ahead := cacheMB << 20 / 4
	ahead = max(8<<20, min(ahead, 64<<20))
	e := &engine{token: token, path: path, client: client, store: store, active: map[metainfo.Hash]*activity{}, ahead: ahead}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		fmt.Fprintln(os.Stderr, "listen:", err)
		os.Exit(4)
	}
	fmt.Printf("listening %s\n", ln.Addr())
	go e.reap()

	mux := http.NewServeMux()
	mux.HandleFunc("POST /add", e.auth(e.add))
	mux.HandleFunc("GET /stats/{hash}", e.auth(e.stats))
	mux.HandleFunc("POST /drop/{hash}", e.auth(e.drop))
	mux.HandleFunc("POST /scrape", e.auth(e.scrape))
	mux.HandleFunc("GET /vpn", e.auth(e.vpnStatus))
	mux.HandleFunc("GET /s/{token}/{hash}/{index}/{name}", e.stream)
	mux.HandleFunc("HEAD /s/{token}/{hash}/{index}/{name}", e.stream)
	_ = (&http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}).Serve(ln)
}

func (e *engine) auth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		got := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		if subtle.ConstantTimeCompare([]byte(got), []byte(e.token)) != 1 {
			http.Error(w, `{"error":"wrong token"}`, http.StatusUnauthorized)
			return
		}
		next(w, r)
	}
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func parseHash(s string) (metainfo.Hash, bool) {
	var h metainfo.Hash
	if len(s) != 40 || h.FromHexString(s) != nil {
		return h, false
	}
	return h, true
}

func (e *engine) touch(h metainfo.Hash) *activity {
	e.mu.Lock()
	defer e.mu.Unlock()
	a := e.active[h]
	if a == nil {
		a = &activity{}
		e.active[h] = a
	}
	a.lastUsed.Store(time.Now().UnixNano())
	return a
}

type addRequest struct {
	Hash     string   `json:"hash"`
	Trackers []string `json:"trackers"`
	WaitMs   int      `json:"wait_ms"`
}

type fileInfo struct {
	Index int    `json:"index"`
	Path  string `json:"path"`
	Size  int64  `json:"size"`
}

// Adds a torrent by info hash and waits for its file list from the swarm.
func (e *engine) add(w http.ResponseWriter, r *http.Request) {
	var req addRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		reply(w, 400, map[string]string{"error": "bad request"})
		return
	}
	h, ok := parseHash(strings.ToLower(req.Hash))
	if !ok {
		reply(w, 400, map[string]string{"error": "bad info hash"})
		return
	}
	trackers := append([]string{}, req.Trackers...)
	trackers = append(trackers, defaultTrackers...)
	tiers := make([][]string, 0, len(trackers))
	seen := map[string]bool{}
	for _, t := range trackers {
		t = strings.TrimSpace(t)
		if t == "" || seen[t] || !(strings.HasPrefix(t, "udp://") || strings.HasPrefix(t, "http://") || strings.HasPrefix(t, "https://")) || !e.path.trackerOK(t) {
			continue
		}
		seen[t] = true
		tiers = append(tiers, []string{t})
	}
	// Kill switch: with a VPN set, nothing is added until it works.
	ready, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	err := e.path.ready(ready)
	cancel()
	if err != nil {
		reply(w, 503, map[string]string{"error": "vpn"})
		return
	}
	t, _ := e.client.AddTorrentOpt(torrent.AddTorrentOpts{InfoHash: h})
	t.AddTrackers(tiers)
	if os.Getenv("P2P_DEBUG_ALL") == "1" {
		go func() { <-t.GotInfo(); t.DownloadAll() }()
	}
	e.touch(h)
	wait := time.Duration(req.WaitMs) * time.Millisecond
	if wait <= 0 || wait > 3*time.Minute {
		wait = 60 * time.Second
	}
	select {
	case <-t.GotInfo():
	case <-time.After(wait):
		reply(w, 504, map[string]string{"error": "no peers sent the torrent's details in time"})
		return
	case <-r.Context().Done():
		return
	}
	files := make([]fileInfo, 0)
	for i, f := range t.Files() {
		files = append(files, fileInfo{Index: i, Path: f.DisplayPath(), Size: f.Length()})
	}
	reply(w, 200, map[string]any{"name": t.Name(), "files": files})
}

// Serves one file of a torrent with byte ranges, reading ahead of the playhead.
func (e *engine) stream(w http.ResponseWriter, r *http.Request) {
	if subtle.ConstantTimeCompare([]byte(r.PathValue("token")), []byte(e.token)) != 1 {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	h, ok := parseHash(strings.ToLower(r.PathValue("hash")))
	index, err := strconv.Atoi(r.PathValue("index"))
	if !ok || err != nil {
		http.NotFound(w, r)
		return
	}
	t, found := e.client.Torrent(h)
	if !found || t.Info() == nil || index < 0 || index >= len(t.Files()) {
		http.NotFound(w, r)
		return
	}
	a := e.touch(h)
	a.readers.Add(1)
	defer func() { a.readers.Add(-1); a.lastUsed.Store(time.Now().UnixNano()) }()
	f := t.Files()[index]
	reader := f.NewReader()
	defer reader.Close()
	reader.SetContext(r.Context())
	if os.Getenv("P2P_NORESP") != "1" {
		reader.SetResponsive()
	}
	ahead := e.ahead
	if v, _ := strconv.ParseInt(os.Getenv("P2P_AHEAD_MB"), 10, 64); v > 0 {
		reader.SetReadahead(v << 20)
	} else {
		// Small window first: from where the player starts reading (the start, or after a seek) only startAhead is
		// asked for, so every peer's speed goes to the bytes the picture needs; it grows by twice what was read,
		// back to the full window within the first seconds of playback.
		reader.SetReadaheadFunc(func(c torrent.ReadaheadContext) int64 {
			return rampedAhead(c.CurrentPos-c.ContiguousReadStartPos, ahead)
		})
	}
	w.Header().Set("Accept-Ranges", "bytes")
	http.ServeContent(w, r, r.PathValue("name"), time.Time{}, trackedReader{reader, a, index})
}

// The read-ahead at the start of a stretch of reading.
const startAhead = 4 << 20

// The read-ahead after read bytes of one stretch: startAhead, growing by twice what was read, at most full.
func rampedAhead(read, full int64) int64 {
	if full <= startAhead {
		return full
	}
	return min(full, startAhead+2*max(read, 0))
}

// Peers and download speed, for the app's status line.
func (e *engine) stats(w http.ResponseWriter, r *http.Request) {
	h, ok := parseHash(strings.ToLower(r.PathValue("hash")))
	if !ok {
		reply(w, 400, map[string]string{"error": "bad info hash"})
		return
	}
	t, found := e.client.Torrent(h)
	if !found {
		reply(w, 404, map[string]string{"error": "not added"})
		return
	}
	a := e.touch(h)
	s := t.Stats()
	read := s.BytesReadUsefulData.Int64()
	now := time.Now().UnixNano()
	var speed int64
	if prev, at := a.lastRead.Swap(read), a.lastAt.Swap(now); at > 0 && now > at {
		speed = (read - prev) * int64(time.Second) / (now - at)
	}
	ready, target := startProgress(t, a)
	reply(w, 200, map[string]any{
		"peers": s.ActivePeers, "seeds": s.ConnectedSeeders, "known": s.TotalPeers,
		"bytes_per_second": max(speed, 0), "has_info": t.Info() != nil,
		"start_ready": ready, "start_target": target,
	})
}

func (e *engine) drop(w http.ResponseWriter, r *http.Request) {
	h, ok := parseHash(strings.ToLower(r.PathValue("hash")))
	if ok {
		if t, found := e.client.Torrent(h); found {
			t.Drop()
		}
		e.mu.Lock()
		delete(e.active, h)
		e.mu.Unlock()
	}
	reply(w, 200, map[string]bool{"ok": true})
}

// Drops torrents nobody has read for a while: no seeding after watching, and their pieces leave the disk.
func (e *engine) reap() {
	for range time.Tick(20 * time.Second) {
		cutoff := time.Now().Add(-idleDrop).UnixNano()
		for _, t := range e.client.Torrents() {
			h := t.InfoHash()
			e.mu.Lock()
			a := e.active[h]
			idle := a == nil || (a.readers.Load() == 0 && a.lastUsed.Load() < cutoff)
			if idle {
				delete(e.active, h)
			}
			e.mu.Unlock()
			if idle {
				t.Drop()
			}
		}
	}
}

// Android has no /etc/resolv.conf, so Go's own resolver needs servers: the device's (from the app), then public ones.
func useDNS(servers []string) {
	list := make([]string, 0, len(servers)+2)
	for _, s := range servers {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		if net.ParseIP(s) != nil {
			s = net.JoinHostPort(s, "53")
		}
		list = append(list, s)
	}
	list = append(list, "1.1.1.1:53", "8.8.8.8:53")
	var next atomic.Uint32
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		var d net.Dialer
		var last error
		start := int(next.Add(1))
		for i := range list {
			c, err := d.DialContext(ctx, network, list[(start+i)%len(list)])
			if err == nil {
				return c, nil
			}
			last = err
		}
		return nil, last
	}}
}
