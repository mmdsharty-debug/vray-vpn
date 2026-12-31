package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const example = `{"configs":[{"id":"a","country_code":"DE","name":"One","raw_content":"socks://127.0.0.1:8001","smart_ok":false,"peer_group_id":"g"},{"id":"b","peer_group_id":"g","country_code":"NL","data":"vless://11111111-1111-4111-8111-111111111111@exit.example:443?security=tls&sni=exit.example"},{"id":"c","data":"ss://YWVzLTI1Ni1nY206ZXhhbXBsZQ@edge.example:443#Edge"},{"id":"disabled","data":"socks://localhost:20","is_active":false}],"chains":[{"id":"ab","name":"A to B","config_ids":["a","b"]},{"id":"bad","name":"No","config_ids":["a","x"]}],"warp":{"enabled":true,"masque_sni":"vpn.example","endpoint":"192.0.2.1:443"},"ping_timeout_ms":3500}`

func TestPanel(t *testing.T) {
	key := bytes.Repeat([]byte{22}, 32)
	block, _ := aes.NewCipher(key)
	g, _ := cipher.NewGCM(block)
	iv := make([]byte, 12)
	body, _ := json.Marshal(obj{"alg": "AES-256-GCM", "iv": iv, "payload": g.Seal(nil, iv, []byte(example), nil)})
	if _, e := parseFeed(body, ""); e == nil {
		t.Fatal("missing key accepted")
	}
	if _, e := parseFeed(body, strings.Repeat("a", 64)); e == nil {
		t.Fatal("wrong key accepted")
	}
	f, e := parseFeed(body, hex.EncodeToString(key))
	if e != nil || len(f.Nodes) != 4 || f.Warp.SNI != "vpn.example" || f.Ping != 3500 {
		t.Fatal(e, f)
	}
	if len(candidates("auto", f.Nodes, nil)) != 2 || candidates("auto", f.Nodes, map[string]int{"c": 42})[0].ID != "c" {
		t.Fatal("smart")
	}
	if len(candidates("region:DE", f.Nodes, nil)) != 1 || len(candidates("a", f.Nodes, nil)) != 2 {
		t.Fatal("region or peer")
	}
	if c := candidates("quick:b", f.Nodes, nil); len(c) != 1 || c[0].Hops[0] != "c" {
		t.Fatal("quick")
	}
	if len(candidates("quick:bad", f.Nodes, nil)) != 0 {
		t.Fatal("missing exit")
	}
}
func TestSubscription(t *testing.T) {
	text := "socks://example.org:1080#%D8%AA%D8%B3%D8%AA\nsocks://example.org:1080#%D8%AA%D8%B3%D8%AA\nhy2://test@demo.example:443#Server\nmalformed\n"
	f, e := parseFeed([]byte(base64.RawStdEncoding.EncodeToString([]byte(text))), "")
	if e != nil || len(f.Nodes) != 2 || f.Nodes[0].Name != "تست" || f.Nodes[1].Protocol != "Hysteria2" {
		t.Fatal(e, f)
	}
	for _, bad := range []string{"", "junk", "{}", `{"configs":[]}`} {
		if _, e := parseFeed([]byte(bad), ""); e == nil {
			t.Fatal(bad)
		}
	}
}
func TestLibrary(t *testing.T) {
	home := t.TempDir()
	a, _ := openApp(home, "")
	if e := a.Import(example, ""); e != nil {
		t.Fatal(e)
	}
	nodes := a.d.nodes()
	if len(nodes) != 4 {
		t.Fatal(len(nodes))
	}
	if e := a.Remove(nodes[0].ID); e == nil {
		t.Fatal("dependent removed")
	}
	if e := a.Chain("", "bad", []string{nodes[0].ID, nodes[0].ID}); e == nil {
		t.Fatal("repeated hop accepted")
	}
	if e := a.Chain(nodes[3].ID, "New", []string{nodes[1].ID, nodes[2].ID}); e != nil {
		t.Fatal(e)
	}
	if e := a.Remove(nodes[0].ID); e != nil {
		t.Fatal(e)
	}
	if e := a.Star(nodes[1].ID); e != nil {
		t.Fatal(e)
	}
	b, e := openApp(home, "")
	if e != nil || len(b.d.nodes()) != 3 || !b.d.Favorites[nodes[1].ID] {
		t.Fatal(e)
	}
	if strings.Contains(b.Snapshot(-1), "vless://") {
		t.Fatal("raw links in snapshot")
	}
}
func TestWarp(t *testing.T) {
	d := initial()
	f, _ := parseFeed([]byte(example), "")
	d.Feed = f
	b, args, e := warpArgs([]byte("{}"), d, 1234, "warp.json")
	if e != nil || !strings.Contains(string(b), "192.0.2.1") || !strings.Contains(strings.Join(args, " "), "--sni-address vpn.example") {
		t.Fatal(e)
	}
	d.Config.H2 = true
	d.Config.Endpoint = "[2001:db8::1]:8443"
	d.Config.SNI = "Second.Example"
	b, args, e = warpArgs([]byte("{}"), d, 1234, "warp.json")
	if e != nil || !strings.Contains(string(b), "endpoint_h2_v6") || !strings.Contains(strings.Join(args, " "), "second.example") {
		t.Fatal(e)
	}
	for _, s := range []string{"127.0.0.1", "*.example", "https://x.example", "x.123", "a..z", "bad.example:443", "a-.b"} {
		if validSNI(s) {
			t.Fatal(s)
		}
	}
}
func TestReports(t *testing.T) {
	d := initial()
	n := Node{ID: "chain:1", Hops: []string{"a", uid()}}
	d.record(n, 1000000000010, 1)
	if len(d.Reports) != 2 || d.Reports[1].Up != 10 || d.Reports[1].Connects != 0 || d.Reports[0].Config != n.Hops[1] {
		t.Fatal(d.Reports)
	}
	if usageURL("https://x.example/file?secret=x") != "" {
		t.Fatal("subscription report")
	}
}
func TestCancel(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	a.async("testing", func(ctx context.Context, d Data) error { <-ctx.Done(); return nil })
	if a.Sync() == nil {
		t.Fatal("concurrent job")
	}
	a.shutdown()
	if a.phase != "idle" {
		t.Fatal("stale phase")
	}
}
func setupEngine(t *testing.T) engine {
	dir := os.Getenv("VRAY_TEST_ENGINE")
	if dir == "" {
		t.Skip("VRAY_TEST_ENGINE is not set")
	}
	b, _ := filepath.Abs(dir)
	return engine{dir: b, home: t.TempDir()}
}
func TestNativeConfig(t *testing.T) {
	e := setupEngine(t)
	ctx := context.Background()
	d := initial()
	d.Feed, _ = parseFeed([]byte(example), "")
	d.Config.Mode = "tun"
	d.Config.Exclude = "demo.exe"
	cmd := e.command(ctx, "sing-box", "check", "-c", "stdin")
	cmd.Stdin = bytes.NewReader(routeConfig(d.Config, 18081, 18082, "example"))
	if b, err := cmd.CombinedOutput(); err != nil {
		t.Fatal(err, string(b))
	}
	list := d.nodes()
	for _, s := range []string{"trojan://demo@localhost:433?security=tls", "hy2://abc@localhost:8443?sni=example.org", "wireguard://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D@localhost:1234?publickey=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D&address=10.10.0.2%2F32", "vmess://" + base64.StdEncoding.EncodeToString([]byte(`{"v":"2","ps":"Demo","id":"11111111-1111-4111-8111-111111111111","add":"example.org","port":443,"net":"ws","tls":"tls","path":"/"}`)), `{"outbounds":[{"protocol":"socks","settings":{"servers":[{"address":"localhost","port":1080}]}}]}`} {
		n, ok := makeNode(s, "")
		if !ok {
			t.Fatal("bad fixture")
		}
		list = append(list, n)
	}
	jobs, err := e.convert(ctx, list, index(list), d.Config)
	if err != nil {
		t.Fatal(err)
	}
	for _, j := range jobs {
		t.Run(j.Node.Protocol, func(t *testing.T) {
			if len(j.Input) == 0 {
				t.Fatal("empty config")
			}
			cmd := e.command(ctx, "xray", "run", "-test", "-config", "stdin:")
			cmd.Stdin = bytes.NewReader(j.Input)
			if b, err := cmd.CombinedOutput(); err != nil {
				t.Fatal(string(b))
			}
		})
	}
}
func TestLocalTransport(t *testing.T) {
	// No live server. Confirm a local HTTP 204 across mixed -> SOCKS -> Xray -> local HTTP.
	e := setupEngine(t)
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests.Add(1); w.WriteHeader(204) }))
	defer server.Close()
	e.testURL = server.URL
	ctx, cancel := context.WithTimeout(context.Background(), 18*time.Second)
	defer cancel()
	n, _ := makeNode("socks://127.0.0.1:9#Local", "")
	s := initial().Config
	s.Mode = "local"
	s.Port = freePort()
	jobs, err := e.convert(ctx, []Node{n}, index([]Node{n}), s)
	if err != nil {
		t.Fatal(err)
	}
	l := &link{port: jobs[0].Port}
	defer l.close()
	if l.upstream, err = e.xray(ctx, jobs[0]); err != nil {
		t.Fatal(err)
	}
	if err = e.route(ctx, l, s); err != nil {
		t.Fatal(err)
	}
	if _, err = e.check(ctx, s.Port, 3000); err != nil {
		t.Fatal(err)
	}
	if requests.Load() != 1 {
		t.Fatal(requests.Load())
	}
	time.Sleep(250 * time.Millisecond)
	u, v, err := l.counts()
	if err != nil || u+v == 0 {
		t.Fatalf("stats %d/%d %v", u, v, err)
	}
	l.close()
	if !portFree(s.Port) {
		t.Fatal("port locked")
	}
}
func TestLocalUpstream(t *testing.T) {
	// Validate a real SOCKS handshake against a fake loopback peer only.
	e := setupEngine(t)
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(5 * time.Second))
		buf := make([]byte, 512)
		if _, err = io.ReadFull(c, buf[:2]); err != nil {
			return
		}
		io.ReadFull(c, buf[:int(buf[1])])
		c.Write([]byte{5, 0})
		io.ReadFull(c, buf[:4])
		size := 4
		if buf[3] == 3 {
			io.ReadFull(c, buf[:1])
			size = int(buf[0])
		}
		io.ReadFull(c, buf[:size+2])
		c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
		c.Read(buf)
		fmt.Fprint(c, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
	}()
	n, _ := makeNode("socks://"+ln.Addr().String(), "")
	s := initial().Config
	s.Bypass = false
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	jobs, err := e.convert(ctx, []Node{n}, index([]Node{n}), s)
	if err != nil {
		t.Fatal(err)
	}
	var cfg obj
	json.Unmarshal(jobs[0].Input, &cfg)
	delete(cfg, "routing")
	delete(cfg, "dns")
	jobs[0].Input, _ = json.Marshal(cfg)
	p, err := e.xray(ctx, jobs[0])
	if err != nil {
		t.Fatal(err)
	}
	defer p.stop()
	e.testURL = "http://192.0.2.1/generate_204"
	if _, err = e.check(ctx, jobs[0].Port, 3500); err != nil {
		t.Fatal(err)
	}
}
