package de.evp.helfer.dashdl;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

import de.evp.helfer.hls.HlsRemux;

/**
 * Zweite Meinung zur WebM-Ausgabe: Media3s MatroskaExtractor (die Bibliothek hinter vielen Android-Playern) liest die vom Helfer
 * zusammengebaute Datei – Spuren, Zahl und Zeiten der Proben, Vollbilder, Dauer und Sprungstellen.
 *   java TestWebmMedia3 FIXTURES_DIR AUSGABE.webm
 */
public final class TestWebmMedia3 {
    static final class Track implements TrackOutput {
        final int type;
        Format format;
        long n, keys, first = -1, last = -1, bytes;
        boolean ordered = true;
        Track(int type) { this.type = type; }
        @Override public void format(Format f) { format = f; }
        @Override public int sampleData(DataReader in, int length, boolean allowEnd, int part) throws IOException {
            int k = in.read(new byte[length], 0, length);
            if (k < 0) { if (allowEnd) return C.RESULT_END_OF_INPUT; throw new java.io.EOFException(); }
            bytes += k;
            return k;
        }
        @Override public void sampleData(ParsableByteArray d, int length, int part) { d.skipBytes(length); bytes += length; }
        @Override public void sampleMetadata(long us, int flags, int size, int offset, CryptoData crypto) {
            if (us < last || crypto != null) ordered = false;
            if (n++ == 0) first = us;
            last = us;
            if ((flags & C.BUFFER_FLAG_KEY_FRAME) != 0) keys++;
        }
    }

    static ExtractorInput input(RandomAccessFile f, long pos) throws IOException {
        f.seek(pos);
        return new DefaultExtractorInput((b, off, len) -> { int k = f.read(b, off, len); return k < 0 ? C.RESULT_END_OF_INPUT : k; }, pos, f.length());
    }

    public static void main(String[] a) throws Exception {
        File d = new File(a[0], "webm"), out = new File(a[1]);
        List<File> v = new ArrayList<>(), s = new ArrayList<>();
        v.add(new File(d, "init-1.webm")); s.add(new File(d, "init-2.webm"));
        for (String t : new String[] {"7", "4011", "8015", "12019", "16023"}) v.add(new File(d, "chunk-1-" + t + ".webm"));
        for (String t : new String[] {"0", "4001", "8001", "12001", "16001"}) s.add(new File(d, "chunk-2-" + t + ".webm"));
        HlsRemux.Result r = new WebmRemux().remux(new HlsRemux.Input(v, s, false, 1_000_000), out, () -> false);
        List<Track> tracks = new ArrayList<>();
        SeekMap[] map = new SeekMap[1];
        MatroskaExtractor x = new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA);
        try (RandomAccessFile f = new RandomAccessFile(out, "r")) {
            boolean sniff = x.sniff(input(f, 0));
            x.init(new ExtractorOutput() {
                @Override public TrackOutput track(int id, int type) { Track t = new Track(type); tracks.add(t); return t; }
                @Override public void endTracks() { }
                @Override public void seekMap(SeekMap m) { map[0] = m; }
            });
            PositionHolder p = new PositionHolder();
            ExtractorInput in = input(f, 0);
            while (true) {
                int k = x.read(in, p);
                if (k == Extractor.RESULT_END_OF_INPUT) break;
                if (k == Extractor.RESULT_SEEK) in = input(f, p.position);
            }
            check("Media3 erkennt die Ausgabe als Matroska/WebM", sniff, "");
        }
        Track vt = tracks.get(0), at = tracks.get(1);
        check("Media3: genau zwei Spuren, VP9 640×268 und Opus 48 kHz stereo", tracks.size() == 2 && "video/x-vnd.on2.vp9".equals(vt.format.sampleMimeType) && vt.format.width == 640 && vt.format.height == 268
            && "audio/opus".equals(at.format.sampleMimeType) && at.format.channelCount == 2 && at.format.sampleRate == 48000 && at.format.initializationData.size() == 3, vt.format + " " + at.format);
        check("Media3: 480 Bilder (davon 10 Vollbilder) und 999 Tonblöcke, Zeiten nie fallend, nichts verschlüsselt", vt.n == 480 && vt.keys == 10 && at.n == 999 && r.videoSamples == vt.n && r.audioSamples == at.n && vt.ordered && at.ordered,
            vt.n + "/" + vt.keys + " " + at.n);
        SeekMap m = map[0];
        check("Media3: spulbar, Dauer 20,02 s, Sprung auf 11 s landet auf dem Vollbild bei 10,01 s", m != null && m.isSeekable() && Math.abs(m.getDurationUs() - 20_020_000) <= 2_000 && Math.abs(m.getSeekPoints(11_000_000).first.timeUs - 10_010_000) <= 2_000,
            m == null ? "-" : m.getDurationUs() + " " + m.getSeekPoints(11_000_000));
        System.exit(failed ? 1 : 0);
    }

    static boolean failed;
    static void check(String name, boolean ok, Object detail) { failed |= !ok; System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : "  -> " + detail)); }
}
