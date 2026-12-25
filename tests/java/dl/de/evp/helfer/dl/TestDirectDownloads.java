package de.evp.helfer.dl;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.evp.helfer.net.LocalTestClients;
import de.evp.helfer.net.RequestContext;
import de.evp.helfer.net.SafeHttpClient;

/**
 * JVM-Tests der MP4-Download-Engine gegen echte lokale HTTP-Server (echte Sockets, alle Prüfschichten des
 * SafeHttpClient aktiv). Läuft mit kleinem Heap: große Dateien müssen gestreamt werden.
 */
public final class TestDirectDownloads {
    static int passed, failed;
    static File root;

    interface Body { void run() throws Exception; }

    static void check(String name, Body b) {
        try { b.run(); passed++; System.out.println("PASS " + name); }
        catch (Throwable t) { failed++; System.out.println("FAIL " + name + ": " + t); t.printStackTrace(System.out); }
    }

    static void expect(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    // ------------------------------------------------------------------ Testinhalt (deterministisch, nie im Speicher)

    static int at(long i) {
        if (i < 8) return new byte[] {0, 0, 0, 0x18, 'f', 't', 'y', 'p'}[(int) i] & 0xff;
        return (int) (((i * 2654435761L) >>> 13) & 0xff);
    }

    static void content(OutputStream out, long from, long to) throws IOException {   // [from, to)
        byte[] buf = new byte[64 << 10];
        for (long p = from; p < to; ) {
            int n = (int) Math.min(buf.length, to - p);
            for (int k = 0; k < n; k++) buf[k] = (byte) at(p + k);
            out.write(buf, 0, n);
            p += n;
        }
    }

    static byte[] expectedSha(long total) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        content(new OutputStream() {
            @Override public void write(int b) { md.update((byte) b); }
            @Override public void write(byte[] b, int off, int len) { md.update(b, off, len); }
        }, 0, total);
        return md.digest();
    }

    static byte[] fileSha(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        return md.digest();
    }

    // ------------------------------------------------------------------ lokaler HTTP-Server

    static final class Req {
        final String line;
        final Map<String, String> headers;
        Req(String line, Map<String, String> headers) { this.line = line; this.headers = headers; }
        String header(String n) { return headers.get(n.toLowerCase(Locale.ROOT)); }
        long rangeStart() {
            String r = header("range");
            if (r == null) return -1;
            return Long.parseLong(r.substring("bytes=".length(), r.indexOf('-')));
        }
    }

    interface Handler { void handle(Req req, OutputStream out, int index) throws Exception; }

    static final class Server implements AutoCloseable {
        final ServerSocket ss;
        final Handler handler;
        final AtomicInteger connections = new AtomicInteger();
        final AtomicInteger requests = new AtomicInteger();
        final List<Req> seen = new CopyOnWriteArrayList<>();
        final List<Socket> open = new CopyOnWriteArrayList<>();
        final AtomicInteger aborted = new AtomicInteger();
        volatile boolean closed;

        Server(Handler handler) throws IOException { this(handler, new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))); }

        Server(Handler handler, ServerSocket socket) throws IOException {
            this.ss = socket;
            this.handler = handler;
            Thread t = new Thread(this::loop, "test-http");
            t.setDaemon(true);
            t.start();
        }

        int port() { return ss.getLocalPort(); }
        String url(String path) { return (ss instanceof javax.net.ssl.SSLServerSocket ? "https" : "http") + "://dl.example:" + port() + path; }

        void loop() {
            while (!closed) {
                Socket s;
                try { s = ss.accept(); } catch (IOException e) { return; }
                connections.incrementAndGet();
                open.add(s);
                Thread t = new Thread(() -> serve(s), "test-conn");
                t.setDaemon(true);
                t.start();
            }
        }

        void serve(Socket s) {
            try (Socket sock = s) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                while (true) {
                    String line = readLine(in);
                    if (line == null || line.isEmpty()) return;
                    Map<String, String> h = new HashMap<>();
                    for (String l; !(l = readLine(in)).isEmpty(); ) {
                        int c = l.indexOf(':');
                        h.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
                    }
                    Req r = new Req(line, h);
                    seen.add(r);
                    int idx = requests.getAndIncrement();
                    handler.handle(r, out, idx);
                    out.flush();
                }
            } catch (Exception e) {
                aborted.incrementAndGet();
            } finally {
                open.remove(s);
            }
        }

        @Override public void close() throws IOException {
            closed = true;
            ss.close();
            for (Socket s : open) { try { s.close(); } catch (IOException ignored) { } }
        }
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) return b.length() == 0 ? null : b.toString();
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    static void head(OutputStream out, String status, String... headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(status).append("\r\n");
        for (String h : headers) if (!h.isEmpty()) b.append(h).append("\r\n");
        b.append("\r\n");
        out.write(b.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    /** Ganze Datei oder Bereich; {@code cutAt} &gt;= 0: Verbindung nach so vielen Bytes (absolut) hart beenden. */
    static void serveFile(Req r, OutputStream out, long total, String etag, long cutAt) throws IOException {
        long start = r.rangeStart();
        String ifRange = r.header("if-range");
        if (start >= 0 && ifRange != null && !ifRange.equals(etag)) start = -1;   // RFC 9110 13.1.5: dann ganze Ressource
        String validator = etag == null ? "" : "ETag: " + etag;
        if (start < 0) {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total, "Accept-Ranges: bytes", validator);
            start = 0;
        } else {
            head(out, "206 Partial Content", "Content-Type: video/mp4", "Content-Length: " + (total - start),
                "Content-Range: bytes " + start + "-" + (total - 1) + "/" + total, validator);
        }
        long end = cutAt >= 0 && cutAt > start ? Math.min(cutAt, total) : total;
        content(out, start, end);
        out.flush();
        if (end < total) throw new IOException("cut");    // Verbindung schließen: Unterbrechung
    }

    // ------------------------------------------------------------------ Testablage (Ordner)

    static class DirStore implements DownloadStore {
        final File dir;
        final AtomicLong free = new AtomicLong(Long.MAX_VALUE / 4);
        volatile long freeAfterBytes = -1, freeLater = 0;      // ab so vielen geschriebenen Bytes: free = freeLater
        volatile long failWriteAfter = -1;                     // simuliertes ENOSPC beim Schreiben
        final AtomicLong written = new AtomicLong();
        final AtomicInteger created = new AtomicInteger(), committed = new AtomicInteger(), aborted = new AtomicInteger();
        byte[] journal;
        volatile boolean failJournal;
        volatile int failJournalAfterSaves = -1;              // so viele Schreibvorgänge gelingen, dann Fehler
        volatile boolean writable = true;
        volatile byte[] journalAtCreate, journalAtCommit;     // Stand des Journals bei einem "Absturz" an dieser Stelle
        volatile boolean failPublishedCheck;
        volatile RuntimeException commitThrows;   // P4c-3: RuntimeException beim Veröffentlichen (MediaStore)
        int saves;

        DirStore(String name) throws IOException {
            dir = new File(root, name);
            if (!dir.mkdirs()) throw new IOException("mkdir");
        }

        @Override public long freeBytes() {
            if (freeAfterBytes >= 0 && written.get() >= freeAfterBytes) return freeLater;
            return free.get();
        }

        @Override public boolean writable() { return writable; }

        @Override public boolean isPublished(String ref, long total) throws IOException {
            if (failPublishedCheck) throw new IOException("media store unavailable");
            File f = new File(ref);
            return f.getParentFile() != null && f.getParentFile().equals(dir) && f.isFile() && f.length() == total;
        }

        @Override public Target create(String displayName, String mime) throws IOException {
            expect(mime.equals("video/mp4"), "mime");
            created.incrementAndGet();
            journalAtCreate = loadJournal();
            File part = File.createTempFile(".part-", ".tmp", dir);
            File fin = new File(dir, displayName);
            OutputStream fos = new FileOutputStream(part);
            OutputStream counted = new OutputStream() {
                @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    if (failWriteAfter >= 0 && written.get() + len > failWriteAfter) throw new IOException("ENOSPC");
                    fos.write(b, off, len);
                    written.addAndGet(len);
                }
                @Override public void close() throws IOException { fos.close(); }
            };
            return new Target() {
                boolean done;
                @Override public OutputStream out() { return counted; }
                @Override public String ref() { return fin.getPath(); }
                @Override public synchronized Object commit() throws IOException {
                    fos.close();
                    RuntimeException boom = commitThrows;
                    if (boom != null) throw boom;          // P4c-3: Providerfehler beim Veröffentlichen nachbilden
                    if (!part.renameTo(fin)) throw new IOException("rename");
                    done = true;
                    committed.incrementAndGet();
                    journalAtCommit = loadJournal();     // veröffentlicht, Journal noch nicht "DONE"
                    return fin;
                }
                @Override public synchronized void abort() {
                    if (done) return;
                    try { fos.close(); } catch (IOException ignored) { }
                    part.delete();
                    aborted.incrementAndGet();
                }
            };
        }

        @Override public synchronized byte[] loadJournal() { return journal == null ? null : journal.clone(); }

        @Override public synchronized void saveJournal(byte[] data) throws IOException {
            if (failJournal || (failJournalAfterSaves >= 0 && saves >= failJournalAfterSaves)) throw new IOException("journal");
            saves++;
            journal = data.clone();
        }

        String[] files() { String[] l = dir.list(); return l == null ? new String[0] : l; }
        File only() { String[] l = files(); expect(l.length == 1, "files: " + String.join(",", l)); return new File(dir, l[0]); }
        void expectEmpty() { expect(files().length == 0, "leftovers: " + String.join(",", files())); }
    }

    // ------------------------------------------------------------------ Rückmeldungen

    static class Events implements DirectDownloads.Listener {
        final Map<String, String> finished = new ConcurrentHashMap<>();
        final List<String> all = new CopyOnWriteArrayList<>();
        @Override public void progress(String id, String title, long bytes, long total) { all.add("progress " + id + " " + title + " " + bytes + "/" + total); }
        final List<String> waits = new CopyOnWriteArrayList<>();   // P4c: jede Pause vor einem erneuten Versuch
        @Override public void waiting(String id, String title, Retry.Wait wait) { if (wait != Retry.Wait.NONE) waits.add(id + " " + wait); }
        @Override public synchronized void finished(String id, String title, String state, String reason, Object saved) {
            expect(state.equals("done") == (saved instanceof File), "saved handle only on done: " + state + " " + saved);
            all.add("finished " + id + " " + title + " " + state + " " + reason);
            finished.put(id, state + (reason.isEmpty() ? "" : ":" + reason));
            notifyAll();
        }
        synchronized String await(String id, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (!finished.containsKey(id)) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new AssertionError("timeout waiting for " + id);
                wait(left);
            }
            return finished.get(id);
        }
    }

    static int idCounter;
    static synchronized String newId() { return String.format(Locale.ROOT, "%032x", ++idCounter); }

    /** P4c: Wartezeiten 1000-fach verkürzt (2 ms … 600 ms), Netz immer da. */
    static final Retry FAST = new Retry(Retry.Network.ALWAYS, Retry.Clock.SYSTEM, 1000);

    static DirectDownloads engine(SafeHttpClient c, DirStore store, Events ev) throws IOException {
        DirectDownloads d = new DirectDownloads(c, store, ev, 60_000);
        d.setRetry(FAST);
        return d;
    }

    /** Steuerbares Netz für die Wiederaufnahme-Tests. */
    static final class Net implements Retry.Network {
        final java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean(true);
        Retry retry;
        @Override public boolean online() { return on.get(); }
        void set(boolean v) { on.set(v); if (retry != null) retry.networkChanged(); }
    }

    /** Startet einen Download und wartet auf das Ende; liefert "zustand[:grund]". */
    static String run(Server srv, DirStore store, String path) throws Exception {
        Events ev = new Events();
        DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
        String id = newId();
        d.start(id, srv.url(path), "Clip");
        String r = ev.await(id, 60_000);
        d.stopAll();
        if (System.getenv("DL_DEBUG") != null) System.out.println("  " + path + " -> " + r);
        return r;
    }

    // ------------------------------------------------------------------ Tests

    public static void main(String[] args) throws Exception {
        root = new File(args[0]);
        check("large file streamed with bounded heap, sha-256 identical", TestDirectDownloads::largeFile);
        check("wrong status / 206 to plain request", TestDirectDownloads::statusChecks);
        check("content-length required, type and mp4 signature", TestDirectDownloads::headerChecks);
        check("too large rejected before any byte stored", TestDirectDownloads::tooLarge);
        check("truncated body without validator fails, partial file removed", TestDirectDownloads::truncatedNoValidator);
        check("weak etag does not allow resume", TestDirectDownloads::weakEtag);
        check("interruption resumed with exact range, content identical", TestDirectDownloads::resumeOk);
        check("range errors: 200 to range, wrong start/end/total, length, changed etag", TestDirectDownloads::rangeErrors);
        check("at most MAX_RESUMES (" + DirectDownloads.MAX_RESUMES + ") automatic resumes, then failed", TestDirectDownloads::maxResumes);
        check("P4c: 503 then 200 on the first request: retried with pause, one file", TestDirectDownloads::retryInitial503);
        check("P4c: 401/404/410 never retried (exactly one request)", TestDirectDownloads::noRetryFinal);
        check("403: each further form at most once, only what differs; every rule of the server that a form meets is found", TestDirectDownloads::forms);
        check("403: refused in every form, overload, partial range, page instead of file: failed http_403, nothing stored", TestDirectDownloads::formsRefused);
        check("403: security check, cancel and process end between the forms", TestDirectDownloads::formsLimits);
        check("403: last resort is the system's own network layer: HTTPS only, once with and once without origin, resumes in it", TestDirectDownloads::formsSystem);
        check("P4c: offline after interruption: no request while offline, resumes when back, exact content", TestDirectDownloads::offlineThenResume);
        check("P4c: 503 on a resume request: retried, then resumed exactly", TestDirectDownloads::resume503);
        check("P4c: cancel while waiting for the network: cancelled at once, never resumed", TestDirectDownloads::cancelWhileOffline);
        check("P4c: offline longer than the limit: failed, partial removed", TestDirectDownloads::offlineTooLong);
        check("P4c: no strong ETag: interruption is not retried (one request)", TestDirectDownloads::noValidatorNoRetry);
        check("If-Range honoured: changed representation answers 200, never mixed", TestDirectDownloads::ifRangeHonoured);
        check("only syntactically strong ETags allow resume", TestDirectDownloads::etagSyntax);
        check("content-encoding other than identity rejected", TestDirectDownloads::contentEncoding);
        check("storage not writable (permission): failed before any network access", TestDirectDownloads::storagePermission);
        check("crash recovery: published -> done, unpublished -> interrupted, unsure -> interrupted", TestDirectDownloads::crashRecovery);
        check("journal write failure after create: failed, partial removed", TestDirectDownloads::journalFailureAfterCreate);
        check("job slots report activity only on 0->1 and 1->0 (CPU lock on Android)", TestDirectDownloads::slotActivity);
        check("no space before download: nothing created", TestDirectDownloads::noSpaceBefore);
        check("no space during download: stopped and cleaned", TestDirectDownloads::noSpaceDuring);
        check("write error (ENOSPC) is a storage failure, never resumed", TestDirectDownloads::writeError);
        check("cancel during body: connection closed, partial removed", TestDirectDownloads::cancelBody);
        check("cancel while waiting for headers (no 30 s read timeout)", TestDirectDownloads::cancelHeaders);
        check("cancel unknown id / after done", TestDirectDownloads::cancelOther);
        check("duplicate and late start: one request only", TestDirectDownloads::duplicates);
        check("server closed the idle keep-alive connection: next download uses a new one (no retry needed)", TestDirectDownloads::staleIdleConnection);
        check("parallel eviction leaves active body intact during redirect and strong-ETag resume", TestDirectDownloads::parallelRedirectResume);
        check("parallel job returns a closed connection after the other job's eviction", TestDirectDownloads::parallelIdleReturn);
        check("journal across restart: done stays done, running becomes interrupted", TestDirectDownloads::journal);
        check("journal failure: start refused, nothing fetched", TestDirectDownloads::journalFailure);
        check("corrupt journal fails closed", TestDirectDownloads::corruptJournal);
        check("parallel limit: third start busy, not recorded", TestDirectDownloads::parallelLimit);
        check("blocked targets: failed, zero connections, no fallback", TestDirectDownloads::blocked);
        check("blocked redirect: second server never contacted", TestDirectDownloads::blockedRedirect);
        check("no URL in responses, journal or notifications", TestDirectDownloads::noUrlLeak);
        check("no cookies or credentials sent", TestDirectDownloads::noCredentials);
        check("stopAll cancels running downloads", TestDirectDownloads::stopAll);
        check("file name never from URL", TestDirectDownloads::names);
        check("P4c-3: failure classes are distinguishable (storage commit, progress listener, real network cut)", TestDirectDownloads::failureClasses);
        check("P1: every job ends and frees its slot despite failing cleanup (response/output close, abort, journal, wake lock, listener, after publish, Error)", TestDirectDownloads::cleanupFailures);
        check("P4c-3 P2: encrypted source – resume after process end, changed file, cancel, no strong ETag, expiry", TestDirectDownloads::vault);
        check("Referer: server 404 without, 200 with page origin; resume and stored resume keep it; cross-host redirect drops it; public files unchanged", TestDirectDownloads::refererRequired);
        System.out.println("dl tests: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void slotActivity() {
        JobSlots s = new JobSlots(2, 4);
        List<Boolean> ev = new ArrayList<>();
        s.setActivity(ev::add);
        expect(ev.isEmpty(), "no report while idle");
        expect(s.tryAcquire(), "first");
        expect(s.tryAcquireWithConnection(), "second");
        expect(!s.tryAcquire(), "third refused");
        expect(ev.equals(Arrays.asList(true)), "one 'active' for two jobs: " + ev);
        s.release();
        expect(ev.equals(Arrays.asList(true)), "still active with one job: " + ev);
        s.releaseWithConnection();
        expect(ev.equals(Arrays.asList(true, false)), "'idle' after the last job: " + ev);
        expect(s.tryAcquireWithConnection(), "again");
        List<Boolean> late = new ArrayList<>();
        s.setActivity(late::add);
        expect(late.equals(Arrays.asList(true)), "a listener set while a job runs learns it at once: " + late);
        s.releaseWithConnection();
        expect(late.equals(Arrays.asList(true, false)) && ev.size() == 3, "only the current listener: " + late + " " + ev);
        expect(s.inUse() == 0 && s.httpInUse() == 0, "all free");
    }

    static void largeFile() throws Exception {
        long total = Long.getLong("dl.large", 512L << 20);
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, "\"v1\"", -1))) {
            DirStore store = new DirStore("large");
            Runtime rt = Runtime.getRuntime();
            AtomicLong peak = new AtomicLong();
            Thread sampler = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    peak.accumulateAndGet(rt.totalMemory() - rt.freeMemory(), Math::max);
                    try { Thread.sleep(20); } catch (InterruptedException e) { return; }
                }
            });
            sampler.setDaemon(true);
            sampler.start();
            long t0 = System.nanoTime();
            String r = run(srv, store, "/big.mp4?token=SECRET");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            sampler.interrupt();
            expect(r.equals("done"), r);
            File f = store.only();
            expect(f.getName().equals("Clip.mp4"), f.getName());
            expect(f.length() == total, "length " + f.length());
            expect(java.util.Arrays.equals(fileSha(f), expectedSha(total)), "sha-256");
            System.out.println("  " + (total >> 20) + " MiB in " + ms + " ms, heap peak " + (peak.get() >> 20) + " MiB of max "
                + (rt.maxMemory() >> 20) + " MiB");
            expect(srv.requests.get() == 1, "requests " + srv.requests.get());
            f.delete();
        }
    }

    static void statusChecks() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/404")) head(out, "404 Not Found", "Content-Length: 0");
            else if (r.line.contains("/206")) head(out, "206 Partial Content", "Content-Length: 16", "Content-Range: bytes 0-15/16");
            else head(out, "500 Oops", "Content-Length: 0");
            if (r.line.contains("/206")) content(out, 0, 16);
        })) {
            DirStore store = new DirStore("status");
            expect(run(srv, store, "/404").equals("failed:http_404"), "404");
            expect(run(srv, store, "/206").equals("failed:http_206"), "206");
            expect(run(srv, store, "/500").equals("failed:http_500"), "500");
            expect(store.created.get() == 0, "nothing created");
            store.expectEmpty();
        }
    }

    static void headerChecks() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/chunked")) {
                head(out, "200 OK", "Content-Type: video/mp4", "Transfer-Encoding: chunked");
                out.write("8\r\n\0\0\0\u0018ftyp\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            } else if (r.line.contains("/html")) {
                head(out, "200 OK", "Content-Type: text/html; charset=utf-8", "Content-Length: 16");
                content(out, 0, 16);
            } else if (r.line.contains("/notmp4")) {
                head(out, "200 OK", "Content-Type: application/octet-stream", "Content-Length: 16");
                out.write("<html><body></bo".getBytes(StandardCharsets.ISO_8859_1));
            } else if (r.line.contains("/empty")) {
                head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 0");
            } else if (r.line.contains("/notype")) {
                head(out, "200 OK", "Content-Length: 1024");
                content(out, 0, 1024);
            }
        })) {
            DirStore store = new DirStore("headers");
            expect(run(srv, store, "/chunked").equals("failed:no_length"), "chunked");
            expect(run(srv, store, "/html").equals("failed:type"), "html");
            expect(run(srv, store, "/notmp4").equals("failed:not_mp4"), "not mp4");
            expect(run(srv, store, "/empty").equals("failed:no_length"), "empty");
            expect(store.created.get() == 0, "nothing created");
            expect(run(srv, store, "/notype").equals("done"), "no content-type is accepted when the signature matches");
            expect(store.only().length() == 1024, "length");
        }
        expect(DirectDownloads.acceptedType("video/MP4; codecs=avc1"), "params");
        expect(!DirectDownloads.acceptedType("video/webm"), "webm");
        expect(!DirectDownloads.acceptedType("application/vnd.apple.mpegurl"), "hls");
        expect(!DirectDownloads.acceptedType("application/dash+xml"), "dash");
    }

    static void tooLarge() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + (DirectDownloads.MAX_FILE_BYTES + 1));
            content(out, 0, 8);
        })) {
            DirStore store = new DirStore("toolarge");
            expect(run(srv, store, "/huge").equals("failed:too_large"), "too large");
            expect(store.created.get() == 0, "nothing created");
        }
    }

    /**
     * P4c-3 (Review-Befund B): drei Fehlerquellen, drei Klassen. Vorher meldete jede RuntimeException „failed:network“,
     * sodass ein verschwundener MediaStore-Eintrag oder eine fehlschlagende Benachrichtigung wie ein Netzabbruch aussah.
     * Abbruch- und Sicherheitsregeln bleiben gleich: in allen Fällen nichts veröffentlicht, Teil-Datei entfernt.
     */
    static void failureClasses() throws Exception {
        long total = 1 << 20;
        // 1) RuntimeException beim Veröffentlichen (wie MediaStore „No item at …“ nach fremdem Löschen)
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, -1))) {
            DirStore store = new DirStore("cls-commit");
            store.commitThrows = new IllegalStateException("java.io.FileNotFoundException: No item at content://media/external/downloads/39");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4?sig=SECRET"), "Commit");
            String r = ev.await(id, 30_000);
            expect(r.equals("failed:storage"), "commit RuntimeException is a storage failure, got " + r);
            String cause = d.diagnostics(id);
            expect(cause.startsWith("IllegalStateException") && cause.contains("No item at"), "cause names the provider failure: " + cause);
            expect(!cause.contains("SECRET") && !cause.contains("127.0.0.1"), "no source address in the cause: " + cause);
            expect(store.committed.get() == 0 && store.aborted.get() == 1, "nothing published, partial removed");
            store.expectEmpty();
            expect(srv.requests.get() == 1, "no retry after a storage failure");
            d.stopAll();
        }
        // 2) RuntimeException in der Fortschrittsmeldung (Benachrichtigung)
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, -1))) {
            DirStore store = new DirStore("cls-listener");
            Events ev = new Events() {
                @Override public void progress(String id, String title, long bytes, long total) { throw new IllegalArgumentException("notification failed"); }
            };
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Listener");
            String r = ev.await(id, 30_000);
            expect(r.equals("failed:internal"), "listener RuntimeException is internal, not network, got " + r);
            String cause = d.diagnostics(id);
            expect(cause.startsWith("IllegalArgumentException at ") && !cause.contains("notification failed"), "class and app location only: " + cause);
            expect(store.committed.get() == 0 && store.aborted.get() == 1, "nothing published, partial removed");
            store.expectEmpty();
            d.stopAll();
        }
        // 2b) unerwartete RuntimeException außerhalb der Ablagegrenzen (hier: Schreibrecht-Abfrage) – „internal“
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, -1))) {
            DirStore store = new DirStore("cls-unexpected") {
                @Override public boolean writable() { throw new SecurityException("permission service unavailable"); }
            };
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Unexpected");
            String r = ev.await(id, 30_000);
            expect(r.equals("failed:internal"), "unexpected RuntimeException is internal, got " + r);
            expect(d.diagnostics(id).startsWith("SecurityException at "), "class and location: " + d.diagnostics(id));
            expect(srv.requests.get() == 0 && store.created.get() == 0, "nothing fetched, nothing created");
            d.stopAll();
        }
        // 3) echter Netzabbruch mitten im Body (ohne starken ETag: kein Fortsetzen)
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, 300_000))) {
            DirStore store = new DirStore("cls-network");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4?sig=SECRET"), "Network");
            String r = ev.await(id, 30_000);
            expect(r.equals("failed:network"), "a cut connection stays a network failure, got " + r);
            String cause = d.diagnostics(id);
            expect(!cause.isEmpty() && cause.contains("Exception") && !cause.contains("SECRET") && !cause.contains("127.0.0.1"),
                "network cause is class/location only, no address: " + cause);
            expect(store.committed.get() == 0 && store.aborted.get() == 1, "nothing published, partial removed");
            store.expectEmpty();
            d.stopAll();
        }
    }

    // ------------------------------------------------------------------ P1 (Codex-Folgereview): Abschluss trotz Aufräumfehlern

    /** Ablage, deren Ziele beim Abbrechen bzw. nach dem Veröffentlichen (ref) einmalig scheitern; optional Journal-RuntimeException. */
    static class FaultyStore extends DirStore {
        volatile boolean abortThrows, refThrowsAfterCommit, outCloseThrows;
        volatile RuntimeException journalThrows;
        FaultyStore(String name) throws IOException { super(name); }
        @Override public Target create(String displayName, String mime) throws IOException {
            Target t = super.create(displayName, mime);
            return new Target() {
                volatile boolean committed;
                final OutputStream out = new java.io.FilterOutputStream(t.out()) {
                    @Override public void write(byte[] b, int off, int len) throws IOException { this.out.write(b, off, len); }
                    @Override public void close() throws IOException {
                        super.close();
                        if (outCloseThrows) { outCloseThrows = false; throw new IOException("close failed"); }
                    }
                };
                @Override public OutputStream out() { return out; }
                @Override public String ref() {
                    if (committed && refThrowsAfterCommit) { refThrowsAfterCommit = false; throw new IllegalStateException("ref after publish"); }
                    return t.ref();
                }
                @Override public Object commit() throws IOException { Object o = t.commit(); committed = true; return o; }
                @Override public void abort() {
                    t.abort();
                    if (abortThrows) { abortThrows = false; throw new IllegalStateException("abort failed"); }
                }
            };
        }
        @Override public synchronized void saveJournal(byte[] data) throws IOException {
            RuntimeException j = journalThrows;
            if (j != null) throw j;
            super.saveJournal(data);
        }
    }

    static final class Boom extends Error { Boom(String m) { super(m); } }

    /** Ein weiterer Auftrag derselben Engine muss danach normal fertig werden (Plätze und Zähler frei). */
    static void followUp(DirectDownloads d, Events ev, Server srv, DirStore store, String what) throws Exception {
        String id = newId();
        int before = store.committed.get();
        String s = d.start(id, srv.url("/v.mp4"), "FollowUp");
        expect(!s.contains("busy"), what + ": follow-up job accepted, got " + s);
        String r = ev.await(id, 30_000);
        expect(r.equals("done"), what + ": follow-up job done, got " + r);
        expect(store.committed.get() == before + 1, what + ": follow-up published");
    }

    /** Teilfall: Fehler sammeln statt abbrechen, damit jeder Fall einzeln sichtbar ist (alter Code: alle roten Fälle). */
    static void sub(java.util.List<String> failures, String name, Body b) {
        try { b.run(); System.out.println("  ok   " + name); }
        catch (Throwable t) { failures.add(name); System.out.println("  FAIL " + name + ": " + t); }
    }

    static void cleanupFailures() throws Exception {
        long total = 1 << 20;
        Handler files = (r, out, i) -> {
            if (r.line.contains("/missing")) head(out, "404 Not Found", "Content-Length: 0");
            else serveFile(r, out, total, null, -1);
        };
        java.util.List<Throwable> uncaught = new CopyOnWriteArrayList<>();
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> uncaught.add(e));
        try {
            java.util.List<String> subFailures = new ArrayList<>();
            // (1) response.close() wirft – auf dem Fehlerweg (404) und auf dem Erfolgsweg (Folgeauftrag)
            sub(subFailures, "(1) response.close() wirft – auf dem Fehlerweg (404) und auf dem Erfolgsweg (Folgeauftrag)", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-response-close");
                    Events ev = new Events();
                    SafeHttpClient http = LocalTestClients.loopback(srv.port());
                    LocalTestClients.closeThrows(http, () -> new IllegalStateException("response close failed"));
                    DirectDownloads d = engine(http, store, ev);
                    String id = newId();
                    d.start(id, srv.url("/missing.mp4"), "RespClose");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("failed:http_404"), "response close: original reason kept, got " + r);
                    expect(d.awaitIdle(5_000), "response close: worker accounted as finished");
                    followUp(d, ev, srv, store, "response close (success path)");
                    File[] fs = store.dir.listFiles((dd, n) -> n.endsWith(".mp4"));
                    expect(fs != null && fs.length == 1 && fs[0].length() == total, "response close: published file kept after close failure");
                    d.stopAll();
                }
            });
            // (2) Output-Close scheitert vor dem Veröffentlichen: Ablagefehler, Teil-Datei weg, kein Publish
            sub(subFailures, "(2) Output-Close scheitert vor dem Veröffentlichen: Ablagefehler, Teil-Datei weg, kein Publish", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-out-close");
                    store.outCloseThrows = true;
                    Events ev = new Events();
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "OutClose");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("failed:storage"), "output close: storage failure, got " + r);
                    expect(store.committed.get() == 0 && store.aborted.get() == 1, "output close: not published, partial removed");
                    followUp(d, ev, srv, store, "output close");
                    d.stopAll();
                }
            });
            // (3) target.abort() scheitert nach einem Schreibfehler: ursprüngliche Ursache bleibt, Auftrag endet
            sub(subFailures, "(3) target.abort() scheitert nach einem Schreibfehler: ursprüngliche Ursache bleibt, Auftrag endet", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-abort");
                    store.failWriteAfter = 300_000;
                    store.abortThrows = true;
                    Events ev = new Events();
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "Abort");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("failed:storage"), "abort failure: original reason kept, got " + r);
                    String cause = d.diagnostics(id);
                    expect(cause.startsWith("IOException: ENOSPC"), "abort failure: primary cause first: " + cause);
                    expect(cause.contains("IllegalStateException"), "abort failure: secondary failure recorded: " + cause);
                    expect(d.awaitIdle(5_000), "abort failure: worker accounted as finished");
                    store.failWriteAfter = -1;
                    followUp(d, ev, srv, store, "abort failure");
                    d.stopAll();
                }
            });
            // (4) Journal wirft eine RuntimeException vor dem Arbeiterstart: nichts bleibt reserviert
            sub(subFailures, "(4) Journal wirft eine RuntimeException vor dem Arbeiterstart: nichts bleibt reserviert", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-journal");
                    Events ev = new Events();
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    store.journalThrows = new IllegalStateException("journal provider");
                    String id = newId();
                    String s;
                    try { s = d.start(id, srv.url("/v.mp4"), "Journal"); } catch (RuntimeException e) { s = "threw " + e; }
                    expect(s.contains("busy"), "journal failure: start refused cleanly, got " + s);
                    expect(d.status(id).contains("\"state\":\"unknown\""), "journal failure: job not reserved: " + d.status(id));
                    expect(d.awaitIdle(1_000), "journal failure: no running job left");
                    expect(srv.requests.get() == 0, "journal failure: nothing fetched");
                    store.journalThrows = null;
                    String again = d.start(id, srv.url("/v.mp4"), "Journal");
                    expect(!again.contains("busy") && ev.await(id, 10_000).equals("done"), "journal failure: same id starts later, got " + again);
                    d.stopAll();
                }
            });
            // (5) CPU-Sperre (Platz-Aktivität) wirft beim Freigeben (wie DeadSystemException in WakeLock.release)
            sub(subFailures, "(5) CPU-Sperre (Platz-Aktivität) wirft beim Freigeben (wie DeadSystemException in WakeLock.release)", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-wakelock");
                    Events ev = new Events();
                    JobSlots slots = new JobSlots(DirectDownloads.MAX_PARALLEL, 4);
                    java.util.concurrent.atomic.AtomicInteger releaseFailures = new java.util.concurrent.atomic.AtomicInteger(1);
                    slots.setActivity(any -> { if (!any && releaseFailures.getAndDecrement() > 0) throw new IllegalStateException("DeadSystemException"); });
                    DirectDownloads d = new DirectDownloads(LocalTestClients.loopback(srv.port()), store, ev, 60_000, slots);
                    d.setRetry(FAST);
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "Wake");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("done"), "wake lock release failure: terminal event still delivered, got " + r);
                    String journal = new String(store.loadJournal(), StandardCharsets.US_ASCII);
                    expect(journal.contains(id + " DONE "), "wake lock release failure: journal records DONE: " + journal);
                    expect(slots.inUse() == 0 && slots.httpInUse() == 0, "wake lock release failure: slots free");
                expect(slots.lastActivityFailure.startsWith("release IllegalStateException"), "wake lock release failure recorded in the slots: " + slots.lastActivityFailure);
                // auch direkt (HLS nutzt dieselben Plätze ohne die Absicherung der MP4-Engine): Melden wirft nie
                JobSlots direct = new JobSlots(1, 2);
                direct.setActivity(any -> { throw new IllegalStateException("DeadSystemException"); });
                expect(direct.tryAcquireWithConnection(), "acquire despite a failing wake lock");
                direct.releaseWithConnection();
                expect(direct.inUse() == 0 && direct.httpInUse() == 0 && direct.lastActivityFailure.startsWith("release"), "release despite a failing wake lock");
                    followUp(d, ev, srv, store, "wake lock release failure");
                    d.stopAll();
                }
            });
            // (6) Abschluss-Listener wirft: Auftrag bleibt fertig, Arbeiter stirbt nicht unbemerkt, Folgeauftrag läuft
            sub(subFailures, "(6) Abschluss-Listener wirft: Auftrag bleibt fertig, Arbeiter stirbt nicht unbemerkt, Folgeauftrag läuft", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-listener");
                    java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger(1);
                    Events ev = new Events() {
                        @Override public synchronized void finished(String id, String title, String state, String reason, Object saved) {
                            super.finished(id, title, state, reason, saved);
                            if (failures.getAndDecrement() > 0) throw new IllegalStateException("notification failed");
                        }
                    };
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    int before = uncaught.size();
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "Listener");
                    expect(ev.await(id, 10_000).equals("done"), "finish listener failure: done reported");
                    expect(d.awaitIdle(5_000) && d.status(id).contains("\"state\":\"done\""), "finish listener failure: state stays done");
                    Thread.sleep(200);
                    expect(uncaught.size() == before, "finish listener failure is contained, not thrown out of the worker: " + uncaught);
                    followUp(d, ev, srv, store, "finish listener failure");
                    d.stopAll();
                }
            });
            // (7) Veröffentlicht, danach scheitert ein Folgeschritt (ref): bleibt fertig, Datei bleibt
            sub(subFailures, "(7) Veröffentlicht, danach scheitert ein Folgeschritt (ref): bleibt fertig, Datei bleibt", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-after-publish");
                    store.refThrowsAfterCommit = true;
                    Events ev = new Events();
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "AfterPublish");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("done"), "failure after publish: download stays done, got " + r);
                    expect(store.committed.get() == 1 && store.aborted.get() == 0, "failure after publish: published, never aborted");
                    File[] fs = store.dir.listFiles((dd, n) -> n.endsWith(".mp4"));
                    expect(fs != null && fs.length == 1 && fs[0].length() == total, "failure after publish: file kept");
                    d.stopAll();
                }
            });
            // (8) Error im Ablauf (z. B. OutOfMemoryError in der Anzeige): Endzustand, Plätze frei
            sub(subFailures, "(8) Error im Ablauf (z. B. OutOfMemoryError in der Anzeige): Endzustand, Plätze frei", () -> {
                try (Server srv = new Server(files)) {
                    FaultyStore store = new FaultyStore("p1-error");
                    java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger(1);
                    Events ev = new Events() {
                        @Override public void progress(String id, String title, long bytes, long total) { if (failures.getAndDecrement() > 0) throw new Boom("progress"); }
                    };
                    DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
                    String id = newId();
                    d.start(id, srv.url("/v.mp4"), "Error");
                    String r = ev.await(id, 10_000);
                    expect(r.equals("failed:internal"), "error: terminal failure, got " + r);
                    expect(store.committed.get() == 0 && store.aborted.get() == 1, "error: nothing published, partial removed");
                    expect(d.awaitIdle(5_000), "error: worker accounted as finished");
                    followUp(d, ev, srv, store, "error");
                    d.stopAll();
                }
            });
            if (!subFailures.isEmpty()) throw new AssertionError(subFailures.size() + " case(s) failed: " + subFailures);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
        }
    }

    static void truncatedNoValidator() throws Exception {
        long total = 1 << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, 300_000))) {
            DirStore store = new DirStore("trunc");
            expect(run(srv, store, "/v.mp4").equals("failed:network"), "network");
            expect(srv.requests.get() == 1, "no resume without validator");
            expect(store.created.get() == 1 && store.aborted.get() == 1 && store.committed.get() == 0, "aborted");
            store.expectEmpty();
        }
    }

    static void weakEtag() throws Exception {
        long total = 1 << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, "W/\"weak\"", 300_000))) {
            DirStore store = new DirStore("weak");
            expect(run(srv, store, "/v.mp4").equals("failed:network"), "network");
            expect(srv.requests.get() == 1, "weak etag must not resume");
            store.expectEmpty();
        }
    }

    static void resumeOk() throws Exception {
        long total = 6L << 20;
        try (Server srv = new Server((r, out, i) -> {
            // Erster Abruf bricht bei 1 MiB ab, zweiter bei 3 MiB, dritter liefert den Rest.
            long cut = i == 0 ? 1 << 20 : i == 1 ? 3 << 20 : -1;
            serveFile(r, out, total, "\"abc\"", cut);
        })) {
            DirStore store = new DirStore("resume");
            expect(run(srv, store, "/v.mp4").equals("done"), "done");
            expect(srv.requests.get() == 3, "requests " + srv.requests.get());
            expect(srv.seen.get(0).header("range") == null, "first without range");
            expect(srv.seen.get(1).header("range").equals("bytes=" + (1 << 20) + "-" + (total - 1)), srv.seen.get(1).header("range"));
            expect(srv.seen.get(2).header("range").equals("bytes=" + (3 << 20) + "-" + (total - 1)), srv.seen.get(2).header("range"));
            // If-Range mit genau dem starken ETag der ersten Antwort, nie ohne (RFC 9110 13.1.5).
            expect(srv.seen.get(0).header("if-range") == null, "no If-Range without Range");
            expect("\"abc\"".equals(srv.seen.get(1).header("if-range")) && "\"abc\"".equals(srv.seen.get(2).header("if-range")), "If-Range");
            File f = store.only();
            expect(java.util.Arrays.equals(fileSha(f), expectedSha(total)), "sha-256 after resume");
        }
        // Last-Modified ist kein starker Validator (Sekundenauflösung, RFC 9110 8.8.2.2): kein Fortsetzen, sauberer Fehler.
        try (Server srv = new Server((r, out, i) -> {
            long start = r.rangeStart();
            if (start < 0) head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 4096", "Last-Modified: Tue, 01 Sep 2026 10:00:00 GMT");
            else head(out, "206 Partial Content", "Content-Type: video/mp4", "Content-Length: " + (4096 - start),
                "Content-Range: bytes " + start + "-4095/4096", "Last-Modified: Tue, 01 Sep 2026 10:00:00 GMT");
            content(out, Math.max(0, start), start < 0 ? 1000 : 4096);
            if (start < 0) throw new IOException("cut");
        })) {
            DirStore store = new DirStore("resume-lm");
            String r = run(srv, store, "/v.mp4");
            expect(r.equals("failed:network"), "last-modified only: " + r);
            expect(srv.requests.get() == 1, "no range request with Last-Modified only");
            expect(store.created.get() == 1 && store.aborted.get() == 1, "partial removed");
            store.expectEmpty();
        }
    }

    static void rangeErrors() throws Exception {
        long total = 1 << 20, cut = 200_000;
        String[][] cases = {
            // Antwort auf die Fortsetzung, erwarteter Grund
            {"200", "range_ignored"},
            {"bad-start", "range_mismatch"},
            {"bad-end", "range_mismatch"},
            {"bad-total", "range_mismatch"},
            {"bad-header", "range_header"},
            {"no-header", "range_header"},
            {"bad-length", "range_length"},
            {"etag-changed", "changed"},
            {"etag-missing", "changed"},
            {"416", "range_http_416"},
            {"weak-etag", "changed"},
            {"multipart", "range_multipart"},
            {"gzip", "encoding"},
        };
        for (String[] c : cases) {
            String mode = c[0];
            try (Server srv = new Server((r, out, i) -> {
                if (i == 0) { serveFile(r, out, total, "\"e1\"", cut); return; }
                long s = r.rangeStart();
                String cr = "Content-Range: bytes " + s + "-" + (total - 1) + "/" + total;
                String len = "Content-Length: " + (total - s);
                String et = "ETag: \"e1\"";
                String ty = "Content-Type: video/mp4", enc = "";
                switch (mode) {
                    case "200": head(out, "200 OK", "Content-Length: " + total, et); content(out, 0, total); return;
                    case "bad-start": cr = "Content-Range: bytes " + (s - 1) + "-" + (total - 1) + "/" + total; len = "Content-Length: " + (total - s + 1); break;
                    case "bad-end": cr = "Content-Range: bytes " + s + "-" + (total - 2) + "/" + total; len = "Content-Length: " + (total - s - 1); break;
                    case "bad-total": cr = "Content-Range: bytes " + s + "-" + (total - 1) + "/" + (total + 1); break;
                    case "bad-header": cr = "Content-Range: items " + s + "-" + (total - 1) + "/" + total; break;
                    case "no-header": cr = "X-None: 1"; break;
                    case "bad-length": len = "Content-Length: " + (total - s - 10); break;
                    case "etag-changed": et = "ETag: \"e2\""; break;
                    case "etag-missing": et = "X-None: 1"; break;
                    case "416": head(out, "416 Range Not Satisfiable", "Content-Length: 0"); return;
                    case "weak-etag": et = "ETag: W/\"e1\""; break;
                    case "multipart": ty = "Content-Type: multipart/byteranges; boundary=B"; cr = "X-None: 1"; break;
                    case "gzip": enc = "Content-Encoding: gzip"; break;
                    default: throw new AssertionError(mode);
                }
                head(out, "206 Partial Content", ty, len, cr, et, enc);
                long n = Long.parseLong(len.substring("Content-Length: ".length()));
                content(out, s, s + n);
            })) {
                DirStore store = new DirStore("range-" + mode);
                String r = run(srv, store, "/v.mp4");
                expect(r.equals("failed:" + c[1]), mode + ": " + r);
                expect(srv.requests.get() == 2, mode + ": requests " + srv.requests.get());
                expect("\"e1\"".equals(srv.seen.get(1).header("if-range")), mode + ": If-Range");
                store.expectEmpty();
            }
        }
        expect(!DirectDownloads.CONTENT_RANGE.matcher("bytes 1-2/*").matches(), "unknown total rejected");
        expect(!DirectDownloads.CONTENT_RANGE.matcher("bytes 99999999999999999999-1/2").matches(), "overflow rejected");
    }

    static void maxResumes() throws Exception {
        long total = 1 << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, "\"x\"", Math.max(0, r.rangeStart()) + 100_000))) {
            DirStore store = new DirStore("maxres");
            expect(run(srv, store, "/v.mp4").equals("failed:network"), "network");
            expect(srv.requests.get() == 1 + DirectDownloads.MAX_RESUMES, "requests " + srv.requests.get());
            store.expectEmpty();
        }
    }

    // ------------------------------------------------------------------ P4c: automatische Wiederaufnahme

    static void retryInitial503() throws Exception {
        long total = 256 << 10;
        try (Server srv = new Server((r, out, i) -> {
            if (i < 2) { head(out, "503 Service Unavailable", "Content-Length: 0"); return; }
            serveFile(r, out, total, "\"x\"", -1);
        })) {
            DirStore store = new DirStore("retry503");
            expect(run(srv, store, "/v.mp4").equals("done"), "done after 503");
            expect(srv.requests.get() == 3, "requests " + srv.requests.get());
            expect(store.created.get() == 1 && store.committed.get() == 1, "one file");
        }
    }

    static void noRetryFinal() throws Exception {
        for (String code : new String[] {"401 Unauthorized", "404 Not Found", "410 Gone"}) {
            try (Server srv = new Server((r, out, i) -> head(out, code, "Content-Length: 0"))) {
                DirStore store = new DirStore("final-" + code.substring(0, 3));
                String r = run(srv, store, "/v.mp4");
                expect(r.equals("failed:http_" + code.substring(0, 3)), code + ": " + r);
                expect(srv.requests.get() == 1, code + ": requests " + srv.requests.get());
                store.expectEmpty();
            }
        }
    }

    static final RequestContext PAGE_CTX = RequestContext.of("http://page.example/", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Chrome/143.0.0.0 Mobile Safari/537.36");

    static String field(String json, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    /** Ein Download mit Seitenkontext; liefert {Ende, Antwortcodes je Form}. */
    static String[] runForms(Server srv, DirStore store, String path, RequestContext ctx) throws Exception {
        return runForms(LocalTestClients.loopback(srv.port()), srv, store, path, ctx);
    }

    static String[] runForms(SafeHttpClient http, Server srv, DirStore store, String path, RequestContext ctx) throws Exception {
        Events ev = new Events();
        DirectDownloads d = engine(http, store, ev);
        String id = newId();
        d.start(id, srv.url(path), "Clip", ctx);
        String r = ev.await(id, 60_000), tries = field(d.status(id), "tries");
        d.stopAll();
        return new String[] {r, tries};
    }

    static void deny(OutputStream out) throws IOException { head(out, "403 Forbidden", "Content-Length: 0"); }

    /** Weist die Anfrage der erste Regel ab, die der Server anlegt? Nur diese Kopfzeilen unterscheiden die Formen. */
    static boolean admits(String rule, Req r) {
        String ua = String.valueOf(r.header("user-agent"));
        switch (rule) {
            case "range": return r.header("range") != null;
            case "accept": return "*/*".equals(r.header("accept")) && r.header("accept-language") != null;
            case "referer": return r.header("referer") == null && r.header("range") != null;
            case "agent": return !ua.startsWith("Mozilla/");
            default: return false;
        }
    }

    static void forms() throws Exception {
        long total = 1 << 20, cut = 300_000;
        Object[][] cases = {
            // Regel des Servers, Antwortcodes je Form, Anfragen bis zur Datei
            {"range", "403,206", 2}, {"accept", "403,206", 2}, {"referer", "403,403,206", 3}, {"agent", "403,403,403,200", 4},
        };
        for (Object[] k : cases) {
            String rule = (String) k[0];
            int n = (Integer) k[2];
            AtomicInteger bodies = new AtomicInteger();
            try (Server srv = new Server((r, out, i) -> {
                if (!admits(rule, r)) { deny(out); return; }
                serveFile(r, out, total, "\"v\"", bodies.getAndIncrement() == 0 ? cut : -1);   // einmal unterbrochen
            })) {
                DirStore store = new DirStore("forms-" + rule);
                String[] r = runForms(srv, store, "/v.mp4?sig=TOKEN", PAGE_CTX);
                expect(r[0].equals("done") && r[1].equals(k[1]), rule + ": " + r[0] + " " + r[1]);
                expect(srv.requests.get() == n + 1, rule + ": requests " + srv.requests.get());
                expect(java.util.Arrays.equals(fileSha(store.only()), expectedSha(total)), rule + ": sha-256");
                // Fortsetzen in genau der Form, die der Server angenommen hat
                Req ok = srv.seen.get(n - 1), again = srv.seen.get(n);
                expect(("bytes=" + cut + "-" + (total - 1)).equals(again.header("range")) && "\"v\"".equals(again.header("if-range")), rule + ": resume range " + again.header("range"));
                for (String h : new String[] {"user-agent", "referer", "accept", "accept-language"}) {
                    expect(java.util.Objects.equals(ok.header(h), again.header(h)), rule + ": resume differs in " + h);
                }
                // Erste Anfrage unverändert; nie Cookies, Anmeldung oder nachgeahmte Browser-Angaben; jede Anfrage anders
                Req first = srv.seen.get(0);
                expect(first.header("range") == null && first.header("accept") == null && PAGE_CTX.referer.equals(first.header("referer")), rule + ": first request changed");
                java.util.Set<String> shapes = new java.util.HashSet<>();
                for (Req q : srv.seen) {
                    for (String h : q.headers.keySet()) {
                        expect(Arrays.asList("host", "connection", "user-agent", "accept-encoding", "referer", "range", "if-range", "accept", "accept-language").contains(h), rule + ": header " + h);
                    }
                    expect(shapes.add(q.headers.toString()), rule + ": same request twice");
                }
            }
        }
        // Ohne Kontext gibt es weder Referer noch Browser-Kennung wegzulassen: nur die eine Form, die sich unterscheidet
        try (Server srv = new Server((r, out, i) -> deny(out))) {
            DirStore store = new DirStore("forms-plain");
            String[] r = runForms(srv, store, "/v.mp4", RequestContext.NONE);
            expect(r[0].equals("failed:http_403") && r[1].equals("403,403") && srv.requests.get() == 2, "without context: " + r[0] + " " + r[1]);
            store.expectEmpty();
        }
        // HTTPS-Seite, HTTP-Ziel: die Herkunft ging nie mit, also auch keine Form „ohne Herkunft“
        try (Server srv = new Server((r, out, i) -> deny(out))) {
            String[] r = runForms(srv, new DirStore("forms-https"), "/v.mp4", RequestContext.of("https://page.example/", PAGE_CTX.userAgent));
            expect(r[1].equals("403,403,403") && srv.requests.get() == 3 && srv.seen.stream().allMatch(q -> q.header("referer") == null), "https page, http target: " + r[1]);
        }
        // Angenommen im ersten Versuch: kein Feld, keine weitere Anfrage
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            String[] r = runForms(srv, new DirStore("forms-none"), "/v.mp4", PAGE_CTX);
            expect(r[0].equals("done") && r[1].isEmpty() && srv.requests.get() == 1, "accepted at once: " + r[1]);
        }
    }

    static void formsRefused() throws Exception {
        Object[][] cases = {
            {"/always", "403,403,403,403", 4}, {"/busy", "403,429", 2}, {"/part", "403,206,206,403", 4}, {"/page", "403,200,200,403", 4},
            {"/gone", "403,404,404,403", 4}, {"/drop", "403,0,0,403", 4}, {"/multi", "403,206,206,403", 4},
        };
        for (Object[] k : cases) {
            String path = (String) k[0];
            try (Server srv = new Server((r, out, i) -> {
                if (r.header("range") == null) { deny(out); return; }
                switch (path) {
                    case "/busy": head(out, "429 Too Many Requests", "Content-Length: 0", "Retry-After: 0"); return;
                    case "/part": head(out, "206 Partial Content", "Content-Type: video/mp4", "Content-Length: 100", "Content-Range: bytes 0-99/4096"); content(out, 0, 100); return;
                    case "/multi": head(out, "206 Partial Content", "Content-Type: multipart/byteranges; boundary=x", "Content-Length: 100", "Content-Range: bytes 0-99/100"); content(out, 0, 100); return;
                    case "/page": head(out, "200 OK", "Content-Type: text/html", "Content-Length: 100"); content(out, 0, 100); return;
                    case "/gone": head(out, "404 Not Found", "Content-Length: 0"); return;
                    case "/drop": throw new IOException("drop");
                    default: deny(out);
                }
            })) {
                DirStore store = new DirStore("refused-" + path.substring(1));
                String[] r = runForms(srv, store, path, PAGE_CTX);
                expect(r[0].equals("failed:http_403") && r[1].equals(k[1]), path + ": " + r[0] + " " + r[1]);
                expect(srv.requests.get() == (Integer) k[2], path + ": requests " + srv.requests.get());
                expect(store.created.get() == 0, path + ": nothing created");
                store.expectEmpty();
            }
        }
    }

    /** Netzschicht des Systems (Android 14 und neuer) als letzte Form: nur bei HTTPS und nur, wenn alles davor abgewiesen wurde. */
    static void formsSystem() throws Exception {
        File p12 = new File(root.getParentFile(), "server.p12");
        long total = 1 << 20, cut = 300_000;
        java.util.function.Predicate<Req> system = r -> "system".equals(r.header("x-netz"));
        RequestContext ctx = RequestContext.of("https://page.example/", PAGE_CTX.userAgent);
        // Regel des Servers, Antworten je Form, Anfragen bis zur Datei
        Object[][] cases = {{"system", "403,403,403,403,206", 5}, {"system-noref", "403,403,403,403,403,206", 6}, {"player", "403,206", 2}};
        for (Object[] k : cases) {
            String rule = (String) k[0];
            int n = (Integer) k[2];
            AtomicInteger bodies = new AtomicInteger();
            try (Server srv = new Server((r, out, i) -> {
                boolean ok = rule.equals("player") ? r.header("range") != null : system.test(r) && (rule.equals("system") || r.header("referer") == null);
                if (!ok) { deny(out); return; }
                serveFile(r, out, total, "\"v\"", bodies.getAndIncrement() == 0 ? cut : -1);
            }, LocalTestClients.tlsSocket(p12))) {
                DirStore store = new DirStore("forms-" + rule);
                String[] r = runForms(LocalTestClients.system(srv.port(), p12, () -> true), srv, store, "/v.mp4?sig=TOKEN", ctx);
                expect(r[0].equals("done") && r[1].equals(k[1]), rule + ": " + r[0] + " " + r[1]);
                expect(srv.requests.get() == n + 1, rule + ": requests " + srv.requests.get());
                expect(java.util.Arrays.equals(fileSha(store.only()), expectedSha(total)), rule + ": sha-256");
                Req again = srv.seen.get(n);
                expect(("bytes=" + cut + "-" + (total - 1)).equals(again.header("range")) && "\"v\"".equals(again.header("if-range")), rule + ": resume range");
                expect(system.test(again) == !rule.equals("player"), rule + ": resume in another layer");
                for (int i = 0; i < n + 1; i++) {
                    Req q = srv.seen.get(i);
                    expect(system.test(q) == (i >= 4), rule + ": layer of request " + i);
                    for (String h : new String[] {"cookie", "authorization", "origin", "sec-fetch-mode"}) expect(q.header(h) == null, rule + ": " + h);
                }
            }
        }
        // Überall abgewiesen: sechs Anfragen, dann Schluss. Proxy eingetragen: wie ohne diese Schicht
        for (boolean usable : new boolean[] {true, false}) {
            try (Server srv = new Server((r, out, i) -> deny(out), LocalTestClients.tlsSocket(p12))) {
                DirStore store = new DirStore("forms-system-no-" + usable);
                String[] r = runForms(LocalTestClients.system(srv.port(), p12, () -> usable), srv, store, "/v.mp4", ctx);
                expect(r[0].equals("failed:http_403") && r[1].equals(usable ? "403,403,403,403,403,403" : "403,403,403,403") && srv.requests.get() == (usable ? 6 : 4), "refused: " + r[0] + " " + r[1]);
                store.expectEmpty();
            }
        }
        // Unverschlüsselte Adresse: diese Schicht wird gar nicht erst gefragt, der Grund bleibt „abgewiesen“
        try (Server srv = new Server((r, out, i) -> deny(out))) {
            DirStore store = new DirStore("forms-system-http");
            String[] r = runForms(LocalTestClients.system(srv.port(), p12, () -> true), srv, store, "/v.mp4", PAGE_CTX);
            expect(r[0].equals("failed:http_403") && r[1].equals("403,403,403,403") && srv.requests.get() == 4, "plain http: " + r[0] + " " + r[1]);
            store.expectEmpty();
        }
        // Weiterleitung ins eigene Netz auch hier: Ende des Auftrags
        try (Server srv = new Server((r, out, i) -> { if (system.test(r)) head(out, "302 Found", "Location: https://192.168.1.1/v.mp4", "Content-Length: 0"); else deny(out); }, LocalTestClients.tlsSocket(p12))) {
            DirStore store = new DirStore("forms-system-blocked");
            String[] r = runForms(LocalTestClients.system(srv.port(), p12, () -> true), srv, store, "/v.mp4", ctx);
            expect(r[0].startsWith("failed:blocked_") && srv.requests.get() == 5, "blocked: " + r[0] + " " + srv.requests.get());
            store.expectEmpty();
        }
        // Abbruch, während diese Schicht auf Antwort wartet
        try (Server srv = new Server((r, out, i) -> { if (system.test(r)) Thread.sleep(60_000); else deny(out); }, LocalTestClients.tlsSocket(p12))) {
            DirStore store = new DirStore("forms-system-cancel");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.system(srv.port(), p12, () -> true), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip", ctx);
            long until = System.currentTimeMillis() + 10_000;
            while (srv.requests.get() < 5 && System.currentTimeMillis() < until) Thread.sleep(10);
            d.cancel(id);
            expect(ev.await(id, 5_000).equals("cancelled") && srv.requests.get() == 5, "cancelled: " + ev.finished.get(id) + " " + srv.requests.get());
            store.expectEmpty();
        }
    }

    static void formsLimits() throws Exception {
        // Weiterleitung auf ein gesperrtes Ziel in einer weiteren Form: Ende, keine weitere Form
        try (Server srv = new Server((r, out, i) -> {
            if (r.header("range") == null) deny(out);
            else head(out, "302 Found", "Location: http://192.168.1.1/v.mp4", "Content-Length: 0");
        })) {
            DirStore store = new DirStore("forms-blocked");
            String[] r = runForms(srv, store, "/v.mp4", PAGE_CTX);
            expect(r[0].startsWith("failed:blocked_") && srv.requests.get() == 2, "blocked: " + r[0] + " " + srv.requests.get());
            store.expectEmpty();
        }
        // Abbruch, während eine weitere Form auf Antwort wartet: sofort Ende, keine weitere Anfrage
        try (Server srv = new Server((r, out, i) -> { if (r.header("range") == null) deny(out); else Thread.sleep(60_000); })) {
            DirStore store = new DirStore("forms-cancel");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip", PAGE_CTX);
            long until = System.currentTimeMillis() + 5_000;
            while (srv.requests.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
            d.cancel(id);
            expect(ev.await(id, 5_000).equals("cancelled"), "cancelled: " + ev.finished.get(id));
            Thread.sleep(300);
            expect(srv.requests.get() == 2, "no form after cancel: " + srv.requests.get());
            store.expectEmpty();
        }
        // Prozessende mitten in der Datei: Neustart aus dem Tresor beginnt gleich mit der angenommenen Kennung
        long total = 65536;
        java.util.concurrent.atomic.AtomicBoolean stall = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (Server srv = new Server((r, out, i) -> {
            if (!admits("agent", r)) { deny(out); return; }
            if (stall.get()) { head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total, "ETag: \"s\""); content(out, 0, 8); out.flush(); Thread.sleep(60_000); }
            else serveFile(r, out, total, "\"s\"", -1);
        })) {
            SoftSealer key = new SoftSealer();
            java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
            File vdir = new File(root, "vault-forms");
            DirStore store = new DirStore("vault-forms-store");
            DirectDownloads d1 = engine(LocalTestClients.loopback(srv.port()), store, new Events());
            d1.setVault(new SourceVault(vdir, key, now::get));
            String id = newId();
            d1.start(id, srv.url("/v.mp4"), "Clip", PAGE_CTX);
            long until = System.currentTimeMillis() + 5_000;
            while (store.created.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(10);
            DirStore after = new DirStore("vault-forms-after");
            after.journal = store.loadJournal();
            Events ev = new Events();
            DirectDownloads d2 = engine(LocalTestClients.loopback(srv.port()), after, ev);
            d2.setVault(new SourceVault(vdir, key, now::get));
            stall.set(false);
            int before = srv.requests.get();
            expect(before == 4 && d2.resumeStored() == 1, "stored source: " + before);
            expect(ev.await(id, 10_000).equals("done"), "resumed: " + ev.finished.get(id));
            expect(srv.requests.get() == before + 1, "accepted at once after the restart: " + (srv.requests.get() - before));
            expect(java.util.Arrays.equals(fileSha(after.only()), expectedSha(total)), "sha-256 after restart");
            d1.stopAll();
        }
    }

    /** Erster Abruf bricht bei {@code cut} ab und schaltet dabei das Netz ab; danach liefert der Server ab Range. */
    static void offlineThenResume() throws Exception {
        long total = 1 << 20, cut = 300_000;
        Net net = new Net();
        Retry retry = new Retry(net, Retry.Clock.SYSTEM, 1000);
        net.retry = retry;
        try (Server srv = new Server((r, out, i) -> {
            if (i == 0) net.set(false);           // Flugmodus mitten im Download
            serveFile(r, out, total, "\"x\"", i == 0 ? cut : -1);
        })) {
            DirStore store = new DirStore("offline");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            d.setRetry(retry);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            long until = System.currentTimeMillis() + 5_000;
            while (!d.status(id).contains("\"wait\":\"offline\"") && System.currentTimeMillis() < until) Thread.sleep(10);
            expect(d.status(id).contains("\"state\":\"running\"") && d.status(id).contains("\"wait\":\"offline\""), d.status(id));
            Thread.sleep(1_500);                  // länger als alle verkürzten Pausen zusammen
            expect(srv.requests.get() == 1, "no request while offline: " + srv.requests.get());
            expect(ev.all.stream().noneMatch(e -> e.startsWith("finished")), "still running while offline");
            net.set(true);
            expect(ev.await(id, 10_000).equals("done"), "done after network returned");
            expect(srv.requests.get() == 2, "exactly one resume: " + srv.requests.get());
            expect(("bytes=" + cut + "-" + (total - 1)).equals(srv.seen.get(1).header("range")), "range " + srv.seen.get(1).header("range"));
            expect("\"x\"".equals(srv.seen.get(1).header("if-range")), "If-Range");
            expect(!d.status(id).contains("\"wait\""), d.status(id));
            expect(java.util.Arrays.equals(fileSha(store.only()), expectedSha(total)), "sha-256 after resume");
        }
    }

    static void resume503() throws Exception {
        long total = 1 << 20, cut = 200_000;
        try (Server srv = new Server((r, out, i) -> {
            if (i == 1 || i == 2) { head(out, "503 Service Unavailable", "Content-Length: 0"); return; }
            serveFile(r, out, total, "\"x\"", i == 0 ? cut : -1);
        })) {
            DirStore store = new DirStore("resume503");
            expect(run(srv, store, "/v.mp4").equals("done"), "done");
            expect(srv.requests.get() == 4, "requests " + srv.requests.get());
            expect(java.util.Arrays.equals(fileSha(store.only()), expectedSha(total)), "sha-256 after resume");
        }
    }

    static void cancelWhileOffline() throws Exception {
        long total = 1 << 20;
        Net net = new Net();
        Retry retry = new Retry(net, Retry.Clock.SYSTEM, 1000);
        net.retry = retry;
        try (Server srv = new Server((r, out, i) -> { net.set(false); serveFile(r, out, total, "\"x\"", 100_000); })) {
            DirStore store = new DirStore("cancel-offline");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            d.setRetry(retry);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            long until = System.currentTimeMillis() + 5_000;
            while (!d.status(id).contains("\"wait\":\"offline\"") && System.currentTimeMillis() < until) Thread.sleep(10);
            expect(d.status(id).contains("\"wait\":\"offline\""), d.status(id));
            long t0 = System.nanoTime();
            d.cancel(id);
            expect(ev.await(id, 5_000).equals("cancelled"), "cancelled");
            expect((System.nanoTime() - t0) / 1_000_000 < 1_500, "cancel took too long");
            net.set(true);
            Thread.sleep(800);
            expect(srv.requests.get() == 1, "never resumed after cancel: " + srv.requests.get());
            store.expectEmpty();
        }
    }

    static void offlineTooLong() throws Exception {
        long total = 1 << 20;
        Net net = new Net();
        Retry retry = new Retry(net, Retry.Clock.SYSTEM, 100_000);   // höchstens 72 ms ohne Netz
        net.retry = retry;
        try (Server srv = new Server((r, out, i) -> { net.set(false); serveFile(r, out, total, "\"x\"", 100_000); })) {
            DirStore store = new DirStore("offline-long");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            d.setRetry(retry);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            expect(ev.await(id, 10_000).equals("failed:network"), "failed after offline limit");
            expect(srv.requests.get() == 1, "requests " + srv.requests.get());
            store.expectEmpty();
        }
    }

    static void noValidatorNoRetry() throws Exception {
        long total = 1 << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, 100_000))) {
            DirStore store = new DirStore("novalidator");
            expect(run(srv, store, "/v.mp4").equals("failed:network"), "failed");
            expect(srv.requests.get() == 1, "requests " + srv.requests.get());
            store.expectEmpty();
        }
    }

    static void noSpaceBefore() throws Exception {
        long total = 1 << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, -1))) {
            DirStore store = new DirStore("nospace");
            store.free.set(total + DirectDownloads.SPACE_RESERVE_BYTES - 1);
            expect(run(srv, store, "/v.mp4").equals("failed:no_space"), "no space");
            expect(store.created.get() == 0, "nothing created");
            store.free.set(total + DirectDownloads.SPACE_RESERVE_BYTES);
            expect(run(srv, store, "/v.mp4").equals("done"), "exactly enough");
        }
    }

    static void noSpaceDuring() throws Exception {
        long total = 32L << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, null, -1))) {
            DirStore store = new DirStore("nospace2");
            store.freeAfterBytes = 4L << 20;      // anderer Prozess füllt den Speicher
            store.freeLater = 8L << 20;          // Rest (≈ 24 MiB) passt nicht mehr
            expect(run(srv, store, "/v.mp4").equals("failed:no_space"), "no space during");
            expect(store.written.get() < 16L << 20, "stopped early: " + store.written.get());
            expect(store.aborted.get() == 1 && store.committed.get() == 0, "aborted");
            store.expectEmpty();
        }
    }

    static void writeError() throws Exception {
        long total = 4L << 20;
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, total, "\"x\"", -1))) {
            DirStore store = new DirStore("enospc");
            store.failWriteAfter = 1L << 20;
            expect(run(srv, store, "/v.mp4").equals("failed:storage"), "storage");
            expect(srv.requests.get() == 1, "write errors are not resumed");
            store.expectEmpty();
        }
    }

    static void cancelBody() throws Exception {
        long total = 64L << 20;
        try (Server srv = new Server((r, out, i) -> {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total, "ETag: \"x\"");
            content(out, 0, 1 << 20);
            out.flush();
            for (long p = 1 << 20; p < total; p += 1024) { content(out, p, p + 1024); out.flush(); Thread.sleep(5); }
        })) {
            DirStore store = new DirStore("cancel");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            long until = System.currentTimeMillis() + 10_000;
            while (store.written.get() < (1 << 20) && System.currentTimeMillis() < until) Thread.sleep(10);
            expect(store.written.get() >= 1 << 20, "started");
            long t0 = System.nanoTime();
            String c = d.cancel(id);
            expect(c.contains("\"id\":\"" + id + "\""), c);
            String r = ev.await(id, 5_000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            expect(r.equals("cancelled"), r);
            expect(ms < 2_000, "cancel took " + ms + " ms");
            expect(d.status(id).contains("\"state\":\"cancelled\""), d.status(id));
            expect(srv.requests.get() == 1, "no resume after cancel");
            store.expectEmpty();
            until = System.currentTimeMillis() + 5_000;
            while (!srv.open.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20);
            expect(srv.open.isEmpty(), "server connection closed");
            d.stopAll();
        }
    }

    static void cancelHeaders() throws Exception {
        try (Server srv = new Server((r, out, i) -> Thread.sleep(60_000))) {
            DirStore store = new DirStore("cancelhdr");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            long until = System.currentTimeMillis() + 5_000;
            while (srv.requests.get() == 0 && System.currentTimeMillis() < until) Thread.sleep(10);
            expect(srv.requests.get() == 1, "request sent");
            long t0 = System.nanoTime();
            d.cancel(id);
            String r = ev.await(id, 5_000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            expect(r.equals("cancelled"), r);
            expect(ms < 2_000, "cancel took " + ms + " ms");
            expect(store.created.get() == 0, "nothing created");
            d.stopAll();
        }
    }

    static void cancelOther() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            DirStore store = new DirStore("cancelother");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String unknown = newId();
            expect(d.cancel(unknown).contains("\"state\":\"unknown\""), "unknown");
            expect(d.status(unknown).contains("\"state\":\"unknown\""), "unknown status");
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            expect(ev.await(id, 10_000).equals("done"), "done");
            expect(d.cancel(id).contains("\"state\":\"done\""), "cancel after done keeps done");
            expect(store.only().length() == 4096, "file kept");
            d.stopAll();
        }
    }

    static void duplicates() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 65536");
            content(out, 0, 8);
            out.flush();
            Thread.sleep(400);
            content(out, 8, 65536);
        })) {
            DirStore store = new DirStore("dup");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            String a = d.start(id, srv.url("/v.mp4"), "Clip");
            String b = d.start(id, srv.url("/v.mp4"), "Clip");          // wiederholt
            String c = d.start(id, srv.url("/other.mp4"), "Other");      // gleiche Kennung, andere URL
            expect(a.contains("\"state\":\"running\""), a);
            expect(b.contains("\"state\":\"running\"") && c.contains("\"state\":\"running\""), b + c);
            expect(ev.await(id, 10_000).equals("done"), "done");
            String late = d.start(id, srv.url("/v.mp4"), "Clip");        // verspätet
            expect(late.contains("\"state\":\"done\""), late);
            Thread.sleep(200);
            expect(srv.requests.get() == 1, "requests " + srv.requests.get());
            expect(store.files().length == 1 && store.created.get() == 1, "one file");
            d.stopAll();
        }
    }

    /**
     * Ein Server beendet eine ruhende Keep-Alive-Verbindung (Zeitgrenze, HTTP/1.0-Server). Ohne automatische Wiederholung
     * (SafeHttpClient) darf der nächste Download nicht über diese tote Pool-Verbindung laufen (gefunden mit Kadri, C3).
     */
    static void staleIdleConnection() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            serveFile(r, out, 4096, "\"v1\"", -1);
            out.flush();
            Thread.sleep(50);
            throw new IOException("idle close");      // Verbindung nach der Antwort schließen (FIN), ohne "Connection: close"
        })) {
            DirStore store = new DirStore("stale");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);   // EIN Client für alle Aufträge
            for (int n = 0; n < 3; n++) {
                String id = newId();
                d.start(id, srv.url("/s" + n + ".mp4"), "Clip");
                String r = ev.await(id, 10_000);
                expect(r.equals("done"), "download " + n + ": " + r);
                Thread.sleep(300);                    // Server hat die Verbindung inzwischen geschlossen
            }
            expect(srv.requests.get() == 3 && srv.connections.get() == 3, "requests " + srv.requests.get() + ", connections " + srv.connections.get());
            // P4c: die automatische Wiederholung darf eine tote Verbindung nicht verdecken – es gibt nichts zu wiederholen
            expect(ev.waits.isEmpty(), "no retry needed, but paused: " + ev.waits);
            d.stopAll();
        }
    }

    static void awaitGate(CountDownLatch latch) {
        try { expect(latch.await(10, TimeUnit.SECONDS), "schedule gate timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }

    static void parallelRedirectResume() throws Exception {
        CountDownLatch firstBody = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/first.mp4")) {
                head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 65536");
                content(out, 0, 8); out.flush(); firstBody.countDown();
                awaitGate(releaseFirst); content(out, 8, 65536);
            } else if (r.line.contains("/redirect")) {
                head(out, "302 Found", "Location: /resume.mp4", "Content-Length: 0");
            } else {
                serveFile(r, out, 4096, "\"parallel\"", r.rangeStart() < 0 ? 1024 : -1);
            }
        })) {
            DirStore store = new DirStore("parallel-redirect-resume");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            try {
                String first = newId(), second = newId();
                d.start(first, srv.url("/first.mp4"), "First");
                awaitGate(firstBody);
                d.start(second, srv.url("/redirect"), "Second");
                expect(ev.await(second, 10_000).equals("done"), "redirect/resume job failed");
                expect(!ev.finished.containsKey(first), "active job must still be held, not cancelled");
                releaseFirst.countDown();
                expect(ev.await(first, 10_000).equals("done"), "active body interrupted by other job");
                expect(srv.requests.get() == 4, "unexpected retry/request count: " + srv.requests.get());
                expect(srv.seen.stream().filter(r -> r.rangeStart() >= 0).allMatch(r -> "\"parallel\"".equals(r.header("if-range"))), "strong validator missing");
                expect(srv.seen.stream().allMatch(r -> r.header("cookie") == null && r.header("authorization") == null && r.header("referer") == null), "credentials leaked");
                expect(java.util.Arrays.equals(fileSha(new File(store.dir, "First.mp4")), expectedSha(65536)), "first hash");
                expect(java.util.Arrays.equals(fileSha(new File(store.dir, "Second.mp4")), expectedSha(4096)), "second hash");
            } finally { releaseFirst.countDown(); d.stopAll(); }
        }
    }

    static void parallelIdleReturn() throws Exception {
        CountDownLatch firstBody = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        CountDownLatch secondCall = new CountDownLatch(1), releaseSecond = new CountDownLatch(1);
        Map<String, okhttp3.Connection> acquired = new ConcurrentHashMap<>();
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/first.mp4")) {
                head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 4096");
                content(out, 0, 8); out.flush(); firstBody.countDown();
                awaitGate(releaseFirst); content(out, 8, 4096);
            } else serveFile(r, out, 4096, null, -1);
        })) {
            SafeHttpClient http = LocalTestClients.loopback(srv.port());
            LocalTestClients.observe(http, new okhttp3.EventListener() {
                @Override public void callStart(okhttp3.Call call) {
                    if (call.request().url().encodedPath().equals("/second.mp4")) {
                        secondCall.countDown(); awaitGate(releaseSecond);
                    }
                }
                @Override public void connectionAcquired(okhttp3.Call call, okhttp3.Connection connection) {
                    acquired.put(call.request().url().encodedPath(), connection);
                }
            });
            DirStore store = new DirStore("parallel-idle-return");
            Events ev = new Events();
            DirectDownloads d = engine(http, store, ev);
            try {
                String first = newId(), second = newId();
                d.start(first, srv.url("/first.mp4"), "First");
                awaitGate(firstBody);
                Socket firstSocket = srv.open.get(0);
                d.start(second, srv.url("/second.mp4"), "Second");
                awaitGate(secondCall);      // second job has evicted while first connection was active
                releaseFirst.countDown();
                expect(ev.await(first, 10_000).equals("done"), "first job"); // connection returned to pool
                firstSocket.close();       // server closes that now-idle connection, before second acquires
                releaseSecond.countDown();
                String outcome = ev.await(second, 10_000);
                boolean reused = acquired.get("/first.mp4") == acquired.get("/second.mp4");
                expect(outcome.equals("done"), "second=" + outcome + ", reusedClosedConnection=" + reused);
                expect(srv.requests.get() == 2, "exactly one request per job");
                expect(java.util.Arrays.equals(fileSha(new File(store.dir, "Second.mp4")), expectedSha(4096)), "second hash");
            } finally { releaseFirst.countDown(); releaseSecond.countDown(); d.stopAll(); }
        }
    }

    /** P2: Software-AES-GCM für die JVM (App: Android-Keystore). */
    static final class SoftSealer implements SourceVault.Sealer {
        final javax.crypto.SecretKey key;
        SoftSealer() throws Exception { javax.crypto.KeyGenerator g = javax.crypto.KeyGenerator.getInstance("AES"); g.init(256); key = g.generateKey(); }
        @Override public byte[] seal(byte[] aad, byte[] plain) throws java.security.GeneralSecurityException {
            byte[] iv = new byte[12]; new java.security.SecureRandom().nextBytes(iv);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, iv));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plain), out = new byte[12 + ct.length];
            System.arraycopy(iv, 0, out, 0, 12); System.arraycopy(ct, 0, out, 12, ct.length);
            return out;
        }
        @Override public byte[] open(byte[] aad, byte[] sealed) throws java.security.GeneralSecurityException {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, sealed, 0, 12));
            c.updateAAD(aad);
            return c.doFinal(sealed, 12, sealed.length - 12);
        }
    }

    static void vault() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean stall = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<String> etag = new java.util.concurrent.atomic.AtomicReference<>("\"v1-65536\"");
        final long total = 65536;
        try (Server srv = new Server((r, out, i) -> {
            String e = r.line.contains("/plain") ? null : etag.get();
            if (stall.get()) {
                head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total, e == null ? "" : "ETag: " + e);
                content(out, 0, 8); out.flush(); Thread.sleep(60_000);
            } else serveFile(r, out, total, e, -1);
        })) {
            SoftSealer key = new SoftSealer();
            java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
            for (String mode : new String[] {"resume", "changed", "cancel", "plain", "expired"}) {
                stall.set(true);
                etag.set("\"v1-65536\"");
                File vdir = new File(root, "vault-" + mode);
                SourceVault v = new SourceVault(vdir, key, now::get);
                DirStore store = new DirStore("vault-store-" + mode);
                Events ev = new Events();
                DirectDownloads d1 = engine(LocalTestClients.loopback(srv.port()), store, ev);
                d1.setVault(v);
                String id = newId();
                d1.start(id, srv.url(mode.equals("plain") ? "/plain.mp4?sig=TOKEN" : "/s.mp4?sig=TOKEN"), "Tresor " + mode);
                long until = System.currentTimeMillis() + 5_000;
                while (store.created.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(10);
                File rec = new File(vdir, id + ".src");
                if (mode.equals("plain")) expect(!rec.exists(), "plain: no stored source without a strong ETag");
                else {
                    expect(rec.isFile(), mode + ": stored");
                    String raw = new String(Files.readAllBytes(rec.toPath()), StandardCharsets.ISO_8859_1);
                    expect(!raw.contains("127.0.0.1") && !raw.contains("TOKEN") && !raw.contains("s.mp4") && !raw.contains("http") && !raw.contains("Tresor"), "record has no plaintext: " + raw);
                }
                // "Absturz": Journal mitten im Lauf, neue Engine (neuer Prozess) mit demselben Tresor
                DirStore crashed = new DirStore("vault-crashed-" + mode);
                crashed.journal = store.loadJournal();
                Events ev2 = new Events();
                DirectDownloads d2 = engine(LocalTestClients.loopback(srv.port()), crashed, ev2);
                d2.setVault(new SourceVault(vdir, key, now::get));
                expect(d2.status(id).contains("\"state\":\"interrupted\""), mode + ": interrupted after restart " + d2.status(id));
                stall.set(false);
                int req = srv.requests.get();
                if (mode.equals("resume")) {
                    expect(d2.canResumeStored(id) && d2.resumeStored() == 1, "resume: started");
                    expect(ev2.await(id, 20_000).equals("done"), "resume: done");
                    File[] fs = crashed.dir.listFiles((dd, n) -> n.endsWith(".mp4"));
                    expect(fs != null && fs.length == 1 && fs[0].length() == total && fs[0].getName().startsWith("Tresor resume"), "resume: exact file with the stored name");
                    expect(!rec.exists(), "resume: stored source deleted after success");
                } else if (mode.equals("changed")) {
                    etag.set("\"v2-65536\"");
                    expect(d2.resumeStored() == 1, "changed: started");
                    expect(ev2.await(id, 20_000).equals("failed:changed"), "changed: failed:changed");
                    File[] fs = crashed.dir.listFiles((dd, n) -> n.endsWith(".mp4"));
                    expect(fs == null || fs.length == 0, "changed: nothing published");
                    expect(!rec.exists(), "changed: stored source deleted");
                } else if (mode.equals("cancel")) {
                    d2.cancel(id);
                    expect(!rec.exists() && d2.resumeStored() == 0 && srv.requests.get() == req, "cancel: deleted at once, never resumed, no request");
                } else if (mode.equals("plain")) {
                    expect(d2.resumeStored() == 0 && srv.requests.get() == req, "plain: nothing to resume");
                } else {
                    now.addAndGet(SourceVault.MAX_AGE_MS);
                    expect(d2.resumeStored() == 0 && srv.requests.get() == req && !rec.exists(), "expired: not resumed, deleted");
                }
                d1.stopAll();
                d2.stopAll();
            }
        }
    }

    static void journal() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/slow")) { head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 65536"); content(out, 0, 8); out.flush(); Thread.sleep(60_000); }
            else serveFile(r, out, 4096, null, -1);
        })) {
            DirStore store = new DirStore("journal");
            Events ev = new Events();
            DirectDownloads d1 = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String done = newId(), running = newId();
            d1.start(done, srv.url("/v.mp4"), "Clip");
            expect(ev.await(done, 10_000).equals("done"), "done");
            d1.start(running, srv.url("/slow"), "Slow");
            long until = System.currentTimeMillis() + 5_000;
            while (srv.requests.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
            // "Absturz": Journal steht auf running; neue Engine liest es ein.
            byte[] snapshot = store.loadJournal();
            expect(new String(snapshot, StandardCharsets.US_ASCII).contains(running + " RUNNING"), "journal running");
            DirStore crashed = new DirStore("journal2");
            crashed.journal = snapshot;
            Events ev2 = new Events();
            DirectDownloads d2 = engine(LocalTestClients.loopback(srv.port()), crashed, ev2);
            expect(d2.status(done).contains("\"state\":\"done\""), d2.status(done));
            expect(d2.status(running).contains("\"state\":\"interrupted\""), d2.status(running));
            int before = srv.requests.get();
            expect(d2.start(done, srv.url("/v.mp4"), "Clip").contains("\"state\":\"done\""), "late start after restart");
            expect(d2.start(running, srv.url("/slow"), "Slow").contains("\"state\":\"interrupted\""), "interrupted is final");
            Thread.sleep(200);
            expect(srv.requests.get() == before, "no request after restart");
            expect(!new String(crashed.loadJournal(), StandardCharsets.US_ASCII).contains("RUNNING"), "journal rewritten");
            d1.stopAll();
            d2.stopAll();
            expect(ev.await(running, 5_000).equals("cancelled"), "stopAll");
        }
        // Begrenzung: höchstens JOURNAL_MAX Einträge, älteste beendete fallen heraus.
        try (Server srv = new Server((r, out, i) -> head(out, "404 Not Found", "Content-Length: 0"))) {
            DirStore store = new DirStore("journal-cap");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String first = null;
            for (int k = 0; k < DirectDownloads.JOURNAL_MAX + 10; k++) {
                String id = newId();
                if (first == null) first = id;
                d.start(id, srv.url("/x"), "x");
                ev.await(id, 10_000);
            }
            String[] lines = new String(store.loadJournal(), StandardCharsets.US_ASCII).split("\n");
            expect(lines.length - 1 <= DirectDownloads.JOURNAL_MAX, "journal size " + lines.length);
            expect(d.status(first).contains("unknown"), "oldest dropped");
            d.stopAll();
        }
    }

    static void journalFailure() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            DirStore store = new DirStore("journalfail");
            store.failJournal = true;
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            String r = d.start(id, srv.url("/v.mp4"), "Clip");
            expect(r.contains("\"state\":\"busy\""), r);
            Thread.sleep(300);
            expect(srv.connections.get() == 0, "nothing fetched without durable record");
            expect(d.status(id).contains("unknown"), "not recorded");
            d.stopAll();
        }
    }

    static void corruptJournal() throws Exception {
        for (String j : new String[] {"garbage", "mp4-jobs-v1\nzz RUNNING 0 0 x", "mp4-jobs-v1\n" + "0".repeat(32) + " NOPE 0 0 x"}) {
            DirStore store = new DirStore("corrupt-" + Math.abs(j.hashCode()));
            store.journal = j.getBytes(StandardCharsets.US_ASCII);
            try {
                engine(LocalTestClients.strict(), store, new Events());
                throw new AssertionError("accepted corrupt journal: " + j);
            } catch (IOException | IllegalArgumentException expected) {
                // Dienst startet keine Downloads mit unklarem Journal (sonst wären Doppelstarts möglich).
            }
        }
    }

    static void parallelLimit() throws Exception {
        Object gate = new Object();
        boolean[] open = {false};
        try (Server srv = new Server((r, out, i) -> {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 4096");
            content(out, 0, 8);
            out.flush();
            synchronized (gate) { while (!open[0]) gate.wait(); }
            content(out, 8, 4096);
        })) {
            DirStore store = new DirStore("parallel");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String a = newId(), b = newId(), c = newId();
            d.start(a, srv.url("/a"), "A");
            d.start(b, srv.url("/b"), "B");
            String third = d.start(c, srv.url("/c"), "C");
            expect(third.contains("\"state\":\"busy\"") && third.contains("\"ok\":false"), third);
            expect(d.status(c).contains("unknown"), "busy is not recorded");
            long until = System.currentTimeMillis() + 5_000;
            while (srv.requests.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
            Thread.sleep(200);
            expect(srv.requests.get() == 2, "only two requests: " + srv.requests.get());
            synchronized (gate) { open[0] = true; gate.notifyAll(); }
            expect(ev.await(a, 10_000).equals("done") && ev.await(b, 10_000).equals("done"), "both done");
            d.start(c, srv.url("/c"), "C");
            expect(ev.await(c, 10_000).equals("done"), "third later");
            d.stopAll();
        }
    }

    static void blocked() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            DirStore store = new DirStore("blocked");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.strict(), store, ev);
            String[][] cases = {
                {"http://127.0.0.1:" + srv.port() + "/v.mp4", "blocked_"},
                {"http://127.0.0.1/v.mp4", "blocked_address"},
                {"http://localhost/v.mp4", "blocked_host_name"},
                {"http://10.0.0.1/v.mp4", "blocked_address"},
                {"http://169.254.169.254/latest/meta-data", "blocked_address"},
                {"http://[::1]/v.mp4", "blocked_address"},
                {"http://[::ffff:192.168.1.1]/v.mp4", "blocked_address"},
                {"http://2130706433/v.mp4", "blocked_"},
                {"http://router.lan/v.mp4", "blocked_host_name"},
                {"ftp://example.com/v.mp4", "blocked_bad_url"},
                {"http://user:pw@example.com/v.mp4", "blocked_credentials_in_url"},
                {"http://example.com:8080/v.mp4", "blocked_port"},
                {"file:///sdcard/x.mp4", "blocked_"},
            };
            for (String[] c : cases) {
                String id = newId();
                d.start(id, c[0], "x");
                String r = ev.await(id, 10_000);
                expect(r.startsWith("failed:" + c[1]), c[0] + " -> " + r);
            }
            expect(srv.connections.get() == 0, "server contacted " + srv.connections.get() + " times");
            expect(store.created.get() == 0, "nothing created");
            d.stopAll();
        }
    }

    static void blockedRedirect() throws Exception {
        try (Server second = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1));
             Server first = new Server((r, out, i) -> head(out, "302 Found", "Location: http://127.0.0.1:" + second.port() + "/v.mp4", "Content-Length: 0"))) {
            DirStore store = new DirStore("redirect");
            String r = run(first, store, "/start");
            expect(r.startsWith("failed:blocked_"), r);
            expect(first.requests.get() == 1, "one request, no retry");
            expect(second.connections.get() == 0, "redirect target contacted");
            store.expectEmpty();
        }
    }

    static void noUrlLeak() throws Exception {
        long total = 2L << 20;
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/fail")) { serveFile(r, out, total, null, 100_000); return; }
            serveFile(r, out, total, "\"x\"", i == 0 ? 500_000 : -1);
        })) {
            DirStore store = new DirStore("leak");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            List<String> responses = new ArrayList<>();
            String a = newId(), b = newId();
            responses.add(d.start(a, srv.url("/media/SECRETPATH.mp4?sig=SECRETTOKEN"), "Clip"));
            expect(ev.await(a, 10_000).equals("done"), "done");
            responses.add(d.start(b, srv.url("/fail/SECRETPATH.mp4?sig=SECRETTOKEN"), "Clip"));
            expect(ev.await(b, 10_000).equals("failed:network"), "fail");
            responses.add(d.status(a));
            responses.add(d.status(b));
            responses.add(d.cancel(a));
            List<String> everything = new ArrayList<>(responses);
            everything.addAll(ev.all);
            everything.add(new String(store.loadJournal(), StandardCharsets.US_ASCII));
            everything.addAll(java.util.Arrays.asList(store.files()));
            for (String s : everything) {
                for (String secret : new String[] {"SECRET", "dl.example", "http", "sig=", String.valueOf(srv.port())}) {
                    expect(!s.contains(secret), "leak of " + secret + " in: " + s);
                }
            }
            d.stopAll();
        }
    }

    static void noCredentials() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            DirStore store = new DirStore("creds");
            expect(run(srv, store, "/v.mp4").equals("done"), "done");
            Req r = srv.seen.get(0);
            for (String h : new String[] {"cookie", "cookie2", "authorization", "proxy-authorization", "referer", "origin"}) {
                expect(r.header(h) == null, "sent " + h);
            }
            expect("identity".equals(r.header("accept-encoding")), "identity");
        }
    }

    static void stopAll() throws Exception {
        try (Server srv = new Server((r, out, i) -> { head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 65536"); content(out, 0, 8); out.flush(); Thread.sleep(60_000); })) {
            DirStore store = new DirStore("stopall");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String a = newId();
            d.start(a, srv.url("/a"), "A");
            long until = System.currentTimeMillis() + 5_000;
            while (store.created.get() == 0 && System.currentTimeMillis() < until) Thread.sleep(10);
            d.stopAll();
            expect(ev.await(a, 5_000).equals("cancelled"), "cancelled");
            expect(d.start(newId(), srv.url("/b"), "B").contains("busy"), "no start after stop");
            store.expectEmpty();
            d.serviceStarted();                                    // Dienst-Neustart im selben Prozess
            expect(d.status(a).contains("cancelled"), "state kept");
            expect(d.start(a, srv.url("/a"), "A").contains("cancelled"), "old id stays final");
        }
    }

    static void names() {
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle(null)).equals("Video.mp4"), "default");
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle("../../etc/passwd")).equals("etcpasswd.mp4"),
            DirectDownloads.fileName(DirectDownloads.displayTitle("../../etc/passwd")));
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle("Urlaub 2026 (Teil 1)")).equals("Urlaub 2026 (Teil 1).mp4"), "plain");
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle("a<b>:c|d?*")).equals("abcd.mp4"), "reserved chars");
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle("....")).equals("Video.mp4"), "dots only");
        expect(DirectDownloads.displayTitle("x".repeat(500)).length() == 80, "length cap");
        expect(DirectDownloads.fileName(DirectDownloads.displayTitle("Ünïcødé")).equals("Ünïcødé.mp4"), "unicode letters kept");
    }

    static void ifRangeHonoured() throws Exception {
        long total = 1 << 20;
        String[] current = {"\"v1\""};
        try (Server srv = new Server((r, out, i) -> {
            String tag = current[0];
            current[0] = "\"v2\"";                         // Darstellung ändert sich nach der ersten Antwort
            serveFile(r, out, total, tag, i == 0 ? 300_000 : -1);
        })) {
            DirStore store = new DirStore("ifrange");
            String r = run(srv, store, "/v.mp4");
            expect(r.equals("failed:range_ignored"), r);
            expect(srv.requests.get() == 2, "requests " + srv.requests.get());
            expect("\"v1\"".equals(srv.seen.get(1).header("if-range")), "If-Range carries the first ETag");
            store.expectEmpty();
        }
    }

    static void etagSyntax() throws Exception {
        for (String tag : new String[] {"abc", "\"a b\"", "W/\"x\"", "\"x", "w/\"x\"", "\"a\"\"b\""}) {
            long total = 1 << 20;
            try (Server srv = new Server((r, out, i) -> {
                head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total, "ETag: " + tag);
                content(out, 0, 200_000);
                out.flush();
                throw new IOException("cut");
            })) {
                DirStore store = new DirStore("etag-" + Math.abs(tag.hashCode()));
                String r = run(srv, store, "/v.mp4");
                expect(r.equals("failed:network") && srv.requests.get() == 1, tag + " -> " + r + " / " + srv.requests.get());
                store.expectEmpty();
            }
        }
        expect(SafeHttpClient.isStrongEtag("\"abc\"") && SafeHttpClient.isStrongEtag("\"\""), "strong");
        expect(!SafeHttpClient.isStrongEtag("W/\"abc\"") && !SafeHttpClient.isStrongEtag(null) && !SafeHttpClient.isStrongEtag("\"\u00e4\""), "weak/invalid");
    }

    static void contentEncoding() throws Exception {
        try (Server srv = new Server((r, out, i) -> {
            head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 4096", "Content-Encoding: gzip");
            content(out, 0, 4096);
        })) {
            DirStore store = new DirStore("encoding");
            expect(run(srv, store, "/v.mp4").equals("failed:encoding"), "gzip");
            expect(store.created.get() == 0, "nothing created");
        }
        expect(DirectDownloads.identityEncoding(null) && DirectDownloads.identityEncoding("identity") && DirectDownloads.identityEncoding(" Identity "), "identity");
        expect(!DirectDownloads.identityEncoding("br") && !DirectDownloads.identityEncoding("gzip, identity"), "encodings");
    }

    static void storagePermission() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 4096, null, -1))) {
            DirStore store = new DirStore("permission");
            store.writable = false;
            expect(run(srv, store, "/v.mp4").equals("failed:storage_permission"), "permission");
            expect(srv.connections.get() == 0, "network contacted without storage permission");
            expect(store.created.get() == 0, "nothing created");
            store.writable = true;
            expect(run(srv, store, "/v.mp4").equals("done"), "after grant");
        }
    }

    static void crashRecovery() throws Exception {
        long total = 256 << 10;
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/slow")) { head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: " + total); content(out, 0, 8); out.flush(); Thread.sleep(60_000); }
            else serveFile(r, out, total, null, -1);
        })) {
            // (a) Absturz nach dem Veröffentlichen, bevor "DONE" im Journal stand: Datei vorhanden -> fertig.
            DirStore store = new DirStore("crash-a");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4"), "Clip");
            expect(ev.await(id, 10_000).equals("done"), "done");
            d.stopAll();
            String atCommit = new String(store.journalAtCommit, StandardCharsets.US_ASCII);
            expect(atCommit.startsWith("mp4-jobs-v2\n") && atCommit.contains(id + " RUNNING ") && !atCommit.endsWith(" -"), "journal at commit: " + atCommit);
            store.journal = store.journalAtCommit;
            DirectDownloads after = engine(LocalTestClients.loopback(srv.port()), store, new Events());
            expect(after.status(id).contains("\"state\":\"done\"") && after.status(id).contains("\"bytes\":" + total), after.status(id));
            int before = srv.requests.get();
            expect(after.start(id, srv.url("/v.mp4"), "Clip").contains("\"state\":\"done\""), "late start");
            expect(srv.requests.get() == before, "no new request");
            expect(!new String(store.journal, StandardCharsets.US_ASCII).contains("RUNNING"), "journal rewritten as done");
            after.stopAll();
            // (c) Prüfung der Ablage scheitert: sicher "interrupted", nie ungeprüft "done".
            store.journal = store.journalAtCommit;
            store.failPublishedCheck = true;
            DirectDownloads unsure = engine(LocalTestClients.loopback(srv.port()), store, new Events());
            expect(unsure.status(id).contains("\"state\":\"interrupted\""), unsure.status(id));
            unsure.stopAll();

            // (b) Absturz während des Schreibens: Verweis steht im Journal, Datei nie veröffentlicht -> unterbrochen.
            DirStore store2 = new DirStore("crash-b");
            Events ev2 = new Events();
            DirectDownloads d2 = engine(LocalTestClients.loopback(srv.port()), store2, ev2);
            String id2 = newId();
            d2.start(id2, srv.url("/slow"), "Slow");
            long until = System.currentTimeMillis() + 5_000;
            while ((store2.journal == null || !new String(store2.journal, StandardCharsets.US_ASCII).matches("(?s).*" + id2 + " RUNNING \\S+ \\S+ \\S* [A-Za-z0-9_-]+.*"))
                   && System.currentTimeMillis() < until) Thread.sleep(10);
            byte[] crashed = store2.loadJournal();
            d2.cancel(id2);                                  // der "abgestürzte" Prozess räumt nichts mehr auf …
            expect(ev2.await(id2, 5_000).equals("cancelled"), "cancelled");
            store2.journal = crashed;                         // … und hinterlässt dieses Journal
            DirectDownloads after2 = engine(LocalTestClients.loopback(srv.port()), store2, new Events());
            expect(after2.status(id2).contains("\"state\":\"interrupted\""), after2.status(id2));
            after2.stopAll();
            d2.stopAll();
        }
        // (d) Journal v1 (vor diesem Schritt) bleibt lesbar; laufend -> unterbrochen.
        DirStore v1 = new DirStore("journal-v1");
        String a = newId(), b = newId();
        v1.journal = ("mp4-jobs-v1\n" + a + " DONE 10 10 \n" + b + " RUNNING 5 10 ").getBytes(StandardCharsets.US_ASCII);
        DirectDownloads e1 = engine(LocalTestClients.strict(), v1, new Events());
        expect(e1.status(a).contains("done") && e1.status(b).contains("interrupted"), "v1");
        e1.stopAll();
        // (e) beschädigter Verweis: sicher fehlschlagen (keine Downloads statt unklarer Zustände).
        DirStore bad = new DirStore("journal-bad-ref");
        bad.journal = ("mp4-jobs-v2\n" + newId() + " RUNNING 5 10  !!!").getBytes(StandardCharsets.US_ASCII);
        try { engine(LocalTestClients.strict(), bad, new Events()); throw new AssertionError("accepted bad ref"); }
        catch (IOException expected) { }
    }

    static void journalFailureAfterCreate() throws Exception {
        try (Server srv = new Server((r, out, i) -> serveFile(r, out, 1 << 20, null, -1))) {
            DirStore store = new DirStore("journal-after-create");
            store.failJournalAfterSaves = 1;                 // Start vermerkt, Verweis nicht mehr
            String r = run(srv, store, "/v.mp4");
            expect(r.equals("failed:storage"), r);
            expect(store.created.get() == 1 && store.aborted.get() == 1 && store.committed.get() == 0, "aborted");
            store.expectEmpty();
        }
    }

    // ------------------------------------------------------------------ Referer der Seitenherkunft (Server verlangt ihn)

    static final String PAGE = "http://site.example/";
    static final String BROWSER_UA = "Mozilla/5.0 (Linux; Android 15; SM-S931B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36";

    /** Wie ein CDN mit Hotlink-Schutz: ohne den Referer der Seitenherkunft 404, sonst die Datei (mit Abbruch-Option). */
    static void guarded(Req r, OutputStream out, long total, String etag, long cutAt) throws IOException {
        if (!PAGE.equals(r.header("referer"))) { head(out, "404 Not Found", "Content-Length: 0"); return; }
        serveFile(r, out, total, etag, cutAt);
    }

    static void refererRequired() throws Exception {
        long total = 3L << 20;
        RequestContext ctx = RequestContext.of(PAGE, BROWSER_UA);
        // 1) ohne Kontext (bisheriger Weg): 404, genau ein Abruf, nichts gespeichert, Helfer-UA, kein Referer
        try (Server srv = new Server((r, out, i) -> guarded(r, out, total, "\"g\"", -1))) {
            DirStore store = new DirStore("referer-none");
            expect(run(srv, store, "/v.mp4").equals("failed:http_404"), "without referer must be 404");
            expect(srv.requests.get() == 1 && srv.seen.get(0).header("referer") == null, "no referer without context");
            expect(srv.seen.get(0).header("user-agent").startsWith("Helper/"), "helper UA without context");
            store.expectEmpty();
        }
        // 2) mit Kontext: 200, Datei exakt; Unterbrechung -> Fortsetzung mit Range/If-Range UND Referer; nie Cookie/Authorization
        try (Server srv = new Server((r, out, i) -> guarded(r, out, total, "\"g\"", i == 0 ? 1 << 20 : -1))) {
            DirStore store = new DirStore("referer-ok");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/v.mp4?sig=x"), "Clip", ctx);
            expect(ev.await(id, 60_000).equals("done"), "with referer: " + ev.finished.get(id));
            d.stopAll();
            expect(srv.requests.get() == 2 && srv.seen.get(1).header("range") != null, "resumed once: " + srv.requests.get());
            for (Req r : srv.seen) {
                expect(PAGE.equals(r.header("referer")), "referer on every request: " + r.header("referer"));
                expect(BROWSER_UA.equals(r.header("user-agent")), "browser UA on every request");
                expect(r.header("cookie") == null && r.header("authorization") == null, "no credentials");
            }
            expect(java.util.Arrays.equals(fileSha(store.only()), expectedSha(total)), "sha-256");
        }
        // 3) Weiterleitung auf einen anderen Host: dort ohne Referer (UA bleibt); Fortsetzung am Ziel ebenfalls ohne Referer
        try (Server srv = new Server((r, out, i) -> {
            String host = r.header("host");
            if (r.line.contains("/hop")) { guardedRedirect(r, out, "http://cdn.example:" + host.substring(host.indexOf(':') + 1) + "/v.mp4"); return; }
            serveFile(r, out, total, "\"x\"", r.rangeStart() < 0 ? 1 << 20 : -1);   // anderer Host verlangt keinen Referer
        })) {
            DirStore store = new DirStore("referer-cross");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String id = newId();
            d.start(id, srv.url("/hop"), "Clip", ctx);
            expect(ev.await(id, 60_000).equals("done"), "cross-host: " + ev.finished.get(id));
            d.stopAll();
            expect(srv.requests.get() == 3, "hop, target, resume: " + srv.requests.get());
            expect(PAGE.equals(srv.seen.get(0).header("referer")), "first host gets the referer");
            expect(srv.seen.get(1).header("referer") == null && srv.seen.get(2).header("referer") == null, "never forwarded to another host");
            expect(srv.seen.get(1).header("host").startsWith("cdn.example") && srv.seen.get(2).header("host").startsWith("cdn.example"), "target host");
            expect(srv.seen.stream().allMatch(r -> BROWSER_UA.equals(r.header("user-agent"))), "browser UA on all hops");
        }
        // 4) Weiterleitung auf demselben Host: Referer bleibt; HTTPS-Seite -> HTTP-Ziel: kein Referer (Herabstufung)
        try (Server srv = new Server((r, out, i) -> {
            if (r.line.contains("/same")) { head(out, "302 Found", "Location: /v.mp4", "Content-Length: 0"); return; }
            guarded(r, out, 4096, null, -1);
        })) {
            DirStore store = new DirStore("referer-same");
            Events ev = new Events();
            DirectDownloads d = engine(LocalTestClients.loopback(srv.port()), store, ev);
            String a = newId(), b = newId();
            d.start(a, srv.url("/same"), "Same", ctx);
            expect(ev.await(a, 30_000).equals("done"), "same-host redirect keeps referer: " + ev.finished.get(a));
            d.start(b, srv.url("/v.mp4"), "Down", RequestContext.of("https://site.example/", null));
            expect(ev.await(b, 30_000).equals("failed:http_404"), "https referer must not go to http: " + ev.finished.get(b));
            d.stopAll();
            expect(srv.seen.get(2).header("referer") == null && srv.seen.get(2).header("user-agent").startsWith("Helper/"), "no referer on downgrade, helper UA without ua");
        }
        // 5) Fortsetzung nach Prozessende aus dem verschlüsselten Tresor: Kontext kommt mit (Datensatz ohne Klartext)
        java.util.concurrent.atomic.AtomicBoolean stall = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (Server srv = new Server((r, out, i) -> {
            if (!PAGE.equals(r.header("referer"))) { head(out, "404 Not Found", "Content-Length: 0"); return; }
            if (stall.get()) { head(out, "200 OK", "Content-Type: video/mp4", "Content-Length: 65536", "ETag: \"t\""); content(out, 0, 8); out.flush(); Thread.sleep(60_000); }
            else serveFile(r, out, 65536, "\"t\"", -1);
        })) {
            SoftSealer key = new SoftSealer();
            File vdir = new File(root, "vault-referer");
            DirStore store = new DirStore("vault-referer-store");
            Events ev = new Events();
            DirectDownloads d1 = engine(LocalTestClients.loopback(srv.port()), store, ev);
            d1.setVault(new SourceVault(vdir, key, () -> 1_000_000L));
            String id = newId();
            d1.start(id, srv.url("/s.mp4"), "Tresor", ctx);
            long until = System.currentTimeMillis() + 5_000;
            File rec = new File(vdir, id + ".src");
            while (!rec.isFile() && System.currentTimeMillis() < until) Thread.sleep(10);
            expect(rec.isFile(), "stored");
            String raw = new String(Files.readAllBytes(rec.toPath()), StandardCharsets.ISO_8859_1);
            expect(!raw.contains("site.example") && !raw.contains("Mozilla"), "record has no plaintext context");
            DirStore crashed = new DirStore("vault-referer-crashed");
            crashed.journal = store.loadJournal();
            Events ev2 = new Events();
            DirectDownloads d2 = engine(LocalTestClients.loopback(srv.port()), crashed, ev2);
            d2.setVault(new SourceVault(vdir, key, () -> 1_000_000L));
            stall.set(false);
            int before = srv.requests.get();
            expect(d2.resumeStored() == 1, "resume started");
            expect(ev2.await(id, 20_000).equals("done"), "stored resume with referer: " + ev2.finished.get(id));
            for (int k = before; k < srv.seen.size(); k++) {
                expect(PAGE.equals(srv.seen.get(k).header("referer")) && BROWSER_UA.equals(srv.seen.get(k).header("user-agent")), "stored context used");
            }
            d1.stopAll(); d2.stopAll();
        }
    }

    static void guardedRedirect(Req r, OutputStream out, String location) throws IOException {
        if (!PAGE.equals(r.header("referer"))) { head(out, "404 Not Found", "Content-Length: 0"); return; }
        head(out, "302 Found", "Location: " + location, "Content-Length: 0");
    }
}
