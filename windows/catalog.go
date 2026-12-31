package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const primary = "https://arrow-api.aliamoouu.workers.dev/api/v1/configs"
const github = "https://raw.githubusercontent.com/mmdsharty-debug/vray-vpn/main/configs.enc"
const direct = "https://arrow.qd.je/api/v1/configs"
const maxFeed = 8 << 20

var badFeed = errors.New("هیچ کانفیگ قابل استفاده‌ای پیدا نشد.")
var badKey = errors.New("برای پنل رمزنگاری‌شده، کلید معتبر AES-256 مدیر سرور لازم است.")
var hostRE = regexp.MustCompile(`^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$`)

type Node struct {
	ID, Name, Country, Protocol, Group string
	Order                              int
	Hops, Flags, Modes                 []string
	GroupName                          string
	Local, Smart, Eligible, Deferred   bool
	Raw                                string `json:"raw,omitempty"`
	Type                               string
}
type Warp struct {
	Enabled  bool
	Endpoint string
	SNI      string `json:"masque_sni"`
}
type Feed struct {
	EmptyReason  string
	Nodes        []Node
	Modes        []Mode
	Warp         Warp
	Notice       string
	Ping         int
	TestMax      int
	AdStatus     string          `json:"-"`
	Ads          json.RawMessage `json:",omitempty"`
	Source       string
	Panel        bool
	Distribution string
	ISP          string
}
type Settings struct {
	Mode, ISP, SNI, Endpoint, Theme, Exclude     string
	Bypass, Fragment, H2, Reconnect, Tray, Usage bool
	Port                                         int
	ShareInstall                                 bool
}
type Data struct {
	Access                string
	Device                device
	Personal              *subscription
	Feed                  Feed
	Local                 []Node
	Config                Settings
	URL, Key              string
	Windows               bool
	WindowsKey, InstallID string
	Updated               int64
	Favorites             map[string]bool
	Reports               []Report
	WarpProfile           []byte
	LastWarp              *warpAttempt
	TotalUp, TotalDown    int64
}

func initial() Data {
	return Data{Windows: true, Feed: Feed{Warp: Warp{Enabled: true}}, Config: Settings{Mode: "system", Theme: "light", Bypass: true, Reconnect: true, Port: 10808}, URL: primary, Favorites: map[string]bool{}}
}
func uid() string {
	b := make([]byte, 16)
	rand.Read(b)
	b[6] = b[6]&15 | 64
	b[8] = b[8]&63 | 128
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
}
func idFor(raw string) string { s := sha256.Sum256([]byte(raw)); return fmt.Sprintf("u:%x", s[:12]) }
func trim(s string, n int) string {
	r := []rune(strings.TrimSpace(s))
	return string(r[:min(len(r), n)])
}
func validSNI(s string) bool {
	if s == "" {
		return true
	}
	if len(s) > 253 || !strings.Contains(s, ".") || net.ParseIP(s) != nil {
		return false
	}
	parts := strings.Split(s, ".")
	for _, v := range parts {
		if !hostRE.MatchString(v) {
			return false
		}
	}
	return strings.IndexFunc(parts[len(parts)-1], func(r rune) bool { return r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' }) >= 0
}
func (s Settings) valid() bool {
	_, endpointOK := normalizedPeer(s.Endpoint, false)
	if s.Mode != "system" && s.Mode != "tun" && s.Mode != "local" || s.Port < 1024 || s.Port > 65535 || !endpointOK || !validSNI(s.SNI) {
		return false
	}
	for _, exe := range excludes(s.Exclude) {
		if !strings.HasSuffix(strings.ToLower(exe), ".exe") || strings.ContainsAny(exe, `\/:*?"<>|`) {
			return false
		}
	}
	return true
}
func excludes(s string) []string {
	var res []string
	for _, exe := range strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == '\n' || r == '،' || r == ';' }) {
		if e := strings.TrimSpace(exe); e != "" {
			res = append(res, e)
		}
	}
	return res
}
func decoded(t string) ([]byte, error) {
	t = strings.TrimRight(strings.TrimSpace(t), "=")
	t = strings.NewReplacer("-", "+", "_", "/").Replace(t)
	return base64.RawStdEncoding.DecodeString(t)
}
func unwrap(input []byte, key string) ([]byte, error) {
	var env struct{ IV, Payload, Alg string }
	if json.Unmarshal(input, &env) != nil || env.Payload == "" {
		return input, nil
	}
	if env.Alg != "" && env.Alg != "AES-256-GCM" {
		return nil, badFeed
	}
	k, err := hex.DecodeString(strings.TrimSpace(key))
	if err != nil || len(k) != 32 {
		return nil, badKey
	}
	block, _ := aes.NewCipher(k)
	g, _ := cipher.NewGCM(block)
	iv, e := decoded(env.IV)
	c, e2 := decoded(env.Payload)
	if e != nil || e2 != nil || len(iv) != g.NonceSize() {
		return nil, badKey
	}
	plain, e := g.Open(nil, iv, c, nil)
	if e != nil {
		return nil, badKey
	}
	return plain, nil
}
func makeNode(raw, name string) (Node, bool) {
	raw = strings.TrimSpace(raw)
	n := Node{ID: idFor(raw), Raw: raw, Name: trim(name, 80), Smart: true, Type: "uri", Eligible: true}
	if len(raw) == 0 || len(raw) > 512<<10 {
		return n, false
	}
	lower := strings.ToLower(raw)
	switch {
	case strings.HasPrefix(raw, "{"):
		var ob struct {
			Outbounds []json.RawMessage
			Protocol  string
			Remarks   string
		}
		if json.Unmarshal([]byte(raw), &ob) != nil || len(ob.Outbounds) == 0 && ob.Protocol == "" {
			return n, false
		}
		n.Type = "json"
		n.Protocol = "JSON"
		n.Eligible = false
		if n.Name == "" {
			n.Name = trim(ob.Remarks, 80)
		}
	case strings.HasPrefix(lower, "[interface]"):
		n.Protocol = "WireGuard"
	default:
		scheme, tail, ok := strings.Cut(raw, "://")
		if !ok || tail == "" {
			return n, false
		}
		n.Protocol = map[string]string{"vless": "VLESS", "trojan": "Trojan", "vmess": "VMess", "ss": "Shadowsocks", "wireguard": "WireGuard", "hy2": "Hysteria2", "hysteria2": "Hysteria2", "socks": "SOCKS"}[strings.ToLower(scheme)]
		if n.Protocol == "" {
			return n, false
		}
		if n.Name == "" {
			if _, frag, ok := strings.Cut(tail, "#"); ok {
				t, _ := url.PathUnescape(frag)
				n.Name = trim(t, 80)
			}
		}
		if n.Protocol == "VMess" && n.Name == "" {
			b, _ := decoded(strings.Split(tail, "#")[0])
			var v struct{ PS string }
			json.Unmarshal(b, &v)
			n.Name = trim(v.PS, 80)
		}
	}
	if n.Name == "" {
		n.Name = n.Protocol + " · " + n.ID[2:8]
	}
	return n, true
}
func index(nodes []Node) map[string]Node {
	m := make(map[string]Node, len(nodes))
	for _, n := range nodes {
		m[n.ID] = n
	}
	return m
}
func chain(id, name string, ids []string, m map[string]Node, local bool) (Node, bool) {
	n := Node{ID: id, Name: trim(name, 64), Protocol: "Chain", Local: local, Hops: ids}
	if len(ids) < 2 || len(ids) > 5 || n.Name == "" {
		return n, false
	}
	seen := map[string]bool{}
	for _, v := range ids {
		h, ok := m[v]
		if !ok || seen[v] || !h.Eligible || (h.Raw == "" && !h.Deferred) {
			return n, false
		}
		n.Country = h.Country
		seen[v] = true
	}
	return n, true
}
func parseFeed(input []byte, key string) (Feed, error) {
	out := Feed{Warp: Warp{Enabled: true}}
	if len(input) > maxFeed {
		return out, badFeed
	}
	p, e := unwrap(input, key)
	if e != nil {
		return out, e
	}
	return parsePlain(p, false)
}
func parsePlain(p []byte, allowEmpty bool) (Feed, error) {
	return parsePayload(p, allowEmpty, false)
}
func parsePayload(p []byte, allowEmpty, metadata bool) (Feed, error) {
	out := Feed{Warp: Warp{Enabled: true}}
	text := strings.TrimSpace(strings.TrimPrefix(string(p), "\ufeff"))
	if !strings.Contains(text, "://") && !strings.HasPrefix(text, "{") && !strings.HasPrefix(text, "[") {
		if b, e := decoded(text); e == nil {
			text = strings.TrimSpace(string(b))
		}
	}
	var panel struct {
		EmptyReason string `json:"empty_reason"`
		Modes       []Mode
		Configs     []struct {
			ID, Name, Data, Country, Modes, Protocol string
			GroupName                                string `json:"peer_group_name"`
			Raw                                      string `json:"raw_content"`
			CC                                       string `json:"country_code"`
			Type                                     string `json:"input_type"`
			Smart                                    *bool  `json:"smart_ok"`
			Active                                   *bool  `json:"is_active"`
			Group                                    string `json:"peer_group_id"`
			Order                                    int    `json:"peer_order"`
		}
		Chains []struct {
			ID, Name string
			IDs      []string `json:"config_ids"`
			Flags    json.RawMessage
		}
		Warp, Popup, Ads json.RawMessage
		Ping             json.RawMessage `json:"ping_timeout_ms"`
		Max              json.RawMessage `json:"ping_test_max_ms"`
		OnlyOlder        bool            `json:"popup_only_for_older_versions"`
		Latest           string          `json:"latest_version"`
		Floor            string          `json:"min_required_version"`
	}
	seen := map[string]Node{}
	add := func(n Node) {
		if _, ok := seen[n.ID]; !ok && len(seen) < 1500 {
			out.Nodes = append(out.Nodes, n)
			seen[n.ID] = n
		}
	}
	if strings.HasPrefix(text, "{") && json.Unmarshal([]byte(text), &panel) == nil && panel.Configs != nil {
		out.Panel = true
		if metadata {
			if len(panel.Configs) == 0 {
				switch panel.EmptyReason {
				case "not_selected", "unavailable", "isp":
					out.EmptyReason = panel.EmptyReason
				}
			}
			panel.Warp = nil
			panel.Popup = nil
			out.AdStatus = startupStatus(panel.Ads)
			out.Ads = catalogAds(panel.Ads)
			panel.Ads = nil
			panel.Max = nil
			panel.Ping = nil
		}
		out.Modes = mergedModes(panel.Modes)
		w := Warp{Enabled: true}
		if json.Unmarshal(panel.Warp, &w) == nil {
			if !validSNI(w.SNI) {
				w.SNI = ""
			}
			w.Endpoint, _ = normalizedPeer(w.Endpoint, true)
			out.Warp = w
		}
		var notice struct{ Title, Message string }
		if panel.Latest == "" {
			panel.Latest = panel.Floor
		}
		if json.Unmarshal(panel.Popup, &notice) == nil && (!panel.OnlyOlder || olderThan(clientVersion, panel.Latest)) {
			out.Notice = trim(strings.Trim(strings.TrimSpace(notice.Title+" — "+notice.Message), " —"), 1000)
		}
		if len(panel.Ads) > 0 && panel.Ads[0] == '{' && len(panel.Ads) <= 512<<10 {
			out.Ads = legacyAds(panel.Ads)
		}
		out.Ping = pingLimit(panel.Ping, 1000)
		out.TestMax = pingLimit(panel.Max, 5000)
		for _, c := range panel.Configs {
			if c.Active != nil && !*c.Active {
				continue
			}
			if strings.TrimSpace(c.Raw) == "" {
				c.Raw = c.Data
			}
			n, ok := makeNode(c.Raw, c.Name)
			if metadata {
				if c.Raw != "" || c.Type != "uri" || !deviceUUID.MatchString(c.ID) {
					return Feed{}, invalidService
				}
				n = Node{ID: c.ID, Name: trim(c.Name, 80), Protocol: trim(c.Protocol, 20), Eligible: true, Deferred: true}
				if n.Name == "" {
					n.Name = "Server " + c.ID[:6]
				}
				ok = true
			}
			if !ok {
				continue
			}
			if c.Type != "" {
				n.Type = c.Type
			}
			if c.ID != "" {
				// Keep server IDs separate from local, chain and selector namespaces.
				if len(c.ID) > 128 || strings.Contains(c.ID, ":") || c.ID == "warp" || c.ID == "auto" || strings.TrimSpace(c.ID) == "" {
					continue
				}
				n.ID = c.ID
			}
			if c.CC == "" {
				c.CC = c.Country
			}
			n.Country = strings.ToUpper(trim(c.CC, 2))
			n.Group = c.Group
			n.GroupName = trim(c.GroupName, 64)
			for _, slug := range strings.Split(strings.ToLower(c.Modes), ",") {
				if slug = strings.TrimSpace(slug); modeSlug.MatchString(slug) {
					n.Modes = append(n.Modes, slug)
				}
			}
			n.Order = c.Order
			n.Smart = c.Smart == nil || *c.Smart
			add(n)
		}
		for _, c := range panel.Chains {
			if c.ID == "" {
				continue
			}
			if n, ok := chain("chain:"+c.ID, c.Name, c.IDs, seen, false); ok {
				var flags []any
				if json.Unmarshal(c.Flags, &flags) == nil {
					n.Flags = make([]string, len(c.IDs))
					for i, v := range flags[:min(len(flags), len(n.Flags))] {
						if x, ok := v.(string); ok {
							n.Flags[i] = trim(x, 16)
						}
					}
				}
				add(n)
			}
		}
	} else {
		var lines []string
		switch {
		case strings.HasPrefix(text, "{") || strings.HasPrefix(strings.ToLower(text), "[interface]"):
			lines = []string{text}
		case strings.HasPrefix(text, "["):
			var raws []json.RawMessage
			if json.Unmarshal([]byte(text), &raws) == nil {
				for _, v := range raws {
					var s string
					if json.Unmarshal(v, &s) != nil {
						s = string(v)
					}
					lines = append(lines, s)
				}
			}
		default:
			lines = strings.Split(text, "\n")
		}
		for _, line := range lines {
			if n, ok := makeNode(line, ""); ok {
				add(n)
			}
		}
	}
	if len(out.Nodes) == 0 && !(allowEmpty && out.Panel && len(panel.Configs) == 0) {
		return out, badFeed
	}
	return out, nil
}
func (d Data) nodes() []Node {
	list := append([]Node{}, d.Feed.Nodes...)
	for _, n := range d.Local {
		if len(n.Hops) == 0 {
			list = append(list, n)
		}
	}
	m := index(list)
	for _, n := range d.Local {
		if len(n.Hops) > 0 {
			if ch, ok := chain(n.ID, n.Name, n.Hops, m, true); ok {
				ch.Flags = n.Flags
				list = append(list, ch)
			}
		}
	}
	classify(list, mergedModes(d.Feed.Modes))
	return list
}
func pingLimit(raw json.RawMessage, floor int) int {
	var n int
	if json.Unmarshal(raw, &n) != nil || n <= 0 {
		return 0
	}
	return max(floor, min(n, 600000))
}
func olderThan(current, latest string) bool {
	a, b := strings.Split(current, "."), strings.Split(latest, ".")
	number := func(v []string, i int) int {
		if i >= len(v) {
			return 0
		}
		n, _ := strconv.Atoi(regexp.MustCompile("[0-9]+").FindString(v[i]))
		return n
	}
	for i := 0; i < max(len(a), len(b)); i++ {
		l, r := number(a, i), number(b, i)
		if l != r {
			return l < r
		}
	}
	return false
}

type feedSource struct{ address, label, isp string }

func sources(d Data) []feedSource {
	if d.Windows {
		return []feedSource{{d.URL, "پنل ویندوز", d.Config.ISP}}
	}
	if d.URL != primary {
		return []feedSource{{d.URL, "اشتراک شخصی", d.Config.ISP}}
	}
	return []feedSource{{primary, "کلادفلر", d.Config.ISP}, {github, "گیت‌هاب", ""}, {direct, "سرور مستقیم", d.Config.ISP}}
}

func readPanel(input []byte, d Data, src feedSource) (Feed, error) {
	if len(input) > maxFeed {
		return Feed{}, badFeed
	}
	if d.Windows {
		return privateFeed(input, d.WindowsKey)
	}
	if d.URL != primary {
		return parseFeed(input, d.Key)
	}
	// The existing Android envelope remains valid for provisioned installations.
	// The backup can consume a cached desktop distribution but cannot replace it.
	var env struct{ Windows json.RawMessage }
	if json.Unmarshal(input, &env) != nil {
		return Feed{}, badFeed
	}
	dist := d.Feed.Distribution
	if len(env.Windows) > 0 {
		var win struct{ IV, Payload, Distribution string }
		if json.Unmarshal(env.Windows, &win) == nil && win.IV != "" && win.Payload != "" {
			if src.address != github && win.Distribution != "" {
				dist = win.Distribution
			}
			f, err := parseFeed(env.Windows, dist)
			if err == nil && f.Panel {
				f.Distribution = dist
				return f, nil
			}
		}
	}
	f, err := parseFeed(input, d.Key)
	if err != nil {
		return Feed{}, err
	}
	if !f.Panel {
		return Feed{}, badFeed
	}
	f.Distribution = d.Feed.Distribution
	return f, nil
}

func getFeed(ctx context.Context, d Data, src feedSource) (Feed, error) {
	u, err := url.Parse(strings.TrimSpace(src.address))
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil {
		return Feed{}, badFeed
	}
	if src.isp != "" {
		q := u.Query()
		q.Set("isp", src.isp)
		u.RawQuery = q.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, "GET", u.String(), nil)
	if err != nil {
		return Feed{}, badFeed
	}
	if d.Windows {
		if src.address != d.URL || !validPrivateURL(d.URL) || !keyFormat.MatchString(d.WindowsKey) {
			return Feed{}, needKey
		}
		req.Header.Set("Accept", desktopAccept)
		req.Header.Set(windowsHeader, d.WindowsKey)
		req.Header.Set("Cache-Control", "no-cache, no-store")
	} else if d.URL == primary {
		req.Header.Set("Cache-Control", "no-cache")
		req.Header.Set("Accept", "application/json")
		if src.address != github {
			req.Header.Set("Accept", "application/vnd.vrayvpn.windows+json, application/json")
		}
	}
	client := http.Client{Timeout: 8 * time.Second, CheckRedirect: func(r *http.Request, prev []*http.Request) error {
		if d.Windows || d.Access == "personal" {
			return http.ErrUseLastResponse
		}
		if r.URL.Scheme != "https" || r.URL.User != nil || len(prev) > 4 || d.URL == primary && !strings.EqualFold(r.URL.Host, u.Host) {
			return badFeed
		}
		return nil
	}}
	r, e := client.Do(req)
	if e != nil {
		return Feed{}, errors.New("اتصال به منبع برقرار نشد.")
	}
	defer r.Body.Close()
	if d.Windows {
		switch r.StatusCode {
		case 401:
			return Feed{}, invalidKey
		case 403:
			return Feed{}, revokedKey
		}
	}
	if r.StatusCode != 200 {
		return Feed{}, fmt.Errorf("HTTP %d", r.StatusCode)
	}
	b, e := io.ReadAll(io.LimitReader(r.Body, maxFeed+1))
	if e != nil {
		return Feed{}, badFeed
	}
	return readPanel(b, d, src)
}

func syncSource(ctx context.Context, d Data, update func(string), validate func(context.Context, *Feed, Settings) error) (Feed, error) {
	var keyErr bool
	var last error
	targets := sources(d)
	for i, src := range targets {
		if ctx.Err() != nil {
			return Feed{}, ctx.Err()
		}
		update(fmt.Sprintf("دریافت از %s • %d / %d", src.label, i+1, len(targets)))
		f, e := getFeed(ctx, d, src)
		if e == nil && len(f.Nodes) > 0 && validate != nil {
			update("بررسی مسیرهای " + src.label)
			e = validate(ctx, &f, d.Config)
		}
		if ctx.Err() != nil {
			return Feed{}, ctx.Err()
		}
		if e == nil {
			f.Source = src.label
			f.ISP = d.Config.ISP
			return f, nil
		}
		keyErr = keyErr || errors.Is(e, badKey)
		last = e
	}
	if d.Windows {
		return Feed{}, last
	}
	if keyErr {
		if d.URL == primary && d.Key == "" {
			return Feed{}, errors.New("پاسخ پنل رمزگذاری شده است. مدیر سرویس باید پشتیبانی ویندوز را در پنل فعال کند.")
		}
		return Feed{}, badKey
	}
	if d.URL == primary {
		return Feed{}, errors.New("از هیچ‌یک از سه منبع، فهرست معتبر سرورها دریافت نشد.")
	}
	return Feed{}, last
}
