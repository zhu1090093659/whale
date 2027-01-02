//go:build !windows

package main

import (
	"errors"
	"os"
	"syscall"

	"golang.org/x/sys/unix"
)

func protectDirectory(path string) error { return os.Chmod(path, 0700) }

func privateAccess(_ string, info os.FileInfo) error {
	if info.Mode().Perm()&0077 != 0 || info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) {
		return errors.New("仅允许运行账号访问（目录 0700、私钥 0600）")
	}
	return nil
}

func lockInstance(f *os.File) error { return unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB) }
