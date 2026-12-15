package main

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/tracker/udp"
)

// Live seeder counts: asks UDP trackers how many seeders each torrent has right now (BEP 15 scrape; one packet
// carries up to 74 hashes). Answers that arrive within the wait are merged, keeping each torrent's largest count.

type scrapeRequest struct {
	Hashes   []string `json:"hashes"`
	Trackers []string `json:"trackers"`
	WaitMs   int      `json:"wait_ms"`
}

type scrapeCount struct {
	Seeders  int32 `json:"seeders"`
	Leechers int32 `json:"leechers"`
}

const scrapeBatch = 70

func (e *engine) scrape(w http.ResponseWriter, r *http.Request) {
	var req scrapeRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		reply(w, 400, map[string]string{"error": "bad request"})
		return
	}
	var hashes []metainfo.Hash
	seen := map[metainfo.Hash]bool{}
	for _, s := range req.Hashes {
		if h, ok := parseHash(strings.ToLower(s)); ok && !seen[h] && len(hashes) < 500 {
			seen[h] = true
			hashes = append(hashes, h)
		}
	}
	if e.path.packet == nil { // SOCKS5: no UDP, so no live counts
		reply(w, 200, map[string]any{"counts": map[string]scrapeCount{}})
		return
	}
	wait := time.Duration(max(300, min(req.WaitMs, 5000))) * time.Millisecond
	ctx, cancel := context.WithTimeout(r.Context(), wait)
	defer cancel()

	var mu sync.Mutex
	counts := map[string]scrapeCount{}
	var wg sync.WaitGroup
	for _, host := range scrapeHosts(req.Trackers) {
		for start := 0; start < len(hashes); start += scrapeBatch {
			batch := hashes[start:min(start+scrapeBatch, len(hashes))]
			wg.Add(1)
			go func() {
				defer wg.Done()
				out, err := scrapeUDP(ctx, host, batch, e.path.packet)
				if err != nil {
					return
				}
				mu.Lock()
				defer mu.Unlock()
				for i, res := range out {
					if i >= len(batch) {
						break
					}
					key := batch[i].HexString()
					if old, ok := counts[key]; !ok || res.Seeders > old.Seeders {
						counts[key] = scrapeCount{Seeders: res.Seeders, Leechers: res.Leechers}
					}
				}
			}()
		}
	}
	wg.Wait()
	mu.Lock()
	defer mu.Unlock()
	reply(w, 200, map[string]any{"counts": counts})
}

// The popular public trackers, then the links' own UDP trackers; at most 10 hosts.
func scrapeHosts(extra []string) []string {
	var hosts []string
	seen := map[string]bool{}
	for _, raw := range append(append([]string{}, defaultTrackers...), extra...) {
		u, err := url.Parse(strings.TrimSpace(raw))
		if err != nil || u.Scheme != "udp" || u.Host == "" || seen[u.Host] {
			continue
		}
		seen[u.Host] = true
		hosts = append(hosts, u.Host)
		if len(hosts) == 10 {
			break
		}
	}
	return hosts
}

func scrapeUDP(ctx context.Context, host string, batch []metainfo.Hash, listen func(network, addr string) (net.PacketConn, error)) (udp.ScrapeResponse, error) {
	cc, err := udp.NewConnClient(udp.NewConnClientOpts{Network: "udp4", Host: host, ListenPacket: listen})
	if err != nil {
		return nil, err
	}
	defer cc.Close()
	ihs := make([]udp.InfoHash, len(batch))
	for i, h := range batch {
		ihs[i] = h
	}
	return cc.Client.Scrape(ctx, ihs)
}
