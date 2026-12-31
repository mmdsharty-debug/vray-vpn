package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"testing"
	"time"
)

func auditService(t *testing.T, count int) *App {
	t.Helper()
	a, err := openApp(t.TempDir(), "")
	if err != nil {
		t.Fatal(err)
	}
	if err = changeMode(a, "service", "https://panel.example/api/v1/configs", true); err != nil {
		t.Fatal(err)
	}
	a.d.Device.Status = "active"
	a.d.Device.Expires = time.Now().Add(time.Hour).Unix()
	a.lease = lease{a.d.Device.ID, strings.Repeat("a", 64), time.Now().Add(time.Minute)}
	for i := 0; i < count; i++ {
		a.d.Feed.Nodes = append(a.d.Feed.Nodes, Node{ID: uid(), Smart: true, Eligible: true, Name: "test", Type: "uri", Deferred: true})
	}
	a.d.Updated = time.Now().Unix()
	return a
}

func TestAuditAccessDenied(t *testing.T) {
	for _, tc := range []struct {
		path string
		code int
		want string
	}{{"resolve", 403, "revoked"}, {"check", 410, "expired"}, {"catalog", 423, "pending"}, {"resolve", 401, "unknown"}} {
		t.Run(tc.want, func(t *testing.T) {
			a := auditService(t, 1)
			a.ping[a.d.Feed.Nodes[0].ID] = 42
			var calls int
			mockPanel(t, func(r *http.Request) (*http.Response, error) {
				if strings.HasSuffix(r.URL.Path, "/session") {
					return response(r, 200, `{"token":"`+strings.Repeat("c", 64)+`","ttl":900,"expires":2000000000}`)
				}
				calls++
				return response(r, tc.code, "")
			})
			err := a.withAccess(context.Background(), a.d, tc.path, obj{}, &obj{})
			if err == nil || a.d.Device.Status != tc.want || a.lease.Token != "" || len(a.d.Feed.Nodes) != 0 || len(a.ping) != 0 {
				t.Fatalf("status %s, cached=%d, retained lease=%t", a.d.Device.Status, len(a.d.Feed.Nodes), a.lease.Token != "")
			}
			if (tc.code == 401 && calls != 2) || (tc.code != 401 && calls != 1) {
				t.Fatal(calls)
			}
			reopened, e := openApp(a.engine.home, "")
			if e != nil || reopened.d.Device.Status != tc.want || reopened.d.Device.ID != a.d.Device.ID {
				t.Fatal("state not persisted", e)
			}
		})
	}
}
func TestAuditTransientErrorPreservesCatalog(t *testing.T) {
	for _, code := range []int{404, 429, 503} {
		t.Run(http.StatusText(code), func(t *testing.T) {
			a := auditService(t, 1)
			mockPanel(t, func(r *http.Request) (*http.Response, error) { return response(r, code, "") })
			if err := a.withAccess(context.Background(), a.d, "resolve", obj{}, &obj{}); err == nil || len(a.d.Feed.Nodes) != 1 || a.d.Device.Status != "active" {
				t.Fatal("lost cache")
			}
		})
	}
}
func TestAuditInvalidSession(t *testing.T) {
	for _, tc := range []struct {
		name         string
		ttl, expires int64
	}{
		{"expired", 900, 1}, {"zero-lifetime", 0, time.Now().Add(time.Hour).Unix()}, {"oversized", 901, time.Now().Add(time.Hour).Unix()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			a := auditService(t, 1)
			a.lease = lease{}
			calls := 0
			mockPanel(t, func(r *http.Request) (*http.Response, error) {
				calls++
				if strings.HasSuffix(r.URL.Path, "/session") {
					b, _ := json.Marshal(obj{"token": strings.Repeat("b", 64), "ttl": tc.ttl, "expires": tc.expires})
					return response(r, 200, string(b))
				}
				return response(r, 200, "{}")
			})
			err := a.withAccess(context.Background(), a.d, "catalog", obj{}, &obj{})
			if err == nil || calls != 1 || a.lease.Token != "" {
				t.Fatalf("invalid session accepted, %d calls", calls)
			}
		})
	}
}
func TestAuditQuickLimit(t *testing.T) {
	a := auditService(t, 9)
	var requests int
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		requests++
		var b struct{ IDs []string }
		if json.NewDecoder(r.Body).Decode(&b) != nil || len(b.IDs) > 5 || len(b.IDs) == 0 {
			t.Error("wrong group")
		}
		return response(r, 403, "")
	})
	if err := a.Measure([]string{"quick:" + a.d.Feed.Nodes[0].ID}); err != nil {
		t.Fatal(err)
	}
	waitSync(t, a)
	if requests != 1 || a.problem != deviceRevoked.Error() {
		t.Fatalf("requests=%d %s", requests, a.problem)
	}
}
func TestAuditLocalSelection(t *testing.T) {
	n := Node{ID: "local", Local: true, Group: "same", Raw: "socks://localhost"}
	other := Node{ID: uid(), Group: "same", Deferred: true}
	if len(candidates(n.ID, []Node{n, other}, nil)) != 1 {
		t.Fatal("personal selection includes service peer")
	}
}
func TestAuditChangeISP(t *testing.T) {
	a := auditService(t, 1)
	a.d.Config.Usage = true
	c := a.d.Config
	c.ISP = "mci"
	old := a.d.Device
	a.d.Reports = []Report{{ID: uid()}}
	b, _ := json.Marshal(obj{"Access": "service", "Config": c, "URL": a.d.URL})
	if err := a.Save(string(b)); err != nil {
		t.Fatal(err)
	}
	if len(a.d.Feed.Nodes) > 0 || a.d.Updated != 0 || a.d.Device != old || len(a.d.Reports) != 1 {
		t.Fatal("stale routes or lost device/report")
	}
}
func TestAuditShutdown(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	a.shutdown()
	if err := a.async("testing", func(context.Context, Data) error { return nil }); err == nil {
		t.Fatal("operation started after shutdown")
	}
}
func TestAuditPortAndCancel(t *testing.T) {
	e := setupEngine(t)
	a := auditService(t, 1)
	a.engine = e
	ctx, stop := context.WithCancel(context.Background())
	stop()
	_, _, err := a.selectRoute(ctx, a.d, []task{{Node: Node{ID: "warp"}}})
	if !errors.Is(err, context.Canceled) {
		t.Fatal("cancelled selection was accepted")
	}
}

func TestAuditLiveExpiry(t *testing.T) {
	e := setupEngine(t)
	a := auditService(t, 1)
	a.engine = e
	a.engine.testURL = "http://health.example.test/generate_204"
	a.d.Config.Mode = "local"
	a.d.Config.Port = freePort()
	port := a.d.Config.Port
	n := a.d.Feed.Nodes[0]
	uri, _, _ := testExit(t, "health.example.test")
	old := http.DefaultTransport
	mockPanel(t, func(r *http.Request) (*http.Response, error) {
		if r.URL.Hostname() == "127.0.0.1" {
			return old.RoundTrip(r)
		}
		if !strings.HasSuffix(r.URL.Path, "/resolve") {
			return response(r, 500, "")
		}
		b, _ := json.Marshal(obj{"routes": []obj{{"id": n.ID, "raw_content": uri}}})
		return response(r, 200, string(b))
	})
	a.d.Device.Expires = time.Now().Add(4 * time.Second).Unix()
	if err := a.Connect(n.ID); err != nil {
		t.Fatal(err)
	}
	defer a.shutdown()
	seen := false
	end := time.Now().Add(7 * time.Second)
	for time.Now().Before(end) {
		a.mu.Lock()
		phase, problem, status := a.phase, a.problem, a.d.Device.Status
		a.mu.Unlock()
		if phase == "online" {
			seen = true
		}
		if phase == "idle" {
			if !seen || status != "expired" || !strings.Contains(problem, deviceExpired.Error()) || !portFree(port) {
				t.Fatal(seen, status, problem)
			}
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("session still running past expiry")
}
