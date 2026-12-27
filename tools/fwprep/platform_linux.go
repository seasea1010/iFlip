// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"errors"
	"fmt"
	"os"
	"syscall"

	"golang.org/x/sys/unix"
)

// affinityCPUs is how many processors this process may run on, or 0 where that
// cannot be told. The app pins fwprep to a subset of the cores on the devices
// whose remaining cores fault (Pin.java), and Android's cpusets can do the
// same; sizing the worker pool by every processor would oversubscribe them.
func affinityCPUs() int {
	var set unix.CPUSet
	if err := unix.SchedGetaffinity(0, &set); err != nil {
		return 0
	}
	return set.Count()
}

// syncTree flushes everything written under dir to storage in one syncfs, so
// an install's tens of thousands of files cost one batched flush at the end
// instead of an fsync each (which the unpacking never did, leaving a power
// cut free to keep the done markers and lose the files). A file system or
// sandbox that refuses syncfs outright is not a reason to fail an install
// that is otherwise complete, so those errors only warn.
func syncTree(dir string) error {
	f, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer f.Close()
	err = unix.Syncfs(int(f.Fd()))
	if err == nil {
		return nil
	}
	if errors.Is(err, syscall.ENOSYS) || errors.Is(err, syscall.EINVAL) || errors.Is(err, syscall.EPERM) {
		fmt.Fprintf(os.Stderr, "fwprep: syncfs %s refused (%v); continuing without the final flush\n", dir, err)
		return nil
	}
	return err
}
