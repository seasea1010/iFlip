// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * The firmware, from Apple's servers: of the IPSW (a zip archive, the phone's 11.4 GB) only
 * the members iFlip uses, read with byte ranges: the System volume's image, the OS cryptex's
 * (the shared cache; a watch has none) and the device tree. Which they are is the Device's.
 * Each goes to files/firmware/NAME.part in chunks of CHUNK bytes; files/firmware/NAME.part.chunks
 * says how much of each chunk is on the storage, so a download goes on from where it stopped.
 * When all are there, its CRC (the zip's) is checked and it is renamed NAME. Where Apple has
 * only an OTA update (Device.ota) that is the one member, the whole file. Run by
 * DownloadService; the guide shows `status`.
 *
 * How it goes fast, and stays going: up to the chosen number of range requests at once
 * (FirmwareConnections, a ceiling the download backs off below when the server pushes back),
 * over connections kept alive between chunks. Work is handed out in segments of a chunk; a
 * worker with nothing to take steals the tail of the largest segment still running, so one
 * slow connection cannot hold the end of a member hostage. A connection that stops bringing
 * bytes, or only trickles, is cut and its segment resumed on a fresh one, without disturbing
 * the others; a broken segment is queued again with a growing wait, and only a member that
 * keeps failing without making progress gives up. Members come down largest first and each is
 * checked (in parallel pieces, FirmwareCrc) while the next downloads. If the connection turns
 * metered or mobile under a running download, it pauses where it is, with the reason in
 * `status`, rather than spend the user's data; resuming is manual, on unmetered Wi-Fi.
 */
final class FirmwareDownload {
    private static final String TAG = "iFlip";

    static {
        // Ask the connection pool to keep as many idle connections as there can be
        // workers, so a finished chunk's connection is reused for the next instead of
        // paying a fresh TCP and TLS handshake per chunk. Where the platform ignores
        // the property, nothing is lost but the reuse.
        if (System.getProperty("http.maxConnections") == null)
            System.setProperty("http.maxConnections", "16");
    }

    /** What is downloaded of the firmware of the device the app is now (Device has its members). */
    static long total(Context c) {
        return Device.current(c).downloadTotal();
    }

    enum Phase { IDLE, CONNECTING, DOWNLOADING, RECONNECTING, WAITING, VERIFYING, PAUSED, DONE, FAILED }

    /** What the guide and the notification show; written by the download's thread. */
    static final class Status {
        volatile Phase phase = Phase.IDLE;
        volatile long done;
        volatile double speed;          // bytes a second, smoothed (FirmwareSpeed)
        volatile long etaSeconds = -1;  // time left at that pace, held while waiting; -1 unknown
        volatile int retryIn;           // seconds, while WAITING
        volatile int activeConnections; // range requests under way right now
        volatile int connectionLimit;   // the ceiling currently in force, at most the chosen number
        volatile boolean meteredPaused; // paused because the connection turned metered or mobile
        volatile String error;          // while FAILED
        volatile boolean noSpace;       // while FAILED
    }

    static final Status status = new Status();

    /**
     * A member is fetched in chunks of this size; a stopped download loses at most the
     * segments under way. The chunk list names its chunk size in a first line
     * ("#chunk N"); a list without one is an earlier build's, counted on 32 MB
     * chunks, and is read across onto this grid so its progress is kept
     * (FirmwareChunks).
     */
    private static final long CHUNK = 8L << 20;
    /** A segment with more than this still to come can have its tail stolen. */
    private static final long MIN_STEAL = 1L << 20;
    /** Progress records are forced to storage at least this often, and this much at a time. */
    private static final long LOG_FLUSH_BYTES = 32L << 20;
    private static final long LOG_FLUSH_NS = 5_000_000_000L;
    /** A connection bringing nothing for this long is cut and its segment resumed afresh. */
    private static final long STALL_NS = 8_000_000_000L;
    /** Or bringing less than this over a ten-second window, with plenty still to come. */
    private static final long TRICKLE_BYTES_PER_SECOND = 16L << 10;
    private static final int MAX_CHUNK_FAILURES = 8;
    private static final int MAX_RUN_FAILURES = 12;
    private static final long PROGRESS_RESET_BYTES = 4L << 20;

    private final Context context;
    private final Device device;  // whose firmware this downloads
    private final int rangeConnections;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final long deadlineNanos;  // 0 when unbounded
    private final long totalBytes;
    private final FirmwareSpeed speed = new FirmwareSpeed();
    private final Map<String, Integer> crcFailures = new HashMap<>();
    private volatile boolean stopped;
    private volatile boolean timedOut;
    private final Set<HttpURLConnection> connections = Collections.synchronizedSet(new HashSet<>());
    private String etag;
    private volatile boolean networkNeeded = true;  // false once every member is here
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback meteredCallback;

    FirmwareDownload(Context c) {
        context = c.getApplicationContext();
        device = Device.current(context);
        rangeConnections = FirmwareConnectionChooser.get(context);
        connectTimeoutMs = 10000;
        readTimeoutMs = 15000;
        deadlineNanos = 0;
        totalBytes = device.downloadTotal();
    }

    private FirmwareDownload(Device device, int connectTimeoutMs, int readTimeoutMs, long deadlineNanos) {
        this.context = null;
        this.device = device;
        this.rangeConnections = 1;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.deadlineNanos = deadlineNanos;
        this.totalBytes = device.downloadTotal();
    }

    static File dir(Context c) {
        return new File(Kernel.home(c), "firmware");
    }

    /** Where a member goes, whole and checked. */
    static File file(Context c, String member) {
        return new File(dir(c), member.substring(member.lastIndexOf('/') + 1));
    }

    private static File part(Context c, String member) {
        return new File(file(c, member).getPath() + ".part");
    }

    /**
     * How much of each chunk of a member's .part is on the storage: a first line
     * "#chunk N" naming the chunk size, then a line "I" for chunk I whole, "I+N"
     * for its first N bytes (where a stopped download left it).
     */
    private static File chunks(Context c, String member) {
        return new File(file(c, member).getPath() + ".part.chunks");
    }

    private static long chunkSize(long size, int i) {
        return Math.min(size, (i + 1) * CHUNK) - i * CHUNK;
    }

    /** The chunk size a list declares, or -1 where it declares none (an earlier build's). */
    private static long declaredChunkSize(File list) {
        try (BufferedReader r = new BufferedReader(new FileReader(list))) {
            String first = r.readLine();
            if (first != null && first.startsWith("#chunk "))
                return Long.parseLong(first.substring(7).trim());
        } catch (IOException | NumberFormatException e) {
            // no readable declaration: treated as an earlier build's list
        }
        return -1;
    }

    /**
     * How many bytes, from its start, of each chunk of the member's .part are there. A .part
     * without a list is one an earlier build wrote from its start, as far as its length. A
     * list written for another chunk size is read across: the bytes it vouches for are the
     * same bytes, whatever grid they were counted on.
     */
    private static long[] chunksGot(Context c, String member, long size) {
        File part = part(c, member), list = chunks(c, member);
        long[] got = new long[(int) ((size + CHUNK - 1) / CHUNK)];
        if (!part.exists()) return got;
        long have = part.length();
        if (have > size) return got;  // not this member's
        if (!list.exists()) {
            for (int i = 0; i < got.length; i++) got[i] = Math.max(0, Math.min(chunkSize(size, i), have - i * CHUNK));
            return got;
        }
        String text;
        try {
            text = new String(readAll(list), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + list, e);
            return got;
        }
        return FirmwareChunks.parse(text, size, have, CHUNK);
    }

    private static long bytes(long[] got) {
        long n = 0;
        for (long g : got) n += g;
        return n;
    }

    static boolean downloaded(Context c) {
        for (String m : Device.current(c).members) if (!file(c, m).exists()) return false;
        return true;
    }

    /** How much is on the device: what the guide shows before a download starts again. */
    static long have(Context c) {
        long n = 0;
        for (String m : Device.current(c).members) {
            long size = sizeOf(c, m);
            n += file(c, m).exists() ? size : bytes(chunksGot(c, m, size));
        }
        return n;
    }

    static void delete(Context c) {
        for (String m : Device.current(c).members) deleteMember(c, m);
        status.phase = Phase.IDLE;
        status.done = 0;
        status.speed = 0;
        status.etaSeconds = -1;
        status.meteredPaused = false;
    }

    static boolean deleteMember(Context c, String member) {
        File list = chunks(c, member);
        File part = part(c, member);
        boolean deleted = true;
        for (File f : new File[] {part, new File(part.getPath() + ".inflated"), list, new File(list.getPath() + ".new"), file(c, member)}) {
            if (!f.delete() && f.exists()) {
                Log.w(TAG, "cannot delete " + f);
                deleted = false;
            }
        }
        return deleted;
    }

    private static long sizeOf(Context c, String member) {
        Device d = Device.current(c);
        for (int i = 0; i < d.members.length; i++) if (d.members[i].equals(member)) return d.sizes[i];
        throw new IllegalArgumentException(member);
    }

    /** Ends the download where it is (from any thread); run() returns with PAUSED. */
    void stop() {
        stopped = true;
        disconnectAll();
    }

    private void disconnectAll() {
        HttpURLConnection[] open;
        synchronized (connections) {
            open = connections.toArray(new HttpURLConnection[0]);
        }
        for (HttpURLConnection c : open) c.disconnect();
    }

    private static synchronized void addDone(long n) {
        status.done += n;
    }

    /** A fresh speed sample into the status: the guide's and notification's numbers. */
    private void sampleSpeed() {
        long now = System.nanoTime();
        speed.record(now, status.done, Math.max(0, totalBytes - status.done));
        status.speed = speed.speed();
        status.etaSeconds = speed.etaSeconds();
    }

    private static final class Stopped extends IOException { }

    /** A download that trying again would not mend. */
    private static final class Failed extends IOException {
        final boolean noSpace;

        Failed(String why, boolean noSpace) {
            super(why);
            this.noSpace = noSpace;
        }
    }

    /** An HTTP answer that trying again later might mend, with the server's own wait if it gave one. */
    private static final class HttpError extends IOException {
        final int code;
        final int retryAfterSeconds;  // 0 where the server gave none

        HttpError(int code, int retryAfterSeconds) {
            super("HTTP " + code + " from Apple's server");
            this.code = code;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    // ---- the connection turning metered ----

    /**
     * Whether the connection as it stands must not carry this download: mobile data
     * however the plan is marked, or a metered connection however Android reports it
     * (isActiveNetworkMetered, which follows the user's own marking — tethered Wi-Fi
     * marked metered included — and the NOT_METERED capability). No network at all is
     * not this: that is the waiting-and-retrying path, and the moment a metered one
     * takes its place this says so. Judged the same way the guide judges starting.
     */
    private boolean meteredNow() {
        if (context == null) return false;
        try {
            if (connectivity == null)
                connectivity = context.getSystemService(ConnectivityManager.class);
            if (connectivity == null) return false;
            Network network = connectivity.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null
                    : connectivity.getNetworkCapabilities(network);
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                return false;
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || connectivity.isActiveNetworkMetered()
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        } catch (RuntimeException e) {
            return false;  // the poll in the download loop asks again in a moment
        }
    }

    /**
     * Pauses the download where it is if the connection has turned metered or mobile,
     * with the reason in the status; resuming is the user's, back on unmetered Wi-Fi.
     * Returns whether it paused. Asked on every network change, before every request,
     * and while waiting to retry, so no new request starts on the wrong connection and
     * the ones under way are cut.
     */
    private boolean pauseIfMetered() {
        if (stopped || context == null || !networkNeeded || !meteredNow()) return false;
        status.meteredPaused = true;
        Log.w(TAG, "firmware download paused: the connection is metered or mobile data");
        stop();
        return true;
    }

    private void watchMetered() {
        if (context == null) return;
        try {
            if (connectivity == null)
                connectivity = context.getSystemService(ConnectivityManager.class);
            if (connectivity == null) return;
            meteredCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { pauseIfMetered(); }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    pauseIfMetered();
                }
                @Override public void onLost(Network network) { pauseIfMetered(); }
            };
            connectivity.registerDefaultNetworkCallback(meteredCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot watch the network for a metered turn; polling instead", e);
            meteredCallback = null;
        }
    }

    private void unwatchMetered() {
        if (connectivity != null && meteredCallback != null) {
            try {
                connectivity.unregisterNetworkCallback(meteredCallback);
            } catch (RuntimeException ignored) {
            }
        }
        meteredCallback = null;
    }

    // ---- running ----

    /**
     * Downloads what is missing; returns when it is all there, paused, or failed for
     * good. A failure that trying again might mend is retried after a wait that grows
     * to fifteen seconds (or the server's own Retry-After, where it gave one), but
     * only so many times without real progress: a download that cannot get anywhere
     * fails with its reason instead of waiting for ever, and can be resumed by hand.
     */
    void run() {
        status.error = null;
        status.noSpace = false;
        status.meteredPaused = false;
        status.speed = 0;
        status.etaSeconds = -1;
        status.retryIn = 0;
        status.activeConnections = 0;
        status.connectionLimit = rangeConnections;
        status.done = have(context);
        networkNeeded = status.done < totalBytes;
        speed.reset();
        sampleSpeed();
        watchMetered();
        try {
            if (pauseIfMetered()) {
                status.phase = Phase.PAUSED;
                return;
            }
            List<Member> plan = null;  // the archive's layout does not move between retries
            int failures = 0;
            int wait = 1;
            long progressMark = status.done;
            while (true) {
                status.phase = Phase.CONNECTING;
                status.done = have(context);  // less what a thrown-away member had of itself
                try {
                    dir(context).mkdirs();
                    if (plan == null) plan = plan();
                    fetchAll(plan);
                    status.phase = Phase.DONE;
                    status.speed = 0;
                    status.etaSeconds = 0;
                    status.activeConnections = 0;
                    return;
                } catch (Stopped e) {
                    status.phase = Phase.PAUSED;
                    status.speed = 0;
                    status.activeConnections = 0;
                    return;
                } catch (Failed e) {
                    Log.e(TAG, "firmware download failed", e);
                    status.error = e.getMessage();
                    status.noSpace = e.noSpace;
                    status.phase = Phase.FAILED;
                    status.speed = 0;
                    status.activeConnections = 0;
                    return;
                } catch (IOException e) {
                    if (stopped) {
                        status.phase = Phase.PAUSED;
                        status.speed = 0;
                        status.activeConnections = 0;
                        return;
                    }
                    if (isNoSpace(e)) {
                        status.error = e.getMessage();
                        status.noSpace = true;
                        status.phase = Phase.FAILED;
                        status.speed = 0;
                        status.activeConnections = 0;
                        return;
                    }
                    long haveNow = have(context);
                    status.done = haveNow;
                    if (haveNow - progressMark >= PROGRESS_RESET_BYTES) {
                        failures = 0;
                        wait = 1;
                        progressMark = haveNow;
                    }
                    if (++failures > MAX_RUN_FAILURES) {
                        Log.e(TAG, "firmware download failed after " + failures + " tries", e);
                        status.error = e.getMessage();
                        status.noSpace = false;
                        status.phase = Phase.FAILED;
                        status.speed = 0;
                        status.activeConnections = 0;
                        return;
                    }
                    int waitSeconds = wait;
                    if (e instanceof HttpError && ((HttpError) e).retryAfterSeconds > 0)
                        waitSeconds = Math.max(waitSeconds,
                                Math.min(((HttpError) e).retryAfterSeconds, 300));
                    Log.w(TAG, "firmware download: " + e + "; again in " + waitSeconds + " s");
                    status.phase = Phase.WAITING;
                    status.activeConnections = 0;
                    long until = System.nanoTime() + waitSeconds * 1_000_000_000L;
                    while (!stopped) {
                        long left = until - System.nanoTime();
                        if (left <= 0) break;
                        status.retryIn = (int) ((left + 999_999_999L) / 1_000_000_000L);
                        sampleSpeed();  // held: the wait does not move the time left
                        pauseIfMetered();
                        try {
                            Thread.sleep(Math.min(500, Math.max(1, left / 1_000_000L)));
                        } catch (InterruptedException x) {
                            stop();
                        }
                    }
                    status.retryIn = 0;
                    if (stopped) {
                        status.phase = Phase.PAUSED;
                        status.speed = 0;
                        return;
                    }
                    wait = Math.min(wait * 2, 15);
                }
            }
        } finally {
            unwatchMetered();
        }
    }

    private static boolean isNoSpace(IOException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("ENOSPC") || m.contains("No space left");
    }

    /**
     * Every member in the plan that is not already here, largest first, each checked
     * while the next downloads. A member whose check fails is fetched once more; a
     * second bad check is the failure, not another lap.
     */
    private void fetchAll(List<Member> plan) throws IOException {
        VerifyQueue verifies = new VerifyQueue();
        try {
            List<Member> mismatched = new ArrayList<>();
            for (Member m : plan) {
                if (file(context, m.name).exists()) continue;
                if (pauseIfMetered()) throw new Stopped();
                downloadMember(m);
                verifies.submit(m);
                verifies.collect(mismatched);
                IOException failure = verifies.failure();
                if (failure != null) throw failure;
            }
            networkNeeded = false;  // checking what is here needs no connection
            status.phase = Phase.VERIFYING;
            verifies.awaitAll();
            verifies.collect(mismatched);
            IOException failure = verifies.failure();
            if (failure != null) throw failure;
            if (stopped) throw new Stopped();
            for (Member m : mismatched) {
                networkNeeded = true;
                // Thrown away by its check; fetched and checked once more, here and now.
                if (pauseIfMetered()) throw new Stopped();
                downloadMember(m);
                if (verifyMember(m) == Verify.MISMATCH)
                    throw new Failed(m.name + ": wrong checksum", false);
            }
        } finally {
            verifies.close();
        }
    }

    /** One member, downloaded and checked, in one go. */
    void fetch(Member m) throws IOException {
        downloadMember(m);
        status.phase = Phase.VERIFYING;
        if (verifyMember(m) == Verify.MISMATCH)
            throw new IOException(m.name + ": wrong checksum");
    }

    // ---- the archive ----

    private static final long NO_CRC = -1;

    static final class Member {
        String name;
        int method;       // 0 stored, 8 deflated
        long crc, size, compressedSize, header;  // crc: or NO_CRC; header: the local header's offset
        long data;        // the data's offset, from the local header
    }

    /** The members to fetch, where they are in the archive, from its end (the central directory). */
    private List<Member> plan() throws IOException {
        return plan(null);
    }

    private List<Member> plan(String onlyMember) throws IOException {
        etag = null;
        if (device.ota()) {
            // An encrypted Apple Archive, fetched whole. fwprep checks all of it as it reads it.
            if (!"AEA1".equals(new String(get(0, 4), StandardCharsets.US_ASCII)))
                throw new Failed("not an encrypted Apple Archive", false);
            Member m = new Member();
            m.name = device.members[0];
            m.size = m.compressedSize = device.ipswSize;
            m.crc = NO_CRC;
            return Collections.singletonList(m);
        }
        long tailFrom = FirmwareRange.tailStart(device.ipswSize, 65536);
        byte[] tail = get(tailFrom, (int) (device.ipswSize - tailFrom));  // also takes the archive's strong ETag, if any
        ByteBuffer b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = FirmwareRange.findEocd(b);
        if (eocd < 0) throw new Failed("not a zip archive", false);
        long cdSize = b.getInt(eocd + 12) & 0xffffffffL, cdOffset = b.getInt(eocd + 16) & 0xffffffffL;
        if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL) {
            // ZIP64: its locator just before the end record gives its own end record.
            int loc = eocd - 20;
            if (loc < 0 || b.getInt(loc) != 0x07064b50) throw new Failed("no ZIP64 end record", false);
            long z = b.getLong(loc + 8);
            byte[] rec = get(z, 56);
            ByteBuffer r = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
            if (r.getInt(0) != 0x06064b50) throw new Failed("bad ZIP64 end record", false);
            cdSize = r.getLong(40);
            cdOffset = r.getLong(48);
        }
        if (cdSize <= 0 || cdSize > (16 << 20)) throw new Failed("central directory of " + cdSize + " bytes", false);
        if (cdOffset < 0 || cdOffset > device.ipswSize || cdSize > device.ipswSize - cdOffset)
            throw new Failed("central directory outside archive", false);
        ByteBuffer cd = ByteBuffer.wrap(get(cdOffset, (int) cdSize)).order(ByteOrder.LITTLE_ENDIAN);
        Set<String> wanted = new HashSet<>();
        if (onlyMember == null) {
            Collections.addAll(wanted, device.members);
        } else {
            wanted.add(onlyMember);
        }
        List<FirmwareRange.ZipEntryInfo> entries;
        try {
            entries = FirmwareRange.parseCentralDirectory(cd, device.ipswSize, wanted);
        } catch (IOException e) {
            throw new Failed(e.getMessage(), false);
        }
        List<Member> plan = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (FirmwareRange.ZipEntryInfo entry : entries) {
            for (int i = 0; i < device.members.length; i++) {
                if (device.members[i].equals(entry.name) && (onlyMember == null || onlyMember.equals(entry.name))) {
                    if (!seen.add(entry.name))
                        throw new Failed("duplicate member " + entry.name, false);
                    if (entry.compressedSize != device.sizes[i] || (entry.method != 0 && entry.method != 8))
                        throw new Failed(entry.name + " is not as expected", false);
                    Member m = new Member();
                    m.name = entry.name;
                    m.method = entry.method;
                    m.crc = entry.crc;
                    m.compressedSize = entry.compressedSize;
                    m.size = entry.size;
                    m.header = entry.header;
                    plan.add(m);
                }
            }
        }
        int expected = onlyMember == null ? device.members.length : 1;
        if (plan.size() != expected) throw new Failed("the archive lacks members iFlip needs", false);
        // The largest first: its check then runs under the next member's download, and
        // the small members' checks are over in moments at the end. The archive itself
        // has already been read and judged above, so nothing is learned later by
        // fetching a small member first.
        java.util.Collections.sort(plan, (x, y) -> Long.compare(y.compressedSize, x.compressedSize));
        for (Member m : plan) {
            ByteBuffer h = ByteBuffer.wrap(get(m.header, 30)).order(ByteOrder.LITTLE_ENDIAN);
            try {
                m.data = FirmwareRange.memberDataOffset(h, m.header, m.compressedSize, device.ipswSize);
            } catch (IOException e) {
                throw new Failed(e.getMessage() + ": " + m.name, false);
            }
        }
        return plan;
    }

    static FirmwareDownload forMember(Device device, int connectTimeoutMs, int readTimeoutMs, long deadlineNanos) {
        return new FirmwareDownload(device, connectTimeoutMs, readTimeoutMs, deadlineNanos);
    }

    boolean isStopped() {
        return stopped;
    }

    boolean isTimedOut() {
        return timedOut;
    }

    /**
     * Fetches and CRC-verifies one IPSW member into {@code dest} without touching
     * {@link #status} or {@code files/firmware/}. Compressed bytes are saved to
     * {@code dest + ".part"} so slow or interrupted transfers resume across attempts via HTTP
     * Range instead of restarting from byte 0. When {@code deadlineNanos != 0}, a watchdog
     * cancels active connections at expiry so blocking connects, metadata reads, and payload
     * reads are all bounded by the overall deadline.
     */
    void fetchMemberResumable(String memberName, File dest) throws IOException {
        final Object watchLock = new Object();
        final boolean[] watchDone = {false};
        Thread watchdog = null;
        if (deadlineNanos != 0) {
            watchdog = new Thread(() -> {
                boolean expired = false;
                synchronized (watchLock) {
                    while (!watchDone[0]) {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0) {
                            expired = true;
                            break;
                        }
                        long ms = remainingNanos / 1_000_000L;
                        int ns = (int) (remainingNanos % 1_000_000L);
                        try {
                            watchLock.wait(ms, ns);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
                if (expired) {
                    timedOut = true;
                    stop();
                }
            }, "idroid-member-deadline");
            watchdog.setDaemon(true);
            watchdog.start();
        }
        File part = new File(dest.getPath() + ".part");
        File inflated = new File(dest.getPath() + ".inflated");
        try {
            checkDeadline();
            if (stopped) throw new Stopped();
            Member m = plan(memberName).get(0);
            if (m.method == 8 && m.size > (256L << 20))
                throw new Failed("deflated member of " + m.size + " bytes", false);
            long have = part.isFile() ? part.length() : 0;
            if (have > m.compressedSize) {
                part.delete();
                have = 0;
            }
            if (have < m.compressedSize) {
                HttpURLConnection c = open(m.data + have, m.data + m.compressedSize - 1);
                boolean whole = false;
                try {
                    if (stopped) throw new Stopped();
                    checkDeadline();
                    try (InputStream raw = c.getInputStream();
                         FileOutputStream out = new FileOutputStream(part, have > 0)) {
                        byte[] buf = new byte[256 << 10];
                        while (have < m.compressedSize) {
                            if (stopped) throw new Stopped();
                            checkDeadline();
                            int want = (int) Math.min(buf.length, m.compressedSize - have);
                            int n = raw.read(buf, 0, want);
                            if (n < 0) break;
                            if (stopped) throw new Stopped();
                            if (n > 0) {
                                out.write(buf, 0, n);
                                have += n;
                            }
                            checkDeadline();
                        }
                        whole = have == m.compressedSize;
                    }
                } finally {
                    connections.remove(c);
                    if (!whole) c.disconnect();  // a whole range read leaves the connection reusable
                }
                if (have != m.compressedSize)
                    throw new IOException(m.name + ": connection ended early (" + have + "/" + m.compressedSize + ")");
            }
            if (m.method == 8) {
                inflated.delete();
                long crc;
                try {
                    crc = inflateToFile(part, inflated, m.size);
                } catch (Failed e) {
                    part.delete();
                    throw e;
                }
                if (crc != m.crc) {
                    part.delete();
                    throw new Failed(m.name + ": wrong checksum", false);
                }
                if (dest.exists()) dest.delete();
                if (!inflated.renameTo(dest)) throw new IOException("cannot rename " + inflated);
                part.delete();
            } else {
                long crc = crc(part, m.compressedSize);
                if (crc != m.crc) {
                    part.delete();
                    throw new Failed(m.name + ": wrong checksum", false);
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) throw new IOException("cannot rename " + part);
            }
        } catch (IOException | RuntimeException e) {
            inflated.delete();
            if (timedOut) throw new IOException("firmware download timed out", e);
            throw e;
        } finally {
            synchronized (watchLock) {
                watchDone[0] = true;
                watchLock.notifyAll();
            }
            if (watchdog != null) {
                try { watchdog.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    // ---- a member: downloading it, then checking it ----

    /** The member's compressed bytes into its .part, resuming from its chunk list. */
    private void downloadMember(Member m) throws IOException {
        if (m.method == 8 && m.size > (256L << 20))
            throw new Failed("deflated member of " + m.size + " bytes", false);
        File part = part(context, m.name), list = chunks(context, m.name);
        long size = m.compressedSize;
        long[] got = chunksGot(context, m.name, size);
        long have = bytes(got);
        if (have == 0) {  // nothing of it, or not this member's
            part.delete();
            list.delete();
        }
        long free = Setup.freeStorage(context);
        if (!new File(Kernel.home(context), "setup-ignore-space").exists() && free < size - have + (256L << 20))
            throw new Failed("not enough free storage", true);
        if (have >= size) return;
        List<Integer> todo = new ArrayList<>();
        for (int i = 0; i < got.length; i++) if (got[i] < chunkSize(size, i)) todo.add(i);
        status.phase = Phase.DOWNLOADING;
        if (!list.exists() || part.length() < size || declaredChunkSize(list) != CHUNK) {
            // Also replace a stale list before extending a short file: otherwise
            // a second interruption would count the new zero-filled tail as data.
            // A list of another chunk size is rewritten on this grid from what it
            // vouched for, before any line of this grid is appended to it. Written
            // aside and renamed, so a list is there whole or not at all.
            StringBuilder b = new StringBuilder("#chunk ").append(CHUNK).append('\n');
            for (int i = 0; i < got.length; i++)
                if (got[i] == chunkSize(size, i)) b.append(i).append('\n');
                else if (got[i] > 0) b.append(i).append('+').append(got[i]).append('\n');
            File next = new File(list.getPath() + ".new");
            try (FileOutputStream o = new FileOutputStream(next)) {
                o.write(b.toString().getBytes(StandardCharsets.US_ASCII));
                o.getFD().sync();
            }
            if (!next.renameTo(list)) throw new IOException("cannot rename " + next);
        }
        try (RandomAccessFile file = new RandomAccessFile(part, "rw");
             FileOutputStream log = FirmwareChunkLog.append(list)) {
            if (file.length() != size) file.setLength(size);
            download(m, file.getChannel(), log, todo, got);
        }
    }

    private enum Verify { OK, MISMATCH }

    /**
     * The member whole in its .part, checked and renamed into place. A member that
     * does not check out is thrown away and reported MISMATCH, to be fetched once
     * more; the second bad check of the same member is a failure. An I/O failure
     * writing the inflated member keeps the .part: checking it again may work.
     */
    private Verify verifyMember(Member m) throws IOException {
        File part = part(context, m.name), whole = file(context, m.name), list = chunks(context, m.name);
        if (stopped) throw new Stopped();
        if (m.method == 8) {
            File inflated = new File(part.getPath() + ".inflated");
            try {
                if (inflateToFile(part, inflated, m.size) != m.crc)
                    return mismatch(m, part, list, inflated);
            } catch (Failed corrupt) {
                return mismatch(m, part, list, inflated);
            } catch (IOException e) {
                inflated.delete();
                throw e;
            }
            if (!inflated.renameTo(whole)) {
                inflated.delete();
                throw new Failed("cannot rename " + inflated, false);
            }
            part.delete();
            list.delete();
            Log.i(TAG, "firmware: " + m.name + " downloaded");
            return Verify.OK;
        }
        if (m.crc != NO_CRC && crc(part, m.compressedSize) != m.crc)
            return mismatch(m, part, list, null);
        if (stopped) throw new Stopped();
        if (!part.renameTo(whole)) throw new Failed("cannot rename " + part, false);
        list.delete();
        Log.i(TAG, "firmware: " + m.name + " downloaded");
        return Verify.OK;
    }

    private Verify mismatch(Member m, File part, File list, File inflated) throws Failed {
        // The list marks the compressed bytes complete. Retrying with it would just
        // check the same bad bytes again, so they go, and the count they added to
        // the progress goes with them.
        if (inflated != null) inflated.delete();
        part.delete();
        list.delete();
        addDone(-m.compressedSize);
        int failures = crcFailures.merge(m.name, 1, Integer::sum);
        Log.w(TAG, "firmware: " + m.name + " did not check out (" + failures + ")");
        if (failures >= 2) throw new Failed(m.name + ": wrong checksum", false);
        return Verify.MISMATCH;
    }

    /** Members checked one at a time on their own thread, under the next download. */
    private final class VerifyQueue {
        private final ArrayDeque<Member> queue = new ArrayDeque<>();
        private final List<Member> mismatched = new ArrayList<>();
        private IOException failure;
        private boolean closed;
        private final Thread thread = new Thread(this::work, "iFlip-firmware-verify");

        VerifyQueue() {
            thread.start();
        }

        synchronized void submit(Member m) {
            queue.add(m);
            notifyAll();
        }

        /** Takes the members that did not check out so far into {@code into}. */
        synchronized void collect(List<Member> into) {
            into.addAll(mismatched);
            mismatched.clear();
        }

        synchronized IOException failure() {
            return failure;
        }

        private void work() {
            for (;;) {
                Member m;
                synchronized (this) {
                    while (queue.isEmpty() && !closed) {
                        try {
                            wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (queue.isEmpty()) return;
                    m = queue.poll();
                    checking = true;
                }
                try {
                    if (verifyMember(m) == Verify.MISMATCH) {
                        synchronized (this) {
                            mismatched.add(m);
                            notifyAll();
                        }
                    }
                } catch (IOException e) {
                    synchronized (this) {
                        if (failure == null && !(e instanceof Stopped)) failure = e;
                        notifyAll();
                    }
                }
                synchronized (this) {
                    checking = false;
                    notifyAll();
                }
            }
        }

        /** Waits until every submitted member is checked, sampling the speed meanwhile. */
        void awaitAll() {
            for (;;) {
                if (idle()) return;
                sampleSpeed();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    stop();
                    return;
                }
            }
        }

        private boolean checking;

        private synchronized boolean idle() {
            return queue.isEmpty() && !checking;
        }

        void close() {
            synchronized (this) {
                closed = true;
                notifyAll();
            }
            boolean interrupted = false;
            for (;;) {
                try {
                    thread.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;  // the check must not outlive the run
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // ---- the segments ----

    /** A piece of a chunk still to fetch: bytes [start, end) of the member. */
    private static final class Segment {
        final int chunk;
        final long start;
        volatile long at;    // the next byte to write; under this segment's lock while writing
        volatile long end;   // shrinks when a worker steals the tail
        volatile HttpURLConnection connection;
        volatile long lastByteAt;
        volatile long windowAt;
        volatile long windowBytes;
        volatile boolean stalled;  // cut by the watchdog, not by the network
        volatile long startedAt;   // when its fetch began; only a segment that has
                                   // been running a while has its tail stolen, so a
                                   // fast segment is not cut for nothing
        long readyAt;              // not before this nanoTime (a wait after a failure)

        Segment(int chunk, long start, long end) {
            this.chunk = chunk;
            this.start = start;
            this.at = start;
            this.end = end;
        }
    }

    /** What of one chunk is on the storage, as merged intervals; its prefix is the list's word. */
    private static final class ChunkState {
        final long start;   // the chunk's first byte in the member
        final long size;
        final TreeMap<Long, Long> intervals = new TreeMap<>();  // start -> end, merged
        long prefix;        // bytes from the chunk's start that are there

        ChunkState(long start, long size, long got) {
            this.start = start;
            this.size = size;
            this.prefix = got;
            if (got > 0) intervals.put(start, start + got);
        }

        synchronized long prefix() {
            return prefix;
        }

        /** Records bytes [from, to) as there; returns how far the prefix grew. */
        synchronized long add(long from, long to) {
            if (to <= from) return 0;
            long a = from, b = to;
            Map.Entry<Long, Long> before = intervals.floorEntry(from);
            if (before != null && before.getValue() >= from) {
                a = before.getKey();
                b = Math.max(b, before.getValue());
            }
            for (Map.Entry<Long, Long> e = intervals.ceilingEntry(a);
                 e != null && e.getKey() <= b; e = intervals.ceilingEntry(a)) {
                b = Math.max(b, e.getValue());
                intervals.remove(e.getKey());
            }
            intervals.put(a, b);
            if (a <= start + prefix && b > start + prefix) {
                long grown = Math.min(size, b - start) - prefix;
                prefix += grown;
                return grown;
            }
            return 0;
        }

        synchronized boolean complete() {
            return prefix >= size;
        }
    }

    /** Progress lines waiting to be forced to storage, in a batch. */
    private static final class ChunkLog {
        private final FileChannel out;
        private final FileOutputStream log;
        private final StringBuilder pending = new StringBuilder();
        private long pendingBytes;
        private long pendingSince;

        ChunkLog(FileChannel out, FileOutputStream log) {
            this.out = out;
            this.log = log;
        }

        synchronized void record(String line, long bytes) {
            if (pending.length() == 0) pendingSince = System.nanoTime();
            pending.append(line);
            pendingBytes += bytes;
        }

        synchronized boolean due() {
            return pending.length() > 0 && (pendingBytes >= LOG_FLUSH_BYTES
                    || System.nanoTime() - pendingSince >= LOG_FLUSH_NS);
        }

        /**
         * The data first, then the lines that vouch for it: a line that survives a
         * power cut must never claim bytes that did not. Between flushes a sudden
         * end loses at most the batch, which is fetched again; a pause or a failure
         * flushes on the way out, so nothing is lost there.
         */
        synchronized void flush() throws IOException {
            if (pending.length() == 0) return;
            out.force(false);
            log.write(pending.toString().getBytes(StandardCharsets.US_ASCII));
            log.getFD().sync();
            pending.setLength(0);
            pendingBytes = 0;
        }
    }

    /**
     * The chunks `todo` of the member, fetched in segments by up to the chosen number
     * of workers. A worker with nothing queued steals the tail of the largest segment
     * still running; a segment that breaks is queued again after a wait; a connection
     * that stalls is cut by the watchdog here and only its segment resumed. The number
     * of requests at once backs off below the chosen ceiling when the server or the
     * network pushes back and climbs back as segments land. Returns when all are
     * there, or throws what ended it.
     */
    private void download(Member m, FileChannel out, FileOutputStream logStream,
                          List<Integer> todo, long[] got) throws IOException {
        ChunkState[] chunks = new ChunkState[got.length];
        for (int i = 0; i < got.length; i++)
            chunks[i] = new ChunkState(i * CHUNK, chunkSize(m.compressedSize, i), got[i]);
        ChunkLog log = new ChunkLog(out, logStream);
        ArrayDeque<Segment> queue = new ArrayDeque<>();
        for (int i : todo)
            queue.add(new Segment(i, i * CHUNK + got[i], i * CHUNK + chunks[i].size));
        Set<Segment> active = new HashSet<>();
        AtomicReference<IOException> failure = new AtomicReference<>();
        int[] chunkFailures = new int[got.length];
        int[] chunkStalls = new int[got.length];
        // The ceiling in force, and the recent record it adapts on. Guarded by `queue`.
        int[] limit = {rangeConnections};
        long[] notBefore = {0};  // a server-wide wait (Retry-After), for every worker
        int[] successes = {0};
        int[] consecutiveFailures = {0};

        Runnable workerBody = () -> {
            byte[] buf = new byte[256 << 10];
            for (;;) {
                Segment seg = acquire(queue, active, limit, notBefore, failure);
                if (seg == null) return;
                try {
                    fetchSegment(m, seg, chunks[seg.chunk], out, log, buf, failure);
                    synchronized (queue) {
                        active.remove(seg);
                        consecutiveFailures[0] = 0;
                        if (++successes[0] >= Math.max(4, limit[0]) && limit[0] < rangeConnections) {
                            limit[0]++;
                            successes[0] = 0;
                            Log.i(TAG, "firmware download: back up to " + limit[0] + " connections");
                        }
                        queue.notifyAll();
                    }
                } catch (Stopped e) {
                    synchronized (queue) {
                        active.remove(seg);
                        queue.notifyAll();
                    }
                    return;
                } catch (Failed e) {
                    synchronized (queue) {
                        active.remove(seg);
                        queue.notifyAll();
                    }
                    setFailure(failure, queue, e);
                    return;
                } catch (IOException e) {
                    synchronized (queue) {
                        active.remove(seg);
                        queue.notifyAll();
                    }
                    if (stopped || failure.get() != null) return;
                    if (isNoSpace(e)) {
                        setFailure(failure, queue, new Failed(e.getMessage(), true));
                        return;
                    }
                    boolean stalled = seg.stalled;
                    int failures = stalled ? ++chunkStalls[seg.chunk] : ++chunkFailures[seg.chunk];
                    long waitMs;
                    synchronized (queue) {
                        consecutiveFailures[0]++;
                        successes[0] = 0;
                        if (e instanceof HttpError && (((HttpError) e).code == 429
                                || ((HttpError) e).code == 503)) {
                            // The server is pushing back: fewer requests, and its wait.
                            limit[0] = Math.max(1, limit[0] / 2);
                            waitMs = Math.max(1000,
                                    Math.min(((HttpError) e).retryAfterSeconds, 300) * 1000L);
                            synchronized (queue) {
                                notBefore[0] = Math.max(notBefore[0],
                                        System.nanoTime() + waitMs * 1_000_000L);
                            }
                            Log.w(TAG, "firmware download: " + e + "; down to " + limit[0]
                                    + " connections, waiting " + waitMs / 1000 + " s");
                        } else {
                            if (stalled && consecutiveFailures[0] >= 2 && limit[0] > 1) {
                                limit[0]--;
                                consecutiveFailures[0] = 0;
                                Log.w(TAG, "firmware download: connections stalling; down to "
                                        + limit[0]);
                            } else if (consecutiveFailures[0] >= 3 && limit[0] > 1) {
                                limit[0] = Math.max(1, limit[0] / 2);
                                consecutiveFailures[0] = 0;
                                Log.w(TAG, "firmware download: connections breaking; down to "
                                        + limit[0]);
                            }
                            waitMs = Math.min(8000, 500L << Math.min(4, failures - 1));
                        }
                    }
                    if (failures > MAX_CHUNK_FAILURES) {
                        setFailure(failure, queue, e);
                        return;
                    }
                    Log.w(TAG, "firmware segment of chunk " + seg.chunk + " of " + m.name
                            + ": " + e + "; again in " + waitMs + " ms");
                    if (seg.at < seg.end) {
                        Segment again = new Segment(seg.chunk, seg.at, seg.end);
                        again.readyAt = System.nanoTime() + waitMs * 1_000_000L;
                        synchronized (queue) {
                            queue.add(again);
                            queue.notifyAll();
                        }
                    }
                }
            }
        };

        int workers = rangeConnections;  // idle ones steal tails, even of a lone chunk
        Thread[] threads = new Thread[workers];
        for (int w = 0; w < workers; w++) {
            threads[w] = new Thread(workerBody, "iFlip-firmware-" + w);
            threads[w].start();
        }
        // The watchdog and the status, while the workers go.
        long lastProgressAt = System.nanoTime();
        long lastDone = status.done;
        try {
            for (;;) {
                boolean alive = false;
                for (Thread t : threads) if (t.isAlive()) alive = true;
                if (!alive) break;
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    stop();
                }
                long now = System.nanoTime();
                if (status.done != lastDone) {
                    lastDone = status.done;
                    lastProgressAt = now;
                }
                sampleSpeed();
                synchronized (queue) {
                    status.activeConnections = active.size();
                    status.connectionLimit = limit[0];
                    long ready = Long.MAX_VALUE;
                    if (active.isEmpty()) {
                        ready = notBefore[0];
                        for (Segment s : queue) ready = Math.min(ready, s.readyAt);
                    }
                    status.retryIn = ready == Long.MAX_VALUE || ready <= now ? 0
                            : (int) ((ready - now + 999_999_999L) / 1_000_000_000L);
                }
                if (!stopped && failure.get() == null) {
                    status.phase = now - lastProgressAt < 3_000_000_000L
                            ? Phase.DOWNLOADING : Phase.RECONNECTING;
                    pauseIfMetered();
                    watchStalls(queue, active, now);
                    if (log.due()) {
                        try {
                            log.flush();
                        } catch (IOException e) {
                            setFailure(failure, queue,
                                    isNoSpace(e) ? new Failed(e.getMessage(), true) : e);
                        }
                    }
                }
            }
        } finally {
            for (Thread t : threads) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    stop();
                }
            }
            status.activeConnections = 0;
            // Whatever progress is recorded goes to storage on the way out, paused
            // or failed alike, so resuming never refetches it.
            try {
                log.flush();
            } catch (IOException e) {
                if (failure.get() == null && !stopped) failure.set(e);
            }
        }
        if (stopped) throw new Stopped();
        IOException e = failure.get();
        if (e != null) throw e;
        for (int i : todo)
            if (!chunks[i].complete())
                throw new IOException(m.name + ": chunk " + i + " incomplete");
    }

    private void setFailure(AtomicReference<IOException> failure, ArrayDeque<Segment> queue,
                            IOException e) {
        if (failure.compareAndSet(null, e)) {
            disconnectAll();
            synchronized (queue) {
                queue.notifyAll();
            }
        }
    }

    /**
     * The next segment for a worker: the first queued one that is ready, within the
     * ceiling in force; failing that, the stolen tail of the largest segment still
     * running; failing that, a wait. Null when all is done, stopped, or failed.
     */
    private Segment acquire(ArrayDeque<Segment> queue, Set<Segment> active, int[] limit,
                            long[] notBefore, AtomicReference<IOException> failure) {
        synchronized (queue) {
            for (;;) {
                if (stopped || failure.get() != null) return null;
                long now = System.nanoTime();
                if (active.size() < limit[0] && now >= notBefore[0]) {
                    Segment ready = null;
                    for (Segment s : queue) {
                        if (s.readyAt <= now) {
                            ready = s;
                            break;
                        }
                    }
                    if (ready != null) {
                        queue.remove(ready);
                        active.add(ready);
                        return ready;
                    }
                    Segment stolen = steal(active);
                    if (stolen != null) {
                        active.add(stolen);
                        return stolen;
                    }
                }
                if (queue.isEmpty() && active.isEmpty()) return null;
                try {
                    queue.wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /** The tail half of the largest segment still running, or null where none is big enough. */
    private Segment steal(Set<Segment> active) {
        Segment largest = null;
        long most = MIN_STEAL;
        long now = System.nanoTime();
        for (Segment s : active) {
            if (now - s.startedAt < 2_500_000_000L) continue;
            long remaining = s.end - s.at;
            if (remaining > most) {
                most = remaining;
                largest = s;
            }
        }
        if (largest == null) return null;
        synchronized (largest) {
            long remaining = largest.end - largest.at;
            if (remaining <= MIN_STEAL) return null;
            long mid = largest.at + remaining / 2;
            Segment tail = new Segment(largest.chunk, mid, largest.end);
            largest.end = mid;
            return tail;
        }
    }

    /**
     * Cuts connections that have stopped bringing bytes, or only trickle, so their
     * segments resume on fresh ones instead of holding the member up. The others are
     * left alone.
     */
    private void watchStalls(ArrayDeque<Segment> queue, Set<Segment> active, long now) {
        List<Segment> snapshot;
        synchronized (queue) {
            snapshot = new ArrayList<>(active);
        }
        for (Segment seg : snapshot) {
            HttpURLConnection c = seg.connection;
            if (c == null || seg.at >= seg.end) continue;
            boolean cut = false;
            if (now - seg.lastByteAt >= STALL_NS) {
                cut = true;
            } else if (now - seg.windowAt >= 10_000_000_000L) {
                long rate = seg.windowBytes * 1_000_000_000L / (now - seg.windowAt);
                if (rate < TRICKLE_BYTES_PER_SECOND && seg.end - seg.at > (256L << 10)) {
                    cut = true;
                } else {
                    seg.windowAt = now;
                    seg.windowBytes = 0;
                }
            }
            if (cut) {
                Log.w(TAG, "firmware download: a connection stalled at chunk " + seg.chunk
                        + "; cutting it and resuming its segment afresh");
                seg.stalled = true;
                c.disconnect();
            }
        }
    }

    /**
     * One segment, written where it goes in `out`, its bytes recorded in the chunk's
     * state (and the list, where they extend the chunk's prefix). Throws what ended
     * it short; the caller queues the remainder again.
     */
    private void fetchSegment(Member m, Segment seg, ChunkState chunk, FileChannel out,
                              ChunkLog log, byte[] buf,
                              AtomicReference<IOException> failure) throws IOException {
        long start = seg.start;
        if (seg.at >= seg.end) return;
        if (stopped) throw new Stopped();
        if (failure.get() != null) return;
        seg.stalled = false;
        seg.startedAt = System.nanoTime();
        seg.lastByteAt = seg.startedAt;
        seg.windowAt = seg.lastByteAt;
        seg.windowBytes = 0;
        HttpURLConnection c = open(m.data + seg.at, m.data + seg.end - 1);
        seg.connection = c;
        seg.lastByteAt = System.nanoTime();
        boolean whole = false;
        long uncounted = 0;
        try (InputStream in = c.getInputStream()) {
            for (;;) {
                long end = seg.end;
                if (seg.at >= end) {
                    whole = seg.at == end;
                    break;
                }
                int want = (int) Math.min(buf.length, end - seg.at);
                int n = in.read(buf, 0, want);
                if (n < 0) break;
                if (n == 0) continue;
                if (stopped) throw new Stopped();
                if (failure.get() != null) return;
                // The end may have been stolen while the read was out: write only
                // what is still this segment's, and let the connection go rather
                // than leave its unread tail to spoil reuse.
                int write;
                synchronized (seg) {
                    write = (int) Math.min(n, Math.max(0, seg.end - seg.at));
                    if (write > 0) {
                        ByteBuffer b = ByteBuffer.wrap(buf, 0, write);
                        long at = seg.at;
                        while (b.hasRemaining()) at += out.write(b, at);
                        seg.at = at;
                    }
                }
                if (write < n) break;
                seg.lastByteAt = System.nanoTime();
                seg.windowBytes += write;
                uncounted += write;
                if (uncounted >= (256L << 10)) {
                    addDone(uncounted);
                    uncounted = 0;
                }
            }
        } finally {
            addDone(uncounted);
            connections.remove(c);
            seg.connection = null;
            if (!whole) c.disconnect();  // a whole range read leaves the connection reusable
            long grown = chunk.add(start, seg.at);
            if (grown > 0) {
                long prefix = chunk.prefix();
                log.record(prefix >= chunk.size ? seg.chunk + "\n"
                        : seg.chunk + "+" + prefix + "\n", grown);
            }
        }
        if (stopped) throw new Stopped();
        if (failure.get() != null) return;
        if (seg.at < seg.end)
            throw new IOException(seg.stalled ? "the connection stalled"
                    : "the connection ended early");
    }

    // ---- checking ----

    /**
     * The CRC of a member's .part, read in parallel pieces for a big member and
     * combined (FirmwareCrc), so checking gigabytes does not leave the network and
     * the other cores idle.
     */
    private long crc(File f, long size) throws IOException {
        int pieces = size < (16L << 20) ? 1
                : Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        if (pieces == 1) return crcPiece(f, 0, size);
        long[] crcs = new long[pieces];
        long[] lengths = new long[pieces];
        AtomicReference<IOException> failure = new AtomicReference<>();
        Thread[] threads = new Thread[pieces];
        for (int p = 0; p < pieces; p++) {
            long from = size * p / pieces;
            long to = size * (p + 1) / pieces;
            lengths[p] = to - from;
            int piece = p;
            threads[p] = new Thread(() -> {
                try {
                    crcs[piece] = crcPiece(f, from, to - from);
                } catch (IOException e) {
                    failure.compareAndSet(null, e);
                }
            }, "iFlip-firmware-crc-" + p);
            threads[p].start();
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop();
            }
        }
        if (stopped) throw new Stopped();
        IOException e = failure.get();
        if (e != null) throw e;
        long crc = 0;
        for (int p = 0; p < pieces; p++) crc = FirmwareCrc.combine(crc, crcs[p], lengths[p]);
        return crc;
    }

    private long crcPiece(File f, long from, long length) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[1 << 20];
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.seek(from);
            long left = length;
            while (left > 0) {
                if (stopped) throw new Stopped();
                checkDeadline();
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new EOFException(f + " ended early");
                crc.update(buf, 0, n);
                left -= n;
            }
        }
        return crc.getValue();
    }

    private void checkDeadline() throws IOException {
        if (deadlineNanos != 0 && deadlineNanos - System.nanoTime() <= 0)
            throw new IOException("firmware download timed out");
    }

    private long inflateToFile(File src, File dst, long size) throws IOException {
        CRC32 crc = new CRC32();
        Inflater inf = new Inflater(true);
        long total = 0;
        byte[] buf = new byte[256 << 10];
        try (InputStream in = new InflaterInputStream(new FileInputStream(src), inf, 256 << 10);
             OutputStream out = new FileOutputStream(dst)) {
            for (int n; (n = in.read(buf)) > 0; ) {
                if (stopped) throw new Stopped();
                checkDeadline();
                total += n;
                if (total > size) throw new Failed("deflated member larger than expected", false);
                crc.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        } catch (ZipException | EOFException e) {
            throw new Failed("bad deflated member", false);
        } finally {
            inf.end();
        }
        if (total != size) throw new Failed("short deflated member", false);
        return crc.getValue();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    // ---- HTTP ----

    /** Bytes `from`..`from + count - 1` of the archive. */
    private byte[] get(long from, int count) throws IOException {
        if (from < 0 || count <= 0 || from > device.ipswSize - count)
            throw new Failed("bad archive range", false);
        HttpURLConnection c = open(from, from + count - 1);
        boolean whole = false;
        try (InputStream in = c.getInputStream()) {
            byte[] data = FirmwareRange.metadata(in, count, deadlineNanos);
            whole = true;
            return data;
        } finally {
            connections.remove(c);
            if (!whole) c.disconnect();  // a whole range read leaves the connection reusable
        }
    }

    /**
     * A bounded range of the archive, `from` to `to` inclusive. Answers that trying
     * again would not mend (the archive gone or changed, a refusal) are failures;
     * answers that might mend (rate limiting, a server error) are HttpErrors carrying
     * the server's own wait where it gave one.
     */
    private HttpURLConnection open(long from, long to) throws IOException {
        if (stopped) throw new Stopped();
        if (pauseIfMetered()) throw new Stopped();
        if (from < 0 || to < from || to >= device.ipswSize)
            throw new Failed("bad archive range", false);
        long now = System.nanoTime();
        int connect = FirmwareRange.remainingTimeoutMs(connectTimeoutMs, deadlineNanos, now);
        int read = FirmwareRange.remainingTimeoutMs(readTimeoutMs, deadlineNanos, now);
        String rangeHeader = FirmwareRange.requestHeader(from, to);
        HttpURLConnection c = (HttpURLConnection) new URL(device.ipswUrl).openConnection();
        connections.add(c);
        if (stopped) {  // stop() ran before the connection was in the set
            connections.remove(c);
            c.disconnect();
            throw new Stopped();
        }
        c.setConnectTimeout(connect);
        c.setReadTimeout(read);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("Range", rangeHeader);
        if (etag != null) c.setRequestProperty("If-Range", etag);
        int code = -1;
        try {
            code = c.getResponseCode();
            if (code == 206) {
                Map<String, List<String>> headers = c.getHeaderFields();
                if (!FirmwareRange.sameArchive(FirmwareRange.singleContentRange(headers),
                        device.ipswSize, from, to))
                    throw new Failed("the firmware on Apple's server is not the expected one", false);
                if (etag == null) etag = FirmwareRange.strongETag(headers);
                return c;
            }
            int retryAfter = retryAfterSeconds(c.getHeaderField("Retry-After"));
            if (code == 200) throw new Failed("the firmware on Apple's server has changed", false);
            if (code == 404 || code == 410) throw new Failed("the firmware is no longer on Apple's server (" + code + ")", false);
            if (code == 416 && !FirmwareRange.unsatisfiedSameArchive(
                    FirmwareRange.singleContentRange(c.getHeaderFields()), device.ipswSize))
                throw new Failed("the firmware on Apple's server is not the expected one", false);
            if (code == 501)
                throw new Failed("HTTP 501: the server does not support this request. Try another network or a local IPSW.", false);
            if (code == 408 || code == 425 || code == 429 || code >= 500)
                throw new HttpError(code, retryAfter);
            // Any other answer — a refusal (401, 403), a bad request, a redirect the
            // connection would not follow — will be the same answer next time.
            throw new Failed("HTTP " + code + " from Apple's server", false);
        } catch (IOException e) {
            connections.remove(c);
            c.disconnect();
            throw e;
        }
    }

    /** A Retry-After header in seconds, as a count or a date; 0 where there is none to read. */
    private static int retryAfterSeconds(String header) {
        if (header == null) return 0;
        header = header.trim();
        try {
            long seconds = Long.parseLong(header);
            return (int) Math.max(0, Math.min(seconds, 3600));
        } catch (NumberFormatException notACount) {
            try {
                long at = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toEpochSecond();
                long seconds = at - System.currentTimeMillis() / 1000;
                return (int) Math.max(0, Math.min(seconds, 3600));
            } catch (RuntimeException notADate) {
                return 0;
            }
        }
    }
}
