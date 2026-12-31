package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

const adFixture = `{"startup_target":"windows","startup_enabled":true,"startup_media_type":"image",
 "startup_media_url":"https://media.example/art.png","startup_click_url":"https://win.example/start",
 "startup_duration_seconds":12,"startup_close_after_seconds":0,"startup_max_total_shows":1,
 "startup_show_countdown":false,"promo_buttons":[
 {"id":"a","enabled":true,"target":"android","text":"phone","click_url":"https://mobile.example/"},
 {"id":"b","enabled":true,"target":"windows","text":"ویندوز","click_url":"https://win.example/info","shape":"pill","token":"sensitive"},
 {"id":"c","enabled":true,"target":"both","text":"مشترک","image_url":"https://media.example/art.png"},
 {"id":"d","enabled":true,"target":"both","text":"unsafe","click_url":"javascript:alert(1)"},
 {"id":"e","enabled":false,"target":"windows","click_url":"https://draft.example/"}
 ],"secret":"sensitive","promo_click_url":"https://mobile.example/"}`

func withAdFixture(ads string) string {
	return strings.TrimSuffix(demoCatalog, "}") + `,"ads":` + ads + `,"popup":{"title":"not allowed"},"warp":{"endpoint":"not allowed"},"ping_timeout_ms":99999}`
}
func TestServiceAds(t *testing.T) {
	a := auditService(t, 1)
	data := withAdFixture(adFixture)
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		if !strings.HasSuffix(r.URL.Path, "/catalog") {
			t.Error("unexpected request")
		}
		return response(r, 200, data)
	})
	syncNow(t, a)
	snap := a.Snapshot(-1)
	for _, key := range []string{"sensitive", "phone", "mobile.example", "draft.example", "not allowed", "unsafe", a.d.Device.Secret, a.lease.Token} {
		if strings.Contains(snap, key) {
			t.Fatal("private or excluded field reached the UI")
		}
	}
	if !strings.Contains(snap, "ویندوز") || !strings.Contains(snap, "مشترک") || !a.promotionAllowed("https://win.example/info") || !a.promotionAllowed("https://win.example/start") || a.promotionAllowed("https://mobile.example/") || a.promotionAllowed("https://draft.example/") {
		t.Fatal("target/link policy")
	}
	reopened, err := openApp(a.engine.home, "")
	if err != nil || reopened.d.Feed.Ads != nil || len(reopened.d.Feed.Nodes) != 1 {
		t.Fatal("unexpected saved catalog")
	}
	data = demoCatalog
	syncNow(t, a)
	if a.d.Feed.Ads != nil || a.promotionAllowed("https://win.example/info") {
		t.Fatal("campaign removed but still visible")
	}
}
func TestAdsOptionalAndIsolated(t *testing.T) {
	for _, bad := range []string{`null`, `{}`, `[]`, `{"promo_buttons":{}}`, `{"startup_enabled":true,"startup_target":"android","startup_media_type":"image","startup_media_url":"https://mobile.example/a"}`, `{"promo_buttons":[{"target":"unknown","enabled":true,"id":"example","text":"x"}]}`, `{"text":"` + strings.Repeat("x", 513<<10) + `"}`} {
		f, err := parsePayload([]byte(withAdFixture(bad)), true, true)
		if err != nil || len(f.Nodes) != 1 || f.Ads != nil {
			t.Fatal("invalid ads affected routes", err)
		}
	}
	for _, raw := range []string{"http://media.example/a", "javascript:void(0)", "https://user@media.example/", "https://127.0.0.1/", "https://[::1]/", "https://localhost/", "https://10.1.1.2/", "https://169.254.169.254/", "https://[::ffff:127.0.0.1]/"} {
		if adHTTPS(raw) {
			t.Fatal("url accepted", raw)
		}
	}
}
func TestLegacyTargeting(t *testing.T) {
	raw := legacyAds(json.RawMessage(strings.Replace(adFixture, `"startup_target":"windows"`, `"startup_target":"android"`, 1)))
	for _, s := range []string{"mobile.example", "win.example/start", "draft.example"} {
		if strings.Contains(string(raw), s) {
			t.Fatal("excluded link", s)
		}
	}
	if !strings.Contains(string(raw), "win.example/info") {
		t.Fatal("legacy targeting")
	}
}
