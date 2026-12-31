package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"time"
)

// Accept the host forms emitted by the Rust panel. Explicit local ports win.
// Old panel suggestions can still use the WireGuard port rather than MASQUE.
func normalizedPeer(raw string, panel bool) (string, bool) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "", true
	}
	if len(raw) > 255 {
		return "", false
	}
	host, port, err := net.SplitHostPort(raw)
	if err != nil {
		host, port, err = net.SplitHostPort(raw + ":443")
		if err != nil {
			return "", false
		}
	}
	if host == "" || strings.HasPrefix(raw, "[") != strings.Contains(host, ":") {
		return "", false
	}
	if net.ParseIP(host) == nil && !validSNI(host) {
		return "", false
	}
	n, err := strconv.ParseUint(port, 10, 16)
	if err != nil || n == 0 {
		return "", false
	}
	if panel && n != 4500 {
		n = 443
	}
	return net.JoinHostPort(strings.ToLower(host), strconv.Itoa(int(n))), true
}

type warpAttempt struct {
	Peer string
	H2   bool
}

func (w warpAttempt) label() string {
	if w.H2 {
		return "WARP · HTTP/2"
	}
	return "WARP · HTTP/3"
}

// Manual endpoints are pinned. A panel suggestion may fall back to Usque's
// registered defaults. Reuse a working transport only for the same settings.
func warpPlan(d Data) []warpAttempt {
	var peers []string
	if d.Config.Endpoint != "" {
		peer, _ := normalizedPeer(d.Config.Endpoint, false)
		peers = []string{peer}
	} else {
		peer, _ := normalizedPeer(d.Feed.Warp.Endpoint, true)
		if peer != "" {
			peers = append(peers, peer)
		}
		peers = append(peers, "")
	}
	protocols := []bool{false, true}
	if d.Config.H2 {
		protocols = []bool{true}
	}
	var plan []warpAttempt
	for _, h2 := range protocols {
		for _, peer := range peers {
			x := warpAttempt{peer, h2}
			if d.LastWarp != nil && *d.LastWarp == x {
				plan = append([]warpAttempt{x}, plan...)
			} else {
				plan = append(plan, x)
			}
		}
	}
	return plan
}

func resolvePeer(ctx context.Context, peer string) (string, error) {
	if peer == "" {
		return "", nil
	}
	h, p, err := net.SplitHostPort(peer)
	if err != nil {
		return "", err
	}
	if net.ParseIP(h) != nil {
		return peer, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, h)
	if err != nil || len(ips) == 0 {
		return "", errors.New("نام میزبان WARP پیدا نشد.")
	}
	return net.JoinHostPort(ips[0].IP.String(), p), nil
}

func (a *App) startWarp(ctx context.Context, d Data, l *link) (int, warpAttempt, error) {
	if !d.Feed.Warp.Enabled {
		return -1, warpAttempt{}, errors.New("پنل WARP را غیرفعال کرده است.")
	}
	if len(d.WarpProfile) == 0 {
		return -1, warpAttempt{}, errors.New("ابتدا دستگاه WARP را ثبت کنید.")
	}
	plan := warpPlan(d)
	var last error
	for i, attempt := range plan {
		if ctx.Err() != nil {
			return -1, warpAttempt{}, ctx.Err()
		}
		a.progress(fmt.Sprintf("%s • %d / %d", attempt.label(), i+1, len(plan)))
		trial := d
		trial.Config.H2 = attempt.H2
		trial.Feed.Warp.Endpoint = ""
		trial.Config.Endpoint, last = resolvePeer(ctx, attempt.Peer)
		if last != nil {
			continue
		}
		last = a.engine.warp(ctx, trial, l)
		if last == nil {
			var ms int
			ms, last = a.engine.check(ctx, l.port, d.Feed.Ping)
			if last == nil {
				return ms, attempt, nil
			}
		}
		l.close()
		l.upstream = nil
	}
	return -1, warpAttempt{}, last
}
