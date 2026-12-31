package main

import (
	"context"
	"embed"
	"errors"
	"github.com/energye/systray"
	"github.com/wailsapp/wails/v2"
	"github.com/wailsapp/wails/v2/pkg/options"
	"github.com/wailsapp/wails/v2/pkg/options/assetserver"
	winopts "github.com/wailsapp/wails/v2/pkg/options/windows"
	wr "github.com/wailsapp/wails/v2/pkg/runtime"
	"golang.org/x/sys/windows"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
)

//go:embed frontend
var assets embed.FS

//go:embed app.ico
var icon []byte

func alert(text string) {
	msg, _ := windows.UTF16PtrFromString(text)
	title, _ := windows.UTF16PtrFromString("VrayVPN")
	windows.MessageBox(0, msg, title, windows.MB_OK|windows.MB_ICONERROR)
}
func (a *App) PickFile() (string, error) {
	file, err := wr.OpenFileDialog(a.ctx, wr.OpenDialogOptions{Title: "ورود کانفیگ", Filters: []wr.FileFilter{{DisplayName: "VPN profiles", Pattern: "*.txt;*.json;*.conf;*.enc;*.url"}}})
	if err != nil || file == "" {
		return "", nil
	}
	switch strings.ToLower(filepath.Ext(file)) {
	case ".txt", ".json", ".conf", ".enc", ".url":
	default:
		return "", badFeed
	}
	info, err := os.Stat(file)
	if err != nil || info.Size() > maxFeed {
		return "", errors.New("حجم مجاز فایل ۸ مگابایت است.")
	}
	b, err := os.ReadFile(file)
	if err != nil {
		return "", errors.New("خواندن فایل ممکن نشد.")
	}
	return string(b), nil
}
func (a *App) OpenPromotion(target string) {
	if a.promotionAllowed(target) {
		wr.BrowserOpenURL(a.ctx, target)
	}
}
func (a *App) Terms() { wr.BrowserOpenURL(a.ctx, "https://www.cloudflare.com/application/terms/") }
func main() {
	home := filepath.Join(os.Getenv("LOCALAPPDATA"), "VrayVPN", "desktop")
	if len(os.Args) == 2 && os.Args[1] == "--restore-on-exit" {
		watch(home)
		return
	}
	file, err := os.Executable()
	if err != nil {
		return
	}
	dir := filepath.Join(filepath.Dir(file), "engine")
	required := []string{"xray.exe", "sing-box.exe", "usque.exe", "vray-converter.exe", "wintun.dll", "geoip.dat", "geosite.dat"}
	for _, name := range required {
		if _, err := os.Stat(filepath.Join(dir, name)); err != nil {
			alert("ابتدا تمام محتویات ZIP را استخراج کنید.\nMissing engine/" + name)
			return
		}
	}
	a, err := openApp(home, dir)
	if err != nil {
		alert(err.Error())
		return
	}
	a.validate = a.engine.validatePanel
	view, _ := fs.Sub(assets, "frontend")
	var quit, ready atomic.Bool
	show := func() {
		if ready.Load() {
			wr.WindowShow(a.ctx)
			wr.WindowUnminimise(a.ctx)
		}
	}
	tray := func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		systray.Run(func() {
			systray.SetIcon(icon)
			systray.SetTooltip("VrayVPN · Windows")
			systray.SetOnClick(func(systray.IMenu) { show() })
			systray.SetOnRClick(func(m systray.IMenu) { m.ShowMenu() })
			systray.AddMenuItem("نمایش برنامه", "").Click(show)
			systray.AddMenuItem("قطع اتصال", "").Click(a.Stop)
			systray.AddSeparator()
			systray.AddMenuItem("خروج", "").Click(func() { quit.Store(true); wr.Quit(a.ctx) })
		}, func() {})
	}
	err = wails.Run(&options.App{
		Title: "VrayVPN", Width: 1130, Height: 790, MinWidth: 900, MinHeight: 665,
		BackgroundColour: options.NewRGB(249, 247, 247),
		AssetServer:      &assetserver.Options{Assets: view, Handler: newMediaHandler(a)}, Bind: []interface{}{a},
		Windows: &winopts.Options{WebviewUserDataPath: filepath.Join(home, "webview"), Theme: winopts.SystemDefault},
		OnStartup: func(ctx context.Context) {
			a.mu.Lock()
			defer a.mu.Unlock()
			a.ctx = ctx
			if recoverProxy(home) != nil {
				a.log("بازیابی پروکسی پیشین ممکن نشد. تنظیمات ویندوز را بررسی کنید.")
			}
			matches, _ := filepath.Glob(filepath.Join(home, "warp-*", "profile.json"))
			for _, p := range matches {
				os.Remove(p)
				os.Remove(filepath.Dir(p))
			}
			ready.Store(true)
			go tray()
			go a.autoSync()
		},
		OnBeforeClose: func(ctx context.Context) bool {
			a.mu.Lock()
			hide := a.d.Config.Tray && !quit.Load()
			a.mu.Unlock()
			if hide {
				wr.WindowHide(ctx)
				return true
			}
			return false
		},
		OnShutdown:         func(context.Context) { ready.Store(false); a.shutdown(); systray.Quit() },
		SingleInstanceLock: &options.SingleInstanceLock{UniqueId: "6c9eb277-f018-4d45-bb4d-f0d78636a21f", OnSecondInstanceLaunch: func(options.SecondInstanceData) { show() }},
	})
	if err != nil {
		alert("اجرای VrayVPN ممکن نشد. نصب Microsoft Edge WebView2 را بررسی کنید.")
	}
}
