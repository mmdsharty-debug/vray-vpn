package main

import (
	"encoding/json"
	"errors"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"
)

func admin() bool { return windows.GetCurrentProcessToken().IsElevated() }
func protect(src []byte, seal bool) ([]byte, error) {
	if len(src) == 0 {
		return nil, errors.New("empty")
	}
	in := windows.DataBlob{Size: uint32(len(src)), Data: &src[0]}
	var out windows.DataBlob
	var err error
	if seal {
		err = windows.CryptProtectData(&in, nil, nil, 0, nil, 1, &out)
	} else {
		err = windows.CryptUnprotectData(&in, nil, nil, 0, nil, 1, &out)
	}
	if err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	return append([]byte(nil), unsafe.Slice(out.Data, out.Size)...), nil
}
func prep(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: windows.CREATE_NO_WINDOW}
}
func guard(cmd *exec.Cmd) (func(), error) {
	job, err := windows.CreateJobObject(nil, nil)
	if err != nil {
		return nil, err
	}
	release := func() { windows.CloseHandle(job) }
	info := windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION{}
	info.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
	if _, err = windows.SetInformationJobObject(job, windows.JobObjectExtendedLimitInformation, uintptr(unsafe.Pointer(&info)), uint32(unsafe.Sizeof(info))); err != nil {
		release()
		return nil, err
	}
	h, err := windows.OpenProcess(windows.PROCESS_SET_QUOTA|windows.PROCESS_TERMINATE, false, uint32(cmd.Process.Pid))
	if err == nil {
		err = windows.AssignProcessToJobObject(job, h)
		windows.CloseHandle(h)
	}
	if err != nil {
		release()
		return nil, err
	}
	return release, nil
}

const proxyKey = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

type backup struct {
	Our, Server, Bypass              string
	Enabled                          uint32
	HadServer, HadBypass, HadEnabled bool
}

func broadcast() {
	f := windows.NewLazySystemDLL("wininet.dll").NewProc("InternetSetOptionW")
	f.Call(0, 39, 0, 0)
	f.Call(0, 37, 0, 0)
}
func recoverProxy(dir string) error {
	path := filepath.Join(dir, "restore.dat")
	raw, e := os.ReadFile(path)
	if os.IsNotExist(e) {
		return nil
	}
	if e != nil {
		return e
	}
	plain, e := protect(raw, false)
	if e != nil {
		return e
	}
	var old backup
	if e = json.Unmarshal(plain, &old); e != nil {
		return e
	}
	k, e := registry.OpenKey(registry.CURRENT_USER, proxyKey, registry.QUERY_VALUE|registry.SET_VALUE)
	if e != nil {
		return e
	}
	defer k.Close()
	server, _, err := k.GetStringValue("ProxyServer")
	if err != nil && err != registry.ErrNotExist {
		return err
	}
	if server == old.Our {
		restore := func(key, v string, had bool) error {
			if had {
				return k.SetStringValue(key, v)
			}
			err := k.DeleteValue(key)
			if err == registry.ErrNotExist {
				return nil
			}
			return err
		}
		// Do not re-enable a proxy disabled manually since our snapshot.
		enabled, _, err := k.GetIntegerValue("ProxyEnable")
		if err != nil && err != registry.ErrNotExist {
			return err
		}
		if enabled == 1 {
			if old.HadEnabled {
				e = k.SetDWordValue("ProxyEnable", old.Enabled)
			} else {
				e = k.DeleteValue("ProxyEnable")
				if e == registry.ErrNotExist {
					e = nil
				}
			}
			if e != nil {
				return e
			}
		}
		b, _, err := k.GetStringValue("ProxyOverride")
		if err != nil && err != registry.ErrNotExist {
			return err
		}
		if b == proxyBypass {
			if e = restore("ProxyOverride", old.Bypass, old.HadBypass); e != nil {
				return e
			}
		}
		if e = restore("ProxyServer", old.Server, old.HadServer); e != nil {
			return e
		}
		broadcast()
	}
	return os.Remove(path)
}

const proxyBypass = "localhost;127.*;[::1];<local>"

func systemProxy(dir, addr string) (func(), error) {
	if e := recoverProxy(dir); e != nil {
		return nil, e
	}
	k, e := registry.OpenKey(registry.CURRENT_USER, proxyKey, registry.QUERY_VALUE|registry.SET_VALUE)
	if e != nil {
		return nil, e
	}
	defer k.Close()
	pac, _, err := k.GetStringValue("AutoConfigURL")
	if err != nil && err != registry.ErrNotExist {
		return nil, err
	}
	if pac != "" {
		return nil, errors.New("PAC فعال است. حالت محلی یا TUN را انتخاب کنید.")
	}
	old := backup{Our: addr}
	v, kind, e := k.GetIntegerValue("ProxyEnable")
	if e != nil && e != registry.ErrNotExist {
		return nil, e
	}
	if e == nil && kind != registry.DWORD {
		return nil, registry.ErrUnexpectedType
	}
	old.HadEnabled = e == nil
	old.Enabled = uint32(v)
	old.Server, kind, e = k.GetStringValue("ProxyServer")
	if e != nil && e != registry.ErrNotExist {
		return nil, e
	}
	if e == nil && kind != registry.SZ {
		return nil, registry.ErrUnexpectedType
	}
	old.HadServer = e == nil
	old.Bypass, kind, e = k.GetStringValue("ProxyOverride")
	if e != nil && e != registry.ErrNotExist {
		return nil, e
	}
	if e == nil && kind != registry.SZ {
		return nil, registry.ErrUnexpectedType
	}
	old.HadBypass = e == nil
	if e = secureSave(filepath.Join(dir, "restore.dat"), old); e != nil {
		return nil, e
	}
	// An independent pipe watcher restores the previous settings if the GUI crashes.
	path, e := os.Executable()
	if e != nil {
		return nil, e
	}
	watchdog := exec.Command(path, "--restore-on-exit")
	prep(watchdog)
	p, e := watchdog.StdinPipe()
	if e != nil {
		return nil, e
	}
	if e = watchdog.Start(); e != nil {
		p.Close()
		return nil, e
	}
	stop := func() { p.Close(); watchdog.Wait(); recoverProxy(dir) }
	if e = k.SetStringValue("ProxyServer", addr); e == nil {
		e = k.SetStringValue("ProxyOverride", proxyBypass)
	}
	if e == nil {
		e = k.SetDWordValue("ProxyEnable", 1)
	}
	if e != nil {
		stop()
		return nil, e
	}
	broadcast()
	return stop, nil
}
func watch(dir string) { io.Copy(io.Discard, os.Stdin); recoverProxy(dir) }
