package main

import (
	"regexp"
	"slices"
	"strings"
)

type Mode struct{ Slug, Title, Icon string }

var modeSlug = regexp.MustCompile("^[a-z0-9_-]{1,40}$")
var builtinModes = []Mode{{"gaming", "گیمینگ", "🎮"}, {"streaming", "استریم", "🎬"}, {"ai", "هوش مصنوعی", "🤖"}, {"trade", "ترید", "📈"}}
var modeWords = map[string][]string{
	"gaming":    {"game", "gaming", "گیم", "بازی", "pubg", "پابجی", "valorant", "fortnite", "فورتنایت", "warzone", "وارزون", "کالاف"},
	"streaming": {"stream", "استریم", "netflix", "نتفلیکس", "youtube", "یوتیوب", "spotify", "اسپاتیفای", "twitch", "توییچ", "disney", "hulu", "فیلم"},
	"ai":        {"chatgpt", "openai", "claude", "gemini", "copilot", "هوش مصنوعی"},
	"trade":     {"trade", "trading", "binance", "bybit", "ترید", "بایننس"},
}

func mergedModes(panel []Mode) []Mode {
	var out []Mode
	seen := map[string]bool{}
	for _, group := range [][]Mode{panel, builtinModes} {
		for _, m := range group {
			m.Slug = strings.ToLower(strings.TrimSpace(m.Slug))
			m.Title = trim(m.Title, 60)
			m.Icon = trim(m.Icon, 12)
			if !modeSlug.MatchString(m.Slug) || m.Title == "" || seen[m.Slug] {
				continue
			}
			if m.Icon == "" {
				m.Icon = "⭐"
			}
			seen[m.Slug] = true
			out = append(out, m)
		}
	}
	return out
}

var persian = strings.NewReplacer("ي", "ی", "ك", "ک", "‌", " ")

func normalizeName(s string) string { return persian.Replace(strings.ToLower(s)) }

// Apply the same grouping to list filters, latency tests and connection pools.
// Do not persist inferred memberships when a panel renames a category.
func classify(list []Node, modes []Mode) {
	for i, n := range list {
		if len(n.Hops) > 0 {
			continue
		}
		name := normalizeName(n.Name)
		for _, m := range modes {
			match := slices.Contains(n.Modes, m.Slug) || strings.Contains(name, normalizeName(m.Title))
			if words, ok := modeWords[m.Slug]; ok {
				for _, word := range words {
					if strings.Contains(name, word) {
						match = true
						break
					}
				}
			} else if strings.Contains(name, m.Slug) {
				match = true
			}
			if match && !slices.Contains(list[i].Modes, m.Slug) {
				if len(list[i].Modes) == len(n.Modes) {
					list[i].Modes = slices.Clone(n.Modes)
				}
				list[i].Modes = append(list[i].Modes, m.Slug)
			}
		}
	}
}
