package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type obj = map[string]any
type engine struct{ dir, home, testURL string }
type process struct {
	cmd  *exec.Cmd
	done chan struct{}
	once sync.Once
}

func (p *process) stop() {
	if p != nil {
		p.once.Do(func() { p.cmd.Process.Kill(); <-p.done })
	}
}
func (e engine) command(ctx context.Context, name string, args ...string) *exec.Cmd {
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	file := filepath.Join(e.dir, name)
	cmd := exec.CommandContext(ctx, file, args...)
	cmd.Dir = e.dir
	prep(cmd)
	return cmd
}
func (e engine) start(ctx context.Context, bin string, input []byte, args ...string) (*process, error) {
	cmd := e.command(ctx, bin, args...)
	if input != nil {
		cmd.Stdin = bytes.NewReader(input)
	}
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("اجزای پوشهٔ engine را بررسی کنید (%s).", bin)
	}
	release, err := guard(cmd)
	if err != nil {
		cmd.Process.Kill()
		cmd.Wait()
		return nil, errors.New("مدیریت فرایند اتصال در ویندوز ممکن نشد.")
	}
	p := &process{cmd: cmd, done: make(chan struct{})}
	go func() { cmd.Wait(); release(); close(p.done) }()
	return p, nil
}
func addr(port int) string { return "127.0.0.1:" + strconv.Itoa(port) }
func portFree(p int) bool {
	ln, e := net.Listen("tcp4", addr(p))
	if e != nil {
		return false
	}
	ln.Close()
	return true
}
func freePort() int {
	ln, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		return 0
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}
func (p *process) ready(ctx context.Context, port int, timeout time.Duration) error {
	deadline := time.NewTimer(timeout)
	defer deadline.Stop()
	tick := time.NewTimer(5 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-p.done:
			return errors.New("هسته آماده نشد. تنظیمات سرور یا دسترسی ویندوز را بررسی کنید.")
		case <-deadline.C:
			return errors.New("زمان راه‌اندازی هسته تمام شد.")
		case <-tick.C:
			c, err := (&net.Dialer{Timeout: 200 * time.Millisecond}).DialContext(ctx, "tcp4", addr(port))
			if err == nil {
				c.Close()
				return nil
			}
			tick.Reset(15 * time.Millisecond)
		}
	}
}

// Use only the bundled binary, never the PATH or a previous JVM.
func (e engine) converter(ctx context.Context, args ...string) *exec.Cmd {
	return e.command(ctx, "vray-converter", args...)
}

type task struct {
	Node  Node
	Port  int
	Input []byte
}

func (e engine) convert(parent context.Context, nodes []Node, all map[string]Node, c Settings) ([]task, error) {
	if len(nodes) == 0 {
		return nil, badFeed
	}
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	var jobs []task
	used := map[int]bool{c.Port: true, 0: true}
	for _, n := range nodes {
		p := freePort()
		for i := 0; i < 8 && used[p]; i++ {
			p = freePort()
		}
		if used[p] {
			return nil, errors.New("پورت آزاد پیدا نشد.")
		}
		used[p] = true
		var hops []obj
		parts := n.Hops
		if len(parts) == 0 {
			parts = []string{n.ID}
		}
		for _, id := range parts {
			x, ok := all[id]
			if !ok || x.Raw == "" {
				return nil, badFeed
			}
			hops = append(hops, obj{"raw": x.Raw, "type": x.Type})
		}
		enc.Encode(obj{"port": p, "hops": hops, "bypass": c.Bypass, "fragment": c.Fragment})
		jobs = append(jobs, task{Node: n, Port: p})
	}
	ctx, cancel := context.WithTimeout(parent, 30*time.Second)
	defer cancel()
	cmd := e.converter(ctx)
	cmd.Stdin = &buf
	out, err := cmd.Output()
	if err != nil {
		return nil, errors.New("اجرای مبدل کانفیگ ناموفق بود. پوشهٔ engine را بررسی کنید.")
	}
	lines := bytes.Split(bytes.TrimSpace(out), []byte{'\n'})
	if len(lines) != len(jobs) {
		return nil, badFeed
	}
	for i, s := range lines {
		if len(bytes.TrimSpace(s)) > 8 && json.Valid(s) {
			jobs[i].Input = s
		}
	}
	return jobs, nil
}
func (e engine) xray(ctx context.Context, t task) (*process, error) {
	if len(t.Input) == 0 {
		return nil, errors.New("قالب این کانفیگ پشتیبانی نمی‌شود.")
	}
	p, err := e.start(ctx, "xray", t.Input, "run", "-config", "stdin:")
	if err != nil {
		return nil, err
	}
	if err = p.ready(ctx, t.Port, 6*time.Second); err != nil {
		p.stop()
		return nil, err
	}
	return p, nil
}
func routeConfig(s Settings, upstream, apiPort int, secret string) []byte {
	ins := []obj{{"type": "mixed", "tag": "mixed", "listen": "127.0.0.1", "listen_port": s.Port}}
	rules := []obj{}
	if s.Mode == "tun" {
		ins = append(ins, obj{"type": "tun", "tag": "tun-in", "interface_name": "VrayVPN", "address": []string{"172.29.231.1/30", "fd8e:6aa8:872c::1/126"}, "auto_route": true, "strict_route": true, "mtu": 1400, "stack": "mixed"})
		direct := append([]string{"xray.exe", "usque.exe"}, excludes(s.Exclude)...)
		rules = append(rules, obj{"inbound": "tun-in", "process_name": direct, "outbound": "direct"}, obj{"inbound": "tun-in", "port": 53, "action": "hijack-dns"}, obj{"inbound": "tun-in", "action": "sniff", "timeout": "300ms"}, obj{"ip_is_private": true, "outbound": "direct"})
	}
	if s.Bypass {
		rules = append(rules, obj{"domain_suffix": []string{".ir"}, "outbound": "direct"})
	}
	cfg := obj{"log": obj{"level": "warn"}, "inbounds": ins,
		"outbounds":    []obj{{"type": "socks", "tag": "via", "server": "127.0.0.1", "server_port": upstream, "version": "5"}, {"type": "direct", "tag": "direct"}},
		"route":        obj{"auto_detect_interface": s.Mode == "tun", "rules": rules, "final": "via"},
		"experimental": obj{"clash_api": obj{"external_controller": addr(apiPort), "secret": secret}}}
	if s.Mode == "tun" {
		cfg["dns"] = obj{"servers": []obj{{"type": "https", "tag": "remote", "server": "1.1.1.1", "detour": "via"}}, "final": "remote"}
	}
	b, _ := json.Marshal(cfg)
	return b
}

type link struct {
	upstream, router *process
	port, api        int
	secret           string
	restore          func()
}

func (l *link) close() {
	if l.restore != nil {
		l.restore()
		l.restore = nil
	}
	l.router.stop()
	l.upstream.stop()
}
func (l *link) counts() (int64, int64, error) {
	req, _ := http.NewRequest("GET", "http://"+addr(l.api)+"/connections", nil)
	req.Header.Set("Authorization", "Bearer "+l.secret)
	c := http.Client{Timeout: 1500 * time.Millisecond, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	r, e := c.Do(req)
	if e != nil {
		return 0, 0, e
	}
	defer r.Body.Close()
	var totals struct{ UploadTotal, DownloadTotal int64 }
	if r.StatusCode != 200 {
		return 0, 0, badFeed
	}
	e = json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&totals)
	return totals.UploadTotal, totals.DownloadTotal, e
}
func (e engine) route(ctx context.Context, l *link, s Settings) error {
	if !portFree(s.Port) {
		return errors.New("پورت محلی اشغال است. در تنظیمات پورت دیگری انتخاب کنید.")
	}
	l.api = freePort()
	l.secret = uid()
	if l.api == 0 || l.api == s.Port {
		return errors.New("پورت کنترل در دسترس نیست.")
	}
	p, err := e.start(ctx, "sing-box", routeConfig(s, l.port, l.api, l.secret), "run", "-c", "stdin")
	if err != nil {
		return err
	}
	l.router = p
	if err = p.ready(ctx, s.Port, 10*time.Second); err != nil {
		return err
	}
	if err = p.ready(ctx, l.api, 5*time.Second); err != nil {
		return err
	}
	if _, _, err = l.counts(); err != nil {
		return errors.New("تأیید هستهٔ شبکه ناموفق بود.")
	}
	return nil
}

// Change system settings only after the final check through the local listener.
func (e engine) activateProxy(ctx context.Context, l *link, s Settings) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if s.Mode == "system" {
		var err error
		l.restore, err = systemProxy(e.home, addr(s.Port))
		if err != nil {
			return errors.New("تنظیم پروکسی ویندوز ممکن نشد. تنظیمات PAC یا حالت محلی را بررسی کنید.")
		}
	}
	return nil
}

const primaryProbe = "https://www.gstatic.com/generate_204"
const secondProbe = "https://cp.cloudflare.com/generate_204"

func (e engine) check(ctx context.Context, port, ms int) (int, error) {
	proxy, _ := url.Parse("socks5://" + addr(port))
	tr := &http.Transport{Proxy: http.ProxyURL(proxy), DisableKeepAlives: true}
	defer tr.CloseIdleConnections()
	targets := []string{e.testURL}
	if e.testURL == primaryProbe {
		targets = append(targets, secondProbe)
	}
	if ms < 1000 {
		ms = 11000
	}
	return probeHTTP(ctx, tr, time.Duration(min(ms, 600000))*time.Millisecond, targets)
}

// Allow the second endpoint to answer a slow first probe, using only
// the selected SOCKS proxy. Cancel any outstanding request on success.
func probeHTTP(ctx context.Context, tr http.RoundTripper, budget time.Duration, targets []string) (int, error) {
	deadline, cancel := context.WithTimeout(ctx, budget)
	defer cancel()
	client := http.Client{Transport: tr, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	failure := errors.New("درخواست آزمایشی از مسیر انتخابی پاسخ نگرفت.")
	type result struct{ status, ms int }
	replies := make(chan result, len(targets))
	sent, received := 0, 0
	launch := func() {
		target := targets[sent]
		sent++
		go func() {
			req, err := http.NewRequestWithContext(deadline, "GET", target, nil)
			if err != nil {
				replies <- result{}
				return
			}
			start := time.Now()
			res, err := client.Do(req)
			if err != nil {
				replies <- result{}
				return
			}
			res.Body.Close()
			replies <- result{res.StatusCode, max(1, int(time.Since(start).Milliseconds()))}
		}()
	}
	timer := time.NewTimer(min(900*time.Millisecond, budget/3))
	defer timer.Stop()
	if len(targets) > 0 {
		launch()
	}
	for received < len(targets) {
		select {
		case <-deadline.Done():
			if ctx.Err() != nil {
				return -1, ctx.Err()
			}
			return -1, failure
		case <-timer.C:
			if sent < len(targets) {
				launch()
			}
		case r := <-replies:
			received++
			if r.status == http.StatusNoContent {
				return r.ms, nil
			}
			if r.status != 0 {
				failure = fmt.Errorf("آزمون اتصال پاسخ HTTP %d گرفت. پاسخ مورد انتظار ۲۰۴ است.", r.status)
			}
			if sent < len(targets) {
				launch()
			}
		}
	}
	if ctx.Err() != nil {
		return -1, ctx.Err()
	}
	return -1, failure
}

func (e engine) register(ctx context.Context) ([]byte, error) {
	dir, err := os.MkdirTemp(e.home, "warp-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "profile.json")
	ctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	cmd := e.command(ctx, "usque", "register", "-a", "-n", "VrayVPN Windows", "-c", path)
	if err = cmd.Run(); err != nil {
		return nil, errors.New("ثبت دستگاه در Cloudflare موفق نبود. اینترنت و دسترسی WARP را بررسی کنید.")
	}
	b, err := os.ReadFile(path)
	if err != nil || !json.Valid(b) {
		return nil, errors.New("پروفایل WARP دریافت نشد.")
	}
	return b, nil
}
func warpArgs(profile []byte, d Data, port int, conf string) ([]byte, []string, error) {
	var cfg obj
	if json.Unmarshal(profile, &cfg) != nil || cfg == nil {
		return nil, nil, errors.New("ابتدا در تنظیمات، WARP را فعال کنید.")
	}
	sni := strings.ToLower(strings.TrimSpace(d.Config.SNI))
	if sni == "" {
		sni = d.Feed.Warp.SNI
	}
	peer := d.Config.Endpoint
	if peer == "" {
		peer = d.Feed.Warp.Endpoint
	}
	peer, ok := normalizedPeer(peer, d.Config.Endpoint == "")
	if !validSNI(sni) || !ok {
		return nil, nil, errors.New("نشانی یا SNI پنل معتبر نیست.")
	}
	args := []string{"socks", "--bind", "127.0.0.1", "--port", strconv.Itoa(port), "--config", conf}
	if d.Config.H2 {
		args = append(args, "--http2")
	}
	if sni != "" {
		args = append(args, "--sni-address", sni)
	}
	if peer != "" {
		ip, ps, _ := net.SplitHostPort(peer)
		key := "endpoint_"
		if d.Config.H2 {
			key += "h2_"
		}
		if strings.Contains(ip, ":") {
			key += "v6"
			args = append(args, "--ipv6")
		} else {
			key += "v4"
		}
		cfg[key] = ip
		args = append(args, "--connect-port", ps)
	}
	b, _ := json.Marshal(cfg)
	return b, args, nil
}
func (e engine) warp(ctx context.Context, d Data, l *link) error {
	if !d.Feed.Warp.Enabled {
		return errors.New("پنل WARP را غیرفعال کرده است.")
	}
	l.port = freePort()
	if l.port == 0 {
		return badFeed
	}
	dir, err := os.MkdirTemp(e.home, "warp-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "profile.json")
	b, args, err := warpArgs(d.WarpProfile, d, l.port, path)
	if err != nil {
		return err
	}
	if err = os.WriteFile(path, b, 0600); err != nil {
		return err
	}
	l.upstream, err = e.start(ctx, "usque", nil, args...)
	if err != nil {
		return err
	}
	return l.upstream.ready(ctx, l.port, 18*time.Second)
}

// Validate the candidate catalog in one native process before publishing it.
// The converter only returns a validity bit for each row and opens no tunnels.
func (e engine) validatePanel(parent context.Context, f *Feed, s Settings) error {
	var buf bytes.Buffer
	w := json.NewEncoder(&buf)
	nodes := index(f.Nodes)
	for _, n := range f.Nodes {
		parts := n.Hops
		if len(parts) == 0 {
			parts = []string{n.ID}
		}
		hops := make([]obj, 0, len(parts))
		for _, id := range parts {
			x := nodes[id]
			hops = append(hops, obj{"raw": x.Raw, "type": x.Type})
		}
		if err := w.Encode(obj{"hops": hops, "bypass": s.Bypass, "fragment": s.Fragment}); err != nil || buf.Len() > 48<<20 {
			return badFeed
		}
	}
	ctx, cancel := context.WithTimeout(parent, 25*time.Second)
	defer cancel()
	cmd := e.converter(ctx, "--validate")
	cmd.Stdin = &buf
	out, err := cmd.Output()
	if err != nil {
		return errors.New("مبدل سرورهای پنل اجرا نشد.")
	}
	flags := bytes.Fields(out)
	if len(flags) != len(f.Nodes) {
		return badFeed
	}
	found := map[string]bool{}
	var valid []Node
	for i, n := range f.Nodes {
		ok := string(flags[i]) == "1"
		for _, id := range n.Hops {
			ok = ok && found[id]
		}
		if ok {
			found[n.ID] = true
			valid = append(valid, n)
		}
	}
	if len(valid) == 0 {
		return badFeed
	}
	f.Nodes = valid
	return nil
}
