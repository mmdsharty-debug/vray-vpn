package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
)

type Report struct {
	ID        string `json:"report_id"`
	InstallID string `json:"install_id,omitempty"`
	Config    string `json:"config_id"`
	Up        int64  `json:"up_bytes"`
	Down      int64  `json:"down_bytes"`
	Connects  int    `json:"connects"`
}
type App struct {
	syncSeq                uint64
	lease                  lease
	closing                bool
	mu                     sync.Mutex
	engine                 engine
	d                      Data
	ctx                    context.Context
	phase, detail, problem string
	active                 Node
	ping                   map[string]int
	timings                []string
	start                  int64
	up, down               int64
	cancel                 context.CancelFunc
	done                   chan struct{}
	revision               int
	validate               func(context.Context, *Feed, Settings) error
}

func secureSave(path string, v any) error {
	bytes, e := json.Marshal(v)
	if e != nil {
		return e
	}
	raw, e := protect(bytes, true)
	if e != nil {
		return e
	}
	tmp, e := os.CreateTemp(filepath.Dir(path), "state-")
	if e != nil {
		return e
	}
	defer os.Remove(tmp.Name())
	_, e = tmp.Write(raw)
	if e == nil {
		e = tmp.Sync()
	}
	c := tmp.Close()
	if e != nil {
		return e
	}
	if c != nil {
		return c
	}
	return os.Rename(tmp.Name(), path)
}
func openApp(home, bin string) (*App, error) {
	if e := os.MkdirAll(home, 0700); e != nil {
		return nil, e
	}
	a := &App{engine: engine{bin, home, primaryProbe}, d: initial(), phase: "idle", ping: map[string]int{}}
	b, e := os.ReadFile(filepath.Join(home, "library.dat"))
	if e == nil {
		a.d.Windows = false // Missing in R2. Never promote the old local key to an HTTP header.
		p, err := protect(b, false)
		if err != nil || json.Unmarshal(p, &a.d) != nil || !a.d.Config.valid() {
			return nil, errors.New("حافظهٔ محلی این کاربر خوانده نشد. برای حفظ اطلاعات بازنویسی نمی‌شود.")
		}
		if !a.d.Windows && a.d.URL == primary && a.d.Key == "" && a.d.Feed.Distribution == "" && !a.d.Feed.Panel {
			var schema struct{ Windows *bool }
			if json.Unmarshal(p, &schema) == nil && schema.Windows == nil {
				a.d.Windows = true
			}
		}
	} else if !os.IsNotExist(e) {
		return nil, e
	}
	if a.d.Access == "service" {
		a.d.Feed.Ads = nil
	}
	return a, nil
}
func (a *App) commit(d Data) error {
	// Do not display a previously cached campaign before authenticating.
	saved := d
	if saved.Access == "service" {
		saved.Feed.Ads = nil
	}
	if err := secureSave(filepath.Join(a.engine.home, "library.dat"), saved); err != nil {
		return errors.New("ذخیرهٔ محلی انجام نشد. فضای دیسک و دسترسی را بررسی کنید.")
	}
	a.d = d
	a.revision++
	return nil
}
func (a *App) log(s string) {
	a.timings = append([]string{time.Now().Format("15:04:05") + "    " + s}, a.timings...)
	if len(a.timings) > 50 {
		a.timings = a.timings[:50]
	}
}
func (a *App) progress(s string) { a.mu.Lock(); defer a.mu.Unlock(); a.detail = s }
func (a *App) Snapshot(rev int) string {
	a.mu.Lock()
	defer a.mu.Unlock()
	m := obj{"phase": a.phase, "detail": a.detail, "error": a.problem, "since": a.start, "up": a.up, "down": a.down, "name": a.active.Name, "id": a.active.ID, "rev": a.revision, "events": a.timings, "pings": a.ping}
	if a.revision != rev {
		list := a.d.nodes()
		for i := range list {
			list[i].Raw = ""
		}
		d := a.d
		// Chains can outlive a removed panel hop. Keep them repairable without
		// ever passing a partial chain to the network engine.
		var broken []Node
		available := index(list)
		for _, n := range d.Local {
			if _, ok := available[n.ID]; !ok && len(n.Hops) > 0 {
				n.Raw = ""
				broken = append(broken, n)
			}
		}
		m["library"] = obj{"syncSeq": a.syncSeq, "remoteCount": d.Feed.serverCount(), "emptyMessage": d.emptyMessage(), "access": d.accessMode(), "personalURL": d.personalURL(), "serviceURL": d.serviceURL(), "deviceID": d.Device.ID, "deviceState": d.Device.Status, "expires": d.Device.Expires, "nodes": list, "broken": broken, "settings": d.Config, "warp": d.Feed.Warp, "registered": len(d.WarpProfile) > 0, "notice": d.Feed.Notice, "panel": d.accessMode() != "personal", "windows": d.Windows, "modes": mergedModes(d.Feed.Modes), "source": d.Feed.Source, "ads": d.Feed.Ads, "adStatus": d.Feed.AdStatus, "pingTimeout": d.Feed.Ping, "testMax": d.Feed.TestMax, "updated": d.Updated, "hasKey": d.hasKey(), "url": d.URL, "stars": d.Favorites, "admin": admin(), "totalUp": d.TotalUp, "totalDown": d.TotalDown, "pending": len(d.Reports)}
	}
	b, _ := json.Marshal(m)
	return string(b)
}

var busy = errors.New("ابتدا اتصال یا عملیات جاری را متوقف کنید.")

func (a *App) async(phase string, f func(context.Context, Data) error) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	ctx, cancel := context.WithCancel(context.Background())
	a.cancel = cancel
	a.phase = phase
	a.done = make(chan struct{})
	a.detail = ""
	a.problem = ""
	d := a.d
	go func() {
		err := f(ctx, d)
		a.mu.Lock()
		defer a.mu.Unlock()
		if err != nil && ctx.Err() == nil {
			a.problem = err.Error()
			a.log(a.problem)
		}
		if a.phase == "online" || a.phase == "stopping" {
			a.log("قطع شد")
		}
		cancel()
		a.cancel = nil
		a.phase = "idle"
		a.detail = ""
		a.up = 0
		a.down = 0
		a.start = 0
		a.active = Node{}
		close(a.done)
	}()
	return nil
}
func (a *App) Stop() {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.cancel != nil {
		a.phase = "stopping"
		a.cancel()
	}
}
func (a *App) shutdown() {
	a.mu.Lock()
	a.closing = true
	if a.cancel != nil {
		a.phase = "stopping"
		a.cancel()
	}
	done := a.done
	a.mu.Unlock()
	if done != nil {
		select {
		case <-done:
		case <-time.After(7 * time.Second):
		}
	}
}
func (a *App) Save(input string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	var opt struct {
		Config                   Settings
		URL, Key                 string
		Forget, Windows, Consent bool
		Access                   string
	}
	if json.Unmarshal([]byte(input), &opt) != nil || !opt.Config.valid() {
		return errors.New("پورت، نام دامنه، نشانی سرور یا نام فایل برنامه را بررسی کنید.")
	}
	opt.URL = strings.TrimSpace(opt.URL)
	u, err := url.Parse(opt.URL)
	if !(opt.Access == "personal" && opt.URL == "") && (err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil) {
		return errors.New("لینک اشتراک باید HTTPS باشد.")
	}
	if opt.Windows && !validPrivateURL(opt.URL) {
		return errors.New("نشانی پنل ویندوز باید با ‎/api/v1/configs پایان یابد و پارامتر نداشته باشد.")
	}
	d := a.d
	if err := d.chooseAccess(opt.Access, opt.URL, opt.Consent); err != nil {
		return err
	}
	if d.Access != "" {
		opt.Windows = false
	}
	if d.Access == "personal" {
		opt.Config.Usage = false
		opt.Config.ShareInstall = false
		opt.Config.ISP = ""
	}
	if d.Access == "service" {
		opt.Key = ""
		opt.Forget = false
	}
	changed := d.URL != opt.URL || d.Windows != opt.Windows || d.Access != a.d.Access
	if changed || opt.Forget {
		d.Key, d.WindowsKey = "", ""
	}
	if key := strings.TrimSpace(opt.Key); key != "" {
		if opt.Forget {
			return errors.New("برای جایگزینی کلید، گزینهٔ حذف را بردارید.")
		}
		if !keyFormat.MatchString(key) {
			return errors.New("کلید باید ۶۴ نویسه از صفر تا ۹ و A تا F باشد.")
		}
		if opt.Windows {
			d.WindowsKey = key
		} else {
			d.Key = key
		}
	}
	changed = changed || d.Key != a.d.Key || d.WindowsKey != a.d.WindowsKey
	if changed {
		d.clearRemote()
	}
	if d.Access == "personal" && d.Personal != nil {
		if opt.URL == d.Personal.URL && opt.Key == "" && !opt.Forget {
			d.restorePersonal()
		}
		d.Personal = nil
	}
	if !opt.Config.Usage {
		d.Reports = nil
		d.InstallID = ""
	}
	if !opt.Config.ShareInstall {
		d.InstallID = ""
		d.Reports = slices.Clone(d.Reports)
		for i := range d.Reports {
			d.Reports[i].InstallID = ""
		}
	}
	filterChanged := d.Access == "service" && !changed && opt.Config.ISP != d.Config.ISP
	if filterChanged {
		// New filters invalidate the catalog only, not device registration
		// or already accumulated usage for this same service.
		d.Feed = initial().Feed
		d.Updated = 0
	}
	reset := changed || filterChanged || opt.Config.Fragment != d.Config.Fragment || opt.Config.Bypass != d.Config.Bypass ||
		opt.Config.Endpoint != d.Config.Endpoint || opt.Config.SNI != d.Config.SNI || opt.Config.H2 != d.Config.H2
	if reset {
		d.LastWarp = nil
	}
	d.URL, d.Windows, d.Config = opt.URL, opt.Windows, opt.Config
	if err := a.commit(d); err != nil {
		return err
	}
	if reset {
		a.ping = map[string]int{}
	}
	if changed {
		a.lease = lease{}
		a.problem = ""
	}
	return nil
}
func (a *App) autoSync() {
	a.mu.Lock()
	d := a.d
	a.mu.Unlock()
	if d.Access == "personal" {
		return
	}
	if d.Access == "service" {
		if d.Device.Status == "active" {
			_ = a.Sync()
		}
		return
	}
	if d.Windows {
		if d.hasKey() {
			_ = a.Sync()
		}
		return
	}
	if d.URL != primary {
		return
	}
	age := time.Now().Unix() - d.Updated
	if d.Feed.Panel && len(d.Feed.Nodes) > 0 && d.Feed.ISP == d.Config.ISP && age >= 0 && age < 300 {
		return
	}
	_ = a.Sync()
}
func (a *App) Sync() error {
	return a.async("sync", func(ctx context.Context, d Data) error {
		if d.Access == "service" {
			return a.syncDevice(ctx, d)
		}
		if d.accessMode() == "personal" && (d.URL == "" || isVendor(d.URL)) {
			return noSubscription
		}
		f, e := syncSource(ctx, d, a.progress, a.validate)
		if d.accessMode() == "personal" {
			f.Ads = nil
			f.Notice = ""
		}
		if e != nil {
			if d.Windows && (errors.Is(e, invalidKey) || errors.Is(e, revokedKey)) {
				a.mu.Lock()
				defer a.mu.Unlock()
				d.clearRemote()
				d.WindowsKey = ""
				a.ping = map[string]int{}
				if err := a.commit(d); err != nil {
					a.d = d
					a.revision++
					return fmt.Errorf("%w %v", e, err)
				}
				return e
			}
			if len(d.Feed.Nodes) > 0 {
				return fmt.Errorf("%w فهرست ذخیره‌شده همچنان در دسترس است.", e)
			}
			return e
		}
		if d.accessMode() != "personal" && !d.Windows && f.Panel && d.Feed.Panel {
			if f.Ads == nil {
				f.Ads = d.Feed.Ads
			}
			if f.Ping == 0 {
				f.Ping = d.Feed.Ping
			}
			if f.TestMax == 0 {
				f.TestMax = d.Feed.TestMax
			}
		}
		if f.Warp != d.Feed.Warp {
			d.LastWarp = nil
		}
		d.Feed = f
		d.Updated = time.Now().Unix()
		if d.Config.Usage {
			d.flush(ctx)
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return a.commitFeed(d)
	})
}
func (a *App) Import(text, key string) error {
	a.mu.Lock()
	if a.closing || a.cancel != nil {
		a.mu.Unlock()
		return busy
	}
	if key == "" {
		key = a.d.Key
	}
	rev, config, validate := a.revision, a.d.Config, a.validate
	a.mu.Unlock()
	f, err := parseFeed([]byte(text), key)
	if err == nil && validate != nil {
		err = validate(context.Background(), &f, config)
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if err != nil {
		return err
	}
	if a.closing || a.cancel != nil || rev != a.revision {
		return busy
	}
	d := a.d
	d.Local = append([]Node{}, d.Local...)
	m := index(d.Local)
	count := 0
	ids := map[string]string{}
	for _, n := range f.Nodes {
		if len(n.Hops) > 0 {
			continue
		}
		old := n.ID
		n.ID = idFor(n.Raw)
		ids[old] = n.ID
		n.Local = true
		if _, ok := m[n.ID]; ok {
			continue
		}
		d.Local = append(d.Local, n)
		m[n.ID] = n
		count++
	}
	for _, n := range f.Nodes {
		if len(n.Hops) > 0 {
			var h []string
			for _, id := range n.Hops {
				h = append(h, ids[id])
			}
			if ch, ok := chain("local:"+uid(), n.Name, h, m, true); ok {
				if slices.ContainsFunc(d.Local, func(existing Node) bool { return ch.Name == existing.Name && slices.Equal(ch.Hops, existing.Hops) }) {
					continue
				}
				ch.Flags = n.Flags
				d.Local = append(d.Local, ch)
				count++
			}
		}
	}
	if count == 0 {
		return errors.New("این کانفیگ‌ها قبلاً وارد شده‌اند.")
	}
	if len(d.Local) > 2000 {
		return errors.New("حداکثر ۲۰۰۰ مسیر محلی قابل نگهداری است.")
	}
	if err = a.commit(d); err == nil {
		a.log(fmt.Sprint(count, " مسیر وارد شد"))
	}
	return err
}
func (a *App) Chain(id, name string, ids []string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	d := a.d
	d.Local = append([]Node{}, d.Local...)
	ch, ok := chain(id, name, ids, index(d.nodes()), true)
	if !ok {
		return errors.New("نام و دو تا پنج سرور متفاوت برای زنجیره لازم است.")
	}
	if id == "" {
		if len(d.Local) >= 2000 {
			return errors.New("حداکثر ۲۰۰۰ مسیر محلی قابل نگهداری است.")
		}
		ch.ID = "local:" + uid()
		d.Local = append(d.Local, ch)
	} else {
		found := false
		for i, x := range d.Local {
			if x.ID == id && len(x.Hops) > 0 {
				d.Local[i] = ch
				found = true
			}
		}
		if !found {
			return badFeed
		}
		delete(a.ping, id)
	}
	return a.commit(d)
}
func (a *App) Remove(id string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	d := a.d
	d.Local = nil
	for _, n := range a.d.Local {
		for _, hop := range n.Hops {
			if hop == id {
				return errors.New("این سرور عضو زنجیره است. ابتدا زنجیره را ویرایش کنید.")
			}
		}
		if n.ID != id {
			d.Local = append(d.Local, n)
		}
	}
	if len(d.Local) == len(a.d.Local) {
		return badFeed
	}
	d.Favorites = cloneFavorites(d.Favorites, id)
	if err := a.commit(d); err != nil {
		return err
	}
	delete(a.ping, id)
	return nil
}
func cloneFavorites(stars map[string]bool, exclude string) map[string]bool {
	result := map[string]bool{}
	for k, v := range stars {
		if k != exclude {
			result[k] = v
		}
	}
	return result
}
func (a *App) Star(id string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	d := a.d
	if _, ok := index(d.nodes())[id]; !ok {
		return badFeed
	}
	d.Favorites = cloneFavorites(d.Favorites, id)
	if !a.d.Favorites[id] {
		d.Favorites[id] = true
	}
	return a.commit(d)
}
func (a *App) RegisterWarp() error {
	return a.async("register", func(ctx context.Context, d Data) error {
		if !d.Feed.Warp.Enabled {
			return errors.New("پنل WARP را غیرفعال کرده است.")
		}
		profile, err := a.engine.register(ctx)
		if err != nil {
			return err
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		if ctx.Err() != nil {
			return ctx.Err()
		}
		d.LastWarp = nil
		d.WarpProfile = profile
		if err = a.commit(d); err == nil {
			a.log("دستگاه WARP ثبت شد")
		}
		return err
	})
}
func (a *App) ForgetWarp() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	d := a.d
	d.LastWarp = nil
	delete(a.ping, "warp")
	d.WarpProfile = nil
	return a.commit(d)
}
func (a *App) mark(id string, ms int) { a.mu.Lock(); a.ping[id] = ms; a.mu.Unlock() }
func (a *App) measure(ctx context.Context, d Data, nodes []Node) error {
	m := index(d.nodes())
	if d.Access == "service" {
		count := 0
		for _, n := range nodes {
			if usesDevice(n, m) {
				count++
			}
		}
		if count > 5 {
			return errors.New("برای تست سرویس حداکثر پنج مسیر را انتخاب کنید.")
		}
	}
	ok := 0
	var failure error
	for pos := 0; pos < len(nodes); pos += 24 {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		jobs, err := a.convert(ctx, d, nodes[pos:min(pos+24, len(nodes))], m)
		if err != nil {
			return err
		}
		success, last := a.probeJobs(ctx, d, jobs, pos, len(nodes))
		wipeInputs(jobs)
		ok += success
		if last != nil {
			failure = last
		}
	}
	if ok == 0 && failure != nil {
		return failure
	}
	return ctx.Err()
}

// Keep only sanitized errors from the core and the HTTP probe.
func (a *App) probeJobs(ctx context.Context, d Data, jobs []task, completed, total int) (int, error) {
	var wg sync.WaitGroup
	var failure error
	ok := 0
	sem := make(chan struct{}, 2)
	for _, job := range jobs {
		select {
		case <-ctx.Done():
			wg.Wait()
			return 0, ctx.Err()
		case sem <- struct{}{}:
		}
		wg.Add(1)
		go func(t task) {
			defer wg.Done()
			defer func() { <-sem }()
			limit := d.Feed.TestMax
			if limit == 0 {
				limit = 18000
			}
			probe, cancel := context.WithTimeout(ctx, time.Duration(limit)*time.Millisecond)
			defer cancel()
			ms := -1
			p, err := a.engine.xray(probe, t)
			if err == nil {
				ms, err = a.engine.check(probe, t.Port, d.Feed.Ping)
				p.stop()
			}
			if probe.Err() != nil {
				ms = -1
				err = errors.New("زمان سنجش مسیر تمام شد.")
			}
			a.mu.Lock()
			defer a.mu.Unlock()
			if ctx.Err() != nil {
				return
			}
			if err == nil {
				ok++
			} else {
				failure = err
			}
			a.ping[t.Node.ID] = ms
			completed++
			a.detail = fmt.Sprintf("%d / %d", completed, total)
		}(job)
	}
	wg.Wait()
	return ok, failure
}
func (a *App) Measure(ids []string) error {
	return a.async("testing", func(ctx context.Context, d Data) error {
		if len(ids) == 1 && ids[0] == "warp" {
			l := new(link)
			defer l.close()
			ms, _, err := a.startWarp(ctx, d, l)
			if ctx.Err() == nil {
				a.mark("warp", ms)
			}
			return err
		}
		if len(ids) == 1 && strings.HasPrefix(ids[0], "quick:") {
			all := d.nodes()
			a.mu.Lock()
			paths := candidates(ids[0], all, a.ping)
			a.mu.Unlock()
			if d.Access == "service" {
				paths = paths[:min(5, len(paths))]
			}
			if len(paths) == 0 {
				return badFeed
			}
			return a.measure(ctx, d, paths)
		}
		var list []Node
		m := index(d.nodes())
		for _, id := range ids {
			if n, ok := m[id]; ok {
				list = append(list, n)
				delete(m, id)
			}
		}
		if len(list) == 0 {
			return badFeed
		}
		a.progress(fmt.Sprintf("0 / %d", len(list)))
		return a.measure(ctx, d, list)
	})
}
func score(p int) int {
	if p == 0 {
		return 999999
	}
	if p < 0 {
		return 1000000
	}
	return p
}
func candidates(selection string, nodes []Node, ping map[string]int) []Node {
	if selection == "warp" {
		return []Node{{ID: "warp", Name: "WARP · MASQUE"}}
	}
	m := index(nodes)
	var list []Node
	if n, ok := m[selection]; ok {
		if n.Group == "" || len(n.Hops) > 0 {
			return []Node{n}
		}
		for _, x := range nodes {
			if x.Group == n.Group && x.ID != n.ID && x.Local == n.Local && x.Deferred == n.Deferred && (x.Raw != "" || x.Deferred) {
				list = append(list, x)
			}
		}
		sort.SliceStable(list, func(i, j int) bool { return list[i].Order < list[j].Order })
		return append([]Node{n}, list...)
	}
	exit := strings.TrimPrefix(selection, "quick:")
	for _, x := range nodes {
		if len(x.Hops) > 0 {
			continue
		}
		switch {
		case selection == "auto" && x.Smart:
			list = append(list, x)
		case strings.HasPrefix(selection, "mode:") && slices.Contains(x.Modes, strings.TrimPrefix(selection, "mode:")):
			list = append(list, x)
		case strings.HasPrefix(selection, "region:") && x.Country == strings.TrimPrefix(selection, "region:"):
			list = append(list, x)
		case strings.HasPrefix(selection, "quick:") && x.Smart && x.ID != exit && x.Eligible && m[exit].Eligible:
			if n, ok := chain("quick:"+x.ID+":"+exit, x.Name+" ← "+m[exit].Name, []string{x.ID, exit}, m, false); ok {
				list = append(list, n)
			}
		}
	}
	key := func(n Node) int {
		if len(n.Hops) > 0 && ping[n.ID] == 0 {
			return score(ping[n.Hops[0]])
		}
		return score(ping[n.ID])
	}
	sort.SliceStable(list, func(i, j int) bool { return key(list[i]) < key(list[j]) })
	return list
}

func (a *App) Connect(selection string) error {
	return a.async("connecting", func(ctx context.Context, d Data) error {
		if d.Config.Mode == "tun" && !admin() {
			return errors.New("برای TUN برنامه را ببندید و با Run as administrator اجرا کنید.")
		}
		if !portFree(d.Config.Port) {
			return errors.New("پورت محلی اشغال است. پورت دیگری انتخاب کنید.")
		}
		all := d.nodes()
		m := index(all)
		a.mu.Lock()
		nodes := candidates(selection, all, a.ping)
		a.mu.Unlock()
		if len(nodes) == 0 {
			return errors.New("سرور سازگار برای این انتخاب موجود نیست.")
		}
		pool := selection == "auto" || strings.HasPrefix(selection, "quick:") || strings.HasPrefix(selection, "region:") || strings.HasPrefix(selection, "mode:")
		last := errors.New("هیچ‌یک از مسیرهای انتخاب‌شده در زمان تعیین‌شده پاسخ نداد.")
	retry:
		for round := 0; round < 3; round++ {
			size := 1 // manual picks and peers are resolved on demand
			if pool {
				size = 6
			}
			if d.Access == "service" && pool {
				size = 5
				nodes = nodes[:min(len(nodes), 5)]
			}
			for group := range slices.Chunk(nodes, size) {
				var jobs []task
				if group[0].ID == "warp" {
					jobs = []task{{Node: group[0]}}
				} else {
					if d.Access == "service" {
						a.progress("دریافت جزئیات مسیر از پنل")
					}
					var err error
					jobs, err = a.convert(ctx, d, group, m)
					if errors.Is(err, routeUnavailable) {
						last = err
						continue
					}
					if err != nil {
						return err
					}
				}
				batch := jobs
				for len(jobs) > 0 {
					if ctx.Err() != nil {
						wipeInputs(batch)
						return ctx.Err()
					}
					if len(jobs) > 1 {
						a.progress("انتخاب اولین مسیر پاسخ‌گو")
					} else {
						a.progress("اتصال به " + jobs[0].Node.Name)
					}
					winner, remaining, err := a.selectRoute(ctx, d, jobs)
					if err != nil {
						last = fmt.Errorf("بررسی مسیر سرور ناموفق بود. %w", err)
						wipeInputs(batch)
						break
					}
					jobs = remaining
					n := winner.job.Node
					a.progress("اتصال به " + n.Name)
					online, err := a.session(ctx, d, winner, batch)
					clear(winner.job.Input)
					last = err
					if errors.Is(err, routeFailure) || errors.Is(err, accessStopped) {
						wipeInputs(batch)
						return err
					}
					if ctx.Err() != nil {
						wipeInputs(batch)
						return nil
					}
					if online {
						a.mark(n.ID, -1)
						if !d.Config.Reconnect {
							return err
						}
						a.mu.Lock()
						a.phase = "connecting"
						a.start = 0
						a.up = 0
						a.down = 0
						a.active = Node{}
						a.log("اتصال از دست رفت. تلاش مجدد")
						a.mu.Unlock()
						select {
						case <-ctx.Done():
							return nil
						case <-time.After(2 * time.Second):
						}
						if pool && len(nodes) > 1 {
							// Stay within the original user-selected pool. A
							// failed winner should not lead the next round.
							for i, x := range nodes {
								if x.ID == n.ID {
									copy(nodes[i:], nodes[i+1:])
									nodes[len(nodes)-1] = x
									break
								}
							}
						}
						if n.ID == "warp" {
							a.mu.Lock()
							d.LastWarp = a.d.LastWarp
							a.mu.Unlock()
						}
						continue retry // never reuse an old resolved batch after a disconnect
					} else {
						a.mark(n.ID, -1)
					}
				}
			}
			break
		}
		return last
	})
}

var routeFailure = errors.New("راه‌اندازی شبکهٔ محلی ناموفق بود.")

// Do not retain the rendered configurations of the other candidates
// for the duration of a connection. Xray has consumed stdin at this point.
func wipeInputs(batch []task) {
	for _, job := range batch {
		clear(job.Input)
	}
}
func (a *App) session(ctx context.Context, d Data, picked candidate, batch []task) (online bool, finalErr error) {
	t := picked.job
	if picked.cancel != nil {
		defer picked.cancel()
	}
	e := a.engine
	n := t.Node
	l := &link{port: t.Port, upstream: picked.proc}
	service := d.Access == "service" && usesDevice(n, index(d.nodes()))
	var refreshExpiry func()
	if service {
		// Device validity is independent of the short-lived API token.
		// Stop at the stated deadline, even during a blocking network check.
		var cancel context.CancelCauseFunc
		ctx, cancel = context.WithCancelCause(ctx)
		var expiry *time.Timer
		refreshExpiry = func() {
			a.mu.Lock()
			until := a.d.Device.Expires
			a.mu.Unlock()
			if expiry != nil {
				expiry.Stop()
			}
			if until <= 0 {
				return
			}
			left := time.Until(time.Unix(until, 0))
			if left <= 0 {
				cancel(deviceExpired)
				return
			}
			expiry = time.AfterFunc(left, func() { cancel(deviceExpired) })
		}
		refreshExpiry()
		defer func() {
			if expiry != nil {
				expiry.Stop()
			}
			cancel(context.Canceled)
			if errors.Is(context.Cause(ctx), deviceExpired) {
				finalErr = fmt.Errorf("%w %w", accessStopped, a.serviceError(d.Device, deviceExpired))
			}
		}()
	}
	defer l.close()
	if ctx.Err() != nil {
		return false, ctx.Err()
	}
	var err error
	ms := picked.ms
	var warp warpAttempt
	if n.ID == "warp" {
		ms, warp, err = a.startWarp(ctx, d, l)
		if err != nil {
			return false, err
		}
		n.Name = warp.label()
	}
	if err = e.route(ctx, l, d.Config); err != nil {
		return false, fmt.Errorf("%w %v", routeFailure, err)
	}
	if _, err = e.check(ctx, d.Config.Port, d.Feed.Ping); err != nil {
		return false, fmt.Errorf("تست از طریق هستهٔ شبکه ناموفق بود. %w", err)
	}
	wipeInputs(batch)
	if err = e.activateProxy(ctx, l, d.Config); err != nil {
		return false, fmt.Errorf("%w %w", routeFailure, err)
	}
	a.mu.Lock()
	if ctx.Err() != nil {
		a.mu.Unlock()
		return false, ctx.Err()
	}
	a.phase = "online"
	a.active = n
	a.start = time.Now().Unix()
	a.ping[n.ID] = ms
	a.detail = ""
	a.log("متصل شد • " + n.Name)
	a.mu.Unlock()
	var up, down int64
	defer func() {
		l.close()
		a.mu.Lock()
		defer a.mu.Unlock()
		data := a.d
		a.up, a.down = 0, 0
		if n.ID == "warp" {
			data.LastWarp = &warp
		}
		data.TotalUp += up
		data.TotalDown += down
		if data.Config.Usage && !errors.Is(context.Cause(ctx), deviceExpired) && (data.Access != "service" || data.Device.Status == "active") {
			data.record(n, up, down)
		}
		if a.commit(data) != nil {
			a.log("آمار جلسه ذخیره نشد")
		}
	}()
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	health := time.NewTicker(35 * time.Second)
	defer health.Stop()
	dropped := errors.New("ارتباط قطع شد. اتصال اینترنت را بررسی کنید.")
	failed := 0
	var accessTick <-chan time.Time
	if service {
		timer := time.NewTicker(5 * time.Minute)
		defer timer.Stop()
		accessTick = timer.C
	}
	for {
		select {
		case <-ctx.Done():
			return true, nil
		case <-l.upstream.done:
			return true, dropped
		case <-l.router.done:
			return true, dropped
		case <-tick.C:
			if u, v, err := l.counts(); err == nil {
				up, down = u, v
				a.mu.Lock()
				a.up = u
				a.down = v
				a.mu.Unlock()
			}
		case <-accessTick:
			if err := a.checkAccess(ctx, d, n); err != nil {
				return true, fmt.Errorf("%w %w", accessStopped, err)
			}
			refreshExpiry()
		case <-health.C:
			ms, err := e.check(ctx, d.Config.Port, d.Feed.Ping)
			if err != nil {
				failed++
				if failed >= 3 {
					return true, dropped
				}
			} else {
				failed = 0
				a.mark(n.ID, ms)
			}
		}
	}
}
func usageURL(s string) string {
	u, e := url.Parse(s)
	if e != nil || u.Scheme != "https" || !strings.HasSuffix(u.Path, "/api/v1/configs") {
		return ""
	}
	u.Path = strings.TrimSuffix(u.Path, "configs") + "usage"
	u.RawQuery = ""
	u.Fragment = ""
	return u.String()
}
func (d *Data) record(n Node, up, down int64) {
	if d.Access == "personal" || n.Local && len(n.Hops) == 0 || usageURL(d.URL) == "" {
		return
	}
	id := n.ID
	if len(n.Hops) > 0 {
		id = n.Hops[len(n.Hops)-1]
	}
	if !regexp.MustCompile(`(?i)^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$`).MatchString(id) {
		return
	}
	if d.Config.ShareInstall && d.Config.Usage && d.InstallID == "" {
		d.InstallID = uid()
	}
	const limit int64 = 1000000000000
	for conn := 1; conn == 1 || up > 0 || down > 0; conn = 0 {
		u, v := min(limit, up), min(limit, down)
		d.Reports = append(d.Reports, Report{ID: uid(), InstallID: d.InstallID, Config: id, Up: u, Down: v, Connects: conn})
		up -= u
		down -= v
	}
}
func (d *Data) flush(parent context.Context) {
	if d.Access == "personal" {
		return
	}
	endpoint := usageURL(d.URL)
	if endpoint == "" {
		return
	}
	ctx, cancel := context.WithTimeout(parent, 6*time.Second)
	defer cancel()
	client := http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	for len(d.Reports) > 0 {
		b, _ := json.Marshal(d.Reports[0])
		req, err := http.NewRequestWithContext(ctx, "POST", endpoint, bytes.NewReader(b))
		if err != nil {
			return
		}
		req.Header.Set("Content-Type", "application/json")
		r, err := client.Do(req)
		if err != nil {
			return
		}
		r.Body.Close()
		c := r.StatusCode
		if !(c >= 200 && c < 300 || c == 400 || c == 404 || c == 413 || c == 422) {
			return
		}
		d.Reports = d.Reports[1:]
	}
}

func (a *App) promotionAllowed(target string) bool {
	u, e := url.Parse(target)
	if e != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" || u.User != nil || len(target) > 2048 || strings.ContainsAny(target, "\r\n\t\\\" ") {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.d.Access == "personal" {
		return false
	}
	if a.d.Access == "service" && (!adHTTPS(target) || a.d.Device.Status != "active" || (a.d.Device.Expires > 0 && a.d.Device.Expires <= time.Now().Unix())) {
		return false
	}
	var ads struct {
		Startup string `json:"startup_click_url"`
		Promo   string `json:"promo_click_url"`
		Buttons []struct {
			URL string `json:"click_url"`
		} `json:"promo_buttons"`
	}
	if json.Unmarshal(a.d.Feed.Ads, &ads) != nil {
		return false
	}
	if target == ads.Startup || target == ads.Promo {
		return true
	}
	for _, b := range ads.Buttons {
		if target == b.URL {
			return true
		}
	}
	return false
}

// Rename a local server without changing the IDs referenced by chains or favourites.
func (a *App) Rename(id, name string) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closing || a.cancel != nil {
		return busy
	}
	name = trim(name, 80)
	if name == "" {
		return errors.New("نام سرور را وارد کنید.")
	}
	d := a.d
	d.Local = slices.Clone(d.Local)
	for i, n := range d.Local {
		if n.ID == id && len(n.Hops) == 0 {
			d.Local[i].Name = name
			return a.commit(d)
		}
	}
	return badFeed
}
