package de.evp.helfer.dashdl;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.evp.helfer.dash.DashException;

/**
 * Strenger Leser für DASH-WebM (Matroska/WebM, RFC 8794 und RFC 9559) mit VP9 oder Opus – ohne Netz, ohne Decoder.
 * Wie {@link Fmp4Inspect}: fail-closed, jedes unbekannte Element an einer geprüften Stelle führt zur Ablehnung mit festem Grund.
 *
 * <ul>
 *   <li>Init: EBML-Kopf ("webm"), ein Segment mit Info und genau einer Spur; Spurart und Codec passen zum MPD (V_VP9 bzw.
 *       A_OPUS mit OpusHead). ContentEncodings (Verschlüsselung oder Kompression) → "encrypted"; Alpha, Zusatzdaten,
 *       Spurverknüpfung oder eigener Zeitmaßstab der Spur → "init_track".</li>
 *   <li>Stück: nur Cluster (dazu Cues, Tags, Void, CRC-32); Blöcke nur der einen Spur, ohne Lacing und ohne Zusatzdaten;
 *       verschlüsselte Blöcke → "encrypted". Jedes VP9-Vollbild trägt die Bildmarke und das Profil aus dem MPD.</li>
 * </ul>
 * Speicher: fester Lesepuffer; Nutzdaten nur blockweise, je Block höchstens {@link #MAX_BLOCK_BYTES}.
 */
final class Webm {
    static final int MAX_BLOCK_BYTES = 8 << 20;
    /** Elemente je Datei (ein Stück von einer Stunde Opus hat rund 180 000 Blöcke). */
    static final int MAX_ELEMENTS = 1 << 20;
    static final int MAX_PRIVATE_BYTES = 4096;
    static final long DEFAULT_SCALE_NS = 1_000_000;

    static final int ID_EBML = 0x1A45DFA3, ID_SEGMENT = 0x18538067, ID_CLUSTER = 0x1F43B675, ID_SEEKHEAD = 0x114D9B74, ID_INFO = 0x1549A966,
        ID_TRACKS = 0x1654AE6B, ID_CUES = 0x1C53BB6B, ID_TAGS = 0x1254C367, ID_CHAPTERS = 0x1043A770, ID_ATTACHMENTS = 0x1941A469,
        ID_VOID = 0xEC, ID_CRC = 0xBF, ID_SCALE = 0x2AD7B1, ID_DURATION = 0x4489, ID_TRACK = 0xAE, ID_TIME = 0xE7, ID_SIMPLE = 0xA3, ID_GROUP = 0xA0,
        ID_BLOCK = 0xA1, ID_BLOCK_DURATION = 0x9B, ID_REFERENCE = 0xFB, ID_DISCARD = 0x75A2, ID_ENCRYPTED = 0xAF, ID_ENCODINGS = 0x6D80;

    private Webm() {}

    static DashException bad(String reason) { return new DashException(reason); }

    /** Element: id mit Längenmarke, Nutzdaten [body, end); end −1 = unbekannte Größe. */
    static final class El {
        final int id;
        final long start, body, end;
        El(int id, long start, long body, long end) { this.id = id; this.start = start; this.body = body; this.end = end; }
        long size() { return end - body; }
    }

    /** Gepufferter wahlfreier Leser; jedes Lesen über das Dateiende hinaus ist ein Strukturfehler. */
    static final class In implements Closeable {
        private final RandomAccessFile f;
        final long length;
        private final byte[] buf = new byte[64 << 10];
        private long at;          // Dateiposition von buf[0]
        private int have;
        long pos;
        int elements;

        In(File file) throws IOException { f = new RandomAccessFile(file, "r"); length = f.length(); }

        private boolean fill() throws IOException {
            if (pos >= at && pos < at + have) return true;
            if (pos < 0 || pos >= length) return false;
            f.seek(pos);
            at = pos;
            have = f.read(buf, 0, (int) Math.min(buf.length, length - pos));
            return have > 0;
        }

        int u8() throws IOException, DashException {
            if (!fill()) throw bad("webm_structure");
            return buf[(int) (pos++ - at)] & 0xff;
        }

        void read(byte[] d, int off, int len) throws IOException, DashException {
            while (len > 0) {
                if (!fill()) throw bad("webm_structure");
                int n = (int) Math.min(len, at + have - pos);
                System.arraycopy(buf, (int) (pos - at), d, off, n);
                pos += n; off += n; len -= n;
            }
        }

        /** Kopf des nächsten Elements; {@code limit}: Ende des umgebenden Elements. */
        El next(long limit) throws IOException, DashException {
            if (++elements > MAX_ELEMENTS) throw bad("webm_structure");
            long start = pos;
            int b = u8(), n = Integer.numberOfLeadingZeros(b) - 24;
            if (n > 3) throw bad("webm_structure");
            int id = b;
            for (int i = 0; i < n; i++) id = (id << 8) | u8();
            int s = u8(), m = Integer.numberOfLeadingZeros(s) - 24;
            if (m > 7) throw bad("webm_structure");
            long v = s & ((1 << (7 - m)) - 1);
            boolean ones = v == (1 << (7 - m)) - 1;
            for (int i = 0; i < m; i++) { int x = u8(); ones &= x == 0xff; v = (v << 8) | x; }
            if (pos > limit) throw bad("webm_structure");
            if (ones) return new El(id, start, pos, -1);
            if (v > limit - pos) throw bad("webm_structure");
            return new El(id, start, pos, pos + v);
        }

        /** Wie {@link #next}, aber nur bekannte Größe. */
        El child(long limit) throws IOException, DashException {
            El e = next(limit);
            if (e.end < 0) throw bad("webm_structure");
            return e;
        }

        long uint(El e) throws IOException, DashException {
            long n = e.size();
            if (n > 8) throw bad("webm_structure");
            pos = e.body;
            long v = 0;
            for (int i = 0; i < n; i++) v = (v << 8) | u8();
            if (v < 0) throw bad("webm_structure");
            return v;
        }

        long sint(El e) throws IOException, DashException {
            long n = e.size();
            if (n > 8) throw bad("webm_structure");
            pos = e.body;
            long v = 0;
            for (int i = 0; i < n; i++) { int x = u8(); v = i == 0 ? (byte) x : (v << 8) | x; }
            return v;
        }

        double number(El e) throws IOException, DashException {
            if (e.size() == 0) return 0;
            if (e.size() != 4 && e.size() != 8) throw bad("webm_structure");
            long v = 0;
            pos = e.body;
            for (int i = 0; i < e.size(); i++) v = (v << 8) | u8();
            return e.size() == 4 ? Float.intBitsToFloat((int) v) : Double.longBitsToDouble(v);
        }

        byte[] bytes(El e, int max) throws IOException, DashException {
            if (e.size() > max) throw bad("webm_structure");
            byte[] d = new byte[(int) e.size()];
            pos = e.body;
            read(d, 0, d.length);
            return d;
        }

        String text(El e) throws IOException, DashException {
            String s = new String(bytes(e, 256), StandardCharsets.US_ASCII);
            int z = s.indexOf('\0');
            return z < 0 ? s : s.substring(0, z);
        }

        @Override public void close() throws IOException { f.close(); }
    }

    /** Eine geprüfte Spur. */
    static final class Track {
        int number;
        boolean video;
        long scale = DEFAULT_SCALE_NS;      // ns je Tick (Info/TimestampScale)
        long defaultDurationNs, codecDelayNs = -1, seekPreRollNs = -1;
        byte[] codecPrivate;
        /** Inhalt von Video bzw. Audio (nur zugelassene Elemente), unverändert übernommen. */
        byte[] shape = new byte[0];
        /** VP9-Profil laut MPD, −1 = nicht angegeben ("vp9"). */
        int profile = -1;
    }

    private static Set<Integer> ids(Integer... v) { return new HashSet<>(Arrays.asList(v)); }

    /** Kopf-, Rand- und Zusatzangaben auf Segmentebene, die den Inhalt nicht verändern. */
    private static final Set<Integer> SEGMENT_SKIP = ids(ID_SEEKHEAD, ID_TAGS, ID_CUES, ID_CHAPTERS, ID_ATTACHMENTS, ID_VOID, ID_CRC);
    /** TrackEntry: ohne Wirkung auf die Wiedergabe (Kennung, Standardspur, Zwischenspeicher, Name, Sprache …). */
    private static final Set<Integer> TRACK_SKIP = ids(0x73C5, 0xB9, 0x88, 0x55AA, 0x55AB, 0x55AC, 0x55AD, 0x55AE, 0x55AF, 0x9C, 0x6DE7, 0x6DF8, 0x234E7A,
        0x536E, 0x22B59C, 0x22B59D, 0x258688, 0xAA, 0x7446, ID_VOID, ID_CRC);
    /** Video: Größe, Beschnitt, Anzeige, Zeilensprung, Stereo, Farbe (auch HDR-Angaben), Projektion. */
    private static final Set<Integer> VIDEO_KEEP = ids(0x9A, 0x9D, 0x53B8, 0xB0, 0xBA, 0x54AA, 0x54BB, 0x54CC, 0x54DD, 0x54B0, 0x54BA, 0x54B2, 0x54B3, 0x55B0, 0x7670,
        ID_VOID, ID_CRC);
    private static final Set<Integer> AUDIO_KEEP = ids(0xB5, 0x78B5, 0x9F, 0x6264, ID_VOID, ID_CRC);

    /** EBML-Kopf lesen und prüfen (Position am Dateianfang). */
    static void ebml(In in) throws IOException, DashException {
        El h = in.child(in.length);
        if (h.id != ID_EBML) throw bad("init_box");
        String type = null;
        while (in.pos < h.end) {
            El e = in.child(h.end);
            if (e.id == 0x4282) type = in.text(e);
            else if (e.id == 0x42F7 && in.uint(e) != 1) throw bad("init_box");        // EBMLReadVersion
            else if (e.id == 0x42F2 && in.uint(e) > 4) throw bad("init_box");          // EBMLMaxIDLength
            else if (e.id == 0x42F3 && in.uint(e) > 8) throw bad("init_box");          // EBMLMaxSizeLength
            else if (e.id == 0x4285 && in.uint(e) > 4) throw bad("init_box");          // DocTypeReadVersion
            in.pos = e.end;
        }
        if (!"webm".equals(type)) throw bad("init_box");
    }

    /** TimestampScale aus Info. */
    static long scale(In in, El info) throws IOException, DashException {
        long v = DEFAULT_SCALE_NS;
        in.pos = info.body;
        while (in.pos < info.end) {
            El e = in.child(info.end);
            if (e.id == ID_SCALE) v = in.uint(e);
            in.pos = e.end;
        }
        if (v < 1 || v > 1_000_000_000L) throw bad("webm_structure");
        return v;
    }

    /** Eine TrackEntry; {@code codecs} null: ohne Vergleich mit dem MPD (Prüfung der eigenen Ausgabe). */
    static Track track(In in, El t, String codecs) throws IOException, DashException {
        Track r = new Track();
        long type = 0;
        String codec = "";
        El shape = null;
        in.pos = t.body;
        while (in.pos < t.end) {
            El e = in.child(t.end);
            switch (e.id) {
                case ID_ENCODINGS: throw bad("encrypted");
                case 0xD7: { long n = in.uint(e); if (n < 1 || n > 126) throw bad("init_track"); r.number = (int) n; break; }
                case 0x83: type = in.uint(e); break;
                case 0x86: codec = in.text(e); break;
                case 0x63A2: r.codecPrivate = in.bytes(e, MAX_PRIVATE_BYTES); break;
                case 0x23E383: r.defaultDurationNs = in.uint(e); break;
                case 0x56AA: r.codecDelayNs = in.uint(e); break;
                case 0x56BB: r.seekPreRollNs = in.uint(e); break;
                case 0x23314F: if (in.number(e) != 1.0) throw bad("init_track"); break;   // TrackTimestampScale
                case 0x55EE: if (in.uint(e) != 0) throw bad("init_track"); break;         // MaxBlockAdditionID
                case 0xE0: case 0xE1:
                    if (shape != null) throw bad("init_track");
                    shape = e;
                    break;
                default: if (!TRACK_SKIP.contains(e.id)) throw bad("init_track");
            }
            in.pos = e.end;
        }
        if (r.number == 0 || (type != 1 && type != 2)) throw bad("init_track");
        r.video = type == 1;
        if (shape == null || (shape.id == 0xE0) != r.video) throw bad("init_track");
        checkShape(in, shape, r.video ? VIDEO_KEEP : AUDIO_KEEP);
        r.shape = in.bytes(shape, MAX_PRIVATE_BYTES);
        if (!codec.equals(r.video ? "V_VP9" : "A_OPUS")) throw bad("codec_mismatch");
        if (r.video) {
            if (codecs != null) {
                Matcher m = VP09.matcher(codecs.trim());
                if (m.matches()) r.profile = Integer.parseInt(m.group(1));
                else if (!codecs.trim().equals("vp9")) throw bad("codec_mismatch");
            }
        } else {
            if (codecs != null && !codecs.trim().equalsIgnoreCase("opus")) throw bad("codec_mismatch");
            opusHead(r);
        }
        if (r.codecDelayNs > 1_000_000_000L || r.seekPreRollNs > 10_000_000_000L || r.defaultDurationNs > 60_000_000_000L) throw bad("init_track");
        return r;
    }

    private static final Pattern VP09 = Pattern.compile("vp09\\.([0-9]{2})\\..*");

    private static void checkShape(In in, El s, Set<Integer> keep) throws IOException, DashException {
        in.pos = s.body;
        while (in.pos < s.end) {
            El e = in.child(s.end);
            // AlphaMode: nur 0 (das Alphabild läge in Zusatzdaten, die nicht übernommen werden)
            if (e.id == 0x53C0 && s.id == 0xE0) { if (in.uint(e) != 0) throw bad("init_track"); }
            else if (!keep.contains(e.id)) throw bad("init_track");
            in.pos = e.end;
        }
    }

    /** OpusHead (RFC 7845 5.1): Version 0.x, Kanäle und Zuordnung vollständig; der Vorlauf ergänzt ein fehlendes CodecDelay. */
    private static void opusHead(Track r) throws DashException {
        byte[] h = r.codecPrivate;
        if (h == null || h.length < 19 || !new String(h, 0, 8, StandardCharsets.US_ASCII).equals("OpusHead") || (h[8] & 0xf0) != 0) throw bad("codec_mismatch");
        int ch = h[9] & 0xff, family = h[18] & 0xff;
        if (ch < 1 || ch > 8 || (family == 0 ? ch > 2 : family != 1 || h.length < 21 + ch)) throw bad("codec_mismatch");
        int skip = (h[10] & 0xff) | ((h[11] & 0xff) << 8);
        if (r.codecDelayNs < 0) r.codecDelayNs = Math.round(skip * 1e9 / 48000);
        if (r.seekPreRollNs < 0) r.seekPreRollNs = 80_000_000;
    }

    /** Init-Ressource einer Spur prüfen. {@code kind}: "video" oder "audio"; {@code codecs}: @codecs aus dem MPD. */
    static Track init(File file, String kind, String codecs) throws IOException, DashException {
        if (file.length() <= 0 || file.length() > Fmp4Inspect.MAX_INIT_BYTES) throw bad("init_size");
        try (In in = new In(file)) {
            ebml(in);
            // Größe des Segments: unbekannt oder die der ganzen (nicht mitgelieferten) Datei – die Init endet mit der Datei
            long seg = segmentHeader(in);
            long scale = DEFAULT_SCALE_NS;
            Track t = null;
            while (in.pos < in.length) {
                El e = in.child(in.length);
                if (e.id == ID_INFO) scale = scale(in, e);
                else if (e.id == ID_TRACKS) {
                    if (t != null) throw bad("init_track");
                    in.pos = e.body;
                    while (in.pos < e.end) {
                        El k = in.child(e.end);
                        if (k.id == ID_TRACK) { if (t != null) throw bad("init_track"); t = track(in, k, codecs); }
                        else if (k.id != ID_VOID && k.id != ID_CRC) throw bad("init_track");
                        in.pos = k.end;
                    }
                } else if (!SEGMENT_SKIP.contains(e.id)) throw bad("init_box");
                in.pos = e.end;
            }
            if (seg < 0 || t == null || t.video != kind.equals("video")) throw bad("init_track");
            t.scale = scale;
            return t;
        }
    }

    /** Kopf des Segments (Größe unbekannt, passend oder größer als die Datei); liefert den Beginn des Inhalts. */
    private static long segmentHeader(In in) throws IOException, DashException {
        int b = in.u8();
        int id = (b << 24) | (in.u8() << 16) | (in.u8() << 8) | in.u8();
        if (id != ID_SEGMENT) throw bad("init_box");
        int s = in.u8(), m = Integer.numberOfLeadingZeros(s) - 24;
        if (m > 7) throw bad("webm_structure");
        for (int i = 0; i < m; i++) in.u8();
        return in.pos;
    }

    /** Ein Block: Zeit in ns, Lage der Nutzdaten in der Datei. */
    static final class Block {
        int track;
        long timeNs, durationNs = -1, discardNs;
        boolean key, discard;
        long pos;
        int size;
    }

    /** Liest die Blöcke eines Medienstücks (oder – mit {@code end} – der Cluster eines Bereichs) in Dateireihenfolge. */
    static final class Blocks implements Closeable {
        final In in;
        final Track track;
        private boolean inCluster;
        private long clusterEnd, clusterTicks;

        Blocks(File f, Track track) throws IOException, DashException {
            in = new In(f);
            this.track = track;
        }

        Block next() throws IOException, DashException {
            while (true) {
                if (!inCluster) {
                    if (in.pos >= in.length) return null;
                    El e = in.next(in.length);
                    if (e.id == ID_CLUSTER) { inCluster = true; clusterEnd = e.end; clusterTicks = -1; continue; }
                    if (e.end < 0 || (e.id != ID_CUES && e.id != ID_TAGS && e.id != ID_VOID && e.id != ID_CRC)) throw bad("segment_box");
                    in.pos = e.end;
                    continue;
                }
                long limit = clusterEnd < 0 ? in.length : clusterEnd;
                if (in.pos >= limit) { inCluster = false; continue; }
                long start = in.pos;
                El e = in.next(limit);
                // unbekannte Größe: der Cluster endet mit dem nächsten Element der Segmentebene
                if (clusterEnd < 0 && (e.id == ID_CLUSTER || e.id == ID_CUES || e.id == ID_TAGS)) { in.pos = start; inCluster = false; continue; }
                if (e.end < 0) throw bad("webm_structure");
                Block b = null;
                if (e.id == ID_TIME) { if (clusterTicks >= 0) throw bad("segment_box"); clusterTicks = in.uint(e); }
                else if (e.id == ID_SIMPLE) b = block(in, e, clusterTicks, track, null);
                else if (e.id == ID_GROUP) b = group(in, e, clusterTicks, track);
                else if (e.id == ID_ENCRYPTED) throw bad("encrypted");
                else if (e.id != 0xA7 && e.id != 0xAB && e.id != ID_VOID && e.id != ID_CRC) throw bad("segment_box");   // Position, PrevSize
                in.pos = e.end;
                if (b != null) return b;
            }
        }

        byte[] payload(Block b) throws IOException, DashException {
            long back = in.pos;
            byte[] d = new byte[b.size];
            in.pos = b.pos;
            in.read(d, 0, d.length);
            in.pos = back;
            return d;
        }

        @Override public void close() throws IOException { in.close(); }
    }

    static Block group(In in, El g, long cluster, Track t) throws IOException, DashException {
        Block b = null;
        long duration = -1, discard = 0;
        boolean ref = false, hasDiscard = false;
        in.pos = g.body;
        while (in.pos < g.end) {
            El e = in.child(g.end);
            switch (e.id) {
                case ID_BLOCK: if (b != null) throw bad("segment_box"); b = block(in, e, cluster, t, Boolean.TRUE); break;
                case ID_BLOCK_DURATION: duration = in.uint(e); break;
                case ID_REFERENCE: ref = true; break;
                case ID_DISCARD: discard = in.sint(e); hasDiscard = true; break;
                case 0xFA: case ID_VOID: case ID_CRC: break;                          // ReferencePriority
                default: throw bad("segment_box");                                      // BlockAdditions, CodecState …
            }
            in.pos = e.end;
        }
        if (b == null) throw bad("segment_box");
        b.key = !ref;
        if (duration >= 0) b.durationNs = ns(duration, t.scale);
        b.discard = hasDiscard;
        b.discardNs = discard;
        if (t.video) picture(in, b, t);
        return b;
    }

    /** SimpleBlock ({@code group} null) oder Block einer BlockGroup. */
    static Block block(In in, El e, long cluster, Track t, Boolean group) throws IOException, DashException {
        if (cluster < 0) throw bad("segment_box");
        in.pos = e.body;
        if (e.size() < 5) throw bad("segment_box");
        int n = in.u8();
        if ((n & 0x80) == 0 || (n & 0x7f) != t.number) throw bad("init_track");
        int rel = (short) ((in.u8() << 8) | in.u8());
        int flags = in.u8();
        if ((flags & 0x06) != 0) throw bad("segment_box");          // Lacing
        if (e.size() - 4 > MAX_BLOCK_BYTES) throw bad("webm_structure");
        Block b = new Block();
        b.track = t.number;
        if (cluster + rel < 0) throw bad("segment_box");
        b.timeNs = ns(cluster + rel, t.scale);
        b.pos = in.pos;
        b.size = (int) (e.end - in.pos);
        b.key = (flags & 0x80) != 0;
        if (group == null && t.video) picture(in, b, t);
        return b;
    }

    /** VP9 (Bitstream 6.2): Bildmarke 0b10 und Profil; ein verschlüsselter oder fremder Inhalt fällt hier auf. */
    private static void picture(In in, Block b, Track t) throws IOException, DashException {
        if (!b.key) return;
        long back = in.pos;
        in.pos = b.pos;
        int x = in.u8();
        in.pos = back;
        int profile = ((x >> 5) & 1) | ((x >> 4) & 1) << 1;
        if ((x >> 6) != 2 || (t.profile >= 0 && profile != t.profile) || (profile & 1) != 0) throw bad("codec_mismatch");
    }

    static long ns(long ticks, long scale) throws DashException {
        try { return Math.multiplyExact(ticks, scale); } catch (ArithmeticException x) { throw bad("webm_structure"); }
    }

    /** Zeitlage eines Stücks (ns): Beginn des ersten, Ende des letzten Blocks. */
    static final class Span {
        long first = -1, last = -1, end = -1;
        int blocks;
        boolean key;      // beginnt mit einem Vollbild
    }

    /** Medienstück vollständig prüfen; Zeiten im Stück nie fallend. */
    static Span segment(File file, Track t) throws IOException, DashException {
        if (file.length() <= 0) throw bad("segment_box");
        Span s = new Span();
        long step = 0;
        try (Blocks in = new Blocks(file, t)) {
            for (Block b; (b = in.next()) != null; ) {
                if (s.blocks++ == 0) { s.first = b.timeNs; s.key = b.key; }
                else if (b.timeNs < s.last) throw bad("segment_timing");
                else step = b.timeNs - s.last;
                s.last = b.timeNs;
                s.end = b.timeNs + (b.durationNs >= 0 ? b.durationNs : t.defaultDurationNs > 0 ? t.defaultDurationNs : step);
            }
        }
        if (s.blocks == 0) throw bad("segment_box");
        return s;
    }
}
