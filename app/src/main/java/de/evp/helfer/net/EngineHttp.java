package de.evp.helfer.net;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.http.HttpEngine;
import android.net.http.HttpException;
import android.net.http.UrlRequest;
import android.net.http.UrlResponseInfo;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@link PlatformHttp} über {@code android.net.http.HttpEngine}, die Netzschicht von Chrome, die Android ab Version 14 selbst
 * mitbringt. Welche Ziele erlaubt sind, entscheidet allein {@link SafeHttpClient}; hier wird nur eine fertige Anfrage gestellt.
 * <ul>
 *   <li>Je Anfrage eine eigene Engine ohne Speicherort, Cache, Cookies und Anmeldung; danach wird sie beendet. Nichts geht von
 *       einem Auftrag auf den nächsten über.</li>
 *   <li>Nur TCP mit TLS (kein QUIC), HTTP/2 oder HTTP/1.1, Zertifikatsprüfung des Systems.</li>
 *   <li>Eine Weiterleitung wird nie befolgt, sondern gemeldet und die Anfrage abgebrochen.</li>
 *   <li>Gelesen wird nur auf Abruf, ein Puffer nach dem anderen (Gegendruck, kein Sammeln im Speicher).</li>
 * </ul>
 */
@TargetApi(34)
final class EngineHttp implements PlatformHttp {
    private static final long HEAD_TIMEOUT_MS = 30_000, READ_TIMEOUT_MS = 30_000;
    private static final int BUFFER = 64 << 10;
    private final Context app;

    EngineHttp(Context app) { this.app = app; }

    @Override public boolean usable() {
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        return cm != null && cm.getDefaultProxy() == null;
    }

    @Override public Answer get(String url, Map<String, String> headers, long timeoutMs, SafeHttpClient.Cancellation cancellation) throws IOException {
        Exchange x = new Exchange(timeoutMs);
        try {
            x.start(app, url, headers);
            if (cancellation != null) cancellation.attach(x::close);
            x.awaitHead();
            return x;
        } catch (IOException e) {
            x.close();
            throw e;
        } catch (RuntimeException | LinkageError e) {   // Netzschicht fehlt oder verweigert (gerätespezifisch): nur diese Form fällt aus
            x.close();
            throw new IOException("platform http unavailable", e);
        }
    }

    private static final class Exchange extends InputStream implements UrlRequest.Callback, Answer {
        private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "engine-http");
            t.setDaemon(true);
            return t;
        });
        private final long deadline;
        private final ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER);
        private HttpEngine engine;
        private UrlRequest request;
        // ab hier unter this
        private UrlResponseInfo info;
        private boolean started, redirected, filled, ended, closed;
        private IOException failure;

        Exchange(long timeoutMs) { deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs); buffer.limit(0); }

        synchronized void start(Context app, String url, Map<String, String> headers) {
            HttpEngine.Builder b = new HttpEngine.Builder(app)
                .setEnableHttpCache(HttpEngine.Builder.HTTP_CACHE_DISABLED, 0)
                .setEnableQuic(false)
                .setEnableHttp2(true)
                .setEnableBrotli(false);
            String agent = headers.get("User-Agent");
            if (agent != null) b.setUserAgent(agent);
            engine = b.build();
            UrlRequest.Builder r = engine.newUrlRequestBuilder(url, thread, this).setHttpMethod("GET").setCacheDisabled(true);
            for (Map.Entry<String, String> h : headers.entrySet()) if (!h.getKey().equals("User-Agent")) r.addHeader(h.getKey(), h.getValue());
            request = r.build();
            request.start();
            started = true;
        }

        /** Wartet, bis {@code ready} gilt oder die Anfrage beendet ist; höchstens {@code limitMs} und nie über das Gesamtende hinaus. */
        private void await(java.util.function.BooleanSupplier ready, long limitMs) throws IOException {
            long end = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs));
            while (!ready.getAsBoolean() && !ended && !closed) {
                long left = end - System.nanoTime();
                if (left <= 0) throw new InterruptedIOException("timeout");
                try { TimeUnit.NANOSECONDS.timedWait(this, left); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException("interrupted"); }
            }
        }

        synchronized void awaitHead() throws IOException {
            await(() -> info != null, HEAD_TIMEOUT_MS);
            if (closed) throw new InterruptedIOException("cancelled");
            if (info == null) throw failure != null ? failure : new IOException("no response");
        }

        // ---- Rückmeldungen der Engine (auf thread) ----
        @Override public synchronized void onRedirectReceived(UrlRequest r, UrlResponseInfo i, String next) {
            redirected = true;   // nie folgen: SafeHttpClient prüft das Ziel und stellt selbst eine neue Anfrage
            info = i;
            notifyAll();
            r.cancel();
        }
        @Override public synchronized void onResponseStarted(UrlRequest r, UrlResponseInfo i) { info = i; notifyAll(); }
        @Override public synchronized void onReadCompleted(UrlRequest r, UrlResponseInfo i, ByteBuffer b) { b.flip(); filled = true; notifyAll(); }
        @Override public void onSucceeded(UrlRequest r, UrlResponseInfo i) { end(null); }
        @Override public void onFailed(UrlRequest r, UrlResponseInfo i, HttpException e) { end(new IOException("platform http", e)); }
        @Override public void onCanceled(UrlRequest r, UrlResponseInfo i) { end(new InterruptedIOException("cancelled")); }

        private synchronized void end(IOException why) {
            ended = true;
            failure = why;
            notifyAll();
            thread.execute(() -> shutdown(0));
        }

        /** Engine beenden, sobald sie die Anfrage losgelassen hat (unmittelbar nach der letzten Rückmeldung kann sie noch zählen). */
        private void shutdown(int attempt) {
            try { engine.shutdown(); } catch (RuntimeException busy) {
                if (attempt < 50) { try { thread.schedule(() -> shutdown(attempt + 1), 100, TimeUnit.MILLISECONDS); return; } catch (RejectedExecutionException e) { /* schon beendet */ } }
            }
            thread.shutdown();
        }

        // ---- Answer ----
        @Override public int code() { return info.getHttpStatusCode(); }
        @Override public String header(String name) {
            String last = null;
            for (Map.Entry<String, String> h : info.getHeaders().getAsList()) if (h.getKey().equalsIgnoreCase(name)) last = h.getValue();
            return last;
        }
        @Override public long headerBytes() {
            long n = 0;
            List<Map.Entry<String, String>> all = info.getHeaders().getAsList();
            for (Map.Entry<String, String> h : all) n += h.getKey().length() + h.getValue().getBytes(StandardCharsets.UTF_8).length + 4;
            return n;
        }
        @Override public long contentLength() {
            String v = header("Content-Length");
            try { return v == null ? -1 : Math.max(-1, Long.parseLong(v.trim())); } catch (NumberFormatException e) { return -1; }
        }
        @Override public InputStream stream() { return this; }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            notifyAll();
            if (engine == null) thread.shutdown();
            else if (!started) thread.execute(() -> shutdown(0));
            else if (!ended) request.cancel();   // endet mit onCanceled → Engine beenden
        }

        // ---- InputStream ----
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (closed) throw new InterruptedIOException("closed");
            if (redirected) return -1;
            if (System.nanoTime() - deadline > 0) { close(); throw new InterruptedIOException("timeout"); }
            if (!buffer.hasRemaining()) {
                if (!ended) {
                    buffer.clear();
                    filled = false;
                    try { request.read(buffer); } catch (RuntimeException e) { buffer.limit(0); throw new IOException("platform http read", e); }
                    try { await(() -> filled, READ_TIMEOUT_MS); }
                    catch (IOException e) { close(); throw e; }
                    if (closed) throw new InterruptedIOException("cancelled");
                }
                if (!filled || !buffer.hasRemaining()) {
                    buffer.limit(0);
                    if (failure != null) throw failure;
                    if (ended) return -1;
                    throw new IOException("empty read");
                }
            }
            int n = Math.min(len, buffer.remaining());
            buffer.get(b, off, n);
            return n;
        }
    }
}
