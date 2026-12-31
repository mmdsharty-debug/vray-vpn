package main

import (
	"context"
	"golang.org/x/sys/windows/registry"
	"os"
	"testing"
	"time"
)

// Only used in a disposable Windows user profile. The test binary also
// plays the part of the production pipe watcher.
func TestMain(m *testing.M) {
	if len(os.Args) == 2 && os.Args[1] == "--restore-on-exit" {
		if dir := os.Getenv("VRAY_TEST_WATCH_HOME"); dir != "" {
			watch(dir)
		}
		return
	}
	os.Exit(m.Run())
}
func TestIsolatedWindowsProxy(t *testing.T) {
	if os.Getenv("VRAY_TEST_ISOLATED_PROXY") != "1" {
		t.Skip("requires disposable Windows profile")
	}
	e := setupEngine(t)
	t.Setenv("VRAY_TEST_WATCH_HOME", e.home)
	k, err := registry.OpenKey(registry.CURRENT_USER, proxyKey, registry.QUERY_VALUE)
	if err != nil {
		t.Fatal(err)
	}
	defer k.Close()
	snapshot := func() [3]string {
		proxy, _, _ := k.GetStringValue("ProxyServer")
		bypass, _, _ := k.GetStringValue("ProxyOverride")
		on, _, _ := k.GetIntegerValue("ProxyEnable")
		return [3]string{proxy, bypass, string(rune(on))}
	}
	old := snapshot()
	uri, hits, _ := testExit(t, "health.example.test")
	s := initial().Config
	s.Mode = "system"
	s.Port = freePort()
	n, _ := makeNode(uri, "test")
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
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
	if snapshot() != old {
		t.Fatal("proxy changed before the final test")
	}
	e.testURL = "http://health.example.test/generate_204"
	if _, err = e.check(ctx, s.Port, 4000); err != nil || hits.Load() != 1 {
		t.Fatal("proxy test", err)
	}
	if err = e.activateProxy(ctx, l, s); err != nil {
		t.Fatal(err)
	}
	if snapshot() != [3]string{addr(s.Port), proxyBypass, "\x01"} {
		t.Fatal("proxy was not set")
	}
	l.close()
	if snapshot() != old {
		t.Fatal("registry was not restored")
	}
}

// Simulate someone turning off the system proxy while the tunnel is running.
func TestIsolatedWindowsProxyManualDisable(t *testing.T) {
	if os.Getenv("VRAY_TEST_ISOLATED_PROXY") != "1" {
		t.Skip("requires disposable Windows profile")
	}
	k, err := registry.OpenKey(registry.CURRENT_USER, proxyKey, registry.QUERY_VALUE|registry.SET_VALUE)
	if err != nil {
		t.Fatal(err)
	}
	defer k.Close()
	prev, _, err := k.GetIntegerValue("ProxyEnable")
	if err != nil && err != registry.ErrNotExist {
		t.Fatal(err)
	}
	if err == nil {
		defer k.SetDWordValue("ProxyEnable", uint32(prev))
	} else {
		defer k.DeleteValue("ProxyEnable")
	}
	if err = k.SetDWordValue("ProxyEnable", 1); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	t.Setenv("VRAY_TEST_WATCH_HOME", dir)
	stop, err := systemProxy(dir, addr(freePort()))
	if err != nil {
		t.Fatal(err)
	}
	if err = k.SetDWordValue("ProxyEnable", 0); err != nil {
		stop()
		t.Fatal(err)
	}
	stop()
	if enabled, _, err := k.GetIntegerValue("ProxyEnable"); err != nil || enabled != 0 {
		t.Fatal("manual disable was overridden", err)
	}
}
