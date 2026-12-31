package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"maps"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"time"
)

// Device is written only through the user's DPAPI-protected library.
// The short-lived bearer is separate and is never part of Data or Snapshot.
type device struct {
	ID, Secret, URL, Status string
	Expires                 int64
}
type lease struct {
	ID, Token string
	Until     time.Time
}
type subscription struct {
	URL, Key string
	Feed     Feed
	Updated  int64
}

var deviceUUID = regexp.MustCompile("(?i)^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$")
var (
	consentRequired = errors.New("ابتدا با ثبت این نصب روی پنل مشخص‌شده موافقت کنید.")
	deviceUnknown   = errors.New("اعتبار دستگاه تأیید نشد. ثبت جدید به‌صورت خودکار انجام نمی‌شود.")
	devicePending   = errors.New("در انتظار تأیید مدیر هستید. شناسه در تنظیمات است. پس از تأیید دوباره همگام‌سازی کنید.")
	deviceRevoked   = errors.New("مدیر دسترسی این نصب را لغو کرده است.")
	deviceExpired   = errors.New("اعتبار این نصب تمام شده است. پس از تمدید توسط مدیر همگام‌سازی کنید.")
	noSubscription  = errors.New("در حالت شخصی ابتدا اشتراک خود را وارد کنید یا یک سرور محلی اضافه کنید.")
	invalidService  = errors.New("پاسخ سرویس ویندوز معتبر نیست. نشانی پنل و نسخهٔ بک‌اند را بررسی کنید.")
)

func (d Data) accessMode() string {
	if d.Access != "" {
		return d.Access
	}
	if d.Windows {
		if !d.hasKey() && d.URL == primary {
			return "personal"
		}
		return "windows"
	}
	if d.URL != primary {
		return "personal"
	}
	return "legacy"
}
func (d Data) personalURL() string {
	if d.accessMode() == "personal" && d.URL != primary {
		return d.URL
	}
	if d.Personal != nil {
		return d.Personal.URL
	}
	return ""
}
func (d Data) serviceURL() string {
	if d.Device.ID != "" {
		return d.Device.URL
	}
	return primary
}
func isVendor(address string) bool {
	u, err := url.Parse(address)
	if err != nil {
		return true
	}
	for _, known := range []string{primary, direct, github} {
		v, _ := url.Parse(known)
		if strings.EqualFold(strings.TrimSuffix(u.Hostname(), "."), v.Hostname()) && (known != github || u.Path == v.Path) {
			return true
		}
	}
	return false
}
func (d *Data) chooseAccess(mode, address string, consent bool) error {
	if mode == "windows" || mode == "legacy" {
		mode = ""
	}
	switch mode {
	case "service":
		if !validPrivateURL(address) {
			return errors.New("نشانی پنل HTTPS باید به ‎/api/v1/configs ختم شود.")
		}
		if d.Device.ID != "" && d.Device.URL != address {
			return errors.New("برای تغییر پنل ابتدا ثبت فعلی را حذف کنید.")
		}
		if d.Access != "service" && !consent {
			return consentRequired
		}
		if d.Device.ID == "" {
			if !consent {
				return consentRequired
			}
			var secret [32]byte
			rand.Read(secret[:])
			d.Device = device{ID: uid(), Secret: hex.EncodeToString(secret[:]), URL: address, Status: "new"}
		}
	case "personal":
		if address != "" && (isVendor(address) || address == d.Device.URL) {
			return errors.New("نشانی پنل سرویس را در بخش سرویس وارد کنید.")
		}
	case "":
	default:
		return badFeed
	}
	if d.accessMode() == "personal" && mode != "personal" && d.URL != "" && d.URL != primary {
		d.Personal = &subscription{d.URL, d.Key, d.Feed, d.Updated}
	}
	d.Access = mode
	return nil
}

// Endpoints have a fixed path and never follow redirects, including same-origin ones.
func (v device) request(ctx context.Context, path, bearer string, body, output any) error {
	if !validPrivateURL(v.URL) || !keyFormat.MatchString(bearer) || !deviceUUID.MatchString(v.ID) {
		return consentRequired
	}
	method := "POST"
	if path == "device" {
		method = "DELETE"
	}
	b, err := json.Marshal(body)
	if err != nil {
		return invalidService
	}
	address := strings.TrimSuffix(v.URL, "/configs") + "/windows/" + path
	status, raw, err := panelExchange(ctx, method, address, path, bearer, b)
	if err != nil {
		return err
	}
	switch status {
	case 200:
	case 401:
		return deviceUnknown
	case 403:
		return deviceRevoked
	case 410:
		return deviceExpired
	case 423:
		return devicePending
	case 429:
		return errors.New("تعداد درخواست‌ها زیاد است. یک دقیقه دیگر دوباره تلاش کنید.")
	case 503:
		if path == "enroll" {
			return errors.New("ثبت دستگاه جدید در این پنل فعلاً بسته است.")
		}
		return invalidService
	case 404:
		if path == "resolve" {
			return routeUnavailable
		}
		return invalidService
	default:
		return invalidService
	}
	if len(raw) > maxFeed || json.Unmarshal(raw, output) != nil {
		return invalidService
	}
	return nil
}

// All lease mutations run inside the exclusive App operation or under mu while idle.
func (a *App) stateChange(v device, status string, expires int64) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	d := a.d
	if d.Access != "service" || d.Device.ID != v.ID {
		return consentRequired
	}
	if d.Device.Status == status && d.Device.Expires == expires && status == "active" {
		return nil
	}
	d.Device.Status = status
	d.Device.Expires = expires
	if status != "active" {
		d.clearRemote()
		a.ping = map[string]int{}
		a.lease = lease{}
	}
	if err := a.commit(d); err != nil {
		// A storage error must not leave the in-memory view authorized.
		if status != "active" {
			a.d = d
			a.revision++
		}
		return err
	}
	return nil
}

// A definitive denial invalidates both metadata and the bearer. Transient
// transport errors, rate limits and a retired route do not revoke a device.
func (a *App) serviceError(v device, err error) error {
	state := ""
	switch {
	case errors.Is(err, deviceUnknown):
		state = "unknown"
	case errors.Is(err, deviceRevoked):
		state = "revoked"
	case errors.Is(err, deviceExpired):
		state = "expired"
	case errors.Is(err, devicePending):
		state = "pending"
	}
	if state != "" {
		if e := a.stateChange(v, state, 0); e != nil {
			return errors.Join(err, e)
		}
	}
	return err
}

func (a *App) withAccess(ctx context.Context, d Data, path string, body, out any) error {
	v := d.Device
	if d.Access != "service" || v.ID == "" || d.URL != v.URL {
		return consentRequired
	}
	identity := obj{"id": v.ID}
	if v.Status == "new" {
		var ack struct{ ID string }
		if e := v.request(ctx, "enroll", v.Secret, identity, &ack); e != nil {
			return e
		}
		if ack.ID != v.ID {
			return invalidService
		}
		if e := a.stateChange(v, "registered", 0); e != nil {
			return e
		}
	}
	for retry := 0; retry < 2; retry++ {
		if a.lease.ID != v.ID || !time.Now().Before(a.lease.Until) || v.Expires > 0 && v.Expires <= time.Now().Unix() {
			a.lease = lease{}
			var auth struct {
				Token        string
				TTL, Expires int64
			}
			if e := v.request(ctx, "session", v.Secret, identity, &auth); e != nil {
				return a.serviceError(v, e)
			}
			if auth.Expires > 0 && auth.Expires <= time.Now().Unix() {
				return a.serviceError(v, deviceExpired)
			}
			if !keyFormat.MatchString(auth.Token) || auth.TTL <= 0 || auth.TTL > 900 || auth.Expires <= 0 {
				return invalidService
			}
			if err := a.stateChange(v, "active", auth.Expires); err != nil {
				return err
			}
			v.Expires = auth.Expires
			until := time.Now().Add(time.Duration(auth.TTL-10) * time.Second)
			if bound := time.Unix(auth.Expires, 0); bound.Before(until) {
				until = bound
			}
			a.lease = lease{v.ID, auth.Token, until}
		}
		e := v.request(ctx, path, a.lease.Token, body, out)
		if !errors.Is(e, deviceUnknown) {
			return a.serviceError(v, e)
		}
		a.lease = lease{}
	}
	return a.serviceError(v, deviceUnknown)
}
func (a *App) syncDevice(ctx context.Context, d Data) error {
	a.progress("بررسی دسترسی سرویس")
	var data json.RawMessage
	if e := a.withAccess(ctx, d, "catalog", obj{"isp": d.Config.ISP}, &data); e != nil {
		return e
	}
	f, e := parsePayload(data, true, true)
	if e != nil || !f.Panel {
		return invalidService
	}
	f.Source = "سرویس ویندوز"
	f.ISP = d.Config.ISP
	a.mu.Lock()
	d = a.d
	a.mu.Unlock()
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
}
func (a *App) Unregister(localOnly bool) error {
	return a.async("sync", func(ctx context.Context, d Data) error {
		v := d.Device
		if v.ID == "" {
			return consentRequired
		}
		if !localOnly {
			var result struct{ Deleted bool }
			if e := v.request(ctx, "device", v.Secret, obj{"id": v.ID}, &result); e != nil {
				return e
			}
			if !result.Deleted {
				return invalidService
			}
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		a.lease = lease{}
		d.Device = device{}
		if d.Access == "service" {
			d.clearRemote()
			d.Access = "personal"
			d.URL = ""
			d.Windows = false
			d.Config.Usage = false
			d.Config.ShareInstall = false
			d.Config.ISP = ""
			d.restorePersonal()
			a.ping = map[string]int{}
		}
		if err := a.commit(d); err != nil {
			return err
		}
		if localOnly {
			a.log("اعتبار محلی پاک شد")
		} else {
			a.log("ثبت دستگاه از پنل حذف شد")
		}
		return nil
	})
}
func (d *Data) restorePersonal() {
	if x := d.Personal; x != nil {
		d.Feed = x.Feed
		d.Updated = x.Updated
		d.URL = x.URL
		d.Key = x.Key
		d.Personal = nil
	}
}

func usesDevice(n Node, m map[string]Node) bool {
	if n.Deferred {
		return true
	}
	for _, id := range n.Hops {
		if m[id].Deferred {
			return true
		}
	}
	return false
}

var routeUnavailable = errors.New("این مسیر دیگر در دسترس نیست. فهرست را به‌روز کنید.")

func serviceIDs(nodes []Node, m map[string]Node) []string {
	var ids []string
	for _, n := range nodes {
		parts := n.Hops
		if len(parts) == 0 {
			parts = []string{n.ID}
		}
		for _, id := range parts {
			if m[id].Deferred && !slices.Contains(ids, id) {
				ids = append(ids, id)
			}
		}
	}
	return ids
}

// Decrypted connection details never enter the catalog or the UI.
func (a *App) materialize(ctx context.Context, d Data, nodes []Node, m map[string]Node) (map[string]Node, error) {
	ids := serviceIDs(nodes, m)
	if len(ids) == 0 {
		return m, nil
	}
	if d.Access != "service" || len(ids) > 5 {
		return nil, badFeed
	}
	var result struct {
		Routes []struct {
			ID  string
			Raw string `json:"raw_content"`
		}
	}
	if e := a.withAccess(ctx, d, "resolve", obj{"ids": ids, "isp": d.Config.ISP}, &result); e != nil {
		return nil, e
	}
	if len(result.Routes) != len(ids) {
		return nil, invalidService
	}
	tmp := maps.Clone(m)
	for _, r := range result.Routes {
		n := tmp[r.ID]
		raw := strings.TrimSpace(r.Raw)
		parsed, ok := makeNode(raw, "route")
		if !slices.Contains(ids, r.ID) || !n.Deferred || !ok || !parsed.Eligible || !strings.Contains(raw, "://") || strings.HasPrefix(raw, "[") || strings.ContainsAny(raw, "\r\n") {
			return nil, invalidService
		}
		n.Raw = raw
		n.Deferred = false
		tmp[r.ID] = n
	}
	return tmp, nil
}
func (a *App) convert(ctx context.Context, d Data, nodes []Node, m map[string]Node) ([]task, error) {
	if d.Access != "service" {
		return a.engine.convert(ctx, nodes, m, d.Config)
	}
	if len(nodes) == 0 {
		return nil, badFeed
	}
	// Resolve up to five distinct IDs per request, including shared hops.
	// Run a single converter so that all listeners get distinct ports.
	tmp := m
	var ready []Node
	for len(nodes) > 0 {
		end := len(nodes)
		for end > 1 && len(serviceIDs(nodes[:end], tmp)) > 5 {
			end--
		}
		batch := nodes[:end]
		resolved, err := a.materialize(ctx, d, batch, tmp)
		if errors.Is(err, routeUnavailable) && len(batch) > 1 {
			// The API rejects a whole batch if just one ID was retired.
			// Isolate only those already selected, never retry access denials.
			for _, n := range batch {
				single, e := a.materialize(ctx, d, []Node{n}, tmp)
				if errors.Is(e, routeUnavailable) {
					a.mark(n.ID, -1)
					continue
				}
				if e != nil {
					return nil, e
				}
				tmp = single
				ready = append(ready, n)
			}
		} else if err != nil {
			return nil, err
		} else {
			tmp = resolved
			ready = append(ready, batch...)
		}
		nodes = nodes[end:]
	}
	if len(ready) == 0 {
		return nil, routeUnavailable
	}
	return a.engine.convert(ctx, ready, tmp, d.Config)
}

var accessStopped = errors.New("اتصال سرویس به دلیل تأیید نشدن دسترسی متوقف شد.")

func (a *App) checkAccess(ctx context.Context, d Data, n Node) error {
	m := index(d.nodes())
	ids := n.Hops
	if len(ids) == 0 {
		ids = []string{n.ID}
	}
	var remote []string
	for _, id := range ids {
		if m[id].Deferred {
			remote = append(remote, id)
		}
	}
	if len(remote) == 0 {
		return nil
	}
	var check struct{ Active bool }
	if e := a.withAccess(ctx, d, "check", obj{"ids": remote, "isp": d.Config.ISP}, &check); e != nil {
		return e
	}
	if !check.Active {
		return errors.New("مسیر دیگر مجاز نیست. فهرست را به‌روز کنید.")
	}
	return nil
}
