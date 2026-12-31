package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"sync/atomic"
	"testing"
	"time"
)

// A SOCKS peer that can reach only the requested test destination. It never
// opens external sockets. Leave unrelated requests (including DoH) unanswered.
func testExit(t *testing.T, dest string) (string, *atomic.Int32, *atomic.Int32) {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	t.Cleanup(func() { ln.Close(); close(done) })
	hits, other := new(atomic.Int32), new(atomic.Int32)
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				c.SetDeadline(time.Now().Add(10 * time.Second))
				b := make([]byte, 512)
				read := func(n int) bool { _, err := io.ReadFull(c, b[:n]); return err == nil }
				if !read(2) || b[0] != 5 || !read(int(b[1])) {
					return
				}
				c.Write([]byte{5, 0})
				if !read(4) || b[1] != 1 {
					return
				}
				var host string
				switch b[3] {
				case 1:
					if !read(4) {
						return
					}
					host = net.IP(b[:4]).String()
				case 3:
					if !read(1) {
						return
					}
					n := int(b[0])
					if !read(n) {
						return
					}
					host = string(b[:n])
				case 4:
					if !read(16) {
						return
					}
					host = net.IP(b[:16]).String()
				default:
					return
				}
				if !read(2) {
					return
				}
				c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
				if host != dest {
					other.Add(1)
					<-done
					return
				}
				req, err := http.ReadRequest(bufio.NewReader(c))
				if err != nil {
					return
				}
				req.Body.Close()
				hits.Add(1)
				fmt.Fprint(c, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
			}()
		}
	}()
	return "socks://" + ln.Addr().String(), hits, other
}

func TestRoutedName(t *testing.T) {
	for _, mode := range []string{"local", "tun"} {
		t.Run(mode, func(t *testing.T) {
			if mode == "tun" && os.Getenv("VRAY_TEST_ISOLATED_TUN") != "1" {
				t.Skip("requires isolated test network")
			}
			e := setupEngine(t)
			uri, hits, other := testExit(t, "health.example.test")
			s := initial().Config
			s.Mode = mode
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
			e.testURL = "http://health.example.test/generate_204"
			if _, err = e.check(ctx, l.port, 4000); err != nil {
				t.Fatalf("upstream %v, hits %d other %d", err, hits.Load(), other.Load())
			}
			if err = e.route(ctx, l, s); err != nil {
				t.Fatal(err)
			}
			if _, err = e.check(ctx, s.Port, 4000); err != nil {
				t.Fatal(err)
			}
			// Exercise actual HTTP proxy traffic, or a socket with no explicit
			// proxy captured by an isolated TUN. Never contact an external peer.
			tr := new(http.Transport)
			if mode == "local" {
				u, _ := url.Parse("http://" + addr(s.Port))
				tr.Proxy = http.ProxyURL(u)
			} else {
				tr.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
					return new(net.Dialer).DialContext(ctx, "tcp4", "198.51.100.27:80")
				}
			}
			defer tr.CloseIdleConnections()
			client := http.Client{Transport: tr, Timeout: 5 * time.Second}
			res, err := client.Get(e.testURL)
			if err != nil {
				t.Fatal(err)
			}
			res.Body.Close()
			if res.StatusCode != 204 || hits.Load() != 3 || other.Load() != 0 {
				t.Fatalf("hits=%d other=%d", hits.Load(), other.Load())
			}
		})
	}
}

func TestDelayedPrimaryProbe(t *testing.T) {
	stopped := make(chan struct{})
	tr := mockClient(func(r *http.Request) (*http.Response, error) {
		if r.URL.String() == primaryProbe {
			<-r.Context().Done()
			close(stopped)
			return nil, r.Context().Err()
		}
		return response(r, 204, "")
	})
	if _, err := probeHTTP(context.Background(), tr, 900*time.Millisecond, []string{primaryProbe, secondProbe}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("abandoned first request")
	}
}

func TestSlowCandidateAndStop(t *testing.T) {
	e := setupEngine(t)
	a, err := openApp(e.home, e.dir)
	if err != nil {
		t.Fatal(err)
	}
	a.engine.testURL = "http://health.example.test/generate_204"
	bad, _, _ := testExit(t, "never.example.test")
	good, hits, _ := testExit(t, "health.example.test")
	first, _ := makeNode(bad, "slow")
	second, _ := makeNode(good, "good")
	list := []Node{first, second}
	a.d.Config.Mode = "local"
	jobs, err := e.convert(context.Background(), list, index(list), a.d.Config)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	picked, unused, err := a.selectRoute(ctx, a.d, jobs)
	if err != nil {
		t.Fatal(err)
	}
	defer picked.cancel()
	defer picked.proc.stop()
	if picked.job.Node.ID != second.ID || hits.Load() != 1 || len(unused) != 1 || !portFree(jobs[0].Port) {
		t.Fatal("did not release slow runner")
	}
	if _, err = a.engine.check(ctx, picked.job.Port, 2000); err != nil {
		t.Fatal("winner was restarted or stopped", err)
	}
	picked.cancel()
	picked.proc.stop()
	ctx2, stop := context.WithCancel(context.Background())
	time.AfterFunc(250*time.Millisecond, stop)
	jobs[1].Input = nil
	if _, _, err = a.selectRoute(ctx2, a.d, jobs); err == nil {
		t.Fatal("ignored cancellation")
	}
	for _, job := range jobs {
		if !portFree(job.Port) {
			t.Fatal("leaked process")
		}
	}
}
