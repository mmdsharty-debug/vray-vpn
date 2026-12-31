package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// Test-only IPC over a child process pipe. No HTTP server, registrations, or internet calls.
func TestUIBridge(t *testing.T) {
	if os.Getenv("VRAY_TEST_UI") != "1" {
		t.Skip("run tests/ui.py")
	}
	a, err := openApp(t.TempDir(), filepath.Join(t.TempDir(), "fake"))
	if err != nil {
		t.Fatal(err)
	}
	defer a.shutdown()
	if os.Getenv("VRAY_TEST_PANEL") == "1" {
		mockPanel(t, func(r *http.Request) (*http.Response, error) {
			if r.URL.String() == primary {
				return response(r, 403, "")
			}
			if r.URL.String() != github {
				return response(r, 500, "")
			}
			return response(r, 200, strings.TrimSuffix(example, "}")+`,"ads":{"startup_enabled":true,"startup_media_type":"image","startup_media_url":"https://media.example/art.png","startup_duration_seconds":12,"startup_close_after_seconds":0,"startup_max_total_shows":1,"promo_buttons":[{"enabled":true,"id":"one","text":"تازه‌های سرویس","click_url":"https://promo.example/","colored":true,"color":"#573253","max_total_shows":1,"shape":"pill"},{"enabled":true,"id":"bad","text":"invalid","click_url":"javascript:alert(1)"},{"enabled":true,"id":"two","text":"پشتیبانی آنلاین"}]},"popup":{"title":"اطلاعیه","message":"به پنل متصل شدید"}}`)
		})
		a.d.Windows = false
		a.autoSync()
		waitSync(t, a)
	}
	if os.Getenv("VRAY_TEST_PANEL") == "0" {
		catalogCalls := 0
		mockPanel(t, func(r *http.Request) (*http.Response, error) {
			switch r.URL.Path {
			case "/api/v1/windows/enroll":
				return response(r, 200, `{"id":"`+a.d.Device.ID+`"}`)
			case "/api/v1/windows/session":
				return response(r, 200, `{"token":"`+strings.Repeat("c", 64)+`","ttl":900,"expires":2000000000}`)
			case "/api/v1/windows/catalog":
				catalogCalls++
				if catalogCalls == 1 {
					return response(r, 200, `{"configs":[],"chains":[],"modes":[]}`)
				}
				ads := adFixture
				if os.Getenv("VRAY_TEST_AD_VIDEO") == "1" {
					ads = strings.ReplaceAll(strings.Replace(ads, `"startup_media_type":"image"`, `"startup_media_type":"video"`, 1), "https://media.example/art.png\",\"startup_click", "https://media.example/start.webm\",\"startup_click")
				}
				return response(r, 200, withAdFixture(ads))
			case "/api/v1/windows/device":
				return response(r, 200, `{"deleted":true}`)
			}
			if r.URL.String() != primary+"?isp=mci" {
				return response(r, 400, "")
			}
			switch r.Header.Get(windowsHeader) {
			case testKey:
				return response(r, 200, encryptedTestFeed(testKey, privateExample))
			case strings.Repeat("a", 64):
				return response(r, 403, "")
			default:
				return response(r, 401, "")
			}
		})
	}
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 1024), maxFeed)
	for scanner.Scan() {
		var call struct {
			Method string
			Args   []json.RawMessage
		}
		json.Unmarshal(scanner.Bytes(), &call)
		str := func(i int) string { var s string; json.Unmarshal(call.Args[i], &s); return s }
		err = nil
		var res any
		switch call.Method {
		case "Unregister":
			err = a.Unregister(string(call.Args[0]) == "true")
		case "Sync":
			err = a.Sync()
		case "OpenPromotion":
			if !a.promotionAllowed(str(0)) {
				err = fmt.Errorf("unknown link")
			}
		case "Snapshot":
			var rev int
			json.Unmarshal(call.Args[0], &rev)
			res = a.Snapshot(rev)
		case "Import":
			err = a.Import(str(0), str(1))
		case "Save":
			err = a.Save(str(0))
		case "Rename":
			err = a.Rename(str(0), str(1))
		case "Star":
			err = a.Star(str(0))
		case "Remove":
			err = a.Remove(str(0))
		case "Chain":
			var ids []string
			json.Unmarshal(call.Args[2], &ids)
			err = a.Chain(str(0), str(1), ids)
		case "Stop":
			a.Stop()
		default:
			err = fmt.Errorf("offline test: unsupported %s", call.Method)
		}
		r := obj{"result": res}
		if err != nil {
			r["error"] = err.Error()
		}
		json.NewEncoder(os.Stdout).Encode(r)
	}
}
