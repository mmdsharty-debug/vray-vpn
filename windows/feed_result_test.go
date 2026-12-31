package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

// An empty authenticated catalog is valid. R1 sent no reason. Neither
// the local profile nor the old remote route should make the sync look full.
func TestPanelReturnsNoServers(t *testing.T) {
	a, err := openApp(t.TempDir(), "")
	if err != nil {
		t.Fatal(err)
	}
	if err := a.Import("socks://localhost:9001#Personal", ""); err != nil {
		t.Fatal(err)
	}
	if err := changeMode(a, "service", primary, true); err != nil {
		t.Fatal(err)
	}
	a.d.Device.Status = "active"
	a.lease = lease{a.d.Device.ID, strings.Repeat("c", 64), time.Now().Add(time.Minute)}
	body := demoCatalog
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/api/v1/windows/catalog" {
			t.Error("unexpected fallback")
		}
		return response(r, 200, body)
	})
	syncNow(t, a)
	if a.d.Feed.serverCount() != 1 || a.syncSeq != 1 {
		t.Fatal("missing initial catalog")
	}
	for reason, want := range map[string]string{"": "پنل هیچ سروری", "not_selected": "انتخاب نکرده", "isp": "همهٔ اپراتورها", "unavailable": "سهمیه", "untrusted": "پنل هیچ سروری"} {
		body = `{"configs":[],"modes":[],"chains":[],"empty_reason":"` + reason + `"}`
		if reason == "" {
			body = `{"configs":[],"modes":[],"chains":[]}`
		}
		syncNow(t, a)
		if a.problem != "" || a.d.Device.Status != "active" || a.d.Updated == 0 || len(a.d.Feed.Nodes) != 0 || len(a.d.Local) != 1 {
			t.Fatal("empty result failed to replace stale remote catalog", reason)
		}
		var snap struct {
			Library struct {
				RemoteCount  int
				EmptyMessage string
			}
		}
		if err := json.Unmarshal([]byte(a.Snapshot(-1)), &snap); err != nil || snap.Library.RemoteCount != 0 || !strings.Contains(snap.Library.EmptyMessage, want) {
			t.Fatal("incorrect status", reason, err, snap)
		}
		if !strings.Contains(a.timings[0], want) {
			t.Fatal("incorrect sync event")
		}
	}
	reopened, err := openApp(a.engine.home, "")
	if err != nil || reopened.d.emptyMessage() == "" {
		t.Fatal("status not restored")
	}
	body = demoCatalog
	syncNow(t, a)
	if a.d.emptyMessage() != "" || a.d.Feed.serverCount() != 1 || a.problem != "" || a.syncSeq != 7 {
		t.Fatal("valid response must clear warning")
	}
	body = `{"configs":null}`
	syncNow(t, a)
	if a.d.Feed.serverCount() != 1 || a.syncSeq != 7 || a.problem == "" {
		t.Fatal("malformed response was treated as successful")
	}
}
func TestServerCountDoesNotIncludeHops(t *testing.T) {
	f := Feed{Nodes: []Node{{ID: "a"}, {ID: "b"}, {ID: "chain:a", Hops: []string{"a", "b"}}, {ID: "local", Local: true}}}
	if f.serverCount() != 2 {
		t.Fatal(f.serverCount())
	}
}
