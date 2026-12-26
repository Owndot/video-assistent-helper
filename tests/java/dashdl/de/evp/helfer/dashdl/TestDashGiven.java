package de.evp.helfer.dashdl;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.zip.Deflater;

import de.evp.helfer.dash.DashLimits;
import de.evp.helfer.dl.JobSlots;
import de.evp.helfer.hls.HlsException;
import de.evp.helfer.net.LocalTestClients;
import de.evp.helfer.net.RequestContext;
import de.evp.helfer.net.SafeHttpClient;
import de.evp.helfer.dashdl.TestDashEngine.Rig;
import de.evp.helfer.dashdl.TestDashEngine.Server;

import static de.evp.helfer.dashdl.TestDashEngine.BIND;
import static de.evp.helfer.dashdl.TestDashEngine.PEER;
import static de.evp.helfer.dashdl.TestDashEngine.await;
import static de.evp.helfer.dashdl.TestDashEngine.check;
import static de.evp.helfer.dashdl.TestDashEngine.clean;
import static de.evp.helfer.dashdl.TestDashEngine.fpAll;
import static de.evp.helfer.dashdl.TestDashEngine.fpOf;
import static de.evp.helfer.dashdl.TestDashEngine.journalText;
import static de.evp.helfer.dashdl.TestDashEngine.mpd;
import static de.evp.helfer.dashdl.TestDashEngine.newId;
import static de.evp.helfer.dashdl.TestDashEngine.optionIds;

/**
 * dashplan v3 (Kadri gibt den Manifesttext mit, den es am laufenden Video belegt hat) und die weiteren Anfrageformen nach 403, über
 * den echten Koordinator gegen einen lokalen Server.
 *   TestDashGiven FIXTURES_DIR ARBEITSORDNER server.p12
 */
public final class TestDashGiven {
    private TestDashGiven() {}

    static byte[] pack(String text) { return pack(text.getBytes(StandardCharsets.UTF_8)); }
    static byte[] pack(byte[] raw) { return pack(raw, 1); }
    /** {@code raw} {@code times}-mal hintereinander, ohne es im Speicher zu wiederholen. */
    static byte[] pack(byte[] raw, int times) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int i = 0; i < times; i++) {
            d.setInput(raw);
            while (!d.needsInput()) out.write(buf, 0, d.deflate(buf));
        }
        d.finish();
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    static String plan(Rig r, String url, String fp, String alt, byte[] given) { return r.engine.planGiven(PEER, BIND, url, fp, new int[] {0, 2}, RequestContext.NONE, alt, given); }

    static String field(String json, String name) { String v = TestDashEngine.field(json, name); return v == null ? "" : v; }

    static String save(Rig r, String plan, String[] idOut) throws Exception {
        String id = newId();
        if (idOut != null) idOut[0] = id;
        r.engine.start(PEER, BIND, id, field(plan, "planId"), optionIds(plan).get(1), "Film");
        return await(r, id);
    }

    public static void main(String[] args) throws Exception {
        TestDashEngine.fx = new File(args[0]);
        TestDashEngine.base = new File(args[1]);
        TestDashEngine.base.mkdirs();
        Server s = new Server();
        try {
            given(s);
            parts(s);
            hostile(s);
            ways(s);
            system(new File(args[2]));
        } finally { s.srv.stop(0); }
        System.out.println("RESULT passed=" + TestDashEngine.passed + " failed=" + TestDashEngine.failed);
        System.exit(TestDashEngine.failed == 0 ? 0 : 1);
    }

    static void given(Server s) throws Exception {
        s.reset();
        Rig r = new Rig("given", s);
        String m = mpd(), url = s.mpdUrl(), fp = fpOf(m, url);
        // Der Server liefert inzwischen ein anderes Manifest (wie eine Seite, die jedes Mal neu signiert)
        s.mpdText = m.replace("<Period", "<BaseURL>?neu</BaseURL><Period");
        String old = plan(r, url, fp, null, null);
        check("ohne Text: der eigene Abruf bringt ein anderes Manifest → manifest_mismatch wie bisher", "manifest_mismatch".equals(field(old, "reason")) && s.mpds.get() == 1, old);
        s.mpds.set(0);
        String p = plan(r, url, fp, null, pack(m));
        check("mit Text: Plan mit denselben zwei Optionen, ohne Abruf des Manifests; Antwort ohne Adresse", "true".equals(field(p, "ok")) && optionIds(p).size() == 2 && s.mpds.get() == 0 && clean(p, s), p);
        String[] id = new String[1];
        String fin = save(r, p, id);
        check("mit Text: vollständiger Download, das Manifest wird auch dabei nicht geholt", "done".equals(field(fin, "state")) && "13".equals(field(fin, "of")) && s.mpds.get() == 0, fin + " " + s.mpds);
        check("mit Text: keine Cookies, Anmeldung oder Origin; nichts vom Manifest auf dem Gerät", s.leaks.isEmpty() && clean(journalText(r, id[0]), s) && !journalText(r, id[0]).contains("MPD"), s.leaks);

        // Unterbrechung: die automatischen Versuche nehmen denselben Text
        s.reset();
        s.mpdText = m.replace("<Period", "<BaseURL>?neu2</BaseURL><Period");
        s.fail503.set(2);
        fin = save(r, plan(r, url, fp, null, pack(m)), null);
        check("mit Text: nach zwei 503 von selbst weiter bis zur Datei, ohne plan_changed", "done".equals(field(fin, "state")) && s.mpds.get() == 0, fin);

        // Mehrere Server im Manifest, gewählt ist der zweite
        s.reset();
        String two = m.replaceFirst("<Period", "<BaseURL>http://127.0.0.1:" + s.port + "/x/void/</BaseURL><BaseURL>http://cdn-b.test:" + s.port + "/f/avc/</BaseURL><Period");
        p = plan(r, url, fpAll(two, url), "m:1", pack(two));
        fin = save(r, p, null);
        check("mit Text und Auswahl m:1: alles vom zweiten Server, Manifest nicht geholt", "done".equals(field(fin, "state")) && s.mpds.get() == 0
            && new java.util.HashSet<>(s.hosts).equals(java.util.Collections.singleton("cdn-b.test:" + s.port)), fin + " " + s.hosts);
        check("mit Text ohne Auswahl bei zwei Servern → mpd_baseurl_multiple", "mpd_baseurl_multiple".equals(field(plan(r, url, fpAll(two, url), null, pack(two)), "reason")), "");
        check("mit Text und nicht erklärter Auswahl → mpd_alt_invalid", "mpd_alt_invalid".equals(field(plan(r, url, fpAll(two, url), "m:5", pack(two)), "reason")), "");
    }

    static boolean ok(String json) { return "true".equals(field(json, "ok")); }

    /** Übergabe in Teilen (dashmpd) und dashplan v3 über den Koordinator. */
    static void parts(Server s) throws Exception {
        s.reset();
        Rig r = new Rig("parts", s);
        String m = mpd(), url = s.mpdUrl(), fp = fpOf(m, url);
        s.mpdText = m.replace("<Period", "<BaseURL>?neu</BaseURL><Period");
        byte[] t = pack(m), a = Arrays.copyOf(t, 100), b = Arrays.copyOfRange(t, 100, 300), c = Arrays.copyOfRange(t, 300, t.length), peer2 = PEER.clone();
        peer2[0] ^= 1;
        String n = GivenTexts.sha256(t);
        java.util.function.BiFunction<byte[], String, String> plan = (peer, name) -> r.engine.plan(peer, BIND, url, fp, null, RequestContext.NONE, null, name);
        boolean all = ok(r.engine.part(PEER, n, 0, 3, a)) && ok(r.engine.part(PEER, n, 1, 3, b));
        check("Teile: vor dem letzten Teil gibt es keinen Plan → mpd_missing", all && "mpd_missing".equals(field(plan.apply(PEER, n), "reason")), "");
        all = ok(r.engine.part(PEER, n, 0, 3, a)) && ok(r.engine.part(PEER, n, 1, 3, b)) && ok(r.engine.part(PEER, n, 2, 3, c));
        String foreign = plan.apply(peer2, n), p = plan.apply(PEER, n), again = plan.apply(PEER, n);
        check("Teile: vollständig → Plan ohne Abruf des Manifests, nur für dieselbe Kanal-Sitzung und nur einmal", all && "mpd_missing".equals(field(foreign, "reason")) && ok(p)
            && "mpd_missing".equals(field(again, "reason")) && s.mpds.get() == 0, foreign + p + again);
        String fin = save(r, p, null);
        check("Teile: vollständiger Download, Manifest nicht geholt", "done".equals(field(fin, "state")) && s.mpds.get() == 0, fin);
        String[][] wrong = {{"zweiter Teil ohne ersten", ""}, {"Teil ausgelassen", "0"}, {"Teil doppelt", "01"}, {"andere Prüfsumme mittendrin", "0x"}, {"andere Anzahl mittendrin", "0o"}, {"mehr Teile als erlaubt", "m"}};
        int refused = 0;
        for (String[] w : wrong) {
            r.engine.part(peer2, n, 0, 1, new byte[] {1});   // fremde Sitzung stört nicht
            if (w[1].startsWith("0")) r.engine.part(PEER, n, 0, 3, a);
            if (w[1].equals("01")) r.engine.part(PEER, n, 1, 3, b);
            String x = w[1].equals("0") ? r.engine.part(PEER, n, 2, 3, c) : w[1].equals("0x") ? r.engine.part(PEER, n.substring(1) + "0", 1, 3, b) : w[1].equals("0o") ? r.engine.part(PEER, n, 1, 4, b)
                : w[1].equals("m") ? r.engine.part(PEER, n, 0, GivenTexts.MAX_PARTS + 1, a) : r.engine.part(PEER, n, 1, 3, b);
            // danach ist alles verworfen: auch ein richtiger Rest hilft nicht mehr
            boolean gone = !ok(r.engine.part(PEER, n, 2, 3, c)) && "mpd_missing".equals(field(plan.apply(PEER, n), "reason"));
            if ("mpd_part".equals(field(x, "reason")) && gone) refused++; else System.out.println("     nicht abgelehnt: " + w[0] + " " + x);
        }
        check("Teile: " + wrong.length + " falsche Folgen abgelehnt, der Text ist danach verworfen", refused == wrong.length, refused);
        r.engine.part(PEER, n, 0, 2, a); r.engine.part(PEER, n, 1, 2, c);
        check("Teile: Prüfsumme passt nicht zum Inhalt → mpd_missing", "mpd_missing".equals(field(plan.apply(PEER, n), "reason")), "");

        GivenTexts g = new GivenTexts();
        byte[] block = new byte[11_250];
        int fit = 0;
        while (fit < GivenTexts.MAX_PARTS && g.add(PEER, n, fit, GivenTexts.MAX_PARTS, block, 0)) fit++;
        byte[] full = g.take(PEER, GivenTexts.sha256(new byte[fit * block.length]), 0);
        check("Teile: angekündigte, aber fehlende Teile → kein Text, auch wenn der Inhalt schon vollständig wäre", g.add(peer2, GivenTexts.sha256(a), 0, 2, a, 0) && g.take(peer2, GivenTexts.sha256(a), 0) == null, "");
        check("Teile: höchstens " + GivenTexts.MAX_BYTES + " Byte zusammen", fit == 16 && full == null, fit);
        for (fit = 0; fit < 16 && g.add(PEER, n, fit, 16, new byte[11_400], 0); ) fit++;
        check("Teile: über der Gesamtgröße abgelehnt", fit == 15, fit);
        check("Teile: verfallen nach zwei Minuten", g.add(PEER, GivenTexts.sha256(a), 0, 1, a, 1000) && g.take(PEER, GivenTexts.sha256(a), 1000 + GivenTexts.TTL_MS) == null
            && g.add(PEER, GivenTexts.sha256(a), 0, 1, a, 1000) && g.take(PEER, GivenTexts.sha256(a), 999 + GivenTexts.TTL_MS) != null, "");
        for (int i = 0; i <= GivenTexts.MAX_PEERS; i++) g.add(new byte[] {(byte) i}, GivenTexts.sha256(a), 0, 1, a, 5000);
        check("Teile: höchstens vier Sitzungen gleichzeitig, die älteste fällt heraus", g.take(new byte[] {0}, GivenTexts.sha256(a), 5000) == null && g.take(new byte[] {1}, GivenTexts.sha256(a), 5000) != null
            && g.take(new byte[] {(byte) GivenTexts.MAX_PEERS}, GivenTexts.sha256(a), 5000) != null, "");
    }

    static void hostile(Server s) throws Exception {
        s.reset();
        Rig r = new Rig("hostile", s);
        String m = mpd(), url = s.mpdUrl(), fp = fpOf(m, url);
        String[] res = {
            plan(r, url, fp, null, pack(m.replace("mediaPresentationDuration", "x=\"1\" mediaPresentationDuration").replaceFirst("bandwidth=\"\\d+", "$01"))),
            plan(r, url.replace("/f/avc/", "/f/other/"), fp, null, pack(m)),
        };
        check("Text passt nicht zum Abdruck (geändert) bzw. gleicher Text unter anderer Adresse → manifest_mismatch",
            Arrays.stream(res).allMatch(x -> "manifest_mismatch".equals(field(x, "reason")) && "fingerprint".equals(field(x, "phase"))), Arrays.toString(res));
        byte[] ok = pack(m), cut = Arrays.copyOf(ok, ok.length - 5), more = Arrays.copyOf(ok, ok.length + 3);
        String[] broken = {plan(r, url, fp, null, cut), plan(r, url, fp, null, more), plan(r, url, fp, null, new byte[] {1, 2, 3, 4}), plan(r, url, fp, null, new byte[] {(byte) 0xff}), plan(r, url, fp, null, pack(""))};
        check("Text abgeschnitten, mit Anhang, kein deflate oder leer → mpd_given, Phase mpd_given",
            Arrays.stream(broken).allMatch(x -> "mpd_given".equals(field(x, "reason")) && "mpd_given".equals(field(x, "phase"))), Arrays.toString(broken));
        byte[] bomb = pack(new byte[1_000_000], 200);
        Runtime rt = Runtime.getRuntime();
        String b;
        try { b = plan(r, url, fp, null, bomb); } catch (OutOfMemoryError e) { b = "kein Speicher"; }
        check("Stark komprimierter Riese (200 MB in " + bomb.length / 1024 + " KB) → manifest_size, ohne ihn auszupacken", "manifest_size".equals(field(b, "reason")) && rt.maxMemory() < 120L << 20, b);
        char[] pad = new char[DashLimits.MAX_MANIFEST_BYTES - m.getBytes(StandardCharsets.UTF_8).length];
        Arrays.fill(pad, ' ');
        String full = m + new String(pad);
        check("Text genau an der Größengrenze wird angenommen, ein Byte mehr nicht", "true".equals(field(plan(r, url, fp, null, pack(full)), "ok")) && "manifest_size".equals(field(plan(r, url, fp, null, pack(full + " ")), "reason")), "");
        String[][] prof = {
            {"Kopierschutz", m.replace("<Representation id=\"0\"", "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\"/><Representation id=\"0\""), "dash_protected"},
            {"Livestream", m.replace("type=\"static\"", "type=\"dynamic\""), "dash_live"},
            {"ohne Ton", m.replaceAll("(?s)<AdaptationSet id=\"1\".*?</AdaptationSet>", ""), "dash_no_audio"},
        };
        for (String[] t : prof) {
            String x = plan(r, url, fpOf(t[1], url), null, pack(t[1]));
            check("mitgegebener Text: " + t[0] + " → " + t[2] + " (dieselben Regeln wie beim eigenen Abruf)", t[2].equals(field(x, "reason")), x);
        }
        String dtd = plan(r, url, fp, null, pack("<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY a \"b\">]><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"/>"));
        check("mitgegebener Text mit DOCTYPE wird vom strengen Leser abgelehnt", field(dtd, "reason").startsWith("mpd_") && "mpd_parse".equals(field(dtd, "phase")), dtd);
        for (String host : new String[] {"10.0.0.1", "192.168.1.1:8080", "localhost:" + s.port, "169.254.169.254"}) {
            String t = m.replaceFirst("<Period", "<BaseURL>http://" + host + "/f/avc/</BaseURL><Period");
            String x = plan(r, url, fpOf(t, url), null, pack(t));
            check("mitgegebener Text nennt ein verbotenes Ziel (" + host + ") → blocked_host, kein Abruf", "blocked_host".equals(field(x, "reason")) && s.asked.isEmpty(), x);
        }
        String file = plan(r, "file:///sdcard/x.mpd", fp, null, pack(m));
        check("Adresse des Manifests ohne http(s) wird auch mit Text abgelehnt", "false".equals(field(file, "ok")) && field(file, "planId").isEmpty() && "mpd_given".equals(field(file, "phase")), file);
        s.redirectPrivate = true;
        String fin = save(r, plan(r, url, fp, null, pack(m)), null);
        check("Stück leitet auf ein Privatnetz weiter → blockiert, keine Datei", field(fin, "reason").startsWith("blocked") && r.store.committed.get() == 0, fin);
    }

    static final String AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36";
    static final RequestContext PAGE = RequestContext.of("http://site.example/", AGENT), SECURE = RequestContext.of("https://site.example/", AGENT);
    static String h(HttpExchange x, String name) { String v = x.getRequestHeaders().getFirst(name); return v == null ? "" : v; }
    static boolean part(HttpExchange x) { return !x.getRequestURI().getPath().endsWith(".mpd"); }

    /** Abruf mit Seitenkontext: Plan (selbst geladen) und Auftrag; Ergebnis des Auftrags. */
    static String go(Rig r, Server s) throws Exception {
        String url = s.mpdUrl(), m = mpd();
        String p = r.engine.plan(PEER, BIND, url, fpOf(m, url), null, PAGE);
        if (!"true".equals(field(p, "ok"))) return p;
        String fin = save(r, p, null);
        s.asked.removeIf(a -> a.startsWith("manifest.mpd"));   // hier zählen nur die Spuren
        return fin;
    }
    static long count(Server s, String start, String end) { return s.asked.stream().filter(a -> a.startsWith(start) && a.endsWith(end)).count(); }

    static void ways(Server s) throws Exception {
        // Jeder Server nimmt nur eine bestimmte Form; die übrigen weist er mit 403 ab
        Object[][] only = {
            {"wie ein Videoplayer (Accept-Language)", (java.util.function.ToIntFunction<HttpExchange>) x -> part(x) && h(x, "Accept-Language").isEmpty() ? 403 : 0, "403,200", 1L},
            {"Videoplayer ohne Herkunft der Seite", (java.util.function.ToIntFunction<HttpExchange>) x -> part(x) && (h(x, "Accept-Language").isEmpty() || !h(x, "Referer").isEmpty()) ? 403 : 0, "403,403,200", 2L},
            {"eigener Name ohne Browserkennung", (java.util.function.ToIntFunction<HttpExchange>) x -> part(x) && h(x, "User-Agent").startsWith("Mozilla") ? 403 : 0, "403,403,403,200", 3L},
        };
        for (Object[] o : only) {
            s.reset();
            Rig r = new Rig("ways" + o[3], s);
            @SuppressWarnings("unchecked") java.util.function.ToIntFunction<HttpExchange> f = (java.util.function.ToIntFunction<HttpExchange>) o[1];
            s.refuse = f;
            String fin = go(r, s);
            long no = count(s, "", " 403");
            check("403, Server nimmt nur „" + o[0] + "“ → Datei; je Spur nur " + o[3] + " Abweisung(en), danach gleich richtig", "done".equals(field(fin, "state")) && o[2].equals(field(fin, "tries"))
                && no == 2 * (long) o[3] && s.asked.size() == 13 + no && s.leaks.isEmpty(), fin + " " + s.asked);
        }
        s.reset();
        Rig r = new Rig("waysno", s);
        s.refuse = x -> part(x) ? 403 : 0;
        String fin = go(r, s);
        check("403 in jeder Form → http_403 am Anfang, je Spur jede Form genau einmal (4 Anfragen), keine Datei", "http_403".equals(field(fin, "reason")) && "interrupted".equals(field(fin, "state"))
            && s.asked.size() <= 8 && s.asked.stream().collect(Collectors.groupingBy(a -> a, Collectors.counting())).values().stream().allMatch(n -> n <= 4) && r.store.committed.get() == 0, fin + " " + s.asked);
        // dieselbe Spur noch einmal (nächstes Stück, zweiter Abruf gleichzeitig): die weiteren Formen nicht von vorn
        SafeHttpClient any = LocalTestClients.strict();
        Ways w = new Ways(any, any, PAGE);
        int[] n1 = {0};
        String[] why = {"", ""};
        int[] at = {0, 0};
        for (int i = 0; i < 2; i++) {
            try { w.get("http://dl.example/x.m4s", new SafeHttpClient.Cancellation(), (hc, c) -> { n1[0]++; throw new HlsException("http_403"); }); }
            catch (HlsException e) { why[i] = e.reason; }
            at[i] = n1[0];
        }
        check("Keine Form hilft: beim nächsten Stück derselben Spur nur noch eine Anfrage", at[0] == 4 && at[1] == 5 && why[0].equals("http_403") && why[1].equals("http_403"), at[0] + " " + at[1]);
        // Überlastung während der weiteren Versuche: sofort Schluss
        s.reset();
        Rig r2 = new Rig("ways429", s);
        s.refuse = x -> !part(x) ? 0 : h(x, "Accept-Language").isEmpty() ? 403 : 429;
        fin = go(r2, s);
        check("429 während der weiteren Formen → keine weitere Form, Grund bleibt http_403", "http_403".equals(field(fin, "reason")) && "403,429".equals(field(fin, "tries")) && s.asked.size() <= 4, fin + " " + s.asked);
        // 403 erst mitten im Download: einmal die weiteren Formen, dann geht es mit der gefundenen weiter
        s.reset();
        Rig r3 = new Rig("waysmid", s);
        s.refuse = x -> x.getRequestURI().getPath().matches(".*chunk-1-0000[3-5]\\.m4s") && !h(x, "Referer").isEmpty() ? 403 : 0;
        fin = go(r3, s);
        check("403 erst ab dem dritten Bildstück → andere Form, vollständige Datei", "done".equals(field(fin, "state")) && "403,403,200".equals(field(fin, "tries")) && count(s, "chunk-1-", " 403") <= 3, fin + " " + s.asked);
        // andere Antworten lösen keine weiteren Formen aus
        for (int code : new int[] {401, 404, 410}) {
            s.reset();
            Rig r4 = new Rig("ways" + code, s);
            s.refuse = x -> part(x) ? code : 0;
            fin = go(r4, s);
            check(code + " löst keine weiteren Formen aus", ("http_" + code).equals(field(fin, "reason")) && s.asked.size() <= 2 && field(fin, "tries").isEmpty(), fin + " " + s.asked);
        }
        // Weiterleitung auf ein Privatnetz in einer der weiteren Formen beendet alles
        s.reset();
        Rig r5 = new Rig("waysred", s);
        s.refuse = x -> {
            if (!part(x)) return 0;
            if (h(x, "Accept-Language").isEmpty()) return 403;
            x.getResponseHeaders().set("Location", "http://10.0.0.1/x");
            return 302;
        };
        fin = go(r5, s);
        check("weitere Form leitet auf ein Privatnetz → blockiert, keine weitere Form", field(fin, "reason").startsWith("blocked") && s.asked.size() <= 4, fin + " " + s.asked);
        // Manifest selbst abgewiesen: dieselben Formen
        s.reset();
        Rig r6 = new Rig("waysmpd", s);
        s.refuse = x -> !part(x) && h(x, "Accept-Language").isEmpty() ? 403 : 0;
        String url = s.mpdUrl(), p = r6.engine.plan(PEER, BIND, url, fpOf(mpd(), url), null, PAGE);
        check("Manifest nur für einen Videoplayer → Plan nach zwei Anfragen", "true".equals(field(p, "ok")) && s.mpds.get() == 2, p + " " + s.mpds);
        s.reset();
        s.refuse = x -> part(x) ? 0 : 403;
        p = r6.engine.plan(PEER, BIND, url, fpOf(mpd(), url), null, PAGE);
        check("Manifest in keiner Form → http_403, vier Anfragen", "http_403".equals(field(p, "reason")) && s.mpds.get() == 4, p + " " + s.mpds);
    }

    /** Netzschicht des Systems (auf dem Handy HttpEngine) über TLS: Server lässt nur sie zu. */
    static void system(File p12) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(p12)) { ks.load(in, "throwaway".toCharArray()); }
        javax.net.ssl.KeyManagerFactory k = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        k.init(ks, "throwaway".toCharArray());
        javax.net.ssl.SSLContext tls = javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(k.getKeyManagers(), null, null);
        HttpsServer hs = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hs.setHttpsConfigurator(new HttpsConfigurator(tls));
        Server s = new Server(hs);
        try {
            String m = mpd(), url = "https://dl.example:" + s.port + "/f/avc/manifest.mpd";
            for (boolean usable : new boolean[] {true, false}) {
                s.reset();
                s.refuse = x -> h(x, "X-Netz").equals("system") ? 0 : 403;
                Rig r = new Rig("system" + usable, s);
                SafeHttpClient http = LocalTestClients.system(s.port, p12, () -> usable);
                DashEngine e = new DashEngine(http, r.store, r.events, new File(r.root.getParentFile(), "tls"), r.remux, new JobSlots(2, 4), 1_000_000);
                String p = e.planGiven(PEER, BIND, url, fpOf(m, url), null, SECURE, null, pack(m)), id = newId();
                e.start(PEER, BIND, id, field(p, "planId"), optionIds(p).get(1), "Film");
                String fin = e.status(id);
                for (int i = 0; i < 1000 && "running".equals(field(fin, "state")); i++) { Thread.sleep(20); fin = e.status(id); }
                List<String> asked = s.asked;
                if (usable) check("Server lässt nur die Netzschicht von Android zu → Datei, je Spur vier Abweisungen, dann alles darüber", "done".equals(field(fin, "state"))
                    && "403,403,403,403,200".equals(field(fin, "tries")) && count(s, "", " 403") == 8 && asked.size() == 21 && s.leaks.isEmpty(), fin + " " + asked);
                else check("dieselbe Seite, Netzschicht nicht nutzbar (Proxy) → http_403, je Spur vier Anfragen", "http_403".equals(field(fin, "reason")) && asked.size() <= 8, fin + " " + asked);
            }
        } finally { hs.stop(0); }
    }
}
