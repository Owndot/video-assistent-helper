package de.evp.helfer.dashdl;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.evp.helfer.dash.DashException;
import de.evp.helfer.hls.HlsException;
import de.evp.helfer.hls.HlsRemux;
import de.evp.helfer.net.RequestContext;

import static de.evp.helfer.dashdl.TestDashEngine.BIND;
import static de.evp.helfer.dashdl.TestDashEngine.PEER;
import static de.evp.helfer.dashdl.TestDashEngine.check;
import static de.evp.helfer.dashdl.TestDashEngine.field;
import static de.evp.helfer.dashdl.TestDashEngine.newId;
import static de.evp.helfer.dashdl.TestDashEngine.optionIds;

/**
 * DASH-WebM (VP9 + Opus): Leser ({@link Webm}), Zusammenbau ({@link WebmRemux}) und der ganze Auftrag in {@link DashEngine} mit
 * dem ECHTEN Zusammenbau gegen den lokalen Server. Soll-Inhalt: die Blöcke jeder Spur sind byte-gleich mit denen der Stücke –
 * verglichen mit einem zweiten, hier geschriebenen einfachen Blocksucher. ffprobe/framemd5/Media3/Chromium: run_webm.sh.
 *   java TestDashWebm FIXTURES_DIR WORK_DIR [AUSGABE.webm]
 */
public final class TestDashWebm {
    static File dir, tmp;

    // ------------------------------------------------------------------ unabhängiger Blocksucher (nur bekannte Größen)

    static int[] vint(byte[] b, int p, boolean marker) {       // {Wert, Länge}; −1 = unbekannt
        int n = Integer.numberOfLeadingZeros(b[p] & 0xff) - 23;
        long v = marker ? b[p] & 0xff : (b[p] & 0xff) & ((1 << (8 - n)) - 1);
        boolean ones = !marker && v == (1 << (8 - n)) - 1;
        for (int i = 1; i < n; i++) { v = (v << 8) | (b[p + i] & 0xff); ones &= (b[p + i] & 0xff) == 0xff; }
        return new int[] {ones ? -1 : (int) v, n};
    }

    /** Liefert je Block "spur ms schlüssel sha(payload)" in Dateireihenfolge. */
    static void blocks(byte[] b, int from, int to, long[] cluster, List<String> out) {
        for (int p = from; p < to; ) {
            int[] id = vint(b, p, true), sz = vint(b, p + id[1], false);
            int body = p + id[1] + sz[1], end = sz[0] < 0 ? to : body + sz[0];
            if (id[0] == 0x18538067 || id[0] == 0x1F43B675) blocks(b, body, end, cluster, out);
            else if (id[0] == 0xE7) { long v = 0; for (int i = body; i < end; i++) v = (v << 8) | (b[i] & 0xff); cluster[0] = v; }
            else if (id[0] == 0xA3 || id[0] == 0xA0) {
                int q = body, qe = end;
                boolean group = id[0] == 0xA0, ref = false;
                if (group) for (int g = body; g < end; ) {
                    int[] gi = vint(b, g, true), gs = vint(b, g + gi[1], false);
                    int gb = g + gi[1] + gs[1];
                    if (gi[0] == 0xA1) { q = gb; qe = gb + gs[0]; }
                    if (gi[0] == 0xFB) ref = true;
                    g = gb + gs[0];
                }
                long ms = cluster[0] + (short) (((b[q + 1] & 0xff) << 8) | (b[q + 2] & 0xff));
                boolean key = group ? !ref : (b[q + 3] & 0x80) != 0;
                out.add((b[q] & 0x7f) + " " + ms + " " + key + " " + TestDashEngine.sha(Arrays.copyOfRange(b, q + 4, qe)));
            }
            p = end;
        }
    }

    static List<String> blocks(byte[] b) { List<String> l = new ArrayList<>(); blocks(b, 0, b.length, new long[1], l); return l; }

    static byte[] read(String name) throws IOException { return Files.readAllBytes(new File(dir, name).toPath()); }

    static File file(byte[] b) throws IOException {
        File f = File.createTempFile("webm", ".bin", tmp);
        Files.write(f.toPath(), b);
        return f;
    }

    interface Act { void run() throws Exception; }

    static String reason(Act a) {
        try { a.run(); return "ok"; }
        catch (DashException e) { return e.reason; }
        catch (HlsException e) { return e.reason; }
        catch (Throwable t) { return t.toString(); }
    }

    static String mpd() throws IOException { return new String(read("manifest.mpd"), StandardCharsets.UTF_8); }

    // ------------------------------------------------------------------ Bausteine für gezielt fehlerhafte Dateien

    static byte[] el(int id, byte[]... parts) throws IOException {
        ByteArrayOutputStream c = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        for (byte[] p : parts) c.write(p);
        WebmRemux.id(o, id);
        WebmRemux.size(o, c.size());
        o.write(c.toByteArray());
        return o.toByteArray();
    }

    static byte[] num(int id, long v) throws IOException { ByteArrayOutputStream o = new ByteArrayOutputStream(); WebmRemux.uint(o, id, v); return o.toByteArray(); }

    static byte[] txt(int id, String s) throws IOException { return el(id, s.getBytes(StandardCharsets.US_ASCII)); }

    static byte[] cat(byte[]... parts) throws IOException { ByteArrayOutputStream o = new ByteArrayOutputStream(); for (byte[] p : parts) o.write(p); return o.toByteArray(); }

    static byte[] head(String type) throws IOException { return el(Webm.ID_EBML, num(0x42F7, 1), num(0x42F2, 4), num(0x42F3, 8), txt(0x4282, type), num(0x4287, 4), num(0x4285, 2)); }

    static byte[] unknownSegment(byte[]... parts) throws IOException {
        return cat(new byte[] {0x18, 0x53, (byte) 0x80, 0x67, 1, -1, -1, -1, -1, -1, -1, -1}, cat(parts));
    }

    static final byte[] OPUS_HEAD = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 1, (byte) 0x80, (byte) 0xbb, 0, 0, 0, 0, 0};

    static byte[] videoTrack(byte[]... extra) throws IOException {
        return el(Webm.ID_TRACK, cat(num(0xD7, 1), num(0x73C5, 1), num(0x83, 1), txt(0x86, "V_VP9")), el(0xE0, num(0xB0, 320), num(0xBA, 134)), cat(extra));
    }

    static byte[] audioTrack(byte[]... extra) throws IOException {
        return el(Webm.ID_TRACK, cat(num(0xD7, 1), num(0x73C5, 1), num(0x83, 2), txt(0x86, "A_OPUS")), el(0xE1, num(0x9F, 2)), cat(extra));
    }

    static byte[] init(byte[] track) throws IOException { return cat(head("webm"), unknownSegment(el(Webm.ID_INFO, num(Webm.ID_SCALE, 1_000_000)), el(Webm.ID_TRACKS, track))); }

    static byte[] simple(int track, int rel, int flags, byte... data) throws IOException {
        return el(Webm.ID_SIMPLE, new byte[] {(byte) (0x80 | track), (byte) (rel >> 8), (byte) rel, (byte) flags}, data);
    }

    static byte[] cluster(long ms, byte[]... parts) throws IOException { return el(Webm.ID_CLUSTER, num(Webm.ID_TIME, ms), cat(parts)); }

    static final byte KEY0 = (byte) 0x82;     // VP9: Bildmarke 10, Profil 0

    // ------------------------------------------------------------------ Leser

    static void reader() throws Exception {
        File vi = new File(dir, "init-1.webm"), ai = new File(dir, "init-2.webm"), vs = new File(dir, "chunk-1-7.webm"), as = new File(dir, "chunk-2-0.webm");
        Webm.Track v = Webm.init(vi, "video", "vp09.00.21.08"), a = Webm.init(ai, "audio", "opus");
        check("Leser: echte Init-Dateien (VP9 Profil 0, Opus mit CodecDelay und SeekPreRoll)", v.video && v.profile == 0 && !a.video && a.codecDelayNs == 6_500_000
            && a.seekPreRollNs == 80_000_000 && a.codecPrivate.length == 19, a.codecDelayNs + " " + a.seekPreRollNs);
        check("Leser: \"vp9\" ohne Einzelheiten wird angenommen", "ok".equals(reason(() -> Webm.init(vi, "video", "vp9"))), "");
        Webm.Span s = Webm.segment(vs, v), t = Webm.segment(as, a);
        check("Leser: Stück beginnt mit Vollbild, Zeiten wie im MPD (7 ms, 4004 ms lang; Ton 7 ms samt CodecDelay)", s.key && s.first == 7_000_000 && Math.abs(s.end - 4_011_000_000L) <= 1_000_000
            && t.first == 7_000_000 && Math.abs(t.end - 4_001_000_000L) <= 20_000_000, s.first + " " + s.end + " " + t.end);
        check("Leser: Spurart und Codec müssen zum MPD passen", "codec_mismatch".equals(reason(() -> Webm.init(ai, "video", "vp9"))) && "init_track".equals(reason(() -> Webm.init(ai, "video", "opus"))) && "codec_mismatch".equals(reason(() -> Webm.init(vi, "video", "vp8")))
            && "codec_mismatch".equals(reason(() -> Webm.init(ai, "audio", "vorbis"))), reason(() -> Webm.init(ai, "video", "vp9")));
        Webm.Track p2 = Webm.init(vi, "video", "vp09.02.21.10");
        check("Leser: anderes VP9-Profil im Bild als im MPD → codec_mismatch", "codec_mismatch".equals(reason(() -> Webm.segment(vs, p2))), "");
        check("Leser: MP4-Dateien sind kein WebM", "init_box".equals(reason(() -> Webm.init(new File(TestDashEngine.fx, "avc/init-0.m4s"), "video", "vp9")))
            || "webm_structure".equals(reason(() -> Webm.init(new File(TestDashEngine.fx, "avc/init-0.m4s"), "video", "vp9"))), "");
        check("Leser: WebM-Stück fällt im MP4-Prüfer durch (keine Verwechslung)", !"ok".equals(reason(() -> Fmp4Inspect.segment(vs))), "");
        // gezielt gebaute Dateien
        check("Leser: eigene Init (Video, Ton) in Ordnung", "ok".equals(reason(() -> Webm.init(file(init(videoTrack())), "video", "vp9")))
            && "ok".equals(reason(() -> Webm.init(file(init(audioTrack(el(0x63A2, OPUS_HEAD)))), "audio", "opus"))), reason(() -> Webm.init(file(init(videoTrack())), "video", "vp9")));
        Webm.Track o = Webm.init(file(init(audioTrack(el(0x63A2, OPUS_HEAD)))), "audio", "opus");
        check("Leser: fehlendes CodecDelay kommt aus dem OpusHead (312 Proben = 6,5 ms), SeekPreRoll 80 ms", o.codecDelayNs == 6_500_000 && o.seekPreRollNs == 80_000_000, o.codecDelayNs + " " + o.seekPreRollNs);
        String[][] bad = {
            {"verschlüsselt (ContentEncodings)", "encrypted", "v", "enc"}, {"Alphabild", "init_track", "v", "alpha"}, {"Zusatzdaten je Block", "init_track", "v", "add"},
            {"eigener Zeitmaßstab der Spur", "init_track", "v", "scale"}, {"unbekanntes Element in der Spur", "init_track", "v", "unk"}, {"OpusHead fehlt", "codec_mismatch", "a", "none"},
            {"OpusHead mit 3 Kanälen ohne Zuordnung", "codec_mismatch", "a", "ch3"}};
        for (String[] c : bad) {
            byte[] tr;
            switch (c[3]) {
                case "enc": tr = videoTrack(el(Webm.ID_ENCODINGS, el(0x6240, num(0x5031, 0), num(0x5033, 1)))); break;
                case "alpha": tr = el(Webm.ID_TRACK, cat(num(0xD7, 1), num(0x83, 1), txt(0x86, "V_VP9")), el(0xE0, num(0xB0, 320), num(0xBA, 134), num(0x53C0, 1))); break;
                case "add": tr = videoTrack(num(0x55EE, 1)); break;
                case "scale": tr = videoTrack(el(0x23314F, new byte[] {0x40, 0, 0, 0})); break;
                case "unk": tr = videoTrack(num(0x4DBC, 1)); break;
                case "none": tr = audioTrack(); break;
                default: { byte[] h = OPUS_HEAD.clone(); h[9] = 3; tr = audioTrack(el(0x63A2, h)); }
            }
            String got = reason(() -> Webm.init(file(init(tr)), c[2].equals("v") ? "video" : "audio", c[2].equals("v") ? "vp9" : "opus"));
            check("Leser: Init abgelehnt – " + c[0], c[1].equals(got), got);
        }
        check("Leser: zwei Spuren in einer Init → init_track", "init_track".equals(reason(() -> Webm.init(file(cat(head("webm"), unknownSegment(el(Webm.ID_TRACKS, videoTrack(), audioTrack(el(0x63A2, OPUS_HEAD)))))), "video", "vp9"))), "");
        check("Leser: DocType matroska → init_box", "init_box".equals(reason(() -> Webm.init(file(cat(head("matroska"), unknownSegment(el(Webm.ID_TRACKS, videoTrack())))), "video", "vp9"))), "");
        Webm.Track tv = Webm.init(file(init(videoTrack())), "video", "vp9");
        Object[][] seg = {
            {"in Ordnung, unbekannte Clustergröße, zwei Cluster", "ok", cat(new byte[] {0x1F, 0x43, (byte) 0xB6, 0x75, 1, -1, -1, -1, -1, -1, -1, -1}, num(0xE7, 0), simple(1, 0, 0x80, KEY0), simple(1, 40, 0, (byte) 0x86),
                cluster(80, simple(1, 0, 0, (byte) 0x86)))},
            {"Lacing", "segment_box", cluster(0, simple(1, 0, 0x82, KEY0, (byte) 1))},
            {"fremde Spur", "init_track", cluster(0, simple(2, 0, 0x80, KEY0))},
            {"verschlüsselter Block", "encrypted", cluster(0, el(Webm.ID_ENCRYPTED, new byte[] {1, 2, 3, 4, 5}))},
            {"Vollbild ohne VP9-Bildmarke (z. B. verschlüsselter Inhalt)", "codec_mismatch", cluster(0, simple(1, 0, 0x80, (byte) 0x01, (byte) 0x99))},
            {"Zusatzdaten in der Blockgruppe", "segment_box", cluster(0, el(Webm.ID_GROUP, el(Webm.ID_BLOCK, new byte[] {(byte) 0x81, 0, 0, 0, KEY0}), el(0x75A1, new byte[] {1})))},
            {"rückwärts laufende Zeit", "segment_timing", cluster(100, simple(1, 0, 0x80, KEY0), simple(1, -40, 0, (byte) 0x86))},
            {"Block vor der Clusterzeit", "segment_box", el(Webm.ID_CLUSTER, simple(1, 0, 0x80, KEY0), num(0xE7, 0))},
            {"kein Block", "segment_box", cluster(0)},
            {"Init statt Stück", "segment_box", init(videoTrack())},
            {"abgeschnitten", "webm_structure", Arrays.copyOf(read("chunk-1-7.webm"), 5000)},
            {"leer", "segment_box", new byte[0]}};
        for (Object[] c : seg) {
            String got = reason(() -> Webm.segment(file((byte[]) c[2]), tv));
            check("Leser: Stück – " + c[0] + " → " + c[1], c[1].equals(got), got);
        }
    }

    /** Zufällig veränderte Dateien: nur feste Gründe, keine andere Ausnahme, kein Hänger. */
    static void fuzz() throws Exception {
        Random r = new Random(20261225);
        byte[] vi = read("init-1.webm"), vs = read("chunk-1-7.webm"), as = read("chunk-2-0.webm");
        Webm.Track v = Webm.init(new File(dir, "init-1.webm"), "video", "vp9"), a = Webm.init(new File(dir, "init-2.webm"), "audio", "opus");
        int ok = 0, no = 0;
        String other = "";
        long t0 = System.nanoTime();
        for (int i = 0; i < 3000; i++) {
            byte[] src = i % 3 == 0 ? vi : i % 3 == 1 ? vs : as, b = src.clone();
            int span = i % 3 == 0 ? b.length : Math.min(b.length, 4000);
            for (int k = 0; k <= r.nextInt(4); k++) b[r.nextInt(span)] = (byte) (r.nextInt(3) == 0 ? 0xff : r.nextInt(256));
            if (r.nextInt(4) == 0) b = Arrays.copyOf(b, r.nextInt(b.length) + 1);
            File f = file(b);
            int kind = i % 3;
            String got = reason(() -> { if (kind == 0) Webm.init(f, "video", "vp9"); else Webm.segment(f, kind == 1 ? v : a); });
            f.delete();
            if (got.equals("ok")) ok++; else if (got.matches("[a-z_]{4,20}")) no++; else other = got;
        }
        check("Leser: 3000 veränderte Dateien – nur feste Gründe, keine andere Ausnahme, unter 30 s", other.isEmpty() && no > 500 && (System.nanoTime() - t0) < 30_000_000_000L, other + " ok=" + ok + " abgelehnt=" + no);
    }

    // ------------------------------------------------------------------ Zusammenbau

    static List<File> track(int rep, String... times) {
        List<File> l = new ArrayList<>();
        l.add(new File(dir, "init-" + rep + ".webm"));
        for (String t : times) l.add(new File(dir, "chunk-" + rep + "-" + t + ".webm"));
        return l;
    }

    static final String[] VT = {"7", "4011", "8015", "12019", "16023"}, AT = {"0", "4001", "8001", "12001", "16001"};

    static List<String> want(int rep, String[] times, int number, long base) throws IOException {
        List<String> l = new ArrayList<>();
        for (String t : times) for (String b : blocks(read("chunk-" + rep + "-" + t + ".webm"))) {
            String[] p = b.split(" ");
            l.add(number + " " + (Long.parseLong(p[1]) - base) + " " + p[2] + " " + p[3]);
        }
        return l;
    }

    static List<String> of(List<String> all, int number) { List<String> l = new ArrayList<>(); for (String b : all) if (b.startsWith(number + " ")) l.add(b); return l; }

    static void remux(File keep) throws Exception {
        WebmRemux m = new WebmRemux();
        File out = new File(tmp, "out.webm");
        HlsRemux.Result r = m.remux(new HlsRemux.Input(track(1, VT), track(2, AT), false, 1_000_000), out, () -> false);
        byte[] b = Files.readAllBytes(out.toPath());
        List<String> got = blocks(b);
        check("Zusammenbau: jeder Bild- und Tonblock byte-gleich, in Folge, mit gemeinsamem Zeitabzug (7 ms)", of(got, 1).equals(want(1, VT, 1, 7)) && of(got, 2).equals(want(2, AT, 2, 7)),
            of(got, 1).size() + "/" + of(got, 2).size());
        check("Zusammenbau: Zeiten der ganzen Datei nie fallend (verschränkt)", ordered(got), "");
        check("Zusammenbau: Messwerte (480 Bilder, 999 Tonblöcke)", r.videoSamples == of(got, 1).size() && r.audioSamples == of(got, 2).size() && r.videoSamples == 480 && r.audioSamples == 999, r.videoSamples + " " + r.audioSamples);
        check("Zusammenbau: eigene Prüfung nimmt die Ausgabe an", "ok".equals(reason(() -> m.verify(out, r, 20.02, 20.0, 1.0, () -> false))), reason(() -> m.verify(out, r, 20.02, 20.0, 1.0, () -> false)));
        check("Prüfung: falsche Zahl, falsche Dauer, abgeschnittene Datei fallen auf", "verify-samples".equals(reason(() -> m.verify(out, new HlsRemux.Result(r.videoSamples + 1, r.audioSamples, 0, 0), 20, 20, 1, () -> false)))
            && "verify-duration".equals(reason(() -> m.verify(out, r, 24, 20, 1, () -> false))) && "verify-structure".equals(reason(() -> m.verify(file(Arrays.copyOf(b, b.length - 1)), r, 20, 20, 1, () -> false))), "");
        if (keep != null) Files.copy(out.toPath(), keep.toPath(), StandardCopyOption.REPLACE_EXISTING);
        check("Zusammenbau: Abbruch → cancelled, keine Ausgabe", "cancelled".equals(reason(() -> m.remux(new HlsRemux.Input(track(1, VT), track(2, AT), false, 1_000_000), out, () -> true))) && !out.exists(), "");
        check("Zusammenbau: Blockgrenze → samples-limit, keine Ausgabe", "samples-limit".equals(reason(() -> m.remux(new HlsRemux.Input(track(1, VT), track(2, AT), false, 100), out, () -> false))) && !out.exists(), "");
        check("Zusammenbau: vertauschte Stücke → webm-time", "webm-time".equals(reason(() -> m.remux(new HlsRemux.Input(track(1, "7", "8015", "4011"), track(2, AT), false, 1_000_000), out, () -> false))) && !out.exists(), "");
        // Fugen: das zweite Stück beginnt vor dem Ende des ersten
        File vi = file(init(videoTrack())), ai = file(init(audioTrack(el(0x63A2, OPUS_HEAD))));
        File v1 = file(cluster(0, simple(1, 0, 0x80, KEY0), simple(1, 40, 0, (byte) 0x86), simple(1, 80, 0, (byte) 0x86))), a1 = file(cluster(0, simple(1, 0, 0x80, (byte) 1), simple(1, 20, 0x80, (byte) 2), simple(1, 40, 0x80, (byte) 3)));
        byte[] discard = el(Webm.ID_GROUP, el(Webm.ID_BLOCK, new byte[] {(byte) 0x81, 0, 40, 0, 6}), num(Webm.ID_BLOCK_DURATION, 20), el(Webm.ID_DISCARD, new byte[] {0x00, (byte) 0xCD, (byte) 0xFE, 0x60}));
        File v2 = file(cluster(79, simple(1, 0, 0x80, KEY0), simple(1, 41, 0, (byte) 0x86))), a2 = file(cluster(40, simple(1, 0, 0x80, (byte) 4), simple(1, 20, 0x80, (byte) 5), discard));
        HlsRemux.Result j = m.remux(new HlsRemux.Input(Arrays.asList(vi, v1, v2), Arrays.asList(ai, a1, a2), false, 100), out, () -> false);
        List<String> jb = blocks(Files.readAllBytes(out.toPath()));
        check("Fuge: Bild rückt auf die nächste Millisekunde (81), doppelter Tonblock (40) entfällt", times(of(jb, 1)).equals("0 40 80 81 120") && times(of(jb, 2)).equals("0 20 40 60 80") && j.audioSamples == 5, times(of(jb, 1)) + " | " + times(of(jb, 2)));
        check("Opus: DiscardPadding des letzten Blocks bleibt erhalten", hex(Files.readAllBytes(out.toPath())).contains("75a2880000000000cdfe60"), "");
        check("Fuge: eigene Prüfung in Ordnung", "ok".equals(reason(() -> m.verify(out, j, 0.12, 0.08, 1, () -> false))), reason(() -> m.verify(out, j, 0.12, 0.08, 1, () -> false)));
        File far = file(cluster(5, simple(1, 0, 0x80, KEY0)));
        check("Fuge: mehr als 67 ms zurück → webm-time", "webm-time".equals(reason(() -> m.remux(new HlsRemux.Input(Arrays.asList(vi, v1, far), Arrays.asList(ai, a1), false, 100), out, () -> false))), "");
        File delta = file(cluster(0, simple(1, 0, 0, (byte) 0x86)));
        check("Zusammenbau: erstes Bild kein Vollbild → no-keyframe", "no-keyframe".equals(reason(() -> m.remux(new HlsRemux.Input(Arrays.asList(vi, delta), Arrays.asList(ai, a1), false, 100), out, () -> false))), "");
        HlsRemux.Result w = m.remux(new HlsRemux.Input(Arrays.asList(vi, file(cluster(130, simple(1, 0, 0x80, KEY0), simple(1, 40, 0, (byte) 0x86)))), Arrays.asList(ai, file(cluster(100, simple(1, 0, 0x80, (byte) 1), simple(1, 20, 0x80, (byte) 1)))), false, 100), out, () -> false);
        List<String> wb = blocks(Files.readAllBytes(out.toPath()));
        check("Zusammenbau: Versatz zwischen Bild und Ton bleibt (30 ms), ein Abzug für beide", w.videoSamples == 2 && times(of(wb, 1)).equals("30 70") && times(of(wb, 2)).equals("0 20"), times(wb));
        // seltene Vollbilder: neue Cluster spätestens nach 5 s, Cues nur auf Vollbilder
        ByteArrayOutputStream lv = new ByteArrayOutputStream(), la = new ByteArrayOutputStream();
        for (int s = 0; s < 40; s++) { lv.write(cluster(s * 1000L, simple(1, 0, s % 20 == 0 ? 0x80 : 0, s % 20 == 0 ? KEY0 : (byte) 0x86))); la.write(cluster(s * 1000L, simple(1, 0, 0x80, (byte) 1), simple(1, 500, 0x80, (byte) 1))); }
        HlsRemux.Result g = m.remux(new HlsRemux.Input(Arrays.asList(vi, file(lv.toByteArray())), Arrays.asList(ai, file(la.toByteArray())), false, 1000), out, () -> false);
        String h = hex(Files.readAllBytes(out.toPath()));
        check("Zusammenbau: Vollbild nur alle 20 s → Cluster ≤ 5 s, zwei Cues", count(h, "1f43b675") == 8 && count(h, "f70101f1") + count(h, "f78101f1") == 2 && "ok".equals(reason(() -> m.verify(out, g, 39, 39.5, 1, () -> false))),
            count(h, "1f43b675") + " " + count(h, "f78101f1"));
    }

    static String times(List<String> b) { StringBuilder s = new StringBuilder(); for (String x : b) s.append(s.length() > 0 ? " " : "").append(x.split(" ")[1]); return s.toString(); }
    static boolean ordered(List<String> b) { long last = -1; for (String x : b) { long t = Long.parseLong(x.split(" ")[1]); if (t < last) return false; last = t; } return true; }
    static String hex(byte[] b) { StringBuilder s = new StringBuilder(b.length * 2); for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x & 0xff)); return s.toString(); }
    static int count(String s, String x) { int n = 0; for (int i = s.indexOf(x); i >= 0; i = s.indexOf(x, i + 1)) n++; return n; }

    // ------------------------------------------------------------------ ganzer Auftrag

    static String url(TestDashEngine.Server s) { return "http://127.0.0.1:" + s.port + "/f/webm/manifest.mpd?t=SECRETTOKEN"; }

    static String plan(TestDashEngine.Rig r, TestDashEngine.Server s, String text) throws Exception {
        return r.engine.plan(PEER, BIND, url(s), TestDashEngine.fpOf(text, url(s)), new int[] {1, 3}, RequestContext.NONE);
    }

    /** Dieselbe Zeitleiste, aber jede Dauer {@code extra} ms zu lang und jeder Beginn ausdrücklich genannt (Rundung des Packagers). */
    static String overlapping(String mpd, long extra) {
        Matcher m = Pattern.compile("<SegmentTimeline>(.*?)</SegmentTimeline>", Pattern.DOTALL).matcher(mpd);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            Matcher s = Pattern.compile("<S (?:t=\"(\\d+)\" )?d=\"(\\d+)\"(?: r=\"(\\d+)\")? */>").matcher(m.group(1));
            StringBuilder tl = new StringBuilder("<SegmentTimeline>");
            long t = 0;
            while (s.find()) {
                if (s.group(1) != null) t = Long.parseLong(s.group(1));
                long d = Long.parseLong(s.group(2)), n = s.group(3) == null ? 1 : Long.parseLong(s.group(3)) + 1;
                for (long i = 0; i < n; i++, t += d) tl.append("<S t=\"").append(t).append("\" d=\"").append(d + extra).append("\"/>");
            }
            m.appendReplacement(out, tl.append("</SegmentTimeline>").toString());
        }
        return m.appendTail(out).toString();
    }

    static void engine(TestDashEngine.Server s) throws Exception {
        s.reset();
        TestDashEngine.Rig r = new TestDashEngine.Rig("webm", s);
        String m = mpd(), p = plan(r, s, m);
        check("Plan: vier Paare (zwei Größen × zwei Tonspuren) als WebM mit VP9 und Opus", optionIds(p).size() == 4 && count(p, "\"container\":\"webm\"") == 4 && p.contains("\"video\":\"vp09.00.21.08\",\"audio\":\"opus\"") && count(p, "\"played\":true") == 1, p);
        String id = newId();
        r.engine.start(PEER, BIND, id, field(p, "planId"), optionIds(p).get(2), "Mein Film");
        String fin = TestDashEngine.await(r, id);
        File[] outs = r.out.listFiles((d, n) -> !n.startsWith("."));
        check("Auftrag: fertig (Init + 5 Bild- und 5 Tonstücke), Datei „Mein Film.webm“, der MP4-Weg blieb unbenutzt", "done".equals(field(fin, "state")) && "12".equals(field(fin, "of")) && outs != null && outs.length == 1
            && outs[0].getName().equals("Mein Film.webm") && r.remux.runs.get() == 0, fin + " " + Arrays.toString(outs) + " " + r.engine.diagnostics(id));
        List<String> got = blocks(Files.readAllBytes(outs[0].toPath()));
        check("Auftrag: Inhalt der gespeicherten Datei byte-gleich mit den Stücken der gewählten Darstellungen", of(got, 1).equals(want(1, VT, 1, 7)) && of(got, 2).equals(want(2, AT, 2, 7)), of(got, 1).size() + " " + of(got, 2).size());
        check("Auftrag: keine Cookies/Authorization/Origin, keine Adresse in Antworten", s.leaks.isEmpty() && !fin.contains("SECRETTOKEN") && !fin.contains("127.0.0.1"), s.leaks);

        // Rundungsfugen: angenommen bis 1/15 s, die Datei ist dieselbe
        String o1 = overlapping(m, 1);
        s.mpdText = o1;
        String p1 = plan(r, s, o1), id1 = newId();
        r.engine.start(PEER, BIND, id1, field(p1, "planId"), optionIds(p1).get(2), "Fuge");
        String f1 = TestDashEngine.await(r, id1);
        File fuge = new File(r.out, "Fuge.webm");
        check("Zeitleiste mit 1 ms Überlappung je Stück: Plan und Datei wie ohne", "done".equals(field(f1, "state")) && fuge.isFile() && Arrays.equals(Files.readAllBytes(fuge.toPath()), Files.readAllBytes(outs[0].toPath())), p1 + " " + f1);
        String o2 = overlapping(m, 66), o3 = overlapping(m, 67);
        s.mpdText = o2;
        String p2 = plan(r, s, o2);
        s.mpdText = o3;
        String p3 = plan(r, s, o3);
        check("Zeitleiste: 66 ms Überlappung noch angenommen, 67 ms abgelehnt (dash_addressing)", "true".equals(field(p2, "ok")) && "dash_addressing".equals(field(p3, "reason")), p2 + " | " + p3);

        // MPD und Inhalt widersprechen sich
        s.reset();
        byte[] c2 = read("chunk-1-4011.webm"), c4 = read("chunk-1-12019.webm");
        s.override.put("chunk-1-4011.webm", c4);
        s.override.put("chunk-1-12019.webm", c2);
        check("Vertauschte Stücke fallen an ihrer Stelle auf (media_duration), keine Datei", "failed:media_duration".equals(once(r, s, m)), s.fullGets);
        s.override.clear();
        s.override.put("chunk-1-8015.webm", cat(head("webm"), new byte[] {1, 2, 3}));
        s.fullGets.clear();
        String foreign = once(r, s, m);
        check("Stück mit fremdem Inhalt → segment_box, sofort beim Laden: nur das parallel laufende Stück kommt noch, keine Tonstücke", foreign.startsWith("failed:segment_box")
            && s.fullGets.toString().contains("chunk-1-8015.webm") && !s.fullGets.toString().contains("chunk-1-16") && !s.fullGets.toString().contains("chunk-2-"), foreign + " " + s.fullGets);
        s.override.clear();
        s.override.put("init-1.webm", init(videoTrack(el(Webm.ID_ENCODINGS, el(0x6240, num(0x5031, 0), num(0x5033, 1))))));
        s.fullGets.clear();
        String enc = once(r, s, m);
        check("Verschlüsselte Spur → encrypted, kein einziges Stück geladen", "failed:encrypted".equals(enc) && s.fullChunks() == 0, enc + " " + s.fullGets);
        s.override.clear();
        // Ton mit eigenem PTO 3 s: im Player liefe er 3 s früher als seine Blockzeiten – nicht versetzt speichern
        String[] from = {"0", "4001", "8001", "12001", "16001", "20001"}, to = {"3000", "7001", "11001", "15001", "19001", "23001"};
        for (int i = 0; i < 6; i++) s.override.put("chunk-2-" + to[i] + ".webm", read("chunk-2-" + from[i] + ".webm"));
        String pto = m.replaceAll("(?s)(<Representation id=\"2\".*?<SegmentTemplate )(.*?)<S t=\"0\"", "$1presentationTimeOffset=\"3000\" $2<S t=\"3000\"");
        s.mpdText = pto;
        String shifted = once(r, s, pto);
        check("Bild und Ton auf verschiedenen Zeitachsen (PTO nur am Ton) → media_duration statt versetzter Datei", !pto.equals(m) && "failed:media_duration".equals(shifted), shifted);
        s.reset();
        s.failPath = "chunk-2-8001.webm"; s.failStatus = 404;
        String f4 = once(r, s, m);
        check("Fehlendes Tonstück (404): unterbrochen, keine unvollständige Datei", f4.startsWith("interrupted:http_404") && r.out.listFiles((d, n) -> n.startsWith("x")).length == 0, f4);
        s.reset();

        // MPD mit beiden Paaren: nie gemischt
        String mixed = m.replace("</Period>", avcSets() + "</Period>");
        s.mpdText = mixed;
        String pm = plan(r, s, mixed);
        check("H.264/AAC und VP9/Opus im selben MPD: nur gleichartige Paare", optionIds(pm).size() == 4 + 2 && count(pm, "\"container\":\"webm\"") == 4 && count(pm, "\"video\":\"avc1") == 2 && !pm.contains("avc1.4d400c\",\"audio\":\"opus") && !pm.contains("8\",\"audio\":\"mp4a"), pm);
        String cross = m.replaceAll("(?s)<AdaptationSet id=\"[12]\" contentType=\"audio\".*?</AdaptationSet>", "").replace("</Period>", avcSets().replaceAll("(?s)<AdaptationSet id=\"10\".*?</AdaptationSet>", "") + "</Period>");
        s.mpdText = cross;
        String pc = plan(r, s, cross);
        check("VP9 nur mit AAC im anderen Behälter: abgelehnt (dash_codec)", "dash_codec".equals(field(pc, "reason")), pc);
        s.reset();
    }

    static String avcSets() throws IOException {
        String a = new String(Files.readAllBytes(new File(TestDashEngine.fx, "avc/manifest.mpd").toPath()), StandardCharsets.UTF_8);
        String sets = a.substring(a.indexOf("<AdaptationSet"), a.indexOf("</Period>"));
        return sets.replace("AdaptationSet id=\"0\"", "AdaptationSet id=\"10\"").replace("AdaptationSet id=\"1\"", "AdaptationSet id=\"11\"").replace("init-$", "../avc/init-$").replace("chunk-$", "../avc/chunk-$");
    }

    static String once(TestDashEngine.Rig r, TestDashEngine.Server s, String m) throws Exception {
        String p = plan(r, s, m), id = newId();
        r.engine.start(PEER, BIND, id, field(p, "planId"), optionIds(p).get(2), "x");
        String fin = TestDashEngine.await(r, id);
        return field(fin, "state") + ":" + field(fin, "reason");
    }

    public static void main(String[] args) throws Exception {
        TestDashEngine.fx = new File(args[0]);
        TestDashEngine.base = new File(args[1]);
        TestDashEngine.base.mkdirs();
        dir = new File(TestDashEngine.fx, "webm");
        tmp = new File(args[1], "tmp");
        tmp.mkdirs();
        reader();
        fuzz();
        remux(args.length > 2 ? new File(args[2]) : null);
        TestDashEngine.Server s = new TestDashEngine.Server();
        try { engine(s); } finally { s.srv.stop(0); }
        System.out.println("RESULT passed=" + TestDashEngine.passed + " failed=" + TestDashEngine.failed);
        System.exit(TestDashEngine.failed == 0 ? 0 : 1);
    }
}
