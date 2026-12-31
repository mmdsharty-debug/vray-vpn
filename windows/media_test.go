package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func mediaApp(t *testing.T, video bool) *App {
	t.Helper()
	a := auditService(t, 1)
	fixture := strings.ReplaceAll(adFixture, "art.png", "photo.jpg")
	if video {
		fixture = strings.Replace(fixture, "photo.jpg", "movie.mp4", 1)
		fixture = strings.Replace(fixture, `"startup_media_type":"image"`, `"startup_media_type":"video"`, 1)
	}
	var raw map[string]any
	if err := json.Unmarshal([]byte(fixture), &raw); err != nil {
		t.Fatal(err)
	}
	buttons := raw["promo_buttons"].([]any)
	raw["promo_buttons"] = append(buttons,
		obj{"target": "both", "id": "zero", "enabled": true, "text": "VrayVPN", "colored": true, "color": "#ac23fa", "height_dp": 50, "width_dp": 0, "shape": "pill"},
		obj{"target": "both", "id": "small", "enabled": true, "text": "دریافت اشتراک", "width_dp": 24, "height_dp": 30},
		obj{"target": "both", "id": "image", "enabled": true, "image_url": "https://media.example/photo.jpg"})
	wire, _ := json.Marshal(raw)
	a.d.Feed.Panel = true
	a.d.Feed.Ads = catalogAds(wire)
	a.syncSeq = 3
	return a
}

func TestMediaAccessAndTypes(t *testing.T) {
	a := mediaApp(t, false)
	h := newMediaHandler(a)
	hits := 0
	payload := "\xff\xd8\xfftest"
	h.client.Transport = mockClient(func(req *http.Request) (*http.Response, error) {
		hits++
		if req.URL.String() != "https://media.example/photo.jpg" || len(req.Header) != 1 || req.Header.Get("Accept") == "" {
			t.Error("wrong target or headers")
		}
		return response(req, 200, payload)
	})
	serve := func(path string, key bool, want int) {
		t.Helper()
		req := httptest.NewRequest("GET", "http://app.test/_campaign/"+path, nil)
		if key {
			req.Header.Set("X-Vray-Media", "1")
		}
		req.Header.Set("Cookie", "test")
		req.Header.Set("Authorization", "Bearer fixture")
		recorder := httptest.NewRecorder()
		h.ServeHTTP(recorder, req)
		if recorder.Code != want {
			t.Fatal(path, recorder.Code, want)
		}
		if want == 200 && (recorder.Body.String() != payload || recorder.Header().Get("Content-Type") != "image/jpeg" || !strings.Contains(recorder.Header().Get("Cache-Control"), "no-store")) {
			t.Fatal("media response")
		}
	}
	serve("start?seq=3", false, 404)
	serve("start?seq=1", true, 403)
	serve("unknown?seq=3", true, 403)
	serve("0?seq=3", true, 403)
	serve("start?seq=3&url=https://ignored.example", true, 200)
	serve("1?seq=3", true, 200)
	payload = "<html>unsupported response</html>"
	serve("start?seq=3", true, 415)
	payload = strings.Repeat("x", imageLimit+1)
	serve("start?seq=3", true, 413)
	a.phase = "online"
	serve("start?seq=3", true, 403)
	a.phase = "idle"
	a.d.Device.Status = "revoked"
	serve("start?seq=3", true, 403)
	a.d.Access = "personal"
	serve("start?seq=3", true, 403)
	if hits != 4 {
		t.Fatal("unexpected media contact", hits)
	}
}
func TestMediaDestinations(t *testing.T) {
	for _, s := range []string{"127.0.0.1", "::1", "10.0.0.1", "169.254.169.254", "::ffff:10.0.0.1", "100.64.1.2", "fe80::1", "fc00::1", "224.0.0.1"} {
		if publicMediaIP(netip.MustParseAddr(s)) {
			t.Fatal("nonpublic destination", s)
		}
	}
	for _, raw := range []string{"https://localhost/a", "https://example.test:8080/a", "http://media.example/a", "https://user@media.example/a"} {
		if mediaURL(raw) {
			t.Fatal(raw)
		}
	}
	h := newMediaHandler(mediaApp(t, true))
	r := httptest.NewRequest("GET", "https://cdn.example/path", nil)
	r.Header.Set("Referer", "https://example.test/secret")
	if err := h.client.CheckRedirect(r, nil); err != nil || r.Header.Get("Referer") != "" {
		t.Fatal("redirect headers")
	}
	if h.client.CheckRedirect(httptest.NewRequest("GET", "https://127.0.0.1/path", nil), nil) == nil {
		t.Fatal("redirect destination")
	}
}

// Only the standalone UI test binary runs this fixture. It never dials the
// internet or reads profiles. The production Wails handler has no listener.
func TestMediaBrowser(t *testing.T) {
	dir := os.Getenv("VRAY_TEST_MEDIA_DIR")
	if dir == "" {
		t.Skip("tests/ads_ui.py")
	}
	a := mediaApp(t, os.Getenv("VRAY_TEST_MEDIA_VIDEO") == "1")
	h := newMediaHandler(a)
	h.client.Transport = mockClient(func(req *http.Request) (*http.Response, error) {
		name := strings.TrimPrefix(req.URL.Path, "/")
		if req.URL.Host != "media.example" || (name != "photo.jpg" && name != "movie.mp4") {
			return response(req, 404, "")
		}
		b, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			return nil, err
		}
		return response(req, 200, string(b))
	})
	mux := http.NewServeMux()
	mux.Handle("/_campaign/", h)
	mux.Handle("/static/", http.StripPrefix("/static/", http.FileServer(http.Dir("frontend"))))
	srv := httptest.NewServer(mux)
	defer srv.Close()
	if err := json.NewEncoder(os.Stdout).Encode(obj{"origin": srv.URL, "snapshot": a.Snapshot(-1)}); err != nil {
		t.Fatal(err)
	}
	var wait [1]byte
	os.Stdin.Read(wait[:])
}

func TestMediaDimensionsAndStatus(t *testing.T) {
	for _, item := range []struct{ from, to, want string }{
		{"https://media.example/art.png", "https://media.example/first photo.jpg", ""},
		{"https://media.example/art.png", "http://media.example/photo.jpg", "url"},
		{`"startup_target":"windows"`, `"startup_target":"android"`, "platform"},
		{`"startup_media_type":"image"`, `"startup_media_type":"audio"`, "kind"},
		{`"startup_enabled":true`, `"startup_enabled":false`, "inactive"},
	} {
		raw := json.RawMessage(strings.Replace(adFixture, item.from, item.to, 1))
		if startupStatus(raw) != item.want {
			t.Fatal(item.want)
		}
		got := string(catalogAds(raw))
		if strings.Contains(got, `"width_dp":0`) || strings.Contains(got, `"height_dp":0`) {
			t.Fatal("unset size serialized as zero")
		}
		if item.want == "" && !strings.Contains(got, "first%20photo.jpg") {
			t.Fatal("space not escaped")
		}
	}
}
