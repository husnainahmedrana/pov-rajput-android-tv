package main

import (
	"strings"
	"testing"
)

const testConf = `[Interface]
PrivateKey = oK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=  # comment
Address = 10.8.0.2/32, fd00::2/128
DNS = 10.8.0.1, search.example
MTU = 1380

[Peer]
PublicKey = GtL7fZc/bLnqZldpVofMCD6hDjrK28SsdLxevJ+qtKU=
Endpoint = vpn.example.net:51820
`

func TestParseWireGuard(t *testing.T) {
	c, err := parseWireGuard(testConf)
	if err != nil {
		t.Fatal(err)
	}
	if c.mtu != 1380 || len(c.addresses) != 2 || len(c.dns) != 1 || c.endpoint != "vpn.example.net:51820" || c.keepalive != 25 || len(c.allowed) != 2 {
		t.Fatalf("parsed %+v", c)
	}
	if a, ok := c.addr(false); !ok || a.String() != "10.8.0.2" {
		t.Fatal("v4 address", a)
	}
	for name, bad := range map[string]string{
		"no peer":     strings.Split(testConf, "[Peer]")[0],
		"no endpoint": strings.Replace(testConf, "Endpoint = vpn.example.net:51820", "", 1),
		"bad key":     strings.Replace(testConf, "GtL7fZc/bLnqZldpVofMCD6hDjrK28SsdLxevJ+qtKU=", "nope", 1),
		"two peers":   testConf + "[Peer]\nPublicKey = GtL7fZc/bLnqZldpVofMCD6hDjrK28SsdLxevJ+qtKU=\n",
	} {
		if _, err := parseWireGuard(bad); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestSocksTrackers(t *testing.T) {
	p, err := startSocks5([]byte(`{"host":"127.0.0.1","port":1080}`)) // an IP: no lookup needed
	if err != nil {
		t.Fatal(err)
	}
	if p.trackerOK("udp://tracker.example:1337/announce") || !p.trackerOK("http://tracker.example/announce") {
		t.Fatal("SOCKS5 must skip UDP trackers only")
	}
}
