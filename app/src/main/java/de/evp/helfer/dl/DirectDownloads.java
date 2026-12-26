package de.evp.helfer.dl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.evp.helfer.ControlCommands;
import de.evp.helfer.net.NetBlockedException;
import de.evp.helfer.net.RequestContext;
import de.evp.helfer.net.SafeHttpClient;
import de.evp.helfer.net.SafeResponse;

/**
 * Direkte Downloads öffentlich erreichbarer MP4-Dateien (Phase C2). Einziger Netzwerkweg: {@link SafeHttpClient};
 * eine abgelehnte Sicherheitsprüfung beendet den Auftrag (kein anderer Abrufweg existiert in dieser Klasse).
 *
 * <ul>
 *   <li>Auftragskennung vom Browser (32 Hex): ein Start je Kennung, auch über Neustarts (Journal). Ein wiederholter
 *       oder verspäteter dlstart liefert den bekannten Zustand und startet nichts.</li>
 *   <li>Höchstens {@link #MAX_PARALLEL} gleichzeitig; darüber "busy" (nicht vermerkt, später erneut möglich).</li>
 *   <li>Prüft Status 200, Content-Length (Pflicht, ≤ Grenze), Content-Type, MP4-Signatur, freien Speicher vor und
 *       während des Downloads und die empfangene Menge (genau Content-Length).</li>
 *   <li>Unterbrechung: Fortsetzen nur mit starkem ETag (If-Range, starker Vergleich), Status 206 und exakt passendem
 *       Content-Range; höchstens {@link #MAX_RESUMES}-mal; sonst Fehler und Entfernen des Unfertigen.</li>
 *   <li>P4c: vor jedem erneuten Verbindungsaufbau (Fortsetzen oder erster Abruf nach Netzfehler bzw. 408/429/5xx)
 *       wartet der Auftrag mit wachsender Pause ({@link Retry}); ohne Netz ohne Anfragen, bis es zurück ist. Nie nach
 *       Abbruch, Sicherheitsprüfung, 401/403/404/410, geänderter Datei oder ohne starken ETag.</li>
 *   <li>Weist der Server den ersten Abruf mit 403 ab, folgt dieselbe Adresse höchstens fünfmal in anderer Form ({@link Form}),
 *       jede genau einmal und ohne Pause; danach ist der Auftrag endgültig abgewiesen. Nie mit Cookies oder Anmeldung,
 *       nie nach einer Sicherheitsprüfung, nie bei 401/404/410 und nie mitten in einer Datei.</li>
 *   <li>Abbruch jederzeit (auch während Verbindungsaufbau); jedes Ende ohne Erfolg entfernt das Unfertige.</li>
 *   <li>Antworten, Journal und Rückmeldungen enthalten nie die URL.</li>
 * </ul>
 */
public final class DirectDownloads implements ControlCommands.DownloadControl {
    public static final int MAX_PARALLEL = 2;
    public static final int MAX_RESUMES = Retry.MAX_ATTEMPTS;
    public static final long MAX_FILE_BYTES = 16L << 30;
    public static final long SPACE_RESERVE_BYTES = 64L << 20;
    static final int JOURNAL_MAX = 256;
    static final long SPACE_RECHECK_BYTES = 8L << 20;
    static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d{1,19})-(\\d{1,19})/(\\d{1,19})");

    /** Rückmeldungen für Benachrichtigungen: nie mit URL. */
    public interface Listener {
        void progress(String id, String title, long bytes, long total);
        /**
         * P4c-3: Fortschritt mit verlässlichem Zähler/Nenner ({@link Progress}). Ohne eigene Umsetzung geht er an
         * {@link #progress(String, String, long, long)} – mit der exakten Größe oder -1, nie mit einer Schätzung.
         */
        default void progress(String id, String title, Progress p) { progress(id, title, p.bytes, p.total); }
        /** {@code saved}: Verweis der Ablage bei "done", sonst null. */
        void finished(String id, String title, String state, String reason, Object saved);
        /** P4c-3: wie oben, bei "done" mit der exakten Größe der veröffentlichten Datei (sonst -1). */
        default void finished(String id, String title, String state, String reason, Object saved, long size) { finished(id, title, state, reason, saved); }
        /** P4c: Auftrag wartet auf Netz bzw. auf den nächsten automatischen Versuch ({@link Retry.Wait#NONE}: geht weiter). */
        default void waiting(String id, String title, Retry.Wait wait) {}
    }

    enum State { RUNNING, DONE, FAILED, CANCELLED, INTERRUPTED }

    static final class Job {
        final String id;
        final String title;
        volatile State state = State.RUNNING;
        volatile long bytes, total = -1;
        volatile String reason = "";
        volatile String ref;      // Verweis der Ablage (Journal), nie die URL
        volatile String cause = "";   // nur Diagnose (Tests/Logs): Ausnahmeklasse eines Ablagefehlers, nie im Status/Kanal
        volatile Retry.Wait wait = Retry.Wait.NONE;   // P4c: wartet gerade auf Netz bzw. auf den nächsten Versuch
        // P2: Fortsetzen aus der gespeicherten Quelle – nur dieselbe Darstellung (starker ETag und exakte Länge)
        volatile String expectEtag;
        volatile long expectTotal = -1;
        final SafeHttpClient.Cancellation cancel = new SafeHttpClient.Cancellation();
        // Anfragekontext dieses Auftrags (Referer der Seitenherkunft, Browser-User-Agent) – nie Cookies/Authorization
        volatile RequestContext context = RequestContext.NONE;
        // Form, in der der Server die Datei herausgab (auch das Fortsetzen nutzt sie); null = erste Form
        volatile Form form;
        volatile String tries = "";   // Antwortcodes je Form nach einer Abweisung ("403,403,200"), 0 = keine Antwort
        Job(String id, String title) { this.id = id; this.title = title; }
    }

    /**
     * Weitere Formen desselben Abrufs nach einer Abweisung (403), in dieser Reihenfolge. Es bleibt dieselbe Adresse mit denselben
     * Prüfungen; geändert wird nur, wie die Anfrage aussieht. Manche Server geben eine öffentliche Datei nur einem Abruf, wie ihn
     * ein Videoplayer stellt (Bereich ab 0, HTTP/2), andere nur ohne fremde Seitenherkunft, wieder andere weisen eine
     * Browser-Kennung ohne Browser ab und lassen die App unter ihrem eigenen Namen zu. Zuletzt folgt, wo es sie gibt, die Netzschicht
     * von Android selbst: Manche Server erkennen schon am Verbindungsaufbau, dass kein Browser fragt.
     */
    public enum Form {
        /** wie ein Videoplayer ({@link SafeHttpClient#likePlayer()}, {@code Range: bytes=0-}) */
        PLAYER,
        /** ebenso, ohne die Herkunft der Seite */
        PLAYER_NO_REFERER,
        /** wie beim ersten Mal, aber unter der eigenen Kennung der App und ohne Seitenherkunft */
        OWN_NAME,
        /** über die Netzschicht des Systems ({@link SafeHttpClient#likeBrowser()}, nur HTTPS), sonst wie {@link #PLAYER} */
        BROWSER,
        /** ebenso, ohne die Herkunft der Seite */
        BROWSER_NO_REFERER;

        public boolean system() { return this == BROWSER || this == BROWSER_NO_REFERER; }

        /** Nur Formen, die sich von allen vorherigen unterscheiden. */
        public boolean differs(RequestContext given, String url) {
            boolean https = url.regionMatches(true, 0, "https:", 0, 6), referred = given.refererFor(https) != null;
            if (system() && !https) return false;
            return this == PLAYER || this == BROWSER || (this == OWN_NAME ? referred || given.userAgent != null : referred);
        }

        public RequestContext context(RequestContext given) {
            return this == PLAYER || this == BROWSER ? given : this == OWN_NAME ? RequestContext.NONE : given.withoutReferer();
        }
    }

    /** Endgültiger Ausgang eines Auftrags (für den Abbruch der Schleife). */
    static final class Fail extends Exception {
        final String reason;
        final String cause;
        Fail(String reason) { this(reason, null); }
        /** Mit Ursache (nur Diagnose): Klasse und Meldung der auslösenden Ausnahme. */
        Fail(String reason, Throwable why) {
            super(reason, null, false, false);
            this.reason = reason;
            this.cause = why == null ? "" : why.getClass().getSimpleName() + ": " + why.getMessage();
        }
        /** P4c-3: Ursache ohne Meldungstext (Netz-Ausnahmen können Hostnamen tragen): Klasse und erste App-Stelle. */
        Fail(String reason, Throwable why, boolean classOnly) {
            super(reason, null, false, false);
            this.reason = reason;
            this.cause = why == null ? "" : where(why);
        }
    }

    /** Nur Diagnose, nie im Kanal: Ausnahmeklasse und die erste Stelle im App-Code (keine Meldung, keine Adresse). */
    static String where(Throwable e) {
        StackTraceElement at = null;
        for (StackTraceElement f : e.getStackTrace()) if (f.getClassName().startsWith("de.evp.helfer")) { at = f; break; }
        if (at == null && e.getStackTrace().length > 0) at = e.getStackTrace()[0];
        String c = at == null ? "" : at.getClassName();
        return e.getClass().getSimpleName() + (at == null ? "" : " at " + c.substring(c.lastIndexOf('.') + 1) + "." + at.getMethodName() + ":" + at.getLineNumber());
    }

    private final SafeHttpClient http, player;
    private final DownloadStore store;
    private final Listener listener;
    private final long callTimeoutMs;
    private final ExecutorService workers;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final AtomicInteger running = new AtomicInteger();
    private final JobSlots slots;
    private boolean stopped;
    private volatile Retry retry = Retry.DEFAULT;

    /** P4c: Wiederholungen (Android: mit Verbindungsüberwachung; Tests: beschleunigt). */
    public void setRetry(Retry r) { this.retry = r; }

    public DirectDownloads(SafeHttpClient http, DownloadStore store, Listener listener) throws IOException {
        this(http, store, listener, SafeHttpClient.MAX_CALL_TIMEOUT_MS, new JobSlots(MAX_PARALLEL, 2 * MAX_PARALLEL));
    }

    /** Wie oben; {@code slots}: mit anderen Download-Arten (HLS) geteilte Obergrenze aktiver Aufträge. */
    public DirectDownloads(SafeHttpClient http, DownloadStore store, Listener listener, JobSlots slots) throws IOException {
        this(http, store, listener, SafeHttpClient.MAX_CALL_TIMEOUT_MS, slots);
    }

    DirectDownloads(SafeHttpClient http, DownloadStore store, Listener listener, long callTimeoutMs) throws IOException {
        this(http, store, listener, callTimeoutMs, new JobSlots(MAX_PARALLEL, 2 * MAX_PARALLEL));
    }

    DirectDownloads(SafeHttpClient http, DownloadStore store, Listener listener, long callTimeoutMs, JobSlots slots) throws IOException {
        if (slots.max > MAX_PARALLEL) throw new IllegalArgumentException("slots");
        this.slots = slots;
        // Jede Anfrage auf eigener Verbindung: nie eine ruhende, vom Server schon geschlossene (SafeHttpClient#withoutConnectionReuse).
        this.http = http.withoutConnectionReuse();
        this.player = http.likePlayer();
        this.store = store;
        this.listener = listener;
        this.callTimeoutMs = callTimeoutMs;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(MAX_PARALLEL, MAX_PARALLEL, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "evp-mp4");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);     // ohne Auftrag keine wartenden Threads
        this.workers = pool;
        loadJournal();
    }

    // ------------------------------------------------------------------ Befehle (DownloadControl)

    @Override public int forms() { return http.hasBrowserLayer() ? 2 : 1; }

    @Override public String start(String id, String url, String name) { return start(id, url, name, RequestContext.NONE); }

    @Override public String start(String id, String url, String name, RequestContext context) {
        Job job;
        synchronized (this) {
            Job known = jobs.get(id);
            if (known != null) return json(known);           // doppelter oder verspäteter Start: nichts Neues
            if (stopped) return busy(id);
            if (running.get() >= MAX_PARALLEL || !slots.tryAcquireWithConnection()) return busy(id);
            job = new Job(id, displayTitle(name));
            job.context = context == null ? RequestContext.NONE : context;
            jobs.put(id, job);
            running.incrementAndGet();
            try {
                saveJournal();                                    // erst vermerkt, dann gestartet (at most once)
            } catch (IOException | RuntimeException e) {          // P1: auch eine RuntimeException darf nichts reserviert lassen
                jobs.remove(id);
                running.decrementAndGet();
                slots.releaseWithConnection();
                return busy(id);
            }
        }
        final Job j = job;
        try {
            workers.execute(() -> run(j, url));
        } catch (RuntimeException rejected) {
            finish(j, State.FAILED, "stopped", null);
        }
        return json(j);
    }

    @Override public synchronized String status(String id) {
        Job j = jobs.get(id);
        return j == null ? unknown(id) : json(j);
    }

    @Override public String cancel(String id) {
        Job j;
        synchronized (this) { j = jobs.get(id); }
        if (j == null) return unknown(id);
        forget(id);   // P2: nach ausdrücklichem Abbruch nie wieder automatisch fortsetzen
        j.cancel.cancel();
        return json(j);
    }

    // ------------------------------------------------------------------ P4c-3 (P2): verschlüsselte Quelle

    private volatile SourceVault vault;

    /** Ablage der Quelle (höchstens 6 h); Einträge ohne unterbrochenen Auftrag werden sofort gelöscht. */
    public void setVault(SourceVault v) {
        v.sweep();
        java.util.Set<String> keep = new java.util.HashSet<>();
        synchronized (this) {
            for (Job j : jobs.values()) if (j.state == State.INTERRUPTED) keep.add(j.id);
            vault = v;
        }
        // eigener Ordner je Engine (MP4/HLS): alles ohne unterbrochenen MP4-Auftrag oder anderer Art sofort löschen
        java.io.File[] fs = v.dirForCleanup().listFiles();
        if (fs != null) for (java.io.File f : fs) {
            String n = f.getName();
            if (!n.endsWith(".src") || n.length() != 36) continue;
            String id = n.substring(0, 32);
            SourceVault.Entry e = keep.contains(id) ? v.get(id) : null;
            if (e == null || !"mp4".equals(e.kind)) v.delete(id);
        }
    }

    /** Gleicher Host (Kleinschreibung, ohne Port) – nur dann darf der Referer bei der Fortsetzung mit. */
    static boolean sameHost(String a, String b) {
        try { return new java.net.URI(a).getHost().equalsIgnoreCase(new java.net.URI(b).getHost()); }
        catch (java.net.URISyntaxException | RuntimeException e) { return false; }
    }

    private static String b64(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }
    private static String unb64(String s) { return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8); }

    /** Nur mit starkem ETag: ohne ihn lässt sich nach einem Prozessende nicht prüfen, ob es dieselbe Datei ist. */
    private void remember(Job job, String url, String etag, long total) {
        SourceVault v = vault;
        if (v == null || job.cancel.isCancelled()) return;
        if (etag == null) { v.delete(job.id); return; }
        RequestContext c = job.context;
        v.put(job.id, "mp4", url, b64(etag) + "|" + total + "|" + b64(job.title) + "|" + b64(c.referer == null ? "" : c.referer)
            + "|" + b64(c.userAgent == null ? "" : c.userAgent));
    }

    private void forget(String id) {
        SourceVault v = vault;
        if (v != null) v.delete(id);
    }

    public boolean canResumeStored(String id) {
        SourceVault v = vault;
        Job j;
        synchronized (this) { j = jobs.get(id); if (j == null || stopped || v == null || j.state != State.INTERRUPTED) return false; }
        SourceVault.Entry e = v.get(id);
        return e != null && "mp4".equals(e.kind);
    }

    /**
     * P2: unterbrochene MP4-Aufträge mit gültiger Quelle neu laden (ab Byte 0, derselbe Auftrag), nur bei unveränderter
     * Darstellung (starker ETag, Länge). Nur auf Anlass des Dienstes bzw. beim Öffnen der App; nie nach Abbruch.
     */
    public int resumeStored() {
        SourceVault v = vault;
        if (v == null) return 0;
        List<String> cand = new ArrayList<>();
        synchronized (this) {
            if (stopped) return 0;
            for (Job j : jobs.values()) if (j.state == State.INTERRUPTED) cand.add(j.id);
        }
        int started = 0;
        for (String id : cand) {
            SourceVault.Entry e = v.get(id);
            if (e == null || !"mp4".equals(e.kind)) continue;
            String[] b = e.binding.split("\\|", -1);
            Job job;
            try {
                if (b.length != 3 && b.length != 5) throw new IllegalArgumentException("binding");
                job = new Job(id, displayTitle(unb64(b[2])));
                if (b.length == 5) {
                    String r = unb64(b[3]), a = unb64(b[4]);
                    job.context = RequestContext.of(r.isEmpty() ? null : r, a.isEmpty() ? null : a);
                }
                job.expectEtag = unb64(b[0]);
                job.expectTotal = Long.parseLong(b[1]);
            } catch (IllegalArgumentException bad) { v.delete(id); continue; }
            synchronized (this) {
                Job known = jobs.get(id);
                if (stopped || known == null || known.state != State.INTERRUPTED) continue;
                if (running.get() >= MAX_PARALLEL || !slots.tryAcquireWithConnection()) break;
                jobs.put(id, job);
                running.incrementAndGet();
                try { saveJournal(); }
                catch (IOException | RuntimeException io) { jobs.put(id, known); running.decrementAndGet(); slots.releaseWithConnection(); continue; }
            }
            started++;
            final Job j = job;
            final String url = e.url;
            try { workers.execute(() -> run(j, url)); }
            catch (RuntimeException rejected) { finish(j, State.INTERRUPTED, "stopped", null); }
        }
        return started;
    }

    /**
     * Dienstende: keine neuen Starts, alle laufenden Aufträge abbrechen (ihre Arbeiter räumen selbst auf). Die Instanz
     * bleibt je Prozess bestehen, damit ein Dienst-Neustart dasselbe Journal weiterführt.
     */
    public void stopAll() {
        List<Job> snapshot;
        synchronized (this) { stopped = true; snapshot = new ArrayList<>(jobs.values()); }
        for (Job j : snapshot) if (j.state == State.RUNNING) j.cancel.cancel();
    }

    /**
     * Wartet höchstens {@code ms}, bis kein Auftrag mehr läuft (jeder Arbeiter hat aufgeräumt und sein Ende gemeldet).
     * Für einen geordneten Dienst-Stopp und für Tests, die den Endzustand prüfen. true = leer.
     */
    public synchronized boolean awaitIdle(long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000L;
        while (running.get() > 0) {
            long left = (end - System.nanoTime()) / 1_000_000L;
            if (left <= 0) return false;
            wait(left);
        }
        return true;
    }

    /** Nur Diagnose: Ursache eines Ablagefehlers dieses Auftrags (leer, wenn keiner). Nie Teil des Kanalstatus. */
    public synchronized String diagnostics(String id) {
        Job j = jobs.get(id);
        return j == null ? "" : j.cause;
    }

    /** Dienststart: Starts wieder annehmen. */
    public synchronized void serviceStarted() { stopped = false; }

    // ------------------------------------------------------------------ Ablauf eines Auftrags

    private void run(Job job, String url) {
        DownloadStore.Target target = null;
        SafeResponse response = null;
        State state = State.FAILED;
        String reason = "network";
        Object saved = null;
        Error fatal = null;
        try {
            // Ablage zuerst: ohne Schreibrecht (Android 8–9: Speicherberechtigung) kein Netzwerkzugriff.
            if (!store.writable()) throw new Fail("storage_permission");
            response = open(job, url);
            checkCancelled(job);
            if (response.code() != 200 && !wholeRange(job.form, response)) throw new Fail("http_" + response.code());
            long total = response.contentLength();
            if (total <= 0) throw new Fail("no_length");
            if (total > MAX_FILE_BYTES) throw new Fail("too_large");
            if (!acceptedType(response.contentType())) throw new Fail("type");
            if (!identityEncoding(response.contentEncoding())) throw new Fail("encoding");
            job.total = total;
            // Fortsetzen nur mit starkem ETag (RFC 9110 8.8.1/13.1.5); Last-Modified und schwache ETags genügen nicht.
            String etag = strongEtag(response.etag());
            String finalUrl = response.url();
            // P2: nach Prozessende nur dieselbe Datei (gleicher starker ETag, gleiche Länge) – sonst nichts schreiben
            if (job.expectTotal >= 0 && (total != job.expectTotal || etag == null || !etag.equals(job.expectEtag))) throw new Fail("changed");
            remember(job, url, etag, total);
            if (freeBytes() < total + SPACE_RESERVE_BYTES) throw new Fail("no_space");
            InputStream in = response.body();
            byte[] head = new byte[8];
            int h = readFully(in, head);
            if (h < 8 || !mp4Signature(head)) throw new Fail("not_mp4");
            try { target = store.create(fileName(job.title), "video/mp4"); } catch (IOException | RuntimeException e) { throw new Fail("storage", e); }
            OutputStream out;
            try { out = target.out(); } catch (IOException | RuntimeException e) { throw new Fail("storage", e); }
            // Verweis vermerken, bevor Daten geschrieben werden: nach einem Absturz lässt sich so feststellen, ob die
            // Datei schon veröffentlicht war (dann "done") oder nicht (dann "interrupted", Reste räumt die Ablage ab).
            job.ref = target.ref();
            synchronized (this) {
                try { saveJournal(); } catch (IOException e) { throw new Fail("storage", e); }
            }
            write(out, head, 8);
            job.bytes = 8;
            byte[] buf = new byte[64 << 10];
            long nextSpaceCheck = SPACE_RECHECK_BYTES, lastNote = 0;
            int resumes = 0;
            while (job.bytes < total) {
                checkCancelled(job);
                int n;
                try {
                    n = in.read(buf, 0, (int) Math.min(buf.length, total - job.bytes));
                    if (n < 0) throw new IOException("short body");
                } catch (NetBlockedException blocked) {
                    throw blocked;
                } catch (IOException interrupted) {
                    checkCancelled(job);
                    while (true) {
                        if (resumes >= MAX_RESUMES || etag == null) throw new Fail("network", interrupted, true);
                        resumes++;
                        response.close();
                        pause(job, resumes);       // P4c: wachsende Pause, ohne Netz warten (Abbruch beendet sofort)
                        // If-Range: der Server liefert 206 nur für dieselbe Darstellung, sonst 200 (dann Fehler, nie Mischen).
                        // Grenze = Gesamtlänge: eine falsche Antwort (200 statt 206) wird so von checkResume benannt.
                        SafeHttpClient by = client(job.form);
                        if (by == null) continue;                  // Netzschicht gerade nicht verwendbar (Proxy): gezählt wie ein Netzfehler
                        try {
                            response = by.get(finalUrl, job.bytes, total - 1, etag, total, callTimeoutMs, job.cancel,
                                sameHost(finalUrl, url) ? job.context : job.context.withoutReferer());
                        } catch (NetBlockedException blocked) {
                            throw blocked;
                        } catch (IOException again) {
                            checkCancelled(job);
                            continue;              // Verbindungsaufbau gescheitert: nächster Versuch (gezählt)
                        }
                        checkCancelled(job);
                        if (Retry.transientStatus(response.code())) continue;   // 408/429/5xx: später erneut (gezählt)
                        break;
                    }
                    checkResume(response, job.bytes, total, etag);
                    in = response.body();
                    continue;
                }
                write(out, buf, n);
                job.bytes += n;
                if (job.bytes >= nextSpaceCheck) {
                    nextSpaceCheck = job.bytes + SPACE_RECHECK_BYTES;
                    // Rest muss weiter passen (halbe Reserve als Puffer für andere Apps); sonst früh und sauber abbrechen.
                    if (freeBytes() < total - job.bytes + SPACE_RESERVE_BYTES / 2) throw new Fail("no_space");
                }
                long now = System.nanoTime();
                if (now - lastNote > 500_000_000L) {
                    lastNote = now;
                    // P4c-3: ein Fehler der Anzeige (Benachrichtigung) ist ein interner Fehler, kein Netzfehler
                    try { listener.progress(job.id, job.title, Progress.mp4(job.bytes, total)); }
                    catch (RuntimeException e) { throw new Fail("internal", e, true); }
                }
            }
            if (in.read() != -1) throw new Fail("long_body");
            checkCancelled(job);
            // P4c-3: auch eine RuntimeException der Ablage (z. B. MediaStore „No item at …“) ist ein Ablagefehler, kein Netzfehler
            try { out.close(); saved = target.commit(); } catch (IOException | RuntimeException e) { throw new Fail("storage", e); }
            // P1: veröffentlicht ist verbindlich – ab hier nie mehr abbrechen, kein späterer Fehler macht daraus "failed"
            DownloadStore.Target published = target;
            target = null;
            state = State.DONE;
            reason = "";
            // nach dem Veröffentlichen (Android 8–9: endgültiger Dateiname); scheitert das, bleibt der beim Anlegen
            // reservierte Verweis im Journal (derselbe endgültige Name bzw. dieselbe Uri)
            try { job.ref = published.ref(); } catch (RuntimeException e) { secondary(job, "ref", e); }
        } catch (Fail f) {
            reason = f.reason;
            job.cause = f.cause;
        } catch (NetBlockedException blocked) {
            // Sicherheitsprüfung abgelehnt: Ende des Auftrags. Kein zweiter Versuch, kein anderer Abrufweg.
            reason = blocked.reason == NetBlockedException.Reason.BODY_TOO_LARGE ? "too_large" : "blocked_" + blocked.reason.name().toLowerCase(Locale.ROOT);
        } catch (IOException e) {
            // Netz (Verbindung/Antwort): Ursache nur als Klasse und Stelle, nie die Meldung (kann den Host nennen)
            reason = "network";
            job.cause = where(e);
        } catch (RuntimeException e) {
            // P4c-3: unerwarteter Fehler im eigenen Ablauf – früher pauschal "network", jetzt unterscheidbar
            reason = "internal";
            job.cause = where(e);
        } catch (Exception e) {
            reason = "network";
            job.cause = where(e);
        } catch (Error e) {
            // P1: auch ein Error (z. B. OutOfMemoryError) führt zu Aufräumen, Endzustand und Freigabe; danach weiterwerfen
            fatal = e;
            if (state != State.DONE) { reason = "internal"; job.cause = where(e); }
        } finally {
            // P1: jeder Schritt läuft unabhängig vom anderen; ein Fehler dabei wird vermerkt, überdeckt aber nie die Ursache
            Throwable c1 = quietly(response == null ? null : response::close);
            Throwable c2 = quietly(target == null ? null : target::abort);
            if (c1 != null) secondary(job, "close", c1);
            if (c2 != null) secondary(job, "abort", c2);
            if (fatal == null) fatal = c1 instanceof Error ? (Error) c1 : c2 instanceof Error ? (Error) c2 : null;
        }
        if (state != State.DONE && job.cancel.isCancelled()) { state = State.CANCELLED; reason = ""; }
        finish(job, state, reason, saved);    // erst nach dem Aufräumen: "beendet" heißt, nichts Unfertiges bleibt
        if (fatal != null) throw fatal;
    }

    private interface Step { void run() throws Exception; }

    /** P1: führt einen Aufräumschritt aus und liefert seinen Fehler, statt ihn weiterzuwerfen. */
    private static Throwable quietly(Step step) {
        if (step == null) return null;
        try { step.run(); return null; } catch (Exception | Error e) { return e; }
    }

    /** P1: Folgefehler nur als Zusatz zur Diagnose (Klasse und Stelle); die erste Ursache bleibt vorn. */
    private static void secondary(Job job, String step, Throwable e) {
        String note = step + ": " + where(e);
        job.cause = job.cause.isEmpty() ? "cleanup " + note : job.cause + "; cleanup " + note;
    }

    /**
     * Erster Abruf. Netzfehler beim Verbindungsaufbau oder 408/429/5xx: nach wachsender Pause erneut (es ist noch
     * nichts geschrieben, also kein doppelter Download), höchstens {@link #MAX_RESUMES}-mal; jede andere Antwort
     * geht unverändert an die Prüfungen in {@link #run}. Bei 403 folgen die weiteren Formen ({@link #otherForms}).
     */
    private SafeResponse open(Job job, String url) throws Exception {
        SafeResponse r = first(job, url);
        if (r.code() != 403) return r;
        r.close();
        return otherForms(job, url);
    }

    /**
     * Der Server hat abgewiesen (403): jede weitere {@link Form} genau einmal, bis eine die ganze Datei bringt. Keine Pausen und
     * keine Wiederholungen; meldet der Server Überlastung oder „zu viele Anfragen“, ist sofort Schluss. Bringt keine etwas, bleibt
     * es beim Grund der ersten Antwort. Eine abgelehnte Sicherheitsprüfung beendet den Auftrag wie immer.
     */
    private SafeResponse otherForms(Job job, String url) throws Exception {
        final RequestContext given = job.context;
        job.tries = "403";
        for (Form f : Form.values()) {
            SafeHttpClient by = f.differs(given, url) ? client(f) : null;
            if (by == null) continue;   // nichts Neues oder auf diesem Gerät nicht vorhanden
            checkCancelled(job);
            boolean range = f != Form.OWN_NAME;
            RequestContext as = f.context(given);
            SafeResponse r;
            try {
                r = by.get(url, range ? 0 : -1, -1, null, MAX_FILE_BYTES, callTimeoutMs, job.cancel, as);
            } catch (NetBlockedException blocked) {
                throw blocked;
            } catch (IOException e) {
                checkCancelled(job);
                job.tries += ",0";
                continue;
            }
            int code = r.code();
            job.tries += "," + code;
            // Nur eine Antwort, die wirklich nach der Datei aussieht (keine Hinweisseite mit 200): alles Weitere prüft run
            if ((code == 200 || wholeRange(f, r)) && r.contentLength() > 0 && acceptedType(r.contentType())) {
                job.form = f;
                job.context = as;
                return r;
            }
            r.close();
            if (Retry.transientStatus(code)) break;
        }
        throw new Fail("http_403");
    }

    /** null: Diese Form gibt es hier (gerade) nicht. */
    private SafeHttpClient client(Form f) { return f == null || f == Form.OWN_NAME ? http : f.system() ? http.likeBrowser() : player; }

    /** 206 auf {@code Range: bytes=0-}: nur, wenn der Bereich genau die ganze Datei ist. Ohne eigene Bereichsanfrage nie. */
    static boolean wholeRange(Form f, SafeResponse r) {
        if (f == null || f == Form.OWN_NAME || r.code() != 206) return false;
        String cr = r.contentRange();
        Matcher m = cr == null ? null : CONTENT_RANGE.matcher(cr.trim());
        if (m == null || !m.matches()) return false;
        try {
            long total = Long.parseLong(m.group(3));
            return Long.parseLong(m.group(1)) == 0 && Long.parseLong(m.group(2)) == total - 1 && r.contentLength() == total;
        } catch (NumberFormatException e) { return false; }
    }

    private SafeResponse first(Job job, String url) throws Exception {
        for (int attempt = 0; ; attempt++) {
            SafeResponse r;
            try {
                r = http.get(url, -1, -1, null, MAX_FILE_BYTES, callTimeoutMs, job.cancel, job.context);
            } catch (NetBlockedException blocked) {
                throw blocked;
            } catch (IOException e) {
                checkCancelled(job);
                if (attempt >= MAX_RESUMES) throw e;
                pause(job, attempt + 1);
                continue;
            }
            if (!Retry.transientStatus(r.code()) || attempt >= MAX_RESUMES) return r;
            r.close();
            pause(job, attempt + 1);
        }
    }

    /** Wartet vor Versuch {@code attempt}; Abbruch oder Aufgeben (zu lange ohne Netz) beendet den Auftrag. */
    private void pause(Job job, int attempt) throws Fail {
        boolean go;
        // Obergrenze ist allein MAX_RESUMES (die Aufrufer zählen); Retry liefert nur die Pause (letzte Stufe bleibt)
        try { go = retry.await(Math.min(attempt, Retry.MAX_ATTEMPTS), job.cancel::isCancelled, w -> { job.wait = w; listener.waiting(job.id, job.title, w); }); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); go = false; }
        finally { job.wait = Retry.Wait.NONE; }
        checkCancelled(job);
        if (!go) throw new Fail("network");
    }

    private long freeBytes() throws Fail {
        try { return store.freeBytes(); } catch (IOException | RuntimeException e) { throw new Fail("storage", e); }
    }

    /** Schreibfehler (z. B. Speicher voll) sind Ablagefehler, keine Netzwerkunterbrechung: nie Fortsetzen. */
    private static void write(OutputStream out, byte[] b, int n) throws Fail {
        try { out.write(b, 0, n); } catch (IOException | RuntimeException e) { throw new Fail("storage", e); }
    }

    private static void checkCancelled(Job job) throws Fail {
        if (job.cancel.isCancelled()) throw new Fail("cancelled");
    }

    static void checkResume(SafeResponse r, long start, long total, String etag) throws Fail {
        // 200 auf eine Anfrage mit If-Range: Darstellung geändert oder Range nicht unterstützt – beides kein Fortsetzen.
        if (r.code() != 206) throw new Fail(r.code() == 200 ? "range_ignored" : "range_http_" + r.code());
        if (!identityEncoding(r.contentEncoding())) throw new Fail("encoding");
        String type = r.contentType();
        if (type != null && type.trim().toLowerCase(Locale.ROOT).startsWith("multipart/")) throw new Fail("range_multipart");
        String cr = r.contentRange();
        Matcher m = cr == null ? null : CONTENT_RANGE.matcher(cr.trim());
        if (m == null || !m.matches()) throw new Fail("range_header");
        long s, e, t;
        try { s = Long.parseLong(m.group(1)); e = Long.parseLong(m.group(2)); t = Long.parseLong(m.group(3)); }
        catch (NumberFormatException nfe) { throw new Fail("range_header"); }
        if (s != start || e != total - 1 || t != total) throw new Fail("range_mismatch");
        if (r.contentLength() != total - start) throw new Fail("range_length");
        // Starker Vergleich (RFC 9110 8.8.3.2): beide stark und zeichengleich; fehlender oder schwacher ETag = geändert.
        if (etag == null || !etag.equals(strongEtag(r.etag()))) throw new Fail("changed");
    }

    /**
     * Endzustand, Freigaben, Journal, Meldung. P1: jeder Schritt läuft, auch wenn ein vorheriger scheitert (Tresor,
     * Plätze/CPU-Sperre, Journal, Anzeige); der Endzustand selbst steht vor allen Schritten fest.
     */
    private void finish(Job job, State state, String reason, Object saved) {
        if (state != State.INTERRUPTED) {
            // P2: fertig/Fehler/Abbruch → gespeicherte Quelle sofort weg
            Throwable v = quietly(() -> forget(job.id));
            if (v != null) secondary(job, "vault", v);
        }
        synchronized (this) {
            job.state = state;
            job.reason = reason;
            running.decrementAndGet();
            try { slots.releaseWithConnection(); } catch (RuntimeException e) { secondary(job, "slots", e); }
            try { saveJournal(); } catch (IOException | RuntimeException ignored) { /* Zustand bleibt im Speicher; nächster Start: interrupted */ }
            notifyAll();
        }
        // bei done: exakte Größe (= Content-Length, vollständig geschrieben und geprüft)
        try { listener.finished(job.id, job.title, state.name().toLowerCase(Locale.ROOT), reason, saved, state == State.DONE ? job.bytes : -1); }
        catch (RuntimeException e) { secondary(job, "listener", e); }
    }

    // ------------------------------------------------------------------ Prüfungen

    /** Der ETag, wenn er stark und syntaktisch gültig ist; sonst null (kein Fortsetzen). */
    static String strongEtag(String etag) {
        return SafeHttpClient.isStrongEtag(etag) ? etag : null;
    }

    /** Nur unkodierte Rümpfe (Accept-Encoding: identity); gzip o. Ä. würde Längen und Bereiche verfälschen. */
    static boolean identityEncoding(String contentEncoding) {
        return contentEncoding == null || contentEncoding.trim().isEmpty() || contentEncoding.trim().equalsIgnoreCase("identity");
    }

    static boolean acceptedType(String contentType) {
        if (contentType == null) return true;
        String t = contentType.toLowerCase(Locale.ROOT);
        int semi = t.indexOf(';');
        if (semi >= 0) t = t.substring(0, semi);
        t = t.trim();
        return t.equals("video/mp4") || t.equals("video/quicktime") || t.equals("video/x-m4v") || t.equals("application/mp4")
            || t.equals("application/octet-stream") || t.equals("binary/octet-stream");
    }

    /** ISO-BMFF: die ersten 8 Byte sind Boxgröße und Boxtyp; erlaubt sind die üblichen ersten Boxen einer MP4-Datei. */
    static boolean mp4Signature(byte[] head) {
        String type = new String(head, 4, 4, StandardCharsets.ISO_8859_1);
        return type.equals("ftyp") || type.equals("moov") || type.equals("mdat") || type.equals("free") || type.equals("skip")
            || type.equals("wide") || type.equals("pnot") || type.equals("uuid");
    }

    private static int readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    /** Anzeigetitel (Benachrichtigung): nie aus der URL; nur sichere Zeichen. */
    public static String displayTitle(String name) {
        if (name == null) return "Video";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length() && b.length() < 80; i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c) || " -_.,()[]!+&'".indexOf(c) >= 0) b.append(c);
        }
        String t = b.toString().trim();
        return t.isEmpty() ? "Video" : t;
    }

    public static String fileName(String title) { return fileName(title, "mp4"); }

    public static String fileName(String title, String extension) {
        String t = title.replace('.', ' ').replace('/', ' ').trim();
        return (t.isEmpty() ? "Video" : t) + "." + extension;
    }

    // ------------------------------------------------------------------ Antworten (ohne URL)

    private static String json(Job j) {
        Retry.Wait w = j.state == State.RUNNING ? j.wait : Retry.Wait.NONE;
        return "{\"ok\":true,\"id\":\"" + j.id + "\",\"state\":\"" + j.state.name().toLowerCase(Locale.ROOT) + "\",\"bytes\":" + j.bytes
            + ",\"total\":" + j.total + ",\"reason\":\"" + j.reason + "\""
            + (w == Retry.Wait.NONE ? "" : ",\"wait\":\"" + (w == Retry.Wait.OFFLINE ? "offline" : "retry") + "\"")
            + (j.tries.isEmpty() ? "" : ",\"tries\":\"" + j.tries + "\"") + "}";
    }

    private static String busy(String id) { return "{\"ok\":false,\"id\":\"" + id + "\",\"state\":\"busy\"}"; }

    private static String unknown(String id) { return "{\"ok\":true,\"id\":\"" + id + "\",\"state\":\"unknown\"}"; }

    // ------------------------------------------------------------------ Journal

    private void loadJournal() throws IOException {
        byte[] raw = store.loadJournal();
        if (raw == null) return;
        String[] lines = new String(raw, StandardCharsets.US_ASCII).split("\n");
        int fields = lines.length == 0 ? -1 : lines[0].equals("mp4-jobs-v2") ? 6 : lines[0].equals("mp4-jobs-v1") ? 5 : -1;
        if (fields < 0) throw new IOException("corrupt download journal");
        boolean changed = false;
        try {
            for (int i = 1; i < lines.length; i++) {
                String[] f = lines[i].split(" ", -1);
                if (f.length != fields || !f[0].matches("[0-9a-f]{32}")) throw new IOException("corrupt download journal");
                Job j = new Job(f[0], "Video");
                State st = State.valueOf(f[1]);
                j.bytes = Long.parseLong(f[2]);
                j.total = Long.parseLong(f[3]);
                j.reason = f[4].matches("[a-z0-9_]{0,40}") ? f[4] : "";
                j.ref = fields == 6 && !f[5].equals("-") ? new String(Base64.getUrlDecoder().decode(f[5]), StandardCharsets.UTF_8) : null;
                if (st == State.RUNNING) {
                    // Neustart während des Downloads: war die Datei schon veröffentlicht (Absturz zwischen Veröffentlichen
                    // und Journal), gilt der Auftrag als fertig; sonst als unterbrochen (Reste räumt die Ablage ab).
                    st = j.ref != null && published(j.ref, j.total) ? State.DONE : State.INTERRUPTED;
                    if (st == State.DONE) { j.bytes = j.total; j.reason = ""; }
                    changed = true;
                }
                j.state = st;
                jobs.put(j.id, j);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("corrupt download journal", e);
        }
        if (changed) saveJournal();
    }

    private boolean published(String ref, long total) {
        try { return total > 0 && store.isPublished(ref, total); } catch (IOException | RuntimeException e) { return false; }
    }

    /** Mit Sperre auf this aufrufen. Älteste beendete Einträge fallen über {@link #JOURNAL_MAX} heraus. */
    private void saveJournal() throws IOException {
        while (jobs.size() > JOURNAL_MAX) {
            String drop = null;
            for (Job j : jobs.values()) if (j.state != State.RUNNING) { drop = j.id; break; }
            if (drop == null) break;
            jobs.remove(drop);
        }
        StringBuilder b = new StringBuilder("mp4-jobs-v2");
        for (Job j : jobs.values()) {
            b.append('\n').append(j.id).append(' ').append(j.state.name()).append(' ').append(j.bytes).append(' ').append(j.total).append(' ').append(j.reason)
                .append(' ').append(j.ref == null ? "-" : Base64.getUrlEncoder().withoutPadding().encodeToString(j.ref.getBytes(StandardCharsets.UTF_8)));
        }
        store.saveJournal(b.toString().getBytes(StandardCharsets.US_ASCII));
    }
}
