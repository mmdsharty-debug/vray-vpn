package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/url"
	"regexp"
	"strings"
)

const desktopAccept = "application/vnd.vrayvpn.windows+json, application/json"
const windowsHeader = "X-Vray-Windows-Key"
const clientVersion = "1.9.99"

var (
	keyFormat  = regexp.MustCompile("^[0-9a-fA-F]{64}$")
	needKey    = errors.New("برای دریافت سرورها، کلید ویندوز این دستگاه را وارد کنید.")
	invalidKey = errors.New("پنل کلید ویندوز را نپذیرفت (۴۰۱). کلید و نشانی پنل را بررسی کنید.")
	revokedKey = errors.New("دسترسی این دستگاه لغو شده است (۴۰۳). از مدیر سرویس کلید جدید بگیرید.")
	badPrivate = errors.New("پاسخ رمزگذاری‌شدهٔ پنل ویندوز تأیید نشد. کلید و نشانی پنل را بررسی کنید.")
)

func validPrivateURL(address string) bool {
	u, err := url.Parse(address)
	return err == nil && u.Scheme == "https" && u.Hostname() != "" && u.User == nil &&
		strings.HasSuffix(u.EscapedPath(), "/api/v1/configs") && !u.ForceQuery && u.RawQuery == "" &&
		u.Fragment == "" && !strings.Contains(address, "#")
}

// R2's Key was for local decryption only. It must never become an HTTP credential.
func (d Data) hasKey() bool {
	if d.Windows {
		return d.WindowsKey != ""
	}
	return d.Key != ""
}

func (d *Data) clearRemote() {
	d.Feed = initial().Feed
	d.LastWarp = nil
	d.Updated = 0
	d.Reports = nil
	d.InstallID = ""
}

// Only the authenticated top-level envelope is valid on the private endpoint.
// An authenticated empty list is authoritative, e.g. after quotas or ISP filtering.
func privateFeed(input []byte, key string) (Feed, error) {
	var wire struct{ Alg, IV, Payload string }
	if json.Unmarshal(input, &wire) != nil || wire.Alg != "AES-256-GCM" || wire.IV == "" || wire.Payload == "" {
		return Feed{}, badPrivate
	}
	plain, err := unwrap(input, key)
	if err != nil {
		return Feed{}, badPrivate
	}
	if !bytes.HasPrefix(bytes.TrimSpace(plain), []byte("{")) {
		return Feed{}, badPrivate
	}
	f, err := parsePlain(plain, true)
	if err != nil || !f.Panel {
		return Feed{}, badPrivate
	}
	return f, nil
}
