package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"
)

func changeMode(a *App, mode, endpoint string, consent bool) error {
	b, _ := json.Marshal(obj{"Access": mode, "URL": endpoint, "Config": a.d.Config, "Consent": consent})
	return a.Save(string(b))
}
func syncNow(t *testing.T, a *App) {
	t.Helper()
	if err := a.Sync(); err != nil {
		t.Fatal(err)
	}
	waitSync(t, a)
}

func TestDeviceLive(t *testing.T) {
	if os.Getenv("VRAY_DEVICE_TEST_API") == "" {
		t.Skip("start with the Rust device_lifecycle test")
	}
	target, e := url.Parse(os.Getenv("VRAY_DEVICE_TEST_API"))
	if e != nil || target.Hostname() != "127.0.0.1" {
		t.Fatal("requires local test API")
	}
	proxy := httptest.NewTLSServer(httputil.NewSingleHostReverseProxy(target))
	defer proxy.Close()
	old := http.DefaultTransport
	http.DefaultTransport = proxy.Client().Transport
	defer func() { http.DefaultTransport = old }()
	a, e := openApp(t.TempDir(), os.Getenv("VRAY_TEST_ENGINE"))
	if e != nil {
		t.Fatal(e)
	}
	if e = changeMode(a, "service", proxy.URL+"/api/v1/configs", true); e != nil {
		t.Fatal(e)
	}
	syncNow(t, a)
	if a.problem != "" || a.d.Device.Status != "active" || len(a.d.Feed.Nodes) != 1 {
		t.Fatal("catalog", a.problem)
	}
	if os.Getenv("VRAY_TEST_AD_TARGETS") == "1" {
		ui := a.Snapshot(-1)
		if !strings.Contains(ui, "https://media.example/start.png") || !strings.Contains(ui, "shared") || !a.promotionAllowed("https://win.example/") || strings.Contains(ui, "mobile.example") || strings.Contains(ui, a.lease.Token) {
			t.Fatal("targeted catalog ads")
		}
	}
	n := a.d.Feed.Nodes[0]
	if !n.Deferred || n.Raw != "" {
		t.Fatal("catalog contained connection credentials")
	}
	if err := a.checkAccess(context.Background(), a.d, n); err != nil {
		t.Fatal(err)
	}
	oldToken := a.lease.Token
	a.lease.Until = time.Time{}
	m := index(a.d.nodes())
	temp, e := a.materialize(context.Background(), a.d, []Node{n}, m)
	if e != nil || temp[n.ID].Raw != "socks://localhost:8077" || m[n.ID].Raw != "" || oldToken == a.lease.Token {
		t.Fatal("resolution/renewal", e)
	}
	if os.Getenv("VRAY_TEST_ENGINE") != "" {
		jobs, e := a.convert(context.Background(), a.d, []Node{n}, m)
		if e != nil || len(jobs) != 1 || len(jobs[0].Input) == 0 || jobs[0].Node.Raw != "" {
			t.Fatal("conversion", e)
		}
	}
	stored, e := openApp(a.engine.home, "")
	if e != nil || stored.d.Feed.Nodes[0].Raw != "" || stored.lease.Token != "" || stored.d.Device.ID != a.d.Device.ID {
		t.Fatal("saved state", e)
	}
	if err := a.Unregister(false); err != nil {
		t.Fatal(err)
	}
	waitSync(t, a)
	if a.problem != "" || a.d.Device.ID != "" || a.d.Access != "personal" || len(a.d.Feed.Nodes) != 0 {
		t.Fatal("deletion", a.problem)
	}
}

const dummyID = "bcfea2e4-e443-4839-9ff6-15b441bd8f81"
const demoCatalog = `{"configs":[{"id":"` + dummyID + `","name":"Gateway","protocol":"vless","input_type":"uri"}]}`

func TestDeviceConsentAndRecovery(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	calls, enroll, status := 0, 0, 423
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		calls++
		raw, _ := io.ReadAll(r.Body)
		if r.URL.Host != "panel.example" || r.URL.RawQuery != "" || r.Header.Get(windowsHeader) != "" || strings.Contains(string(raw), a.d.Device.Secret) {
			t.Error("wrong credential scope")
		}
		switch r.URL.Path {
		case "/api/v1/windows/enroll":
			enroll++
			if string(raw) != `{"id":"`+a.d.Device.ID+`"}` {
				t.Error("unexpected registration data")
			}
			return response(r, 200, string(raw))
		case "/api/v1/windows/session":
			if status != 200 {
				return response(r, status, "")
			}
			return response(r, 200, `{"token":"`+strings.Repeat("c", 64)+`","ttl":900,"expires":2000000000}`)
		case "/api/v1/windows/catalog":
			if status == 403 {
				return response(r, 401, "")
			}
			return response(r, 200, demoCatalog)
		case "/api/v1/windows/device":
			return response(r, 503, "")
		}
		return response(r, 500, "")
	})
	endpoint := "https://panel.example/api/v1/configs"
	a.autoSync()
	if err := changeMode(a, "service", endpoint, false); !errors.Is(err, consentRequired) || a.d.Device.ID != "" {
		t.Fatal("consent")
	}
	if err := changeMode(a, "service", strings.Replace(endpoint, "https", "http", 1), true); err == nil {
		t.Fatal("accepted HTTP")
	}
	if err := changeMode(a, "service", endpoint, true); err != nil || calls != 0 {
		t.Fatal(err, calls)
	}
	syncNow(t, a)
	id := a.d.Device.ID
	if a.d.Device.Status != "pending" || enroll != 1 || strings.Contains(a.Snapshot(-1), a.d.Device.Secret) {
		t.Fatal("pending")
	}
	status = 200
	syncNow(t, a)
	if a.d.Device.Status != "active" || strings.Contains(a.Snapshot(-1), a.lease.Token) || len(a.d.Feed.Nodes) != 1 {
		t.Fatal("active", a.problem)
	}
	if changeMode(a, "service", primary, true) == nil {
		t.Fatal("allowed changing panel with registration")
	}
	status = 403
	syncNow(t, a)
	if a.d.Device.Status != "revoked" || len(a.d.Feed.Nodes) != 0 || a.lease.Token != "" {
		t.Fatal("revocation", a.problem)
	}
	before := calls
	a.autoSync()
	if calls != before || a.cancel != nil {
		t.Fatal("automatic retry")
	}
	status = 410
	syncNow(t, a)
	if a.d.Device.Status != "expired" || enroll != 1 || a.d.Device.ID != id {
		t.Fatal("expiry reset identity")
	}
	if err := a.Unregister(false); err != nil {
		t.Fatal(err)
	}
	waitSync(t, a)
	if a.d.Device.ID != id || a.problem == "" {
		t.Fatal("lost credential after failed delete")
	}
	if err := a.Unregister(true); err != nil {
		t.Fatal(err)
	}
	waitSync(t, a)
	if a.d.Device.ID != "" || a.d.Access != "personal" {
		t.Fatal("local reset")
	}
}
func TestIndependentPersonal(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	calls := 0
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.String() != "https://mine.example/list" || r.Header.Get("Authorization") != "" || r.Header.Get(windowsHeader) != "" {
			t.Error("unexpected service request")
		}
		return response(r, 200, "socks://localhost:12345#Mine")
	})
	a.d.Config.Usage = true
	a.d.Config.ShareInstall = true
	a.d.Config.ISP = "mci"
	if err := changeMode(a, "personal", "", false); err != nil {
		t.Fatal(err)
	}
	a.autoSync()
	syncNow(t, a)
	if calls != 0 || a.d.Config.Usage || a.d.Config.ShareInstall || a.d.Config.ISP != "" {
		t.Fatal("personal privacy")
	}
	if err := changeMode(a, "personal", primary, false); err == nil {
		t.Fatal("accepted vendor URL")
	}
	endpoint := "https://mine.example/list"
	if err := changeMode(a, "personal", endpoint, false); err != nil {
		t.Fatal(err)
	}
	syncNow(t, a)
	if a.problem != "" || len(a.d.Feed.Nodes) != 1 {
		t.Fatal(a.problem)
	}
	if err := changeMode(a, "service", primary, true); err != nil || len(a.d.Feed.Nodes) != 0 {
		t.Fatal(err)
	}
	if err := changeMode(a, "personal", endpoint, false); err != nil {
		t.Fatal(err)
	}
	b, e := openApp(a.engine.home, "")
	if e != nil {
		t.Fatal(e)
	}
	b.autoSync()
	if calls != 1 || b.cancel != nil || len(b.d.Feed.Nodes) != 1 || b.d.Feed.Nodes[0].Name != "Mine" || b.d.Device.ID == "" {
		t.Fatal("personal subscription did not survive")
	}
}
func TestDeviceNoRedirect(t *testing.T) {
	v := device{ID: uid(), URL: primary, Secret: strings.Repeat("f", 64)}
	calls := 0
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		calls++
		res, _ := response(r, 307, "")
		res.Header.Set("Location", "https://other.example/")
		return res, nil
	})
	if v.request(context.Background(), "session", v.Secret, obj{}, &obj{}) == nil || calls != 1 {
		t.Fatal("redirect accepted")
	}
}
func TestRejectUnexpectedRoutes(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	if e := changeMode(a, "service", primary, true); e != nil {
		t.Fatal(e)
	}
	a.d.Device.Status = "active"
	a.lease = lease{a.d.Device.ID, strings.Repeat("c", 64), time.Now().Add(time.Minute)}
	f, _ := parsePayload([]byte(demoCatalog), true, true)
	for _, raw := range []string{`{"protocol":"freedom"}`, "javascript://untrusted", "socks://x:1\nsocks://y:2"} {
		mockPanel(t, func(r *http.Request) (*http.Response, error) {
			b, _ := json.Marshal(obj{"routes": []obj{{"id": dummyID, "raw_content": raw}}})
			return response(r, 200, string(b))
		})
		if _, e := a.materialize(context.Background(), a.d, f.Nodes, index(f.Nodes)); e == nil {
			t.Fatal("accepted invalid route")
		}
	}
}
