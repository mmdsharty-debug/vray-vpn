package main

// Portable engine tests only. Never change host network state in this target.
import (
	"errors"
	"os/exec"
)

func admin() bool                                  { return false }
func protect(data []byte, _ bool) ([]byte, error)  { return data, nil }
func prep(cmd *exec.Cmd)                           {}
func guard(cmd *exec.Cmd) (func(), error)          { return func() {}, nil }
func systemProxy(dir, addr string) (func(), error) { return nil, errors.New("Windows only") }
