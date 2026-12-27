// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	apfs "github.com/blacktop/go-apfs"
	"github.com/blacktop/go-apfs/types"
	"golang.org/x/sys/unix"

	"idroid/tools/fwprep/aea"
)

// image is an APFS image open for reading: a plain one, an AEA archive of one
// (decrypted as it is read with the key from Apple's key server), or an APFS-backed
// UDIF disk image (.dmg; HFS+ images are not read). Its source allows concurrent
// reads; an apfs.Reader does not, so each goroutine takes one of its own.
type image struct {
	path   string
	file   *os.File
	source io.ReaderAt
	size   int64
}

// workers is how many files are unpacked at once: one a processor this
// process may actually run on. GOMAXPROCS already reflects a CPU quota; the
// affinity mask (a pin or a cpuset) can only narrow it further. The cap keeps
// the per-worker reader caches and buffers bounded on many-core hosts: past
// it the flash, not the processors, is the limit. On a phone (four fast and
// four slow cores) every core works, and the shared job and range queues let
// the fast ones take more of the work instead of pinning threads to cores,
// which would strand a fast core whenever its worker waits on storage.
var workers = cpuWorkers()

func cpuWorkers() int {
	n := runtime.GOMAXPROCS(0)
	if a := affinityCPUs(); a > 0 && a < n {
		n = a
	}
	return min(max(n, 1), 16)
}

func init() {
	// No more runnable threads than the workers they serve when a pin or a
	// cpuset narrowed the pool below the processor count.
	if workers < runtime.GOMAXPROCS(0) {
		runtime.GOMAXPROCS(workers)
	}
}

func openImage(path string) (*image, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, err
	}
	img, err := openImageSource(path, f, info.Size())
	if err != nil {
		f.Close()
		return nil, err
	}
	img.file = f
	return img, nil
}

func openImageSource(path string, source io.ReaderAt, size int64) (*image, error) {
	img := &image{path: path, source: source, size: size}
	magic := make([]byte, 4)
	if _, err := source.ReadAt(magic, 0); err == nil && string(magic) == "AEA1" {
		key, err := archiveKey(source, size, path+".key")
		if err != nil {
			return nil, err
		}
		r, err := aea.NewReader(source, size, key, (workers*8+32)<<20)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", path, err)
		}
		img.source, img.size = archiveReader{r, path}, r.Size()
	} else if isUDIF(source, size) {
		d, err := openUDIF(source, size)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", path, err)
		}
		part, n, err := apfsPartition(d, d.Size())
		if err != nil {
			return nil, fmt.Errorf("%s: %w", path, err)
		}
		img.source, img.size = part, n
	}
	return img, nil
}

// archiveReader names the archive in the errors of its reads: a segment that fails its
// check is found only when it is read, long after the archive opened, and the app takes
// the archive's path from the error to replace a damaged download.
type archiveReader struct {
	io.ReaderAt
	path string
}

func (r archiveReader) ReadAt(p []byte, off int64) (int, error) {
	n, err := r.ReaderAt.ReadAt(p, off)
	if err != nil && err != io.EOF {
		err = fmt.Errorf("%s: %w", r.path, err)
	}
	return n, err
}

func (img *image) reader() (*apfs.Reader, error) {
	r, err := apfs.OpenReader(img.source, img.size)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", img.path, err)
	}
	return r, nil
}

func (img *image) Close() error {
	if img.file != nil {
		return img.file.Close()
	}
	return nil
}

// archiveKey is the symmetric key of an AEA archive: unwrapped with the private key that
// Apple's key server publishes at the URL in the archive's metadata. The private key (a
// PEM, public like the URL) is kept in keyFile and taken from there when it is: a second
// try needs no network, nor one that has none (an app in the background on Android).
func archiveKey(f io.ReaderAt, size int64, keyFile string) ([]byte, error) {
	md, err := aea.ReadMetadata(f, size)
	if err != nil {
		return nil, err
	}
	if pem, err := os.ReadFile(keyFile); err == nil && len(pem) > 0 {
		if key, err := md.SymmetricKey(pem); err == nil {
			return key, nil
		}
	}
	keys, err := md.GetPrivateKey(nil)
	if err != nil {
		return nil, err
	}
	for _, pem := range keys {
		key, err := md.SymmetricKey(pem)
		if err != nil {
			return nil, err
		}
		os.WriteFile(keyFile, pem, 0o600) // a cache: without it, the next try fetches again
		return key, nil
	}
	return nil, fmt.Errorf("no private key for the archive")
}

func ls(args []string) error {
	if len(args) < 1 {
		usage()
	}
	img, err := openImage(args[0])
	if err != nil {
		return err
	}
	defer img.Close()
	r, err := img.reader()
	if err != nil {
		return err
	}
	path := ""
	if len(args) > 1 {
		path = args[1]
	}
	dir, err := r.Lookup(path)
	if err != nil {
		return err
	}
	entries, err := r.ReadDirID(dir.ID)
	if err != nil {
		return err
	}
	for _, e := range entries {
		f, err := r.OpenFileID(e.ID)
		if err != nil {
			fmt.Printf("?          %12s %s (%v)\n", "", e.Name, err)
			continue
		}
		fmt.Printf("%-11v %12d %s\n", f.Mode, f.Size, e.Name)
	}
	return nil
}

// Extraction ----------------------------------------------------------------------------

// The walker creates parent directories before handing their children to the workers.
// Empty directories (over 200,000 on the phone) can go straight to the workers too.

type fileJob struct {
	id        uint64
	path, rel string
	first     *fileTarget // nil for an empty directory
}

// All names of an inode share one write. Even if another worker gets there first,
// the contents always go to the first path, whose parent the walker already made.
type fileTarget struct {
	path string
	once sync.Once
	err  error
}

type entryFilter func(dir string, entries []apfs.Entry) []apfs.Entry

type extractOptions struct {
	filter     entryFilter
	afterWrite func(path string) error // once per inode, before making other names
	// meta: the files' and folders' extended attributes and modification times too, and the
	// guest's mode where the host's differs (disk images: hfs.go).
	meta       bool
	quarantine []byte
}

// metaReader is what meta needs of the volume (go-apfs-meta.patch).
type metaReader interface {
	Xattrs(id uint64, limit int64) ([]apfs.Xattr, error)
}

type volumeReader interface {
	ReadDirID(id uint64) ([]apfs.Entry, error)
	OpenFileID(id uint64) (*apfs.File, error)
	Readlink(id uint64) (string, error)
}

type extractor struct {
	extractOptions
	jobs  chan fileJob
	first map[uint64]*fileTarget
	dirs  []dirMode // deferred modes: finish sets them children before parents
	files atomic.Int64
	bytes atomic.Int64
	// dropped: meta extended attributes too large for the host.
	dropped atomic.Int64
	// mu guards first, dirs and walked, which the walkers share.
	mu     sync.Mutex
	walked map[uint64]bool
	// openReader makes another reader of the volume for a walker or a range
	// helper (a Reader is not safe for concurrent use); nil walks and writes
	// with the one reader it is given.
	openReader func() (volumeReader, error)
	// sem bounds how many goroutines write file data at once: a worker holds
	// a token while it unpacks, and a large file's range helpers may take
	// the tokens idle workers leave, so the total never passes workers.
	sem chan struct{}
}

type dirMode struct {
	path  string
	mode  fs.FileMode
	mtime int64 // meta: nanoseconds since 1970
}

// extract copies the tree under `from` (a path in the image) into dest, with the files'
// permission bits, symbolic links and hard links. filter sees directories relative to from.
func extract(img *image, from, dest string, opts extractOptions, progress func(files, bytes int64)) error {
	walker, err := img.reader()
	if err != nil {
		return err
	}
	top, err := walker.Lookup(from)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(dest, 0o755); err != nil {
		return err
	}
	// fwprep extracts one volume at a time. Give new entries their final mode on
	// creation even under Android's 0077 umask, saving a chmod per entry. Defer
	// group/other write access until the file or directory is populated.
	oldMask := syscall.Umask(extractMask)
	defer syscall.Umask(oldMask)
	e := &extractor{
		extractOptions: opts,
		jobs:           make(chan fileJob, 4096),
		first:          map[uint64]*fileTarget{},
		openReader:     func() (volumeReader, error) { return img.reader() },
		sem:            make(chan struct{}, workers),
	}
	done := make(chan struct{})
	var reporter sync.WaitGroup
	if progress != nil {
		reporter.Go(func() {
			for {
				select {
				case <-done:
					return
				case <-tick():
					progress(e.files.Load(), e.bytes.Load())
				}
			}
		})
	}

	var wg sync.WaitGroup
	var failOnce sync.Once
	var failure error
	stop := make(chan struct{})
	fail := func(err error) {
		failOnce.Do(func() {
			failure = err
			close(stop)
		})
	}
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r, err := img.reader()
			if err != nil {
				fail(err)
				return
			}
			buf := make([]byte, 1<<20)
			for job := range e.jobs {
				select {
				case <-stop:
					continue // drain
				default:
				}
				e.sem <- struct{}{}
				select {
				case <-stop:
					<-e.sem
					continue
				default:
				}
				err := e.unpack(r, buf, job)
				<-e.sem
				if err != nil {
					fail(err)
				}
			}
		}()
	}
	walkErr := e.dir(walker, top.ID, dest, "", stop)
	close(e.jobs)
	wg.Wait()
	if walkErr != nil && failure == nil {
		failure = walkErr
	}
	if failure == nil {
		failure = e.finish()
	}
	if n := e.dropped.Load(); n > 0 {
		fmt.Fprintf(os.Stderr, "fwprep: %d extended attributes too large for this file system left out\n", n)
	}
	close(done)
	if progress != nil {
		reporter.Wait() // no late byte counts in the next step
		progress(e.files.Load(), e.bytes.Load())
	}
	return failure
}

// dirJob is a directory still to walk. Its parent has been made (or is dest
// itself), so the files and links found in it can be created at once.
type dirJob struct {
	id        uint64
	dest, rel string
	depth     int
}

// walkQueue hands directories to the walkers depth-first, so the metadata and
// the image segments a subtree needs stay near each other, without a
// goroutine per directory. pending counts the queued and the walking.
type walkQueue struct {
	mu      sync.Mutex
	cond    sync.Cond
	stack   []dirJob
	pending int
	stopped bool
}

func (q *walkQueue) push(job dirJob) {
	q.mu.Lock()
	q.stack = append(q.stack, job)
	q.pending++
	q.cond.Signal()
	q.mu.Unlock()
}

// pop takes the next directory, waiting while others walk. It reports false
// when every directory is done or the walk was stopped.
func (q *walkQueue) pop() (dirJob, bool) {
	q.mu.Lock()
	defer q.mu.Unlock()
	for len(q.stack) == 0 && q.pending > 0 && !q.stopped {
		q.cond.Wait()
	}
	if q.stopped || q.pending == 0 {
		return dirJob{}, false
	}
	job := q.stack[len(q.stack)-1]
	q.stack = q.stack[:len(q.stack)-1]
	return job, true
}

func (q *walkQueue) done() {
	q.mu.Lock()
	q.pending--
	if q.pending == 0 {
		q.cond.Broadcast()
	}
	q.mu.Unlock()
}

func (q *walkQueue) stop() {
	q.mu.Lock()
	q.stopped = true
	q.cond.Broadcast()
	q.mu.Unlock()
}

// dir walks the tree under id into dest. Several walkers share it when
// openReader can give each its own reader: reading a directory, making it and
// creating its links used to be one goroutine's work, and on a volume of
// hundreds of thousands of entries it could leave the file workers waiting
// for jobs. Half as many walkers as file workers (at most four) is enough to
// keep the job queue fed without crowding out the unpacking itself.
func (e *extractor) dir(r volumeReader, id uint64, dest, rel string, stop <-chan struct{}) error {
	e.walked = map[uint64]bool{}
	queue := &walkQueue{}
	queue.cond.L = &queue.mu
	queue.push(dirJob{id, dest, rel, 0})
	walkers := 1
	if e.openReader != nil {
		walkers = min(max(workers/2, 1), 4)
	}
	var wg sync.WaitGroup
	var failOnce sync.Once
	var failure error
	fail := func(err error) {
		failOnce.Do(func() {
			failure = err
			queue.stop()
		})
	}
	for i := 0; i < walkers; i++ {
		wg.Add(1)
		go func(first bool) {
			defer wg.Done()
			r := r
			if !first {
				var err error
				if r, err = e.openReader(); err != nil {
					fail(err)
					return
				}
			}
			for {
				job, ok := queue.pop()
				if !ok {
					return
				}
				select {
				case <-stop:
					// A worker failed: extract reports its error. Drain
					// the accounting so the other walkers can leave.
					queue.done()
					continue
				default:
				}
				err := e.walkDir(r, job, queue, stop)
				queue.done()
				if err != nil {
					fail(err)
					return
				}
			}
		}(i == 0)
	}
	wg.Wait()
	return failure
}

// walkDir walks one directory: it makes the directory (unless it is empty or
// the top), queues its subdirectories, creates its links and queues its
// files for the workers.
func (e *extractor) walkDir(r volumeReader, job dirJob, queue *walkQueue, stop <-chan struct{}) error {
	id, dest, rel, depth := job.id, job.dest, job.rel, job.depth
	// APFS has no hard links to directories. One met again is in itself, or in two places,
	// which a few dozen of them can make into more than any host has room for.
	e.mu.Lock()
	again := depth > 256 || e.walked[id]
	e.walked[id] = true
	e.mu.Unlock()
	if again {
		return fmt.Errorf("%s: APFS directory in a cycle or in two places, or too deep", rel)
	}
	entries, err := r.ReadDirID(id)
	if err != nil {
		return fmt.Errorf("%s: %w", rel, err)
	}
	if e.filter != nil {
		entries = e.filter(rel, entries)
	}
	if rel != "" {
		if len(entries) == 0 {
			select {
			case e.jobs <- fileJob{id: id, path: dest, rel: rel}:
			case <-stop:
			}
			return nil
		}
		if err := e.mkdir(r, id, dest, false); err != nil {
			return fmt.Errorf("%s: %w", rel, err)
		}
	}
	seen := map[string]bool{}
	for _, ent := range entries {
		select {
		case <-stop:
			return nil
		default:
		}
		childRel := ent.Name
		if rel != "" {
			childRel = rel + "/" + ent.Name
		}
		if ent.Name == "" || strings.ContainsAny(ent.Name, "/\x00") || ent.Name == "." || ent.Name == ".." {
			return fmt.Errorf("unsafe name %q in %s", ent.Name, rel)
		}
		if seen[ent.Name] {
			continue
		}
		seen[ent.Name] = true
		path := filepath.Join(dest, ent.Name)
		switch ent.Type {
		case uint16(types.DT_DIR):
			queue.push(dirJob{ent.ID, path, childRel, depth + 1})
		case uint16(types.DT_LNK):
			target, err := r.Readlink(ent.ID)
			if err != nil {
				return fmt.Errorf("%s: %w", childRel, err)
			}
			unlink(path)
			if err := os.Symlink(target, path); err != nil {
				return err
			}
		case uint16(types.DT_REG):
			e.mu.Lock()
			first := e.first[ent.ID]
			if first == nil {
				first = &fileTarget{path: path}
				e.first[ent.ID] = first
			}
			e.mu.Unlock()
			select {
			case e.jobs <- fileJob{ent.ID, path, childRel, first}:
			case <-stop:
				return nil
			}
		default:
			// Devices, sockets, pipes: none belong in a root that is a host directory.
		}
	}
	return nil
}

const extractMask = 0o022

func (e *extractor) mkdir(r volumeReader, id uint64, path string, empty bool) error {
	f, err := r.OpenFileID(id)
	if err != nil {
		return err
	}
	mode := e.modeOf(f.Mode) | 0o700
	err = os.Mkdir(path, mode)
	if err != nil {
		if os.IsExist(err) {
			fi, lerr := os.Lstat(path)
			if lerr != nil || !fi.IsDir() {
				return fmt.Errorf("%s: existing entry is not a directory", path)
			}
		} else {
			return err
		}
	}
	if e.meta {
		if err := markDownload(path, e.quarantine); err != nil {
			return err
		}
		e.applyMeta(r, id, path, f.Mode, true)
	}
	if err != nil || mode&extractMask != 0 || e.meta {
		if empty {
			if e.meta {
				t := time.Unix(0, f.ModTime)
				defer os.Chtimes(path, t, t)
			}
			return os.Chmod(path, mode)
		}
		// Only a walker creates non-empty directories.
		e.mu.Lock()
		e.dirs = append(e.dirs, dirMode{path, mode, f.ModTime})
		e.mu.Unlock()
	}
	return nil
}

func (e *extractor) unpack(r volumeReader, buf []byte, job fileJob) error {
	first := job.first
	if first == nil {
		return e.mkdir(r, job.id, job.path, true)
	}
	first.once.Do(func() {
		first.err = e.file(r, buf, job.id, first.path)
		if first.err == nil && e.afterWrite != nil {
			first.err = e.afterWrite(first.path)
		}
	})
	if first.err != nil {
		return fmt.Errorf("%s: %w", job.rel, first.err)
	}
	if job.path != first.path {
		if err := linkOrCopy(first.path, job.path); err != nil {
			return err
		}
		return markDownload(job.path, e.quarantine)
	}
	return nil
}

// unlink makes way for a link. Unlike os.Remove it leaves an empty folder: the files and the
// mode it is still to be given would go where the link points.
func unlink(path string) error {
	for {
		err := syscall.Unlink(path)
		if err == nil {
			return nil
		}
		if err != syscall.EINTR { // as os.Remove does
			return &os.PathError{Op: "unlink", Path: path, Err: err}
		}
	}
}

// Android may deny hard links to an app. A copy needs the complete file too.
func linkOrCopy(from, to string) error {
	err := os.Link(from, to)
	if err == nil {
		return nil
	}
	// A denied link may not have checked whether the destination exists.
	if removeErr := unlink(to); removeErr != nil && !os.IsNotExist(removeErr) {
		return removeErr
	}
	if os.IsExist(err) && os.Link(from, to) == nil {
		return nil
	}
	return copyFile(from, to)
}

// A file at least rangeThreshold long is written in rangeSize ranges that
// several goroutines share (fileRanges): the shared cache's subcaches are
// hundreds of megabytes each and there are only a handful of them, so one
// worker a file leaves the fast cores idle at the tail and a slow core
// holding the last file long after the others finish. Ranges are large
// enough that the writes stay near-sequential on the flash.
const (
	rangeThreshold = 32 << 20
	rangeSize      = 8 << 20
)

func (e *extractor) file(r volumeReader, buf []byte, id uint64, path string) error {
	f, err := r.OpenFileID(id)
	if err != nil {
		return err
	}
	if f.Size < 0 {
		return errors.New("negative APFS file size")
	}
	mode := e.modeOf(f.Mode) | 0o600
	out, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, mode)
	existing := os.IsExist(err)
	if existing {
		out, err = os.OpenFile(path, os.O_WRONLY|os.O_TRUNC|syscall.O_NOFOLLOW, 0)
	}
	if err != nil {
		return err
	}
	var skipped bool
	if f.Size >= rangeThreshold && e.openReader != nil && e.sem != nil {
		skipped, err = e.fileRanges(f, out, buf, id)
	} else {
		skipped, err = e.copyRange(f, out, buf, 0, f.Size, nil)
	}
	if err == nil && skipped {
		// A skipped zero span at the end left the file short.
		err = out.Truncate(f.Size)
	}
	if err != nil {
		out.Close()
		return err
	}
	special := os.ModeSetuid | os.ModeSetgid | os.ModeSticky
	if existing || mode&extractMask != 0 || mode&special != 0 {
		if err := out.Chmod(mode); err != nil {
			out.Close()
			return err
		}
	}
	if err := out.Close(); err != nil {
		return err
	}
	if e.meta {
		if err := markDownload(path, e.quarantine); err != nil {
			return err
		}
		e.applyMeta(r, id, path, f.Mode, false)
		t := time.Unix(0, f.ModTime)
		os.Chtimes(path, t, t)
	}
	if mode&(fs.ModeSetuid|fs.ModeSetgid) != 0 {
		var owner [8]byte
		binary.LittleEndian.PutUint32(owner[0:4], f.UID)
		binary.LittleEndian.PutUint32(owner[4:8], f.GID)
		if err := unix.Setxattr(path, "user.idroid.owner", owner[:], 0); err != nil {
			return fmt.Errorf("set set-id owner xattr %s: %w", path, err)
		}
	}
	e.files.Add(1)
	return nil
}

// copyRange writes f's [off, off+length) to out at the same offsets, counting
// the logical bytes as progress whether or not they were zero spans left as
// holes. failed, when set, stops it between buffers.
func (e *extractor) copyRange(f *apfs.File, out *os.File, buf []byte, off, length int64, failed *atomic.Bool) (bool, error) {
	skipped := false
	for length > 0 {
		if failed != nil && failed.Load() {
			return skipped, nil
		}
		n := min(int64(len(buf)), length)
		got, err := f.ReadAt(buf[:n], off)
		if err != nil && err != io.EOF {
			return skipped, err
		}
		if int64(got) != n {
			return skipped, io.ErrUnexpectedEOF
		}
		skip, err := writeSparseAt(out, buf[:n], off)
		skipped = skipped || skip
		if err != nil {
			return skipped, err
		}
		off += n
		length -= n
		e.bytes.Add(n)
	}
	return skipped, nil
}

// fileRanges writes a large file range by range. The calling worker always
// works on ranges itself; helpers join only while a writer token (sem) is
// free, which is exactly when other workers have run out of files, and the
// offer is renewed after every range so a file that started while every
// worker was busy still gains helpers as the others finish. Each helper
// opens the file through its own reader. The first error stops new ranges;
// ranges in flight stop between buffers. A partial file is left as it is:
// the install that owns it starts over from an empty staging.
func (e *extractor) fileRanges(f *apfs.File, out *os.File, buf []byte, id uint64) (bool, error) {
	ranges := (f.Size + rangeSize - 1) / rangeSize
	var next, helpers atomic.Int64
	var failed atomic.Bool
	var skipped atomic.Bool
	var once sync.Once
	var failure error
	var wg sync.WaitGroup
	record := func(err error) {
		once.Do(func() {
			failure = err
			failed.Store(true)
		})
	}
	var work func(f *apfs.File, buf []byte)
	spawn := func() {
		// At most one helper a range, and never more than the pool.
		if helpers.Load() >= min(ranges, int64(workers)) || next.Load() >= ranges || failed.Load() {
			return
		}
		select {
		case e.sem <- struct{}{}:
		default:
			return
		}
		helpers.Add(1)
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer func() { <-e.sem }()
			r, err := e.openReader()
			if err == nil {
				var hf *apfs.File
				if hf, err = r.OpenFileID(id); err == nil {
					work(hf, make([]byte, 1<<20))
					return
				}
			}
			record(err)
		}()
	}
	work = func(f *apfs.File, buf []byte) {
		for !failed.Load() {
			i := next.Add(1) - 1
			if i >= ranges {
				return
			}
			off := i * rangeSize
			skip, err := e.copyRange(f, out, buf, off, min(int64(rangeSize), f.Size-off), &failed)
			if skip {
				skipped.Store(true)
			}
			if err != nil {
				record(err)
				return
			}
			spawn()
		}
	}
	for range workers {
		spawn()
	}
	work(f, buf)
	wg.Wait()
	return skipped.Load(), failure
}

var zeroBlock [4096]byte

// writeSparseAt writes p at off, leaving whole zero blocks as holes: the
// shared cache and preallocated files carry long zero runs, and writing them
// out costs flash bandwidth and wear for bytes a hole reads back as. It
// reports whether anything was skipped, so the caller can truncate the file
// to its size when the skipped span was at the end. The block check exits at
// the first differing byte, so ordinary data pays almost nothing for it.
func writeSparseAt(out *os.File, p []byte, off int64) (bool, error) {
	skipped := false
	start := 0 // where the pending non-zero span of p begins
	for i := 0; i < len(p); {
		n := min(len(zeroBlock), len(p)-i)
		if !bytes.Equal(p[i:i+n], zeroBlock[:n]) {
			i += n
			continue
		}
		if i > start {
			if _, err := out.WriteAt(p[start:i], off+int64(start)); err != nil {
				return skipped, err
			}
		}
		skipped = true
		i += n
		start = i
	}
	if len(p) > start {
		if _, err := out.WriteAt(p[start:], off+int64(start)); err != nil {
			return skipped, err
		}
	}
	return skipped, nil
}

// applyMeta gives an unpacked file or folder its extended attributes (as ikernel keeps a
// guest's: user.NAME) and, where the host's mode has more bits than the guest's, the guest's
// in user.idroid.mode (darwin.cpp set_guest_mode).
func (e *extractor) applyMeta(r volumeReader, id uint64, path string, m fs.FileMode, dir bool) {
	if mr, ok := r.(metaReader); ok {
		if list, err := mr.Xattrs(id, hfsMaxAttr); err == nil {
			for _, x := range list {
				if e.quarantine != nil && x.Name == "com.apple.quarantine" {
					continue
				}
				value := x.Value
				if x.Name == "com.apple.FinderInfo" {
					value = append([]byte(nil), value...)
					clearUnsetFinderLocation(value)
					if allZero(value) {
						continue
					}
				}
				err := unix.Setxattr(path, "user."+x.Name, value, 0)
				if err == unix.E2BIG || err == unix.ENOSPC || err == unix.ERANGE {
					e.dropped.Add(1)
				}
			}
		}
	}
	guest := uint32(m.Perm())
	host := guest | 0o600
	if dir {
		host |= 0o700
	}
	if host != guest {
		var b [2]byte
		binary.LittleEndian.PutUint16(b[:], uint16(guest))
		unix.Setxattr(path, "user.idroid.mode", b[:], 0)
	}
}

// finish restores deferred directory modes, children before parents. The
// walkers append in no particular order, so depth decides.
func (e *extractor) finish() error {
	slices.SortFunc(e.dirs, func(a, b dirMode) int {
		return strings.Count(b.path, "/") - strings.Count(a.path, "/")
	})
	for i := range e.dirs {
		if err := os.Chmod(e.dirs[i].path, e.dirs[i].mode); err != nil {
			return err
		}
		if e.meta {
			t := time.Unix(0, e.dirs[i].mtime)
			os.Chtimes(e.dirs[i].path, t, t)
		}
	}
	return nil
}

// modeOf is the mode an entry is unpacked with: the firmware's keeps its set-ID bits (ikernel
// applies XNU's set-ID exec rules to them); a disk image's (meta) does not, its volume being
// mounted nosuid.
func (e *extractor) modeOf(m fs.FileMode) fs.FileMode {
	mode := unixMode(m)
	if e.meta {
		mode &^= fs.ModeSetuid | fs.ModeSetgid
	}
	return mode
}

// unixMode keeps the guest's permission and special bits. The host does not execute these
// Mach-O files, but ikernel reads their mode/owner and emulates XNU's set-id exec rules.
func unixMode(m fs.FileMode) fs.FileMode {
	return m.Perm() | (m & (fs.ModeSetuid | fs.ModeSetgid | fs.ModeSticky))
}

func extractCmd(args []string) error {
	if len(args) < 2 {
		usage()
	}
	img, err := openImage(args[0])
	if err != nil {
		return err
	}
	defer img.Close()
	from := ""
	if len(args) > 2 {
		from = args[2]
	}
	return extract(img, from, args[1], extractOptions{}, func(files, bytes int64) {
		fmt.Printf("progress %d files %d bytes\n", files, bytes)
	})
}

func decryptCmd(args []string) error {
	if len(args) != 2 {
		usage()
	}
	f, err := os.Open(args[0])
	if err != nil {
		return err
	}
	info, err := f.Stat()
	if err != nil {
		return err
	}
	key, err := archiveKey(f, info.Size(), args[0]+".key")
	f.Close()
	if err != nil {
		return err
	}
	return aea.Decrypt(args[0], args[1], key)
}

// copyBuffers are the copyFile buffers: a denied hard link can mean copying
// many files, and a megabyte at a time with the zero spans left as holes
// (writeSparseAt) is far kinder to the flash than io.Copy's 32 KiB.
var copyBuffers = sync.Pool{New: func() any { return new([1 << 20]byte) }}

func copyFile(from, to string) error {
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	info, err := in.Stat()
	if err != nil {
		return err
	}
	mode := unixMode(info.Mode())
	out, err := os.OpenFile(to, os.O_WRONLY|os.O_CREATE|os.O_TRUNC|syscall.O_NOFOLLOW, mode|0o600)
	if err != nil {
		return err
	}
	bufp := copyBuffers.Get().(*[1 << 20]byte)
	defer copyBuffers.Put(bufp)
	buf := bufp[:]
	skipped := false
	for off := int64(0); ; {
		n, rerr := in.Read(buf)
		if n > 0 {
			skip, werr := writeSparseAt(out, buf[:n], off)
			skipped = skipped || skip
			if werr != nil {
				out.Close()
				return werr
			}
			off += int64(n)
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			out.Close()
			return rerr
		}
	}
	if skipped {
		if err := out.Truncate(info.Size()); err != nil {
			out.Close()
			return err
		}
	}
	if err := out.Close(); err != nil {
		return err
	}
	return os.Chmod(to, mode)
}
