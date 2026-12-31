package main

import (
	"fmt"
	"os"
	"testing"
	"time"
)

func TestStartBenchmark(t *testing.T) {
	if os.Getenv("VRAY_BENCH") == "" {
		t.Skip("opt in")
	}
	e := setupEngine(t)
	a, err := openApp(e.home, e.dir)
	if err != nil {
		t.Fatal(err)
	}
	defer a.shutdown()
	a.engine.testURL = "http://health.example.test/generate_204"
	a.d.Config.Mode = "local"
	a.d.Config.Port = freePort()
	mode := os.Getenv("VRAY_BENCH")
	count := 5
	if mode == "manual" {
		count = 1
	}
	var nodes []Node
	for i := 0; i < count; i++ {
		target := "health.example.test"
		if i == 0 && mode == "mixed" {
			target = "no-response.example.test"
		}
		uri, _, _ := testExit(t, target)
		n, _ := makeNode(uri, "test")
		nodes = append(nodes, n)
	}
	a.d.Feed.Nodes = nodes
	which := "auto"
	if mode == "manual" {
		which = nodes[0].ID
	}
	start := time.Now()
	if err = a.Connect(which); err != nil {
		t.Fatal(err)
	}
	for time.Since(start) < 35*time.Second {
		a.mu.Lock()
		phase, issue := a.phase, a.problem
		a.mu.Unlock()
		if phase == "online" {
			fmt.Printf("elapsed_ms %d\n", time.Since(start).Milliseconds())
			return
		}
		if phase == "idle" {
			t.Fatal(issue)
		}
		time.Sleep(2 * time.Millisecond)
	}
	t.Fatal("deadline")
}
