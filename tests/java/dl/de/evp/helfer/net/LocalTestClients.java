package de.evp.helfer.net;

import java.net.InetAddress;
import java.util.Collections;

/** NUR TESTS (nicht in der App): SafeHttpClient mit den Testregeln, die genau einen lokalen Port zulassen. */
public final class LocalTestClients {
    private LocalTestClients() {}

    /** Alle Prüfschichten aktiv; einzig erlaubtes Ziel ist 127.0.0.1:port, Namen lösen nur zu 127.0.0.1 auf. */
    public static SafeHttpClient loopback(int port) throws Exception {
        InetAddress loop = InetAddress.getByName("127.0.0.1");
        return new SafeHttpClient(NetRules.forLocalTests(null, loop, port), host -> Collections.singletonList(loop), null);
    }

    /** Produktive (strenge) Regeln: lokale Ziele sind gesperrt. */
    public static SafeHttpClient strict() {
        return SafeHttpClient.strict(Collections::emptyList);
    }

    /** TLS-Testserver und Clients aus dem Wegwerf-Schlüssel des Laufs (run.sh, Name dl.example). */
    private static javax.net.ssl.SSLContext context(java.io.File p12, boolean server) throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12"), trust = java.security.KeyStore.getInstance("PKCS12");
        try (java.io.InputStream in = new java.io.FileInputStream(p12)) { ks.load(in, "throwaway".toCharArray()); }
        trust.load(null, null);
        trust.setCertificateEntry("server", ks.getCertificate("server"));
        javax.net.ssl.KeyManagerFactory k = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        k.init(ks, "throwaway".toCharArray());
        TRUST.init(trust);
        javax.net.ssl.SSLContext c = javax.net.ssl.SSLContext.getInstance("TLS");
        c.init(server ? k.getKeyManagers() : null, server ? null : TRUST.getTrustManagers(), null);
        return c;
    }
    private static final javax.net.ssl.TrustManagerFactory TRUST;
    static { try { TRUST = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()); } catch (Exception e) { throw new ExceptionInInitializerError(e); } }

    public static java.net.ServerSocket tlsSocket(java.io.File p12) throws Exception {
        return context(p12, true).getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    }

    /** Wie {@link #loopback}, über TLS und mit einer Netzschicht des Systems; deren Anfragen tragen {@code X-Netz: system}. */
    public static SafeHttpClient system(int port, java.io.File p12, java.util.function.BooleanSupplier usable) throws Exception {
        InetAddress loop = InetAddress.getByName("127.0.0.1");
        javax.net.ssl.SSLSocketFactory tls = context(p12, false).getSocketFactory();
        SafeHttpClient.TestTls t = new SafeHttpClient.TestTls(tls, (javax.net.ssl.X509TrustManager) TRUST.getTrustManagers()[0], null);
        return new SafeHttpClient(NetRules.forLocalTests(null, loop, port), host -> Collections.singletonList(loop), t, new Raw(tls, loop, usable));
    }

    /** Nachgebildete Netzschicht: eine einfache HTTP/1.1-Anfrage über eine eigene TLS-Verbindung. */
    private static final class Raw implements PlatformHttp {
        final javax.net.ssl.SSLSocketFactory tls; final InetAddress to; final java.util.function.BooleanSupplier usable;
        Raw(javax.net.ssl.SSLSocketFactory tls, InetAddress to, java.util.function.BooleanSupplier usable) { this.tls = tls; this.to = to; this.usable = usable; }
        @Override public boolean usable() { return usable.getAsBoolean(); }
        @Override public Answer get(String url, java.util.Map<String, String> headers, long timeoutMs, SafeHttpClient.Cancellation cancellation) throws java.io.IOException {
            java.net.URI u = java.net.URI.create(url);
            java.net.Socket s = tls.createSocket(to, u.getPort());
            try {
                cancellation.attach(() -> { try { s.close(); } catch (java.io.IOException e) { /* zu */ } });
                StringBuilder q = new StringBuilder("GET " + u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery()) + " HTTP/1.1\r\nHost: " + u.getHost() + "\r\nX-Netz: system\r\n");
                headers.forEach((k, v) -> q.append(k).append(": ").append(v).append("\r\n"));
                s.getOutputStream().write(q.append("\r\n").toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                java.io.InputStream in = new java.io.BufferedInputStream(s.getInputStream());
                java.util.List<String> head = new java.util.ArrayList<>();
                for (StringBuilder l = new StringBuilder(); ; ) {
                    int b = in.read();
                    if (b < 0) throw new java.io.EOFException("head");
                    if (b == '\n') { if (l.length() == 0) break; head.add(l.toString()); l.setLength(0); } else if (b != '\r') l.append((char) b);
                }
                java.util.Map<String, String> h = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (String l : head.subList(1, head.size())) h.put(l.substring(0, l.indexOf(':')).trim(), l.substring(l.indexOf(':') + 1).trim());
                int code = Integer.parseInt(head.get(0).split(" ")[1]);
                long length = Long.parseLong(h.getOrDefault("Content-Length", "-1"));
                return new Answer() {
                    long left = length;
                    @Override public int code() { return code; }
                    @Override public String header(String n) { return h.get(n); }
                    @Override public long headerBytes() { return head.stream().mapToLong(String::length).sum(); }
                    @Override public long contentLength() { return length; }
                    @Override public java.io.InputStream stream() {
                        return new java.io.InputStream() {   // meldet einen zu kurzen Rumpf wie die echte Schicht als Fehler
                            @Override public int read() throws java.io.IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 255; }
                            @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                                if (left == 0) return -1;
                                int n = in.read(b, off, (int) Math.min(len, left < 0 ? len : left));
                                if (n < 0 && left > 0) throw new java.io.IOException("short");
                                if (n > 0 && left > 0) left -= n;
                                return n;
                            }
                        };
                    }
                    @Override public void close() { try { s.close(); } catch (java.io.IOException e) { /* zu */ } }
                };
            } catch (java.io.IOException | RuntimeException e) { s.close(); throw e; }
        }
    }

    /** Test-only scheduling/observation at callStart, after the engine's eviction and before connection acquisition.
     * The copied builder preserves every guard, timeout, retry policy and the original pool.
     */
    /** P1 (Abschlussfehler): Test-only – das Schließen jeder Antwort wirft nach dem echten Schließen {@code failure}.
     * Alle Prüfschichten bleiben unverändert; es wird nur der Antwortkörper umhüllt.
     */
    public static void closeThrows(SafeHttpClient http, java.util.function.Supplier<RuntimeException> failure) throws Exception {
        java.lang.reflect.Field f = SafeHttpClient.class.getDeclaredField("client");
        f.setAccessible(true);
        okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) f.get(http);
        f.set(http, client.newBuilder().addInterceptor(chain -> {
            okhttp3.Response r = chain.proceed(chain.request());
            okhttp3.ResponseBody body = r.body();
            okhttp3.ResponseBody wrapped = new okhttp3.ResponseBody() {
                @Override public okhttp3.MediaType contentType() { return body.contentType(); }
                @Override public long contentLength() { return body.contentLength(); }
                @Override public okio.BufferedSource source() { return body.source(); }
                @Override public void close() { body.close(); throw failure.get(); }
            };
            return r.newBuilder().body(wrapped).build();
        }).build());
    }

    public static void observe(SafeHttpClient http, okhttp3.EventListener listener) throws Exception {
        java.lang.reflect.Field f = SafeHttpClient.class.getDeclaredField("client");
        f.setAccessible(true);
        okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) f.get(http);
        f.set(http, client.newBuilder().eventListener(listener).build());
    }
}
