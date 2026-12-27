// SPDX-License-Identifier: GPL-3.0-or-later

// Guest processes: one host process each. The process table lives in the shared arena;
// guest pids are this kernel's own (launchd is 1), mapped to host pids.
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>

#include <algorithm>
#include <atomic>
#include <vector>

#include "cred.h"
#include "trap.h"

struct rusage;

namespace idroid::proc {

// Sets up the process table with the first process (pid 1, task 0).
void init_first(int32_t pid);
int32_t self_pid();

// Private file-table helpers have no guest PID. Pair every successful
// clone_helper with wait_helper so pid 1 can collect abandoned helpers.
int clone_helper(int (*fn)(void*), void* stack, int flags, void* arg);
int wait_helper(int pid, int* status, bool nohang = false);

// A kernel object shared by every process, created in the first one (names are fixed in
// proc.cpp: "personas").
void* shared_slot(const char* name, size_t size);
// The owner of a pseudo-terminal's far end (/dev/ttysNNN, the host's /dev/pts/N): XNU's
// grantpt (TIOCPTYGRANT) gives it to the caller's real user, with the group tty. Terminals
// numbered kMaxPtys and above, and one not granted, are the caller's own.
inline constexpr unsigned kMaxPtys = 1024;
void set_pty_owner(unsigned n, uint32_t uid);
// A new pair took number n (an open of /dev/ptmx): the grant of the pair that had it before
// is gone with that pair.
void forget_pty_owner(unsigned n);
uint32_t pty_owner(unsigned n);

// The shared word this process's watcher (kevent's proc_main) sleeps on, bumped and
// futex-woken after the events it follows: exec, fork and exit of the processes it has
// EVFILT_PROC knotes on (watch_proc), and the signals posted to it while it has a signal
// watch. Its own word, not one every process shares, so an event wakes only those it
// concerns. Pid 1's is the table's word, which every process event bumps. Null before init.
std::atomic<uint32_t>* events_word();
struct ExitWatch;
void unwatch_exit(ExitWatch* watch);
// EVFILT_PROC: a process's counters. False if there is no such process.
// A knote passes a null handle at registration and keeps the resulting
// handle until detach. After collection, false still returns its exit status.
bool event_state(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status,
                 ExitWatch** watch = nullptr);
// event_state for an EVFILT_PROC registration: also subscribes this process's watcher to
// `pid`'s exec, fork and exit, in the same lock hold, so an event cannot slip between the
// read and the subscription. Nothing is subscribed when it returns false.
bool watch_proc(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status,
                ExitWatch** watch);
// This process has no EVFILT_PROC knote on `pid` any more: stop waking its watcher for it.
// (A subscription left behind only costs spurious wakeups; it goes with either process's slot.)
void unwatch_proc(int32_t pid);
// event_state for a batch of knotes in one hold of the process table lock, so a watcher
// scanning its EVFILT_PROC knotes after a process event takes that lock once, not once a
// knote. `pid`, `watch` and `status` are event_state's arguments (status kept when nothing
// is known); the rest are its results, `found` its return value.
struct EventState {
  int32_t pid;
  ExitWatch* watch;
  uint32_t execs, forks;
  int32_t status;
  bool found, exited;
};
void event_states(EventState* st, int n);

// EVFILT_SIGNAL: a signal posted to guest process `pid`, counted per signal number so a
// watching kevent gets it whether the signal is masked, ignored or handled. Only counted
// while that process has a signal watch. All of them take the process table lock, so none may
// be called while it is held: post after releasing it.
void post_signal(int32_t pid, int dsig);
uint32_t signal_posts(int32_t pid, int dsig);
// signal_posts of every signal number to `pid` in one lock hold (out[0] is 0).
void signal_posts_all(int32_t pid, uint32_t (&out)[32]);
// Whether this process has an EVFILT_SIGNAL watch (a posted signal then wakes its watcher).
void set_signal_watched(bool on);
// Sets the watch and returns its post count for `dsig` in one lock hold, so a post cannot
// slip between the two steps of registering a watch.
uint32_t watch_signal(int32_t dsig);

// Resolves `guest_path` to its canonical guest path (falling back to `guest_path` if resolution
// fails), opens and holds the executable for csops, and stores path, comm, and image under the
// process table lock, with the exec's arguments (argv, argc of them: see exec_of). Writes the
// stored path to `canonical_out` when non-null.
void record_exec_image(const char* guest_path, char* canonical_out, size_t canonical_cap,
                       int argc = 0, const char* const* argv = nullptr);

// Read the 16-byte _posix_spawnattr prefix and the process type if present.
// A zero size ignores attr. An absent type is zero, preserving the inherited type.
int read_spawn_attr(uint64_t attr, uint64_t attr_size, uint8_t out[16], uint32_t& proc_type);

// Resolves the executable path for posix_spawn, copying and validating guest
// _posix_spawn_file_actions via trap::copy_in and applying PSFA_CHDIR sequentially.
// When `actions_out` is non-null, writes the validated action snapshot into it so the
// caller can execute file actions without re-reading guest memory.
// Returns 0 or a Darwin errno.
int resolve_spawn_path(const char* gpath, uint64_t fa, uint64_t fa_size,
                       char* host_out, char* canonical_out,
                       std::vector<uint8_t>* actions_out = nullptr,
                       char* base_out = nullptr);

// Replaces this process's guest image with `path` and enters it (dyld). The strings are
// copied before the old image goes. Used by the first process, posix_spawn's child and
// execve.
[[noreturn]] void exec_image(const char* path, const char* invoked_path, const char* const* argv,
                             const char* const* envp);

// Reports exit; the parent releases kernel objects after confirming host process death.
void on_exit(int status);
// Records a suspected culprit tweak .dylib from a SpringBoard crash backtrace (or loaded list)
// so the safe-mode fallback notice can report which tweak to remove in Sileo.
void note_tweak_culprit(const char* dylib_name, bool from_backtrace);

// Safe to check while holding a shared lock. Never park a thread with a lock held.
bool ending();
// Does not return on a thread of a process that another of its threads is ending.
void stay_if_ending();

trap::Sys posix_spawn(trap::Ctx& c, const uint64_t* a);
// Whether this process was spawned as an app: the process type of its spawn attributes
// (psa_apptype, POSIX_SPAWN_PROC_TYPE_APP_DEFAULT or _APP_TAL), which a spawn that names none
// keeps from the process before it, as XNU keeps a task's. XNU starts such a process's main
// thread at user-interactive QoS; a daemon's at the legacy class.
bool spawned_as_app();
trap::Sys execve(trap::Ctx& c, const uint64_t* a);
// execve() of `path` (a guest path) with `argv` from the kernel, from within any trap: the
// process becomes that program, with a plain environment (PATH) and the added strings
// guest_env gives it.
[[noreturn]] void exec_replace(const char* path, const char* const* argv);
trap::Sys fork();
trap::Sys wait4(trap::Ctx& c, const uint64_t* a);
trap::Sys wait_id(trap::Ctx& c, const uint64_t* a);
trap::Sys kill(trap::Ctx& c, const uint64_t* a);
// Whether the calling process may send Darwin signal `dsig` to `pid` (false: no such
// process), by XNU's permission rule.
bool may_signal(int32_t pid, int dsig);
// proc_info(PROC_INFO_CALL_TERMINATE)'s action: send SIGKILL to a guest process (the
// memorystatus clean-process path) and wake its parent's child-event waiters.
// Returns 0 or a Darwin errno.
int terminate_process(int32_t pid);
// What a process says of its work through proc_info(PROC_INFO_CALL_DIRTYCONTROL), libproc's
// proc_track_dirty and proc_set_dirty: libxpc marks a daemon dirty while it has a transaction
// open (a request it has not answered) and clean after, so that jetsam takes idle daemons
// first. Zero for a new process, and again at each exec, as in XNU. The values are
// bsd/sys/proc_info_private.h's.
struct DirtyState {
  // PROC_DIRTYCONTROL_*
  enum Flavor : int { kTrack = 1, kSet = 2, kGet = 3, kClear = 4 };
  // PROC_DIRTY_*, the argument of kTrack and kClear. SHUTDOWN_ON_CLEAN (0x20), with which XNU
  // ends the process once it is clean, is accepted and does nothing here: in a whole boot of
  // the firmware no daemon asked for it.
  static constexpr uint32_t kTracked = 1, kIdleExit = 2, kDefer = 4, kLaunching = 8, kDeferAlways = 0x10;
  // PROC_DIRTY_*, the answer of kGet: these, with kTracked and kIdleExit.
  static constexpr uint32_t kIsDirty = 4, kIsLaunching = 8;
  // XNU's longest stay in the aging band, for the daemons launchd starts again at once.
  static constexpr int64_t kIdleAfterNs = 10000000000LL;

  uint32_t flags;       // kTrack's, as asked for so far
  bool by_self;         // dirty, as the process itself says
  bool by_other;        // and as another one said of it (launchd, shutting down)
  int64_t clean_at_ns;  // when it last went clean, or began to be tracked

  bool dirty() const { return by_self || by_other; }
  // In the middle of its work, or so shortly after it that more may follow: a daemon goes
  // clean between the requests of one sign-in, and many go dirty and clean several times a second.
  bool busy(int64_t now_ns) const {
    return (flags & kTracked) && (dirty() || now_ns - clean_at_ns < kIdleAfterNs);
  }
  // Each returns 0 or a Darwin errno; get, kGet's answer.
  int track(uint32_t want, int64_t now_ns);
  int set(bool self, bool on, int64_t now_ns);
  int clear(uint32_t what);
  uint32_t get() const;
};
// proc_info(PROC_INFO_CALL_DIRTYCONTROL).
trap::Sys dirty_control(int32_t pid, int flavor, uint32_t arg);
trap::Sys getppid();
// The canonical guest path of a process's executable (false: no such process).
bool path_of(int32_t pid, char* out, size_t cap);
// The executable's path (as path_of) and the arguments of the process's exec (the first
// ones, whole, NUL-ended; argc counts them), of the one exec: for KERN_PROCARGS2. len is 0
// where none were kept. false: no such process.
bool exec_of(int32_t pid, char* path, size_t path_cap, uint32_t* argc, char* out, size_t cap,
             size_t* len);
// The file a process's executable was mapped from at exec. XNU ties a process's code
// signature to that file (its vnode), not to whatever its path names later: an app
// reinstalled while it runs keeps the old build's signature until it exits. The process
// holds a host descriptor on the file (fd, in host process host_pid; -1: none), so another
// process can still read it once the path names another file. ino 0: not known (the
// process has not entered an image yet).
struct ExecImage {
  uint64_t dev, ino, size;
  int64_t mtime_ns;
  int32_t host_pid;
  int32_t fd;
};
// The guest path and the image of a process's executable (false: no such process).
bool image_of(int32_t pid, char* path, size_t cap, ExecImage* out);
// Whether fd is the descriptor this process holds on its executable: the guest's close,
// dup2 and spawn file actions leave it alone.
bool is_image_fd(int fd);
int32_t ppid_of(int32_t pid);
// Default process group for launchd (pid 1).
inline constexpr int32_t kProcessGroup = 1;
trap::Sys setsid();
trap::Sys getsid(int32_t pid);
trap::Sys setpgid(int32_t pid, int32_t pgid);
trap::Sys getpgid(int32_t pid);
int32_t pgid_of(int32_t pid);
int32_t host_pgid_of_guest(int32_t guest_pgid);
int32_t guest_pgid_of_host(int32_t host_pgid);
// The task index of a live process (-1: none or exited).
int task_of_pid(int32_t pid);  // -1: no such process
int32_t host_pid_of(int32_t pid);  // -1: no such process
int32_t guest_pid_of(int32_t host_pid);  // -1: not a guest process
int32_t guest_pid_of_signal_safe(int32_t host_pid);  // lock-free scan safe inside signal handlers
void reap_auto_reaped_children();  // reap zombies when guest sets SIGCHLD SIG_IGN/SA_NOCLDWAIT
bool take_child_exited();          // lock-free check-and-clear of child-exited flag for self
// The guest's memorystatus level under host memory pressure (see proc.cpp: shed_under_pressure).
// Publish the percentage and the validity of the latest poll together.
struct MemoryPressure {
  int16_t level;
  bool incomplete;

  MemoryPressure sample(long total_kb, long avail_kb) const {
    if (total_kb <= 0 || avail_kb < 0 || avail_kb > total_kb) return {level, true};
    return {static_cast<int16_t>(static_cast<__int128>(avail_kb) * 100 / total_kb), false};
  }
};
MemoryPressure memory_pressure();
inline int32_t memorystatus_level() { return memory_pressure().level; }
bool host_mem_available_bytes(uint64_t* out);

// A cap on the memory the guest is told it has and is shed against, from the ikernel
// process environment variable IDROID_GUEST_MEMORY_LIMIT (a decimal byte count). Unset,
// malformed, or zero means no cap: the guest sees the host's physical memory, as before.
// A cap under 1 GiB is raised to 1 GiB (a smaller guest cannot boot), and one over the
// host's physical memory is lowered to it. Pure, so host tests can pin the parsing and
// clamping; host_bytes 0 (the host size could not be read) lowers the cap only to a
// sanity ceiling (the app's own entry ceiling), so a huge or saturated input never
// becomes the guest's physical memory on a host whose size is unknown, and a host under
// 1 GiB wins over the floor. The result is rounded down to a guest page (16 KiB)
// boundary, so the cap the guest is told about is a whole number of its pages and never
// above what was asked for or what the host has; only a host smaller than one guest
// page keeps its exact size rather than rounding to no cap at all. Surrounding blanks
// are ignored; a sign, a suffix, or anything else after the digits makes the value
// malformed. A digit string too large for 64 bits saturates, so it clamps rather than
// wrapping.
inline constexpr uint64_t kGuestMemoryLimitMinBytes = 1ull << 30;
inline constexpr uint64_t kGuestMemoryLimitMaxUnknownHostBytes = 64ull << 30;
inline constexpr uint64_t kGuestPageBytes = 16384;
inline uint64_t parse_guest_memory_limit(const char* text, uint64_t host_bytes) {
  if (!text) return 0;
  const char* p = text;
  while (*p == ' ' || *p == '\t') ++p;
  if (*p < '0' || *p > '9') return 0;
  uint64_t value = 0;
  for (; *p >= '0' && *p <= '9'; ++p) {
    const uint64_t digit = static_cast<uint64_t>(*p - '0');
    value = value > (UINT64_MAX - digit) / 10 ? UINT64_MAX : value * 10 + digit;
  }
  while (*p == ' ' || *p == '\t') ++p;
  if (*p || !value) return 0;
  if (value < kGuestMemoryLimitMinBytes) value = kGuestMemoryLimitMinBytes;
  if (host_bytes && value > host_bytes) value = host_bytes;
  if (!host_bytes && value > kGuestMemoryLimitMaxUnknownHostBytes)
    value = kGuestMemoryLimitMaxUnknownHostBytes;
  const uint64_t rounded = value & ~(kGuestPageBytes - 1);
  return rounded ? rounded : value;
}
// The cap in force (0: none), read once from the environment: every guest process is
// forked from the first ikernel process, so the answer is the same in all of them.
uint64_t guest_memory_limit_bytes();
// The physical memory the guest is told it has: the cap when one is set, else the host's.
uint64_t guest_physical_memory_bytes();
// The memorystatus percentage under a cap: whichever is tighter, the host's available
// share or the share of the cap the guest has not used. No cap: the host's, unchanged.
inline long guest_memory_effective_pct(long host_pct, uint64_t used_bytes, uint64_t limit_bytes) {
  if (!limit_bytes) return host_pct;
  const long remaining_pct =
      used_bytes >= limit_bytes
          ? 0
          : static_cast<long>(static_cast<__int128>(limit_bytes - used_bytes) * 100 / limit_bytes);
  return host_pct < remaining_pct ? host_pct : remaining_pct;
}
// A host page count as the guest under a cap should see it, scaled by cap/host total.
// No cap, an unknown host total, or a cap covering the host: the count unchanged.
inline uint32_t scale_guest_memory_pages(uint32_t pages, uint64_t limit_bytes,
                                         uint64_t host_total_bytes) {
  if (!limit_bytes || !host_total_bytes || limit_bytes >= host_total_bytes) return pages;
  return static_cast<uint32_t>(static_cast<__int128>(pages) * limit_bytes / host_total_bytes);
}
// One process's jetsam budget left (TASK_VM_INFO.limit_bytes_remaining): half the memory
// the guest is told it has, floored at 1.5 GiB so a small host still leaves an app room.
// Under a cap the floor is itself capped at the cap, so the budget never promises more
// than the whole guest. No cap: the floor and the half are as they always were.
inline uint64_t guest_limit_bytes_remaining(uint64_t total_bytes, uint64_t rss_bytes,
                                            uint64_t limit_bytes) {
  uint64_t floor_bytes = 1536ull << 20;
  if (limit_bytes && floor_bytes > limit_bytes) floor_bytes = limit_bytes;
  uint64_t per_process = total_bytes / 2;
  if (per_process < floor_bytes) per_process = floor_bytes;
  return per_process > rss_bytes ? per_process - rss_bytes : 0;
}
// True for core iOS/macOS system daemons that shed_under_pressure() must never kill.
bool is_protected_daemon(const char* path);
// True for restartable background widget/poster/wallpaper .appex extensions that may be
// shed early under ZRAM swap pressure (12-35% MemAvailable) without disrupting interactive
// extensions such as Share.appex or Folder.appex.
bool is_early_shed_appex(const char* path);
// When the guest sheds under host memory pressure, by how much memory the host has: below
// each level of MemAvailable (a share of MemTotal) a wider set of processes is shed. Each is
// floored at a size in bytes, so where memory is ample nothing changes, and on an 8 GB phone
// (about 7.5 GB of MemTotal, 12% being under 0.9 GB) the guest starts giving memory back
// while Android still has some. Interactive extensions keep their level whatever the host.
struct ShedLevels {
  long ondemand_pct;     // below it, idle on-demand extensions (widgets, posters) whatever
                         // their number (12% where memory is ample, 1.2 GB at least)
  long interactive_pct;  // below it, interactive extensions too (Share.appex, Folder.appex): 12%
  long severe_pct;       // below it, WebKit helpers and non-core daemons (6%, 600 MB at least,
                         // but always under interactive_pct: 11% at most)
  long critical_pct;     // below it, busy daemons too (DirtyState::busy): half of severe_pct
};
// The levels for a host of total_kb. Pure (and inline, with shed_budget and
// shed_pressure below) so host tests can pin the thresholds without a device. The
// total is always the host's, never a guest memory cap: the byte floors below are
// about how much room Android needs left, and feeding them a cap instead would
// raise ondemand_pct to the floor's share of the cap (40% at a 3 GiB cap) and shed
// at a guest merely using most of a cap it was given to use.
inline ShedLevels shed_levels(long total_kb) {
  ShedLevels l{12, 12, 6, 3};
  if (total_kb <= 0) return l;
  // Floors in bytes: with a MemTotal of 10 GB or more, 12% and 6% are already above them.
  constexpr long kOndemandFloorKb = 1200L * 1024, kSevereFloorKb = 600L * 1024;
  l.ondemand_pct = std::max(l.ondemand_pct, (kOndemandFloorKb * 100 + total_kb - 1) / total_kb);
  // Kept under the interactive level, so a helper of the page in use goes after Share.appex.
  l.severe_pct = std::min(l.interactive_pct - 1,
                          std::max(l.severe_pct, (kSevereFloorKb * 100 + total_kb - 1) / total_kb));
  l.critical_pct = l.severe_pct / 2;
  return l;
}
// The tier a guest process at path is shed in with pct% of host memory available (0 first,
// then 1, then 2), or -1 when it is not shed at that level. busy: a daemon in the middle of
// its work, which goes last and only once memory is critical. Its client would lose the
// request (akd, a sign-in), and launchd starts it again for the client's next one.
int shed_tier(const char* path, long pct, const ShedLevels& levels, bool busy = false);
// Maximum processes to shed this tick given host memory and the live count of
// restartable widget, poster and wallpaper extensions. Zero leaves them alone.
// total_kb is the host's total, as in shed_levels; under a guest memory cap the
// caller passes the effective percentage's share of that host total as avail_kb
// (see shed_pressure), so this function's own percentage and levels are the
// host-based ones the effective percentage is compared against.
inline int shed_budget(long total_kb, long avail_kb, long swap_total_kb, long swap_free_kb,
                       int early_appex) {
  if (total_kb <= 0) return 0;
  const long pct = avail_kb * 100 / total_kb;
  const ShedLevels levels = shed_levels(total_kb);
  if (pct < levels.severe_pct) return 16;
  if (pct < levels.ondemand_pct) return 8;
  if (pct >= 35 || early_appex <= 16) return 0;

  // Above the low-memory threshold, shed only the excess. With 17 live
  // extensions and high swap use, one brings the count back to 16. A full
  // batch would give chronod up to seven more extensions to restart.
  const long used = swap_total_kb > swap_free_kb && swap_free_kb >= 0
                        ? swap_total_kb - swap_free_kb : 0;
  const int limit = used * 100 / total_kb >= 25 ? 16 : 32;
  return std::clamp(early_appex - limit, 0, 8);
}
// One tick's shedding inputs, decided purely from the host's meminfo figures and,
// under a guest memory cap, the guest's measured use. The effective percentage is
// whichever share is tighter, the host's MemAvailable or what is left of the cap,
// but it is compared against the host's thresholds: levels come from the host
// total, and shed_budget is given that same host total with the effective
// percentage's share of it as its available, so its percentage, levels and swap
// ratio all agree with the ones here. (Giving either of them the cap as the total
// instead would turn the byte floors into shares of the cap and shed, and pin the
// published level at 20, while the guest was still well inside its cap.)
// Without a cap, or with a cap whose use could not be measured, every value is
// the host's exactly as before the cap existed: budget_avail_kb is avail_kb
// itself, not pct * total / 100, whose flooring could drop shed_budget's own
// percentage a point under the real one at a threshold.
// A meminfo that could not be read still sheds against the cap alone: the
// percentage is then the cap's remaining share, and the levels and budget use
// host_total_fallback_kb (the host size from sysinfo) as their total. With no
// host estimate either, the levels are shed_levels' defaults and the budget
// comes out zero: the percentage is published, nothing is shed, and no figure
// is invented from the cap. incomplete is only for neither being readable: the
// caller keeps its previous sample and sheds nothing, as it always has.
struct ShedPressure {
  long pct;              // the effective percentage, 0..100
  ShedLevels levels;     // host-based thresholds pct is compared against
  long budget_total_kb;  // the host total shed_budget is given (never the cap)
  long budget_avail_kb;  // avail_kb, or pct's share of budget_total_kb under a cap
  bool incomplete;       // neither meminfo nor the cap's use could be read
  long host_pct;         // the host's available share, -1 where meminfo could not be read
  long cap_pct;          // the cap's unused share, -1 where there is no measured cap
};
inline ShedPressure shed_pressure(long total_kb, long avail_kb, uint64_t limit_bytes,
                                  uint64_t used_bytes, bool used_ok,
                                  long host_total_fallback_kb) {
  const bool host_ok = total_kb > 0 && avail_kb >= 0 && avail_kb <= total_kb;
  const bool cap_ok = limit_bytes && used_ok;
  if (!host_ok && !cap_ok) return {0, shed_levels(0), 0, 0, true, -1, -1};
  const long basis_total_kb = total_kb > 0 ? total_kb : host_total_fallback_kb;
  const long host_pct = host_ok ? avail_kb * 100 / total_kb : 100;
  const long pct = cap_ok ? guest_memory_effective_pct(host_pct, used_bytes, limit_bytes)
                          : host_pct;
  const long budget_avail_kb = cap_ok ? pct * basis_total_kb / 100 : avail_kb;
  const long cap_pct = cap_ok ? guest_memory_effective_pct(100, used_bytes, limit_bytes) : -1;
  return {pct, shed_levels(basis_total_kb), basis_total_kb, budget_avail_kb, false,
          host_ok ? host_pct : -1, cap_pct};
}
// Why a tick sheds, for the jetsam log: whichever share is tighter decided the
// effective percentage. Equal shares are both named; an unmeasured side never is.
inline const char* shed_reason(const ShedPressure& shed) {
  if (shed.cap_pct >= 0 && (shed.host_pct < 0 || shed.cap_pct < shed.host_pct))
    return "guest memory limit";
  if (shed.host_pct >= 0 && shed.cap_pct == shed.host_pct)
    return "host memory pressure and guest memory limit";
  return "host memory pressure";
}
// The memorystatus level published for a tick: the effective percentage, held at
// 20 while early shedding is actually taking extensions above that level, so
// vm.memory_pressure engages with it. With no budget the percentage stands as
// measured, however high: a guest inside its cap publishes its real level.
inline int16_t shed_published_level(long pct, int budget) {
  return static_cast<int16_t>(budget && pct >= 20 ? 20 : pct);
}
// vm.page_free_count's ceiling: 100000 guest pages (16 KiB each) is more free memory
// than a small cap has in total, so under a cap the ceiling is the cap's own pages.
inline int32_t guest_page_free_count(uint64_t limit_bytes) {
  constexpr int64_t kFixedPages = 100000;
  if (!limit_bytes) return static_cast<int32_t>(kFixedPages);
  const int64_t cap_pages = static_cast<int64_t>(limit_bytes / kGuestPageBytes);
  return static_cast<int32_t>(cap_pages < kFixedPages ? cap_pages : kFixedPages);
}
// vm.page_free_count as the guest should see it now: the ceiling above, scaled down
// to the share of the guest's physical memory the effective pressure level says is
// still available, so it never promises a roomy free list while memorystatus says
// memory is nearly gone, nor more free pages than are left under the cap. With
// memory ample (a high level on a host-sized guest) the ceiling stands, as before.
// level_pct is memorystatus_level()'s percentage; physical_bytes is what the guest
// is told it has (the cap, else the host). An unknown physical size scales the
// ceiling itself by the level, which still falls as pressure rises.
inline int32_t guest_page_free_count(uint64_t limit_bytes, long level_pct,
                                     uint64_t physical_bytes) {
  const int64_t ceiling = guest_page_free_count(limit_bytes);
  const long level = level_pct < 0 ? 0 : level_pct > 100 ? 100 : level_pct;
  const int64_t basis_pages = physical_bytes
                                  ? static_cast<int64_t>(physical_bytes / kGuestPageBytes)
                                  : ceiling;
  const int64_t available_pages =
      static_cast<int64_t>(static_cast<__int128>(basis_pages) * level / 100);
  return static_cast<int32_t>(available_pages < ceiling ? available_pages : ceiling);
}
// /proc/<pid>/statm's resident and shared page counts (its second and third
// fields). False where either is missing or not a number: a short read is a
// failed read, not a process using nothing.
inline bool parse_statm_resident_shared(const char* text, uint64_t* resident, uint64_t* shared) {
  if (!text || !resident || !shared) return false;
  char* end = nullptr;
  (void)strtoull(text, &end, 10);  // size, not used
  if (!end || end == text) return false;
  const char* field = end;
  const uint64_t r = strtoull(field, &end, 10);
  if (!end || end == field) return false;
  field = end;
  const uint64_t s = strtoull(field, &end, 10);
  if (!end || end == field) return false;
  *resident = r;
  *shared = s;
  return true;
}
// /proc/<pid>/status's VmSwap, in kB. A status with no VmSwap line (a kernel
// without swap accounting) reads as zero swapped, successfully; a VmSwap line
// whose figure cannot be parsed is a failed read.
inline bool parse_vmswap_kb(const char* text, uint64_t* swap_kb) {
  if (!text || !swap_kb) return false;
  const char* line = text;
  while (line && *line) {
    if (strncmp(line, "VmSwap:", 7) == 0) {
      char* end = nullptr;
      const uint64_t kb = strtoull(line + 7, &end, 10);
      if (!end || end == line + 7) return false;
      *swap_kb = kb;
      return true;
    }
    line = strchr(line, '\n');
    if (line) ++line;
  }
  *swap_kb = 0;
  return true;
}
// One process's memory from /proc/<pid>/status alone, in kB: the resident split
// (RssAnon/RssFile/RssShmem) and VmSwap. This is the same accounting the guest's
// whole use was built from statm + status before: statm's resident minus shared
// is RssAnon, and its shared is RssFile + RssShmem (the kernel's MM_FILEPAGES +
// MM_SHMEMPAGES counters, which status reports in kB), so one file read per
// process replaces two without changing what is summed. A status with no VmSwap
// or RssShmem line reads those as zero, as parse_vmswap_kb always has; one with
// no RssAnon or RssFile line, or a figure that cannot be parsed, is a failed
// read, not a process using nothing. Where name is given, the Name: line's value
// (the comm, truncated by the kernel) is copied there, NUL-terminated, so a
// caller handed a bare pid can check the process is the one it meant.
struct StatusMemoryKb {
  uint64_t anon = 0, file = 0, shmem = 0, swap = 0;
};
inline bool parse_status_memory_kb(const char* text, StatusMemoryKb* out, char* name = nullptr,
                                   size_t name_cap = 0) {
  if (!text || !out) return false;
  StatusMemoryKb parsed;
  bool have_anon = false, have_file = false;
  if (name && name_cap) name[0] = '\0';
  const char* line = text;
  while (line && *line) {
    const char* colon = strchr(line, ':');
    const char* eol = strchr(line, '\n');
    if (!eol) eol = line + strlen(line);
    if (colon && colon < eol) {
      const size_t key_len = static_cast<size_t>(colon - line);
      uint64_t* field = nullptr;
      if (key_len == 7 && strncmp(line, "RssAnon", 7) == 0) {
        field = &parsed.anon;
        have_anon = true;
      } else if (key_len == 7 && strncmp(line, "RssFile", 7) == 0) {
        field = &parsed.file;
        have_file = true;
      } else if (key_len == 8 && strncmp(line, "RssShmem", 8) == 0) {
        field = &parsed.shmem;
      } else if (key_len == 6 && strncmp(line, "VmSwap", 6) == 0) {
        field = &parsed.swap;
      } else if (key_len == 4 && strncmp(line, "Name", 4) == 0 && name && name_cap) {
        const char* value = colon + 1;
        while (value < eol && (*value == ' ' || *value == '\t')) ++value;
        const size_t len = std::min(static_cast<size_t>(eol - value), name_cap - 1);
        memcpy(name, value, len);
        name[len] = '\0';
      }
      if (field) {
        const char* value = colon + 1;
        while (value < eol && (*value == ' ' || *value == '\t')) ++value;
        if (value >= eol || *value < '0' || *value > '9') return false;
        char* end = nullptr;
        *field = strtoull(value, &end, 10);
        if (!end || end == value) return false;
      }
    }
    line = *eol ? eol + 1 : nullptr;
  }
  if (!have_anon || !have_file) return false;
  *out = parsed;
  return true;
}
// How many bytes one tick's batch aims to give back, beside shed_budget's count
// cap (which stays as the safety valve): victims are taken largest first within
// their tier until their measured sizes reach this, so one 200 MiB helper is not
// followed by seven bystanders just because the count allowed eight. The aim is
// the deficit to the on-demand level on whichever side is tighter, the host's
// MemAvailable or the guest cap's remaining share, floored at the drop
// ShedBackoff counts as effective (its minimum, or a share of the use where that
// is larger: a batch aiming under it would be judged ineffective however it
// went) and capped per tick, so a deep shortage is still re-measured between batches
// instead of mass-killed in one; severe pressure caps higher. Zero means no
// byte aim, the count alone governs: at or above the on-demand level shedding
// only trims the excess on-demand extensions back to their count limit, where
// stopping early on bytes would leave the excess in place. Pure, like
// shed_pressure, so host tests can pin it.
inline uint64_t shed_byte_budget(long pct, const ShedLevels& levels, long total_kb, long avail_kb,
                                 uint64_t limit_bytes, uint64_t used_bytes, bool used_ok) {
  if (pct >= levels.ondemand_pct) return 0;
  uint64_t deficit = 0;
  if (total_kb > 0 && avail_kb >= 0) {
    const long target_kb = levels.ondemand_pct * total_kb / 100;
    if (avail_kb < target_kb)
      deficit = std::max(deficit, static_cast<uint64_t>(target_kb - avail_kb) * 1024);
  }
  if (limit_bytes && used_ok) {
    const uint64_t target_used = static_cast<uint64_t>(
        static_cast<__int128>(limit_bytes) * (100 - levels.ondemand_pct) / 100);
    if (used_bytes > target_used) deficit = std::max(deficit, used_bytes - target_used);
  }
  constexpr uint64_t kFloorBytes = 16ull << 20;  // ShedBackoff::kMinDropBytes
  const uint64_t ceiling = pct < levels.severe_pct ? 512ull << 20 : 256ull << 20;
  const uint64_t floor =
      std::min(ceiling, used_ok ? std::max(kFloorBytes, used_bytes / 200) : kFloorBytes);
  return std::clamp(deficit, floor, ceiling);
}
// What was shed, by path, so that one iOS starts again at once is not killed in a loop. The
// extension that draws the wallpaper is in use while it shows: shed, it comes straight back, and
// killing it every 20 s for as long as memory stays low costs its whole launch each time and
// gives nothing back. Each time a path is shed again soon after its wait ended, the wait doubles
// (20 s up to 640 s); one that stayed away as long again starts over. Idle ones, which do not
// come back, are shed as before, and below severe_pct the wait is 20 s whatever the history.
// For one thread (pid 1's).
class ShedHistory {
 public:
  static constexpr int64_t kBaseNs = 20000000000LL;
  static constexpr int kMaxDoublings = 5;
  // How long a path shed `again` times in a row is left alone.
  static constexpr int64_t wait_ns(int again) {
    return kBaseNs << (again < 0 ? 0 : again > kMaxDoublings ? kMaxDoublings : again);
  }
  // Whether path may be shed at now_ns.
  bool may_shed(const char* path, int64_t now_ns, bool severe) const;
  // path was shed at now_ns.
  void shed(const char* path, int64_t now_ns);

 private:
  static constexpr int kCap = 512;  // more than the 320 a severe shortage sheds in 20 s
  struct Entry {
    uint64_t hash;  // 0: free
    int64_t at_ns;
    int again;
  };
  static uint64_t hash(const char* path);
  Entry entries_[kCap] = {};
};
// The whole guest's shedding backoff, beside ShedHistory's per-path wait. Shedding a
// batch that does not bring the guest's measured use down (the shed processes came
// straight back, or the rest grew over them) only kills the next bystanders: after
// each batch the next one waits until the batch can be judged (the next tick under
// severe pressure, so a working severe shed is not slowed; a little longer
// otherwise), and a batch judged ineffective starts a cooldown that doubles with
// each ineffective batch in a row, under severe pressure too, though severe
// cooldowns start shorter and cap lower. An effective batch, or pressure clearing
// altogether, resets the count. Where the use could not be measured, the effective
// percentage standing still or falling is judged ineffective instead, so a broken
// measurement cannot leave shedding unbraked. Pure and inline, like shed_pressure,
// so host tests can pin it. For one thread (pid 1's).
class ShedBackoff {
 public:
  static constexpr int64_t kJudgeSevereNs = 1000000000LL;
  static constexpr int64_t kJudgeNs = 2000000000LL;
  static constexpr int64_t kCooldownSevereBaseNs = 5000000000LL;
  static constexpr int64_t kCooldownBaseNs = 10000000000LL;
  static constexpr int64_t kCooldownSevereMaxNs = 30000000000LL;
  static constexpr int64_t kCooldownMaxNs = 120000000000LL;
  // A batch counts as having worked only if the use fell by at least this much:
  // the larger of a floor (one small extension) and a share of the use at the batch.
  static constexpr uint64_t kMinDropBytes = 16ull << 20;

  // Whether a batch may be shed at now_ns, given the guest's measured use
  // (used_ok false: unmeasured) and the tick's effective percentage. Judging the
  // last batch happens here, once its wait is up: an ineffective one sets
  // *cooldown_ns (where given) to the cooldown it starts, so the caller can log it
  // once, and returns false; ticks inside a cooldown or before judgement also
  // return false, with *cooldown_ns left 0.
  bool may_shed(int64_t now_ns, uint64_t used_bytes, bool used_ok, long pct, bool severe,
                int64_t* cooldown_ns = nullptr) {
    if (cooldown_ns) *cooldown_ns = 0;
    if (now_ns < cooldown_until_ns_) return false;
    if (!pending_) return true;
    const int64_t judge_after = severe || batch_severe_ ? kJudgeSevereNs : kJudgeNs;
    if (now_ns - batch_at_ns_ < judge_after) return false;
    pending_ = false;
    if (effective(used_bytes, used_ok, pct)) {
      strikes_ = 0;
      return true;
    }
    ++strikes_;
    const int64_t cooldown = cooldown_ns_for(strikes_, severe);
    cooldown_until_ns_ = now_ns + cooldown;
    if (cooldown_ns) *cooldown_ns = cooldown;
    return false;
  }
  // A batch was shed at now_ns with the guest using used_bytes at pct.
  void note_batch(int64_t now_ns, uint64_t used_bytes, bool used_ok, long pct, bool severe) {
    pending_ = true;
    batch_at_ns_ = now_ns;
    batch_used_bytes_ = used_bytes;
    batch_used_ok_ = used_ok;
    batch_pct_ = pct;
    batch_severe_ = severe;
  }
  // Nothing needs shedding any more: the next shortage starts unbraked.
  void pressure_cleared() {
    pending_ = false;
    strikes_ = 0;
    cooldown_until_ns_ = 0;
  }
  int strikes() const { return strikes_; }
  // The cooldown the strikes-th ineffective batch in a row starts.
  static constexpr int64_t cooldown_ns_for(int strikes, bool severe) {
    int64_t cooldown = severe ? kCooldownSevereBaseNs : kCooldownBaseNs;
    const int64_t cap = severe ? kCooldownSevereMaxNs : kCooldownMaxNs;
    for (int i = 1; i < strikes && cooldown < cap; ++i) cooldown *= 2;
    return cooldown < cap ? cooldown : cap;
  }

 private:
  bool effective(uint64_t used_bytes, bool used_ok, long pct) const {
    if (batch_used_ok_ && used_ok) {
      const uint64_t want = batch_used_bytes_ / 200 > kMinDropBytes
                                ? batch_used_bytes_ / 200
                                : kMinDropBytes;
      return used_bytes + want <= batch_used_bytes_;
    }
    return pct > batch_pct_;
  }
  bool pending_ = false;
  bool batch_used_ok_ = false;
  bool batch_severe_ = false;
  int strikes_ = 0;
  int64_t batch_at_ns_ = 0;
  int64_t cooldown_until_ns_ = 0;
  uint64_t batch_used_bytes_ = 0;
  long batch_pct_ = 0;
};
// The host pids of the guest processes that run (up to cap). Returns how many.
int host_pids(int32_t* out, int cap);
inline constexpr int kMaxProcs = 512;
// Snapshot the live guest PIDs for proc_listpids(PROC_ALL_PIDS).
int guest_pids(int32_t (&out)[kMaxProcs]);
// Snapshot live guest PIDs matching a proc_listpids filter (ALL/PGRP/UID/RUID/PPID).
int filter_pids(int type, uint32_t arg, int32_t (&out)[kMaxProcs]);

struct Memory {
  uint64_t size, resident, peak, anon, file, swap, locked, csw;
  uint64_t footprint() const { return anon + swap; }
};
// Sum of non-PROT_NONE mappings within the guest address range (excludes ikernel's reservation).
uint64_t guest_vsize(int host_pid);
bool memory(int host_pid, Memory& out, bool want_vsize = false);
struct DiskIO {
  uint64_t read, written;
};
DiskIO disk_io(int host_pid);

// Track the process-wide virtual working directory in the shared process table for cross-process queries.
void set_cwd(const char* guest_cwd);
bool cwd_of(int32_t pid, char* out, size_t cap);

bool coalition_of_pid(int32_t pid, uint64_t (&ids)[2]);
struct CoalitionEntry {
  uint64_t id;
  uint32_t type;
  uint32_t tasks;
};
int list_coalitions(int type, bool own_only, uint32_t euid, CoalitionEntry* out, int max_out);
int coalition_pids(uint64_t cid, bool own_only, uint32_t euid, int32_t* out, int max_out, bool* exists_any = nullptr);

// Coalition types and the Darwin-background policy numbers, named as XNU names them
// (osfmk/mach/coalition.h, bsd/sys/coalition_private.h). SUPPRESS_NONE leaves the coalition's
// tasks unthrottled and SUPPRESS_DARWIN_BG throttles them as background tasks.
enum : uint32_t {
  kCoalitionResource = 0,
  kCoalitionJetsam = 1,
  kCoalitionPolicySuppress = 1,
  kCoalitionPolicySuppressNone = 0,
  kCoalitionPolicySuppressDarwinBg = 1,
};
// The type of the coalition a live process belongs to: kCoalitionResource, kCoalitionJetsam, or
// -1 where no live process carries that id.
int coalition_type_of(uint64_t cid);
// Set a coalition's Darwin-background policy. Returns 0, ESRCH, ENOTSUP or EINVAL.
int coalition_policy_set(uint64_t cid, uint32_t flavor, uint32_t value);

struct Transfers {
  std::atomic<uint64_t> reads, writes, read_bytes, written_bytes;
  std::atomic<uint64_t> received, sent, packets_in, packets_out;
  std::atomic<uint64_t> lo_received, lo_sent, lo_packets_in, lo_packets_out;
};
Transfers& transfers();

// Record a guest TCP/UDP socket transfer for interface counters (en0 vs lo0) and per-process stats.
void record_net(bool tcp, bool send, bool loopback, uint64_t bytes, uint64_t packets);

struct NetSnapshot {
  int32_t pid;
  uint32_t uid;
  char comm[17];
  uint64_t tcp_rx_bytes, tcp_tx_bytes, tcp_rx_packets, tcp_tx_packets;
  uint64_t udp_rx_bytes, udp_tx_bytes, udp_rx_packets, udp_tx_packets;
};
int snapshot_net(NetSnapshot* out, int max_out);
uint64_t start_abstime_of(int32_t pid);
// When a process started, on the wall clock (XNU's p_start: kinfo_proc's p_starttime and
// proc_bsdinfo's pbi_start_tvsec/usec, from which ps reckons ELAPSED and STARTED).
// false: no such process.
bool start_time_of(int32_t pid, int64_t* sec, int32_t* usec);

// This process's credentials (XNU keeps them per process, across fork and exec).
struct Cred {
  uint32_t ruid, euid, svuid, rgid, egid, svgid;
  bool sugid = false;  // issetugid(): a set-ID exec or inherited tainted process
  // The groups setgroups/initgroups gave besides egid (login and loginwindow give the user's,
  // admin among them), which a file's group is checked against too. Inherited as the rest.
  uint32_t ngroups = 0;
  uint32_t groups[16] = {};
  // Odd while set_groups changes the list (under the process lock): a reader without the lock
  // (group_list) reads again until it has read the list whole.
  uint32_t groups_seq = 0;
};
// The groups getgroups answers and membership counts, as XNU's credential holds them: egid
// first, then the groups set that differ from it, each once, 16 (NGROUPS) in all at most.
// Read without the lock, and whole. Returns how many.
inline uint32_t group_list(const Cred& cr, uint32_t out[16]) {
  for (;;) {
    const uint32_t seq = __atomic_load_n(&cr.groups_seq, __ATOMIC_ACQUIRE);
    if (seq & 1) continue;
    uint32_t stored[16];
    uint32_t n = __atomic_load_n(&cr.ngroups, __ATOMIC_RELAXED);
    if (n > 16) n = 16;
    for (uint32_t i = 0; i < n; ++i) stored[i] = __atomic_load_n(&cr.groups[i], __ATOMIC_RELAXED);
    const uint32_t egid = __atomic_load_n(&cr.egid, __ATOMIC_RELAXED);
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    if (__atomic_load_n(&cr.groups_seq, __ATOMIC_RELAXED) != seq) continue;
    out[0] = egid;
    uint32_t k = 1;
    for (uint32_t i = 0; i < n && k < 16; ++i) {
      bool seen = false;
      for (uint32_t j = 0; j < k; ++j) seen |= out[j] == stored[i];
      if (!seen) out[k++] = stored[i];
    }
    return k;
  }
}
// Whether cr is a member of gid: primary (the egid, or the rgid for access()) or one of the
// groups group_list gives besides the egid.
inline bool in_group(const Cred& cr, uint32_t gid, uint32_t primary) {
  if (gid == primary) return true;
  uint32_t list[16];
  const uint32_t n = group_list(cr, list);
  for (uint32_t i = 1; i < n; ++i)
    if (list[i] == gid) return true;
  return false;
}
// The calling thread's: the process's, unless the thread has assumed another identity
// (settid, pthread_setugid_np), which then is what it acts as.
Cred& cred();
// setgroups/initgroups: root's list replaces the groups, each kept once, under the process
// lock (as set_ids), so fork and spawn copy the old list or the new one whole, and
// groups_seq around the change, so group_list reads one or the other. 0 or an errno.
int set_groups(const uint32_t* gids, uint32_t n);
// Decide and commit under the process lock; result is the selected credential after commit.
bool set_ids(bool gid, idroid::cred::Which which, uint32_t a, uint32_t b, Cred* result);
inline constexpr uint32_t kAuthIdNone = UINT32_MAX - 100;  // Darwin KAUTH_UID_NONE / KAUTH_GID_NONE
// settid: the calling thread takes uid/gid as its identity, or goes back to the
// process's when uid is kAuthIdNone. Returns 0 or a Darwin errno.
int assume_identity(uint32_t uid, uint32_t gid);
// Whether the calling thread acts as an identity it assumed (settid), not as its process.
bool assumed_identity();
// --guest-env KEY=VALUE: added to the environment of every program spawned or exec'd that
// --only names (debugging: OS_ACTIVITY_DT_MODE=1 sends os_log to stderr, which the trap log
// shows); --system-env KEY=VALUE: added to every program's, whatever --only names (what the
// system needs to run, such as the GPU's settings). g_guest_env_all marks the second kind.
extern const char* g_guest_env[16];
extern bool g_guest_env_all[16];
extern int g_nguest_env;
// Optional comma-separated executable names for cluster affinity.
extern const char* g_p_core_programs;
extern const char* g_e_core_programs;
extern bool g_sileo_enabled;  // read-only boot decision for the installer
extern bool g_tweaks_enabled;
// --refresh HZ, as the variable Core Animation reads its display's beat from (null: none):
// added to the environment of every program.
extern const char* g_panel_env;
// The persona a process runs in (kNoPersona: none, or no such process): the one it was
// spawned into, or its parent's. A process no spawn put into one is in none on the phone's
// root, as this kernel has always answered there, and in the system persona on any other
// (the watch's): its containermanagerd refuses a client that is in no persona. The one answer
// for every caller, persona(2) and the task's bank voucher alike.
inline constexpr uint32_t kNoPersona = 0xffffffffu;
inline constexpr uint32_t kSystemPersona = 99;  // PERSONA_SYSTEM_UID
uint32_t persona_of_pid(int32_t pid);
// The audit session id (au_asid_t) of this process or another (default 100000).
int32_t asid();
void set_asid(int32_t id);
int32_t asid_of_pid(int32_t pid);
// A process member or a live session port (including a right in transit).
bool audit_session_in_use(int32_t asid);
// Whether a sandbox profile has been applied to a process (at spawn, or by itself).
void set_sandboxed();
bool sandboxed(int32_t pid);
// Whether the running executable image carries a container-bypass entitlement (published at
// exec in shared process state so remote sandbox_check queries use the running image's policy
// even if the executable on disk is later replaced).
void set_sandbox_bypass(bool bypass);
bool sandbox_bypass_of_pid(int32_t pid);
// Whether the managed opt-in ElleKit tweak injector was applied to this process by ikernel.
bool tweak_injected(int32_t pid);
// Once, in the first process and after init_first: reads the daemons tweaks ask to be loaded
// into (with --tweaks; /System/Library/Caches/idroid/tweak-daemons, which fwprep writes).
void load_tweak_daemons();
// The sandbox data container path of a process (empty if uncontainerized).
bool set_container(int32_t pid, const char* path);
bool container_of_pid(int32_t pid, char* out, size_t cap);
// Directly indexed, per-Proc-locked snapshot of the calling process's own container path
// (avoids taking the global process-table lock or scanning PIDs).
bool self_container(char* out, size_t cap);
// Lock-free check for whether the calling process currently has a non-empty container.
bool has_container();
// Whether that container is one the process was given, not one only guessed from HOME or
// CFFIXED_USER_HOME at spawn: what Sandbox call 0x43 answers.
bool container_expected();
// Per-task dyld_all_image_infos for SET_DYLD_IMAGES and TASK_DYLD_INFO.
bool update_dyld_info(uint64_t addr, uint64_t size);
bool dyld_info_of_pid(int32_t pid, uint64_t* addr, uint64_t* size);
// A targeted sandbox container extension takes effect only when the recipient consumes it.
void issue_container(int32_t pid, const char* path);
// True if it is the process's own container now (or it has none); false if it keeps another.
bool consume_container(const char* path);
// Another process's credentials (false: no such process).
bool cred_of_pid(int32_t pid, Cred* out);
// RUSAGE_CHILDREN: the usage of the guest children this process's wait4 collected (Linux
// layout). ikernel's own helper processes are not among them.
void children_usage(struct rusage* out);
// What sysctl's KERN_PROC reports of a process, read at once (false: no such process).
// An exited one stays in the table until its parent reaps it.
struct Info {
  int32_t pid;
  char comm[17];  // the executable's name (p_comm)
  int32_t ppid;
  int32_t pgid;
  Cred cred;
  bool exited;
};
bool info_of_pid(int32_t pid, Info* out);
// KERN_PROC's list: each process that matches a selection (filter_pids' types: 1 all, 2 a
// process group, 4 an effective uid, 5 a real uid), unreaped ones included, selected and read
// under one hold of the table lock, so what is given is what was selected. Returns how many
// (at most cap).
int procs_matching(int type, uint32_t arg, Info* out, int cap);
// A process's task role, set by RunningBoard (PRIO_DARWIN_ROLE) and read by task_policy_get.
trap::Sys set_darwin_role(int32_t pid, int32_t darwin_role);
trap::Sys get_darwin_role(int32_t pid);
bool task_role_of_pid(int32_t pid, int32_t* role);
bool set_task_role_of_pid(int32_t pid, int32_t role);
struct TaskSuppressionPolicy {
  int32_t active;
  int32_t lowpri_cpu;
  int32_t timer_throttle;
  int32_t disk_throttle;
  int32_t throughput_qos;
  int32_t suppressed_cpu;
  int32_t background_sockets;
};
bool task_suppression_of_pid(int32_t pid, TaskSuppressionPolicy* out);
bool set_task_suppression_of_pid(int32_t pid, const TaskSuppressionPolicy& policy);
trap::Sys suspend_resume(int32_t pid, bool suspend);
trap::Sys pid_suspend_resume(int32_t pid, bool suspend);
// task_suspend/task_resume on a task port (MIG), by task index.
int task_suspend_resume(int task, bool suspend);

int darwin_signal_to_linux(int sig);
int linux_signal_to_darwin(int sig);

}  // namespace idroid::proc
