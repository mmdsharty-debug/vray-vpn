package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"
	"time"
)

func TestWarpPlan(t *testing.T) {
	for in, want := range map[string]string{
		"162.159.192.1:2408": "162.159.192.1:443", "162.159.192.1": "162.159.192.1:443",
		"engage.cloudflareclient.com": "engage.cloudflareclient.com:443",
		"[2606:4700::1]":              "[2606:4700::1]:443", "[2606:4700::1]:4500": "[2606:4700::1]:4500",
	} {
		got, ok := normalizedPeer(in, true)
		if !ok || got != want {
			t.Errorf("%s => %s, expected %s", in, got, want)
		}
	}
	for _, bad := range []string{"https://example.com", "999.1.1.1:443", "host.example:0", "host.example:65536", "1.2.3.4:", "[bad]", "2606:4700::1", "bad_name:443", "example.org:9:9"} {
		if _, ok := normalizedPeer(bad, true); ok {
			t.Errorf("accepted %q", bad)
		}
	}
	d := initial()
	d.Feed.Warp.Endpoint = "192.0.2.1:2408"
	plan := warpPlan(d)
	if len(plan) != 4 || plan[0].Peer != "192.0.2.1:443" || plan[0].H2 || plan[1].Peer != "" || !plan[3].H2 {
		t.Fatal(plan)
	}
	d.LastWarp = &plan[3]
	if warpPlan(d)[0] != plan[3] {
		t.Fatal("did not reuse working transport")
	}
	d.Config.H2 = true
	d.Config.Endpoint = "[2001:db8::1]:8443"
	if got := warpPlan(d); !slices.Equal(got, []warpAttempt{{"[2001:db8::1]:8443", true}}) {
		t.Fatal(got)
	}
}

func TestChainAfterRefresh(t *testing.T) {
	a, _ := openApp(t.TempDir(), "")
	if err := a.Import("socks://127.0.0.1:3300#One\nsocks://127.0.0.1:3301#Two", ""); err != nil {
		t.Fatal(err)
	}
	a.d.Feed, _ = parseFeed([]byte(example), "")
	first, second := a.d.Local[0].ID, a.d.Local[1].ID
	if err := a.Chain("", "via panel", []string{first, "b"}); err != nil {
		t.Fatal(err)
	}
	if err := a.Rename(first, "Renamed"); err != nil {
		t.Fatal(err)
	}
	a.d.clearRemote()
	var s struct {
		Library struct{ Nodes, Broken []Node }
	}
	if err := json.Unmarshal([]byte(a.Snapshot(-1)), &s); err != nil {
		t.Fatal(err)
	}
	if len(s.Library.Broken) != 1 || len(s.Library.Nodes) != 2 || s.Library.Nodes[0].Name != "Renamed" {
		t.Fatal("lost suspended chain")
	}
	if err := a.Chain(s.Library.Broken[0].ID, "fixed", []string{first, second}); err != nil || len(a.d.nodes()) != 3 {
		t.Fatal("repair", err)
	}
}

func TestNativeLifecycle(t *testing.T) {
	e := setupEngine(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) }))
	defer server.Close()
	a, err := openApp(e.home, e.dir)
	if err != nil {
		t.Fatal(err)
	}
	a.engine.testURL = server.URL
	a.validate = a.engine.validatePanel
	a.d.Config.Mode = "local"
	a.d.Config.Port = freePort()
	port := a.d.Config.Port
	if err = a.Import("vless://invalid", ""); err == nil {
		t.Fatal("accepted unusable profile")
	}
	if err = a.Import("socks://127.0.0.1:5555#Gaming\nsocks://127.0.0.1:5556#Gaming2", ""); err != nil {
		t.Fatal(err)
	}
	if err = a.Connect("mode:gaming"); err != nil {
		t.Fatal(err)
	}
	defer a.shutdown()
	deadline := time.Now().Add(20 * time.Second)
	for {
		a.mu.Lock()
		phase, problem, up, down := a.phase, a.problem, a.up, a.down
		a.mu.Unlock()
		if phase == "online" && up+down > 0 {
			break
		}
		if phase == "idle" || time.Now().After(deadline) {
			t.Fatal(phase, problem)
		}
		time.Sleep(40 * time.Millisecond)
	}
	if portFree(port) {
		t.Fatal("port not listening")
	}
	if _, err = a.engine.check(context.Background(), port, 2000); err != nil {
		t.Fatal(err)
	}
	a.shutdown()
	if a.phase != "idle" || a.problem != "" || a.d.TotalUp+a.d.TotalDown <= 0 || !portFree(port) {
		t.Fatal("session cleanup", a.problem)
	}
}
