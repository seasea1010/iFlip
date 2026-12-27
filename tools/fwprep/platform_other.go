// SPDX-License-Identifier: GPL-3.0-or-later

//go:build !linux

package main

import (
	"os"
	"runtime"
)

// affinityCPUs is how many processors this process may run on, or 0 where that
// cannot be told (platform_linux.go).
func affinityCPUs() int { return 0 }

// syncTree flushes what was written under dir as far as this platform lets a
// directory be flushed; the Linux build syncs the whole file system at once.
func syncTree(dir string) error {
	if runtime.GOOS == "windows" {
		return nil // a directory handle cannot be flushed there
	}
	f, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer f.Close()
	return f.Sync()
}
