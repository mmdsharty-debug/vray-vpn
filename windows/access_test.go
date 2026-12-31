package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const testKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

const privateExample = `{
 "modes":[{"slug":"cinema","title":"سینما","icon":"🎬"},{"slug":"cinema","title":"duplicate"},{"slug":"bad:slug","title":"x"}],
 "configs":[
 {"id":"a","country_code":"DE","name":"Berlin","raw_content":"socks://127.0.0.1:8001","smart_ok":false,"peer_group_name":"Europe","modes":"gaming, cinema"},
 {"id":"b","country_code":"NL","name":"سینما ۲","raw_content":"socks://127.0.0.1:8002"},
 {"id":"c","country_code":"TR","name":"Other","raw_content":"socks://127.0.0.1:8003"}],
 "chains":[{"id":"ab","name":"Europe","config_ids":["a","b"],"flags":[false,"✈️","extra"]}],
 "warp":{"enabled":false},"ping_timeout_ms":3500,"ping_test_max_ms":12000}`

func encryptedTestFeed(key, data string) string {
	raw, _ := hex.DecodeString(key)
	block, _ := aes.NewCipher(raw)
	g, _ := cipher.NewGCM(block)
	iv := make([]byte, g.NonceSize())
	rand.Read(iv)
	envelope, _ := json.Marshal(obj{"alg": "AES-256-GCM", "iv": iv, "payload": g.Seal(nil, iv, []byte(data), nil), "ts": 1234567890})
	return string(envelope)
}

func savePanel(a *App, url, key string, windows, forget bool) error {
	data, _ := json.Marshal(obj{"Config": a.d.Config, "URL": url, "Key": key, "Windows": windows, "Forget": forget})
	return a.Save(string(data))
}

func TestPrivateTLS(t *testing.T) {
	// Match the supplied backend contract over a real local HTTPS connection.
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.URL.RequestURI() != "/api/v1/configs?isp=mci" || r.Header.Get(windowsHeader) != testKey || r.Header.Get("Accept") != desktopAccept || !strings.Contains(r.Header.Get("Cache-Control"), "no-store") {
			t.Error("unexpected private request")
			w.WriteHeader(401)
			return
		}
		w.Header().Set("Cache-Control", "private, no-store")
		w.Write([]byte(encryptedTestFeed(testKey, privateExample)))
	}))
	defer server.Close()
	old := http.DefaultTransport
	http.DefaultTransport = server.Client().Transport
	defer func() { http.DefaultTransport = old }()
	a, err := openApp(t.TempDir(), "")
	if err != nil {
		t.Fatal(err)
	}
	a.autoSync()
	if a.done != nil {
		t.Fatal("attempted sync without key")
	}
	a.d.Config.ISP = "mci"
	if err = savePanel(a, server.URL+"/api/v1/configs", testKey, true, false); err != nil {
		t.Fatal(err)
	}
	a.autoSync()
	waitSync(t, a)
	if a.problem != "" || a.d.Feed.ISP != "mci" || len(a.d.Feed.Nodes) != 4 || a.d.Feed.Warp.Enabled {
		t.Fatal("private sync", a.problem)
	}
	snap := a.Snapshot(-1)
	if strings.Contains(snap, testKey) || strings.Contains(snap, "socks://") {
		t.Fatal("credential in snapshot")
	}
	b, err := openApp(a.engine.home, "")
	if err != nil || b.d.WindowsKey != testKey || len(b.d.Feed.Nodes) != 4 {
		t.Fatal("restart")
	}
	nodes := b.d.nodes()
	if len(b.d.Feed.Modes) != 5 || len(nodes[3].Flags) != 2 || nodes[3].Flags[0] != "" || nodes[3].Flags[1] != "✈️" || nodes[0].GroupName != "Europe" {
		t.Fatal("metadata")
	}
	pool := candidates("mode:cinema", nodes, map[string]int{"b": 10, "a": 40, "c": 1})
	if len(pool) != 2 || pool[0].ID != "b" || pool[1].ID != "a" {
		t.Fatal("mode selection")
	}
	if len(candidates("auto", nodes, nil)) != 2 {
		t.Fatal("smart permission")
	}
}

func TestCredentialScope(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	for _, bad := range []string{"http://test.example/api/v1/configs", "https://user@test.example/api/v1/configs", "https://example.com/api/v1/configs?token=xx", "https://example.org/configs.enc", github} {
		if savePanel(a, bad, testKey, true, false) == nil {
			t.Fatal("invalid panel URL", bad)
		}
	}
	if savePanel(a, primary, "abc", true, false) == nil {
		t.Fatal("short key")
	}
	if err := savePanel(a, primary, testKey, true, false); err != nil {
		t.Fatal(err)
	}
	if err := a.Import("socks://127.0.0.1:8080#Laptop", ""); err != nil {
		t.Fatal(err)
	}
	calls := 0
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.String() != primary {
			t.Error("unexpected fallback")
		}
		response, _ := response(r, 302, "")
		response.Header.Set("Location", "https://unrelated.example/api/v1/configs")
		return response, nil
	})
	if _, err := syncSource(context.Background(), a.d, func(string) {}, nil); err == nil || calls != 1 {
		t.Fatal("redirect or downgrade")
	}
	a.d.Feed, _ = parseFeed([]byte(example), "")
	a.d.Reports = []Report{{ID: uid()}}
	if err := savePanel(a, "https://new.example/api/v1/configs", "", true, false); err != nil {
		t.Fatal(err)
	}
	if a.d.hasKey() || len(a.d.Feed.Nodes) != 0 || len(a.d.Reports) != 0 || len(a.d.Local) != 1 {
		t.Fatal("endpoint did not reset credentials/cache")
	}
	if _, err := syncSource(context.Background(), a.d, func(string) {}, nil); !errors.Is(err, needKey) || calls != 1 {
		t.Fatal("missing key sent")
	}
}

func TestPrivateResponses(t *testing.T) {
	for _, test := range []struct {
		name    string
		status  int
		body    string
		count   int
		key     bool
		problem string
	}{
		{"unknown", 401, "", 0, false, invalidKey.Error()},
		{"revoked", 403, "", 0, false, revokedKey.Error()},
		{"down", 503, "", 4, true, "HTTP 503"},
		{"plaintext", 200, example, 4, true, badPrivate.Error()},
		{"wrong key", 200, encryptedTestFeed(strings.Repeat("a", 64), privateExample), 4, true, badPrivate.Error()},
		{"empty", 200, encryptedTestFeed(testKey, `{"configs":[],"warp":{"enabled":false}}`), 0, true, ""},
	} {
		t.Run(test.name, func(t *testing.T) {
			a, _ := openApp(t.TempDir(), "")
			a.Import("socks://127.0.0.1:8080#Own", "")
			a.d.WindowsKey = testKey
			a.d.Feed, _ = parseFeed([]byte(example), "")
			calls := 0
			mockPanel(t, func(r *http.Request) (*http.Response, error) { calls++; return response(r, test.status, test.body) })
			a.autoSync()
			waitSync(t, a)
			if calls != 1 || a.d.hasKey() != test.key || len(a.d.Feed.Nodes) != test.count || len(a.d.Local) != 1 || !strings.Contains(a.problem, test.problem) || strings.Contains(a.problem, testKey) {
				t.Fatal(calls, a.problem)
			}
			if test.name == "empty" && (a.d.Feed.Warp.Enabled || a.problem != "") {
				t.Fatal("empty list ignored")
			}
			if !test.key {
				again, _ := openApp(a.engine.home, "")
				if again.d.hasKey() || len(again.d.nodes()) != 1 {
					t.Fatal("revocation not persisted")
				}
			}
		})
	}
}

func TestLegacyMigration(t *testing.T) {
	home := t.TempDir()
	data, _ := json.Marshal(obj{"Key": testKey, "Config": initial().Config, "URL": primary})
	raw, err := protect(data, true)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(home, "library.dat"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	a, err := openApp(home, "")
	if err != nil || a.d.Windows || !a.d.hasKey() {
		t.Fatal("migration", err)
	}
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		if r.Header.Get(windowsHeader) != "" {
			t.Fatal("legacy key was forwarded")
		}
		return response(r, 200, encryptedTestFeed(testKey, example))
	})
	if _, err := syncSource(context.Background(), a.d, func(string) {}, nil); err != nil {
		t.Fatal(err)
	}
	if err := savePanel(a, primary, "", true, false); err != nil || a.d.hasKey() || a.d.Key != "" {
		t.Fatal("legacy credential reused")
	}
}

func TestOptInInstall(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	n := Node{ID: uid()}
	a.d.Config.Usage = true
	a.d.record(n, 123, 456)
	if a.d.Reports[0].InstallID != "" {
		t.Fatal("identifier without consent")
	}
	a.d.Config.ShareInstall = true
	a.d.record(n, 123, 456)
	a.d.record(n, 123, 456)
	if a.d.InstallID == "" || a.d.Reports[1].InstallID != a.d.Reports[2].InstallID {
		t.Fatal("unstable identifier")
	}
	a.d.Config.ShareInstall = false
	if err := savePanel(a, primary, "", true, false); err != nil {
		t.Fatal(err)
	}
	if a.d.InstallID != "" || a.d.Reports[1].InstallID != "" {
		t.Fatal("identifier retained")
	}
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		if r.Header.Get(windowsHeader) != "" || r.URL.String() != usageURL(primary) {
			t.Error("usage request")
		}
		return response(r, 200, "")
	})
	a.d.flush(context.Background())
	if len(a.d.Reports) > 0 {
		t.Fatal("pending usage")
	}
}
