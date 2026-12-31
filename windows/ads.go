package main

import (
	"encoding/json"
	"net/netip"
	"net/url"
	"strings"
)

// Catalog ads are optional and have no access to the panel transport. Only
// display fields get through to the WebView, never a raw object or markup.
type serviceButton struct {
	ID      string `json:"id"`
	Enabled bool   `json:"enabled"`
	Target  string `json:"target"`
	Text    string `json:"text"`
	Image   string `json:"image_url"`
	Link    string `json:"click_url"`
	Colored bool   `json:"colored"`
	Color   string `json:"color"`
	Shape   string `json:"shape"`
	Radius  int    `json:"corner_radius_dp"`
	Width   int    `json:"width_dp,omitempty"`
	Height  int    `json:"height_dp,omitempty"`
	Max     int    `json:"max_total_shows"`
	Window  int    `json:"window_seconds"`
	Limit   int    `json:"max_shows_per_window"`
	Epoch   int    `json:"cap_epoch"`
}

type serviceCampaign struct {
	Target    string            `json:"startup_target"`
	Enabled   bool              `json:"startup_enabled"`
	Kind      string            `json:"startup_media_type"`
	Media     string            `json:"startup_media_url"`
	Link      string            `json:"startup_click_url"`
	Countdown *bool             `json:"startup_show_countdown,omitempty"`
	Duration  int               `json:"startup_duration_seconds"`
	Delay     int               `json:"startup_close_after_seconds"`
	Max       int               `json:"startup_max_total_shows"`
	Window    int               `json:"startup_window_seconds"`
	Limit     int               `json:"startup_max_shows_per_window"`
	Epoch     int               `json:"startup_cap_epoch"`
	Buttons   []json.RawMessage `json:"promo_buttons"`
}

func adHTTPS(raw string) bool {
	if len(raw) > 2048 || len(raw) < 8 || !strings.EqualFold(raw[:8], "https://") || strings.ContainsAny(raw, " \t\r\n\\\"") {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || u.User != nil || u.Hostname() == "" {
		return false
	}
	host := strings.TrimSuffix(strings.ToLower(u.Hostname()), ".")
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		return publicMediaIP(ip)
	}
	return strings.Contains(host, ".") && !strings.HasSuffix(host, ".localhost") && !strings.HasSuffix(host, ".local") && strings.Trim(host, ".0123456789") != ""
}
func desktopTarget(t string) bool { return t == "windows" || t == "both" }

func mediaAddress(s string) string {
	return strings.ReplaceAll(strings.TrimSpace(s), " ", "%20")
}

// Only a fixed reason code is exposed. Discard invalid URLs and unrelated data.
func startupStatus(raw json.RawMessage) string {
	if len(raw) == 0 || string(raw) == "null" {
		return "none"
	}
	if len(raw) > 512<<10 {
		return "large"
	}
	var ad struct {
		Enabled bool   `json:"startup_enabled"`
		Target  string `json:"startup_target"`
		Media   string `json:"startup_media_url"`
		Kind    string `json:"startup_media_type"`
	}
	if json.Unmarshal(raw, &ad) != nil {
		return "invalid"
	}
	if !ad.Enabled {
		return "inactive"
	}
	if !desktopTarget(ad.Target) {
		return "platform"
	}
	if !adHTTPS(mediaAddress(ad.Media)) {
		return "url"
	}
	switch strings.ToLower(strings.TrimSpace(ad.Kind)) {
	case "image", "video":
		return ""
	default:
		return "kind"
	}
}

func catalogAds(raw json.RawMessage) json.RawMessage {
	var ad serviceCampaign
	if len(raw) == 0 || len(raw) > 512<<10 || json.Unmarshal(raw, &ad) != nil {
		return nil
	}
	ad.Kind = strings.ToLower(strings.TrimSpace(ad.Kind))
	ad.Media = mediaAddress(ad.Media)
	buttons := ad.Buttons
	ad.Buttons = nil
	if !ad.Enabled || !desktopTarget(ad.Target) || (ad.Kind != "image" && ad.Kind != "video") || !adHTTPS(ad.Media) {
		ad = serviceCampaign{}
	} else if !adHTTPS(ad.Link) {
		ad.Link = ""
	}
	seen := make(map[string]bool)
	for _, rawBtn := range buttons[:min(len(buttons), 50)] {
		var b serviceButton
		if json.Unmarshal(rawBtn, &b) != nil || !b.Enabled || !desktopTarget(b.Target) || b.ID == "" || len(b.ID) > 128 || seen[b.ID] {
			continue
		}
		if b.Link != "" && !adHTTPS(b.Link) {
			continue
		}
		b.Image = mediaAddress(b.Image)
		if !adHTTPS(b.Image) {
			b.Image = ""
		}
		if b.Image == "" && strings.TrimSpace(b.Text) == "" && !b.Colored {
			continue
		}
		seen[b.ID] = true
		data, _ := json.Marshal(b)
		ad.Buttons = append(ad.Buttons, data)
	}
	if !ad.Enabled && len(ad.Buttons) == 0 {
		return nil
	}
	if ad.Buttons == nil {
		ad.Buttons = []json.RawMessage{}
	}
	result, _ := json.Marshal(ad)
	return result
}

// A legacy Android feed can also be opened with a manually supplied key.
// Respect the platform markers when present, preserving pre-R6 ad payloads.
func legacyAds(raw json.RawMessage) json.RawMessage {
	var ads map[string]json.RawMessage
	if json.Unmarshal(raw, &ads) != nil || ads == nil {
		return nil
	}
	if _, ok := ads["startup_target"]; !ok {
		return raw
	}
	var target string
	if json.Unmarshal(ads["startup_target"], &target) != nil || !desktopTarget(target) {
		for k := range ads {
			if strings.HasPrefix(k, "startup_") {
				delete(ads, k)
			}
		}
	}
	for k := range ads {
		if strings.HasPrefix(k, "promo_") && k != "promo_buttons" {
			delete(ads, k)
		}
	}
	var list []json.RawMessage
	_ = json.Unmarshal(ads["promo_buttons"], &list)
	filtered := make([]json.RawMessage, 0, len(list))
	for _, item := range list {
		var b struct {
			Target  string
			Enabled bool
		}
		if json.Unmarshal(item, &b) == nil && b.Enabled && desktopTarget(b.Target) {
			filtered = append(filtered, item)
		}
	}
	ads["promo_buttons"], _ = json.Marshal(filtered)
	data, _ := json.Marshal(ads)
	return data
}
