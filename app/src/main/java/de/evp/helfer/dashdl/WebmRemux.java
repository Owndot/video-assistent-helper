package de.evp.helfer.dashdl;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import de.evp.helfer.dash.DashException;
import de.evp.helfer.hls.HlsException;
import de.evp.helfer.hls.HlsRemux;

/**
 * DASH-WebM (VP9 + Opus, je Spur Init und Stücke) → eine WebM-Datei ohne Neukodierung. Liest nur die übergebenen, bereits
 * verifizierten Dateien, kein Netz, keine Medienbibliothek. Jeder Block wird unverändert übernommen; neu sind nur Kopf, Cluster
 * und Index:
 * <ul>
 *   <li>Zeitmaßstab 1 ms; EIN gemeinsamer Abzug (kleinster erster Zeitstempel beider Spuren), nie je Spur einzeln.</li>
 *   <li>Ein neuer Cluster beginnt an jedem Vollbild, sonst nach höchstens {@link #CLUSTER_MS}; Cues je Vollbild (Spulen),
 *       SeekHead und Dauer werden am Ende an der vorbereiteten Stelle eingetragen.</li>
 *   <li>Opus: OpusHead, CodecDelay, SeekPreRoll und DiscardPadding bleiben erhalten.</li>
 *   <li>Fugen zwischen Stücken: beginnt ein Stück bis {@link #JOINT_MS} vor dem letzten Block des vorigen (Rundung oder
 *       kleine Überlappung), rückt ein Bild auf die nächste Millisekunde und ein doppelter Tonblock entfällt; weiter zurück
 *       oder rückwärts innerhalb eines Stücks → Abbruch.</li>
 * </ul>
 * Speicher: ein Cluster (höchstens {@link #CLUSTER_BYTES} plus ein Block) und der Index.
 */
final class WebmRemux implements HlsRemux {
    static final long CLUSTER_MS = 5000, JOINT_MS = 67;
    static final int CLUSTER_BYTES = 4 << 20;
    private static final int CHECK_EVERY = 256;

    /** Blöcke einer Spur über alle Stücke, mit Ausgabezeit. */
    private static final class Source implements AutoCloseable {
        final Webm.Track track;
        final List<File> files;
        int next = 1;                    // files.get(0) ist die Init
        Webm.Blocks blocks;
        Webm.Block head;
        long headMs, baseNs, lastMs = -1, prevMs = -1, stepMs, endMs, firstMs = -1, count;
        boolean fresh;                   // Beginn eines Stücks: kleine Überlappung mit dem vorigen erlaubt

        Source(List<File> files, String kind) throws IOException, DashException {
            this.files = files;
            this.track = Webm.init(files.get(0), kind, null);
        }

        private Webm.Block raw() throws IOException, DashException {
            while (true) {
                if (blocks == null) {
                    if (next >= files.size()) return null;
                    blocks = new Webm.Blocks(files.get(next++), track);
                    fresh = true;
                }
                Webm.Block b = blocks.next();
                if (b != null) return b;
                blocks.close();
                blocks = null;
            }
        }

        /** Nächsten Block bereitstellen (head null am Ende). */
        void advance() throws IOException, DashException, HlsException {
            while ((head = raw()) != null) {
                long ms = Math.round((head.timeNs - baseNs) / 1e6);
                if (ms < 0) throw new HlsException("negative-timestamp");
                if (lastMs >= 0 && ms <= lastMs) {
                    if (fresh ? ms < lastMs - JOINT_MS : ms < lastMs) throw new HlsException("webm-time");
                    if (fresh) {
                        if (!track.video) continue;      // doppelter Ton an der Fuge
                        ms = lastMs + 1;
                    }
                } else fresh = false;
                headMs = ms;
                return;
            }
        }

        void written() {
            if (firstMs < 0) firstMs = headMs;
            prevMs = lastMs;
            if (prevMs >= 0 && headMs > prevMs) stepMs = headMs - prevMs;
            lastMs = headMs;
            count++;
            long d = head.durationNs >= 0 ? head.durationNs : track.defaultDurationNs;
            endMs = headMs + (d > 0 ? Math.round(d / 1e6) : stepMs);
        }

        @Override public void close() { if (blocks != null) try { blocks.close(); } catch (IOException ignored) { /* nur gelesen */ } }
    }

    // ------------------------------------------------------------------ Schreiben

    static void id(OutputStream o, int id) throws IOException {
        for (int s = 24; s >= 0; s -= 8) if (id >>> s != 0) o.write(id >>> s);
    }

    /** Größe in kürzester Form (nie das Muster „unbekannt“). */
    static void size(OutputStream o, long v) throws IOException {
        int n = 1;
        while (n < 8 && v >= (1L << (7 * n)) - 1) n++;
        for (int i = n - 1; i >= 0; i--) o.write((int) (v >>> (8 * i)) | (i == n - 1 ? 0x80 >> (n - 1) : 0));
    }

    static void bytes(OutputStream o, int id, byte[] d) throws IOException { id(o, id); size(o, d.length); o.write(d); }

    static void uint(OutputStream o, int id, long v) throws IOException {
        int n = 1;
        while (n < 8 && v >>> (8 * n) != 0) n++;
        fixed(o, id, v, n);
    }

    static void fixed(OutputStream o, int id, long v, int n) throws IOException {
        id(o, id);
        size(o, n);
        for (int i = n - 1; i >= 0; i--) o.write((int) (v >>> (8 * i)));
    }

    static void text(OutputStream o, int id, String s) throws IOException { bytes(o, id, s.getBytes(StandardCharsets.US_ASCII)); }

    private static byte[] header() throws IOException {
        ByteArrayOutputStream h = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        uint(h, 0x4286, 1); uint(h, 0x42F7, 1); uint(h, 0x42F2, 4); uint(h, 0x42F3, 8);
        text(h, 0x4282, "webm"); uint(h, 0x4287, 4); uint(h, 0x4285, 2);
        bytes(o, Webm.ID_EBML, h.toByteArray());
        return o.toByteArray();
    }

    /** Feste Länge: Info, Tracks und Cues mit 8-Byte-Positionen (relativ zum Segmentinhalt). */
    private static byte[] seekHead(long info, long tracks, long cues) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        int[] ids = {Webm.ID_INFO, Webm.ID_TRACKS, Webm.ID_CUES};
        long[] at = {info, tracks, cues};
        for (int i = 0; i < 3; i++) {
            ByteArrayOutputStream s = new ByteArrayOutputStream();
            fixed(s, 0x53AB, ids[i] & 0xffffffffL, 4);
            fixed(s, 0x53AC, at[i], 8);
            bytes(all, 0x4DBB, s.toByteArray());
        }
        bytes(o, Webm.ID_SEEKHEAD, all.toByteArray());
        return o.toByteArray();
    }

    private static byte[] info(double durationMs) throws IOException {
        ByteArrayOutputStream h = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        uint(h, Webm.ID_SCALE, Webm.DEFAULT_SCALE_NS);
        fixed(h, Webm.ID_DURATION, Double.doubleToLongBits(durationMs), 8);
        text(h, 0x4D80, "evp-webm"); text(h, 0x5741, "evp-webm");
        bytes(o, Webm.ID_INFO, h.toByteArray());
        return o.toByteArray();
    }

    private static byte[] entry(Webm.Track t, int number) throws IOException {
        ByteArrayOutputStream e = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        uint(e, 0xD7, number); uint(e, 0x73C5, number); uint(e, 0x83, t.video ? 1 : 2); uint(e, 0x9C, 0);
        text(e, 0x22B59C, "und");
        text(e, 0x86, t.video ? "V_VP9" : "A_OPUS");
        if (t.codecPrivate != null) bytes(e, 0x63A2, t.codecPrivate);
        if (t.defaultDurationNs > 0) uint(e, 0x23E383, t.defaultDurationNs);
        if (t.codecDelayNs >= 0) uint(e, 0x56AA, t.codecDelayNs);
        if (t.seekPreRollNs >= 0) uint(e, 0x56BB, t.seekPreRollNs);
        bytes(e, t.video ? 0xE0 : 0xE1, t.shape);
        bytes(o, Webm.ID_TRACK, e.toByteArray());
        return o.toByteArray();
    }

    private static void block(ByteArrayOutputStream c, Source s, int number, long clusterMs, byte[] data) throws IOException {
        Webm.Block b = s.head;
        int rel = (int) (s.headMs - clusterMs);
        byte[] head = {(byte) (0x80 | number), (byte) (rel >> 8), (byte) rel, (byte) (b.key && !b.discard ? 0x80 : 0)};
        if (!b.discard) {
            id(c, Webm.ID_SIMPLE);
            size(c, head.length + data.length);
            c.write(head);
            c.write(data);
            return;
        }
        ByteArrayOutputStream g = new ByteArrayOutputStream(data.length + 64);
        id(g, Webm.ID_BLOCK);
        size(g, head.length + data.length);
        g.write(head);
        g.write(data);
        if (b.durationNs >= 0) uint(g, Webm.ID_BLOCK_DURATION, Math.round(b.durationNs / 1e6));
        if (!b.key) fixed(g, Webm.ID_REFERENCE, Math.max(s.lastMs - s.headMs, -32768), 2);
        fixed(g, Webm.ID_DISCARD, b.discardNs, 8);
        bytes(c, Webm.ID_GROUP, g.toByteArray());
    }

    @Override public Result remux(Input in, File out, BooleanSupplier cancelled) throws IOException, HlsException {
        if (in.video.size() < 2) throw new HlsException("no-video");
        if (in.audio.size() < 2) throw new HlsException("no-audio");
        boolean ok = false;
        try (Source v = new Source(in.video, "video"); Source a = new Source(in.audio, "audio")) {
            Webm.Block fv = v.raw(), fa = a.raw();
            if (fv == null) throw new HlsException("no-video");
            if (fa == null) throw new HlsException("no-audio");
            if (!fv.key) throw new HlsException("no-keyframe");
            v.head = fv; a.head = fa;
            v.baseNs = a.baseNs = Math.min(fv.timeNs, fa.timeNs);
            v.headMs = Math.round((fv.timeNs - v.baseNs) / 1e6);
            a.headMs = Math.round((fa.timeNs - a.baseNs) / 1e6);
            v.fresh = a.fresh = false;

            byte[] head = header(), seek = seekHead(0, 0, 0), info = info(0);
            ByteArrayOutputStream tr = new ByteArrayOutputStream(), te = new ByteArrayOutputStream();
            te.write(entry(v.track, 1));
            te.write(entry(a.track, 2));
            bytes(tr, Webm.ID_TRACKS, te.toByteArray());
            byte[] tracks = tr.toByteArray();
            long content = head.length + 4 + 8;                       // Segmentkopf: Kennung und 8-Byte-Größe
            long infoAt = seek.length, tracksAt = infoAt + info.length, pos = tracksAt + tracks.length;
            List<long[]> cues = new ArrayList<>();                    // {ms, Clusterposition}
            FileOutputStream fo = new FileOutputStream(out);
            try (OutputStream o = new BufferedOutputStream(fo, 256 << 10)) {
                o.write(head);
                id(o, Webm.ID_SEGMENT);
                o.write(new byte[] {1, 0, 0, 0, 0, 0, 0, 0});
                o.write(seek);
                o.write(info);
                o.write(tracks);
                ByteArrayOutputStream c = new ByteArrayOutputStream(1 << 20);
                long clusterMs = -1, n = 0;
                while (v.head != null || a.head != null) {
                    if (n++ % CHECK_EVERY == 0) check(cancelled);
                    // gleiche Zeit: Bild zuerst, damit ein Vollbild den Cluster eröffnet
                    Source s = a.head == null || (v.head != null && v.headMs <= a.headMs) ? v : a;
                    boolean cue = s == v && s.head.key;
                    if (clusterMs < 0 || cue || s.headMs - clusterMs >= CLUSTER_MS || c.size() >= CLUSTER_BYTES) {
                        if (clusterMs >= 0) pos += flush(o, c, clusterMs);
                        clusterMs = s.headMs;
                        if (cue) cues.add(new long[] {clusterMs, pos});
                    }
                    if (s.count + 1 > in.maxSamples) throw new HlsException("samples-limit");
                    block(c, s, s == v ? 1 : 2, clusterMs, s.blocks.payload(s.head));
                    s.written();
                    s.advance();
                }
                pos += flush(o, c, clusterMs);
                long cuesAt = pos;
                ByteArrayOutputStream cp = new ByteArrayOutputStream(), cu = new ByteArrayOutputStream();
                for (long[] q : cues) {
                    ByteArrayOutputStream p = new ByteArrayOutputStream(), t = new ByteArrayOutputStream();
                    uint(p, 0xB3, q[0]);
                    uint(t, 0xF7, 1);
                    uint(t, 0xF1, q[1]);
                    bytes(p, 0xB7, t.toByteArray());
                    bytes(cp, 0xBB, p.toByteArray());
                }
                bytes(cu, Webm.ID_CUES, cp.toByteArray());
                o.write(cu.toByteArray());
                pos += cu.size();
                o.flush();
                try (RandomAccessFile f = new RandomAccessFile(out, "rw")) {
                    ByteArrayOutputStream sz = new ByteArrayOutputStream();
                    sz.write(1);
                    for (int i = 6; i >= 0; i--) sz.write((int) (pos >>> (8 * i)));
                    f.seek(head.length + 4);
                    f.write(sz.toByteArray());
                    f.seek(content);
                    f.write(seekHead(infoAt, tracksAt, cuesAt));
                    f.write(info(Math.max(v.endMs, a.endMs)));
                }
                fo.getFD().sync();
            }
            check(cancelled);
            ok = true;
            return new Result(v.count, a.count, (v.lastMs - v.firstMs) * 1000, (a.lastMs - a.firstMs) * 1000);
        } catch (DashException e) {
            throw new HlsException(e.reason);
        } catch (OutOfMemoryError e) {
            throw new HlsException("memory");
        } finally {
            if (!ok) out.delete();
        }
    }

    /** Cluster mit bekannter Größe schreiben; liefert die geschriebene Länge. */
    private static long flush(OutputStream o, ByteArrayOutputStream c, long ms) throws IOException {
        ByteArrayOutputStream h = new ByteArrayOutputStream(), t = new ByteArrayOutputStream();
        uint(t, Webm.ID_TIME, ms);
        id(h, Webm.ID_CLUSTER);
        size(h, t.size() + c.size());
        t.writeTo(h);
        h.writeTo(o);
        c.writeTo(o);
        long n = h.size() + c.size();
        c.reset();
        return n;
    }

    private static void check(BooleanSupplier cancelled) throws HlsException { if (cancelled.getAsBoolean()) throw new HlsException("cancelled"); }

    // ------------------------------------------------------------------ Prüfung der Ausgabe

    private static final class Count { long n, first = -1, last = -1; }

    @Override public void verify(File out, Result expected, double videoSeconds, double audioSeconds, double toleranceSeconds, BooleanSupplier cancelled)
            throws IOException, HlsException {
        if (!out.isFile() || out.length() < 64) throw new HlsException("verify-missing");
        Count[] count = {new Count(), new Count()};
        double duration = -1;
        List<Long> clusters = new ArrayList<>();
        List<long[]> cues = new ArrayList<>();
        try (Webm.In in = new Webm.In(out)) {
            Webm.ebml(in);
            Webm.El seg = in.child(in.length);
            if (seg.id != Webm.ID_SEGMENT || seg.end != in.length) throw new HlsException("verify-structure");
            Webm.Track[] tracks = null;
            java.util.Map<Integer, Long> index = new java.util.HashMap<>(), found = new java.util.HashMap<>();
            in.pos = seg.body;
            long steps = 0;
            while (in.pos < seg.end) {
                in.elements = 0;
                Webm.El e = in.child(seg.end);
                found.put(e.id, e.start - seg.body);
                if (e.id == Webm.ID_SEEKHEAD) seekHead(in, e, index);
                else if (e.id == Webm.ID_INFO) duration = duration(in, e);
                else if (e.id == Webm.ID_TRACKS) tracks = tracks(in, e);
                else if (e.id == Webm.ID_CLUSTER) {
                    if (tracks == null) throw new HlsException("verify-structure");
                    if ((steps++ & 63) == 0) check(cancelled);
                    clusters.add(e.start - seg.body);
                    cluster(in, e, tracks, count);
                } else if (e.id == Webm.ID_CUES) cues(in, e, cues);
                else throw new HlsException("verify-structure");
                in.pos = e.end;
            }
            for (int want : new int[] {Webm.ID_INFO, Webm.ID_TRACKS, Webm.ID_CUES}) {
                if (index.get(want) == null || !index.get(want).equals(found.get(want))) throw new HlsException("verify-index");
            }
        } catch (DashException e) {
            throw new HlsException("verify-structure");
        }
        Count v = count[0], a = count[1];
        if (v.n == 0 || a.n == 0 || v.n != expected.videoSamples || a.n != expected.audioSamples) throw new HlsException("verify-samples");
        // Spulen: jeder Eintrag zeigt auf den Beginn eines Clusters, der erste auf den Filmanfang
        if (cues.isEmpty() || cues.get(0)[0] != v.first) throw new HlsException("verify-index");
        int at = 0;
        for (long[] q : cues) {
            while (at < clusters.size() && clusters.get(at) < q[1]) at++;
            if (at == clusters.size() || clusters.get(at) != q[1]) throw new HlsException("verify-index");
        }
        if (Math.abs((v.last - v.first) / 1e3 - videoSeconds) > toleranceSeconds) throw new HlsException("verify-duration");
        if (Math.abs((a.last - a.first) / 1e3 - audioSeconds) > toleranceSeconds) throw new HlsException("verify-duration");
        if (duration < Math.max(v.last, a.last) || duration > Math.max(v.last, a.last) + toleranceSeconds * 1000) throw new HlsException("verify-duration");
        if (Math.abs(v.first - a.first) > toleranceSeconds * 1000) throw new HlsException("verify-sync");
    }

    private static void seekHead(Webm.In in, Webm.El h, java.util.Map<Integer, Long> index) throws IOException, DashException {
        in.pos = h.body;
        while (in.pos < h.end) {
            Webm.El s = in.child(h.end);
            int id = 0;
            long at = -1;
            in.pos = s.body;
            while (in.pos < s.end) {
                Webm.El e = in.child(s.end);
                if (e.id == 0x53AB) id = (int) in.uint(e);
                else if (e.id == 0x53AC) at = in.uint(e);
                in.pos = e.end;
            }
            index.put(id, at);
            in.pos = s.end;
        }
    }

    private static double duration(Webm.In in, Webm.El info) throws IOException, DashException, HlsException {
        if (Webm.scale(in, info) != Webm.DEFAULT_SCALE_NS) throw new HlsException("verify-structure");
        in.pos = info.body;
        double d = -1;
        while (in.pos < info.end) {
            Webm.El e = in.child(info.end);
            if (e.id == Webm.ID_DURATION) d = in.number(e);
            in.pos = e.end;
        }
        return d;
    }

    private static Webm.Track[] tracks(Webm.In in, Webm.El all) throws IOException, DashException, HlsException {
        List<Webm.Track> l = new ArrayList<>();
        in.pos = all.body;
        while (in.pos < all.end) {
            Webm.El e = in.child(all.end);
            if (e.id != Webm.ID_TRACK) throw new HlsException("verify-tracks");
            l.add(Webm.track(in, e, null));
            in.pos = e.end;
        }
        if (l.size() != 2 || !l.get(0).video || l.get(1).video || l.get(0).number != 1 || l.get(1).number != 2) throw new HlsException("verify-tracks");
        return l.toArray(new Webm.Track[0]);
    }

    private static void cluster(Webm.In in, Webm.El c, Webm.Track[] tracks, Count[] count) throws IOException, DashException, HlsException {
        long ticks = -1;
        in.pos = c.body;
        while (in.pos < c.end) {
            Webm.El e = in.child(c.end);
            if (e.id == Webm.ID_TIME) ticks = in.uint(e);
            else if (e.id == Webm.ID_SIMPLE || e.id == Webm.ID_GROUP) {
                // Spurnummer steht am Anfang des (ersten) Blocks
                in.pos = e.body;
                if (e.id == Webm.ID_GROUP) in.child(e.end);
                int number = in.u8() & 0x7f;
                if (number != 1 && number != 2) throw new HlsException("verify-tracks");
                Webm.Block b = e.id == Webm.ID_SIMPLE ? Webm.block(in, e, ticks, tracks[number - 1], null) : Webm.group(in, e, ticks, tracks[number - 1]);
                Count k = count[number - 1];
                long ms = b.timeNs / Webm.DEFAULT_SCALE_NS;
                if (ms < k.last) throw new HlsException("verify-timestamps");
                if (k.n++ == 0) k.first = ms;
                k.last = ms;
            } else throw new HlsException("verify-structure");
            in.pos = e.end;
        }
    }

    private static void cues(Webm.In in, Webm.El all, List<long[]> out) throws IOException, DashException {
        in.pos = all.body;
        while (in.pos < all.end) {
            Webm.El p = in.child(all.end);
            long ms = -1, at = -1;
            in.pos = p.body;
            while (in.pos < p.end) {
                Webm.El e = in.child(p.end);
                if (e.id == 0xB3) ms = in.uint(e);
                else if (e.id == 0xB7) {
                    in.pos = e.body;
                    while (in.pos < e.end) { Webm.El x = in.child(e.end); if (x.id == 0xF1) at = in.uint(x); in.pos = x.end; }
                }
                in.pos = e.end;
            }
            out.add(new long[] {ms, at});
            in.pos = p.end;
        }
    }
}
