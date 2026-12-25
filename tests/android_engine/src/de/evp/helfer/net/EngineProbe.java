package de.evp.helfer.net;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Gerätetest von {@link EngineHttp} mit der echten Netzschicht von Android (HttpEngine) gegen einen HTTPS-Server im selben
 * Prozess. Eigene kleine Test-APK (run.sh), nie Teil der App. Die Prüfung der Ziele ({@link SafeHttpClient#likeBrowser()})
 * testet tests/java/net auf der JVM; hier geht es um das, was die JVM nicht zeigen kann.
 */
public final class EngineProbe extends Instrumentation {
    private static final String TAG = "ENGINE_TEST";
    private int passed, failed;
    private String proxy;
    private Context app;

    interface Body { void run() throws Exception; }
    interface Handler { void handle(Request r, OutputStream out, Socket s) throws Exception; }
    static final class Request { String line; final Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER); String raw; }

    @Override public void onCreate(Bundle args) { super.onCreate(args); proxy = args.getString("proxy"); start(); }

    @Override public void onStart() {
        app = getTargetContext().getApplicationContext();
        try { if (proxy != null) proxySet(); else all(); } catch (Throwable t) { say(false, "setup", t); }
        Bundle b = new Bundle();
        b.putString("result", "RESULT engine " + (failed == 0 ? "PASS " : "FAIL ") + passed + "/" + (passed + failed));
        Log.i(TAG, b.getString("result"));
        finish(failed == 0 ? Activity.RESULT_OK : Activity.RESULT_CANCELED, b);
    }

    private void say(boolean ok, String name, Throwable t) {
        if (ok) passed++; else failed++;
        Log.i(TAG, (ok ? "PASS " : "FAIL ") + name + (t == null ? "" : " -> " + Log.getStackTraceString(t).replace('\n', ' ')));
    }
    private void check(String name, Body b) { try { b.run(); say(true, name, null); } catch (Throwable t) { say(false, name, t); } }
    static void expect(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    // ---------------------------------------------------------------- Testserver (HTTP/1.1 über TLS auf 127.0.0.1)

    final class Server implements AutoCloseable {
        final ServerSocket ss;
        final Handler handler;
        final List<Request> seen = new CopyOnWriteArrayList<>();
        final List<Boolean> gone = new CopyOnWriteArrayList<>();
        final AtomicLong written = new AtomicLong();
        Server(String key, Handler handler) throws Exception {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = getContext().getAssets().open(key)) { ks.load(in, "throwaway".toCharArray()); }
            KeyManagerFactory k = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            k.init(ks, "throwaway".toCharArray());
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(k.getKeyManagers(), null, null);
            ss = c.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            this.handler = handler;
            spawn(() -> { while (true) { Socket s = ss.accept(); spawn(() -> serve(s)); } });
        }
        String url(String path) { return "https://localhost:" + ss.getLocalPort() + path; }
        void spawn(Body b) { Thread t = new Thread(() -> { try { b.run(); } catch (Exception e) { /* Verbindung zu */ } }); t.setDaemon(true); t.start(); }
        void serve(Socket s) throws Exception {
            try (Socket sock = s) {
                InputStream in = sock.getInputStream();
                OutputStream raw = sock.getOutputStream();
                OutputStream out = new OutputStream() {
                    @Override public void write(int b) throws IOException { raw.write(b); written.incrementAndGet(); }
                    @Override public void write(byte[] b, int off, int len) throws IOException { raw.write(b, off, len); written.addAndGet(len); }
                };
                while (true) {
                    StringBuilder all = new StringBuilder();
                    while (all.length() < 4 || !all.substring(all.length() - 4).equals("\r\n\r\n")) { int b = in.read(); if (b < 0) return; all.append((char) b); }
                    Request r = new Request();
                    r.raw = all.toString();
                    String[] lines = r.raw.split("\r\n");
                    r.line = lines[0];
                    for (int i = 1; i < lines.length; i++) r.h.put(lines[i].substring(0, lines[i].indexOf(':')), lines[i].substring(lines[i].indexOf(':') + 1).trim());
                    seen.add(r);
                    handler.handle(r, out, sock);
                }
            } finally { gone.add(true); }
        }
        @Override public void close() throws IOException { ss.close(); }
    }

    static void head(OutputStream out, String status, String... headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(status).append("\r\n");
        for (String h : headers) b.append(h).append("\r\n");
        out.write(b.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
    }
    static byte[] block(int n) { byte[] b = new byte[n]; for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + (i >> 8)); return b; }
    static byte[] all(InputStream in) throws IOException { java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[10_000]; for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n); return o.toByteArray(); }
    static Map<String, String> headers(String... kv) { Map<String, String> m = new LinkedHashMap<>(); for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]); return m; }
    static final String UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36";
    static Map<String, String> usual(String... more) {
        Map<String, String> m = headers("User-Agent", UA, "Accept-Encoding", "identity", "Accept", "*/*", "Accept-Language", "de-DE,de;q=0.9", "Referer", "https://page.example/");
        m.putAll(headers(more));
        return m;
    }
    static int engines() { int n = 0; for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("engine-http")) n++; return n; }
    static void until(java.util.function.BooleanSupplier ok, long ms, String what) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (!ok.getAsBoolean()) { if (System.currentTimeMillis() > end) throw new AssertionError(what); Thread.sleep(20); }
    }

    private void all() throws Exception {
        EngineHttp http = new EngineHttp(app);
        long T = 60_000;
        check("usable without a proxy", () -> expect(http.usable(), "not usable"));
        check("file: exact headers, bytes identical, headers readable in any case, nothing added", () -> {
            byte[] file = block(5 << 20);
            try (Server s = new Server("server.p12", (r, out, k) -> { head(out, "206 Partial Content", "content-type: video/mp4", "Content-Length: " + file.length, "Content-Range: bytes 0-" + (file.length - 1) + "/" + file.length, "ETag: \"x\"", "Set-Cookie: a=1; Path=/; Secure"); out.write(file); })) {
                for (int i = 0; i < 2; i++) {
                    try (Answer a = http.get(s.url("/v.mp4?sig=1%2F2&x=%20"), usual("Range", "bytes=0-"), T, null)) {
                        expect(a.code() == 206 && a.contentLength() == file.length && "video/mp4".equals(a.header("Content-Type")) && "\"x\"".equals(a.header("etag")) && a.header("nix") == null, "metadata");
                        expect(a.headerBytes() > 100 && a.headerBytes() < 1000, "header bytes " + a.headerBytes());
                        expect(Arrays.equals(MessageDigest.getInstance("SHA-256").digest(all(a.stream())), MessageDigest.getInstance("SHA-256").digest(file)), "body");
                        expect(a.stream().read() == -1, "end");
                    }
                }
                for (Request r : s.seen) {
                    expect(r.line.equals("GET /v.mp4?sig=1%2F2&x=%20 HTTP/1.1"), r.line);
                    List<String> names = new ArrayList<>(r.h.keySet());
                    List<String> known = Arrays.asList("Accept", "Accept-Encoding", "Accept-Language", "Connection", "Host", "Range", "Referer", "User-Agent");
                    expect(names.equals(known), "headers " + names);
                    expect(r.h.get("User-Agent").equals(UA) && r.h.get("Accept-Encoding").equals("identity") && r.h.get("Range").equals("bytes=0-") && r.h.get("Referer").equals("https://page.example/"), r.raw);
                }
                expect(s.seen.size() == 2, "requests " + s.seen.size());
            }
        });
        check("redirect is reported, never followed", () -> {
            for (String to : new String[] {"/ziel", "https://192.168.1.1/x", "http://localhost/x"}) {
                try (Server s = new Server("server.p12", (r, out, k) -> { if (r.line.contains("/ziel")) head(out, "200 OK", "Content-Length: 0"); else head(out, "302 Found", "Location: " + to, "Content-Length: 0"); })) {
                    try (Answer a = http.get(s.url("/start"), usual(), T, null)) { expect(a.code() == 302 && to.equals(a.header("location")), a.code() + " " + a.header("location")); }
                    Thread.sleep(500);
                    expect(s.seen.size() == 1, "followed: " + s.seen.size());
                }
            }
        });
        check("status codes come through as answers, no automatic repeat or login", () -> {
            for (String code : new String[] {"403 Forbidden", "401 Unauthorized", "404 Not Found", "429 Too Many Requests", "503 Service Unavailable"}) {
                try (Server s = new Server("server.p12", (r, out, k) -> head(out, code, "WWW-Authenticate: Basic realm=\"x\"", "Retry-After: 0", "Content-Length: 0"))) {
                    try (Answer a = http.get(s.url("/"), usual(), T, null)) { expect(a.code() == Integer.parseInt(code.substring(0, 3)), code + " " + a.code()); expect(a.stream().read() == -1, "body"); }
                    expect(s.seen.size() == 1, code + " requests " + s.seen.size());
                }
            }
        });
        check("interrupted body is an error, not a short file", () -> {
            try (Server s = new Server("server.p12", (r, out, k) -> { head(out, "200 OK", "Content-Length: 300000"); out.write(block(100_000)); k.close(); })) {
                try (Answer a = http.get(s.url("/"), usual(), T, null)) { byte[] b = all(a.stream()); throw new AssertionError("no error after " + b.length); } catch (IOException expected) { }
            }
        });
        check("certificate that is not trusted, or for another name: refused before any request", () -> {
            try (Server s = new Server("other.p12", (r, out, k) -> head(out, "200 OK", "Content-Length: 0"))) {
                try { http.get(s.url("/"), usual(), T, null).close(); throw new AssertionError("accepted"); } catch (IOException expected) { }
                expect(s.seen.isEmpty(), "request sent");
            }
            try (Server s = new Server("server.p12", (r, out, k) -> head(out, "200 OK", "Content-Length: 0"))) {
                try { http.get(s.url("/").replace("localhost", "127.0.0.1"), usual(), T, null).close(); throw new AssertionError("other name accepted"); } catch (IOException expected) { }
                expect(s.seen.isEmpty(), "request sent to other name");
            }
        });
        check("cancel while waiting for the answer and in the middle of the body: at once, connection closed", () -> {
            for (boolean body : new boolean[] {false, true}) {
                try (Server s = new Server("server.p12", (r, out, k) -> { if (body) { head(out, "200 OK", "Content-Length: 9000000"); out.write(block(200_000)); out.flush(); } k.getInputStream().read(); throw new IOException("closed"); })) {
                    SafeHttpClient.Cancellation c = new SafeHttpClient.Cancellation();
                    AtomicLong at = new AtomicLong();
                    new Thread(() -> { try { until(() -> s.seen.size() == 1, 20_000, "no request"); Thread.sleep(700); } catch (Exception e) { /* gleich */ } at.set(System.currentTimeMillis()); c.cancel(); }).start();
                    try (Answer a = http.get(s.url("/"), usual(), T, c)) { all(a.stream()); throw new AssertionError("not cancelled"); }
                    catch (IOException expected) { expect(c.isCancelled(), "failed before cancel " + expected); }
                    long took = System.currentTimeMillis() - at.get();
                    expect(took < 3000, "took " + took);
                    until(() -> s.gone.size() == 1, 5_000, "connection still open");
                }
            }
            SafeHttpClient.Cancellation before = new SafeHttpClient.Cancellation();
            before.cancel();
            try (Server s = new Server("server.p12", (r, out, k) -> head(out, "200 OK", "Content-Length: 0"))) {
                try { http.get(s.url("/"), usual(), T, before).close(); throw new AssertionError("answered"); } catch (InterruptedIOException expected) { }
            }
        });
        check("overall time limit holds, also in the body", () -> {
            for (boolean body : new boolean[] {false, true}) {
                try (Server s = new Server("server.p12", (r, out, k) -> { if (body) { head(out, "200 OK", "Content-Length: 9000000"); for (int i = 0; i < 100; i++) { out.write(block(10)); out.flush(); Thread.sleep(200); } } else Thread.sleep(20_000); })) {
                    long t0 = System.currentTimeMillis();
                    try (Answer a = http.get(s.url("/"), usual(), 4_000, null)) { all(a.stream()); throw new AssertionError("no limit"); } catch (IOException expected) { }
                    long took = System.currentTimeMillis() - t0;
                    expect(took >= 3_500 && took < 9_000, "took " + took);
                }
            }
        });
        check("slow reader holds the server back (no collecting in memory)", () -> {
            int size = 96 << 20;
            try (Server s = new Server("server.p12", (r, out, k) -> { head(out, "200 OK", "Content-Length: " + size); byte[] b = block(64 << 10); for (int i = 0; i < size / b.length; i++) out.write(b); })) {
                try (Answer a = http.get(s.url("/"), usual(), T, null)) {
                    byte[] b = new byte[64 << 10];
                    int got = 0;
                    while (got < 1 << 20) got += a.stream().read(b);
                    long w = -1;   // Steht der Server still, liegt der Rest allein in den Puffern des Systems (auf 127.0.0.1 zusammen bis 24 MiB)
                    for (int i = 0; i < 12 && w != s.written.get(); i++) { w = s.written.get(); Thread.sleep(2_000); }
                    expect(w == s.written.get(), "server still writing: " + w);
                    expect(w < 32 << 20, "server wrote " + w);
                    long heap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(), nat = android.os.Debug.getNativeHeapAllocatedSize();
                    expect(heap < 48 << 20 && nat < 48 << 20, "memory " + heap + " " + nat);
                    Log.i(TAG, "MEASURE read=" + got + " serverWrote=" + w + " heap=" + heap + " native=" + nat);
                }
            }
        });
        check("nothing stays behind: no threads, no files", () -> {
            until(() -> engines() == 0, 15_000, "engine threads left " + engines());
            List<String> files = new ArrayList<>();
            list(app.getDataDir(), files);
            files.removeIf((f) -> f.contains("/cache/oat_primary/"));   // legt Android selbst für jede App an (Startabbild)
            expect(files.isEmpty(), "files " + files);
        });
        hello();
    }

    private static void list(java.io.File dir, List<String> into) {
        java.io.File[] l = dir.listFiles();
        if (l != null) for (java.io.File f : l) { if (f.isDirectory()) list(f, into); else into.add(f.getPath()); }
    }

    /** Begrüßung (ClientHello) der Netzschicht als Hex ins Protokoll – zum Vergleich mit einem Browser (run.sh). */
    private void hello() {
        check("ClientHello recorded", () -> {
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                byte[][] got = new byte[1][];
                Thread t = new Thread(() -> { try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    byte[] h = new byte[5];
                    for (int n = 0; n < 5; ) n += in.read(h, n, 5 - n);
                    byte[] b = new byte[(h[3] & 255) << 8 | h[4] & 255];
                    for (int n = 0; n < b.length; ) n += in.read(b, n, b.length - n);
                    got[0] = b;
                } catch (IOException e) { /* unten geprüft */ } });
                t.start();
                try { new EngineHttp(app).get("https://localhost:" + ss.getLocalPort() + "/", usual(), 20_000, null).close(); } catch (IOException expected) { }
                t.join(20_000);
                expect(got[0] != null && got[0][0] == 1, "no ClientHello");
                StringBuilder hex = new StringBuilder();
                for (byte b : got[0]) hex.append(String.format(Locale.ROOT, "%02x", b));
                for (int i = 0; i < hex.length(); i += 3000) Log.i(TAG, "HELLO " + i + " " + hex.substring(i, Math.min(hex.length(), i + 3000)));
            }
        });
    }

    private void proxySet() {
        check("a proxy in the system settings: not usable", () -> until(() -> !new EngineHttp(app).usable(), 10_000, "still usable"));
    }
}
