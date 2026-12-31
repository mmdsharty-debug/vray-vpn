package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// WebView2 gets one more way to load an ad if its own decoder cannot read
// the remote response. The Wails handler accepts a slot, never a URL. There
// is no TCP listener, no access to the config transport and no disk cache.
type mediaHandler struct {
	app    *App
	client *http.Client
	slots  chan struct{}
}

func publicMediaIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	return ip.Zone() == "" && ip.IsGlobalUnicast() && !ip.IsPrivate() &&
		!netip.MustParsePrefix("100.64.0.0/10").Contains(ip) &&
		!netip.MustParsePrefix("198.18.0.0/15").Contains(ip)
}
func mediaURL(s string) bool {
	if !adHTTPS(s) {
		return false
	}
	u, err := url.Parse(s)
	return err == nil && (u.Port() == "" || u.Port() == "443")
}

func newMediaHandler(a *App) *mediaHandler {
	// Validate actual dial addresses, including after DNS and HTTPS redirects.
	d := net.Dialer{Timeout: 7 * time.Second, ControlContext: func(_ context.Context, _, addr string, _ syscall.RawConn) error {
		endpoint, err := netip.ParseAddrPort(addr)
		if err != nil || endpoint.Port() != 443 || !publicMediaIP(endpoint.Addr()) {
			return errors.New("invalid media destination")
		}
		return nil
	}}
	tr := &http.Transport{DialContext: d.DialContext, TLSHandshakeTimeout: 7 * time.Second, ResponseHeaderTimeout: 10 * time.Second, DisableKeepAlives: true, DisableCompression: true}
	c := &http.Client{Transport: tr, Timeout: 22 * time.Second, CheckRedirect: func(req *http.Request, prev []*http.Request) error {
		if len(prev) > 4 || !mediaURL(req.URL.String()) {
			return http.ErrUseLastResponse
		}
		req.Header.Del("Referer")
		return nil
	}}
	return &mediaHandler{app: a, client: c, slots: make(chan struct{}, 2)}
}

func (a *App) campaignSlot(slot, seq string) (string, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	// When connected, leave network selection to WebView2 and the active route.
	if a.closing || (a.phase != "idle" && a.phase != "sync") || seq != strconv.FormatUint(a.syncSeq, 10) ||
		a.d.accessMode() == "personal" || !a.d.Feed.Panel {
		return "", false
	}
	v := a.d.Device
	if a.d.Access == "service" && (v.Status != "active" || (v.Expires > 0 && v.Expires <= time.Now().Unix())) {
		return "", false
	}
	var ad serviceCampaign
	if json.Unmarshal(a.d.Feed.Ads, &ad) != nil {
		return "", false
	}
	valid := func(target string) bool { return desktopTarget(target) || (a.d.Access != "service" && target == "") }
	if slot == "start" && ad.Enabled && valid(ad.Target) && (ad.Kind == "video" || ad.Kind == "image") {
		return ad.Media, ad.Kind == "video"
	}
	i, err := strconv.Atoi(slot)
	if err == nil && i >= 0 && i < len(ad.Buttons) && i < 60 {
		var b serviceButton
		if json.Unmarshal(ad.Buttons[i], &b) == nil && b.Enabled && valid(b.Target) {
			return b.Image, false
		}
	}
	return "", false
}

const imageLimit = 5 << 20
const videoLimit = 16 << 20

func sniffAd(b []byte, video bool) string {
	mime := http.DetectContentType(b)
	if video {
		switch mime {
		case "video/mp4", "video/webm":
			return mime
		}
		return ""
	}
	switch mime {
	case "image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp":
		return mime
	}
	return ""
}

func (h *mediaHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; sandbox")
	w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
	if r.Method != "GET" || !strings.HasPrefix(r.URL.Path, "/_campaign/") || r.Header.Get("X-Vray-Media") != "1" {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	slot, seq := strings.TrimPrefix(r.URL.Path, "/_campaign/"), r.URL.Query().Get("seq")
	addr, video := h.app.campaignSlot(slot, seq)
	if !mediaURL(addr) {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	select {
	case h.slots <- struct{}{}:
		defer func() { <-h.slots }()
	case <-r.Context().Done():
		return
	case <-time.After(4 * time.Second):
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	if current, _ := h.app.campaignSlot(slot, seq); current != addr {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	req, err := http.NewRequestWithContext(r.Context(), "GET", addr, nil)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	limit := int64(imageLimit)
	req.Header.Set("Accept", "image/jpeg,image/png,image/webp,image/gif,image/bmp")
	if video {
		limit = videoLimit
		req.Header.Set("Accept", "video/mp4,video/webm")
	}
	resp, err := h.client.Do(req)
	if err != nil {
		w.WriteHeader(http.StatusGatewayTimeout)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	if resp.ContentLength > limit {
		w.WriteHeader(http.StatusRequestEntityTooLarge)
		return
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	if int64(len(data)) > limit {
		w.WriteHeader(http.StatusRequestEntityTooLarge)
		return
	}
	mime := sniffAd(data, video)
	if mime == "" {
		w.WriteHeader(http.StatusUnsupportedMediaType)
		return
	}
	if current, _ := h.app.campaignSlot(slot, seq); current != addr {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	w.Header().Set("Content-Type", mime)
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	_, _ = w.Write(data)
}
