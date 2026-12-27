package de.evp.helfer.hls;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Welche Bild- und Tonformate ein HLS-Download ohne Neukodierung in eine MP4-Datei übernehmen darf. H.264 und AAC immer;
 * HEVC, AV1, VP9 und Opus nur, wenn das Gerät sie nachweislich abspielen kann ({@code HlsDownloads}). Alles andere
 * (Dolby Vision, AC-3/E-AC-3, FLAC, MP3, VP8 …) bleibt ausgeschlossen: der MP4-Schreiber kann es nicht oder nicht sicher.
 */
public final class HlsFormats {
    public final boolean hevc, av1, vp9, opus;

    public HlsFormats(boolean hevc, boolean av1, boolean vp9, boolean opus) {
        this.hevc = hevc; this.av1 = av1; this.vp9 = vp9; this.opus = opus;
    }

    /** Nur H.264 und AAC, dazu Opus nach Angabe. */
    public static HlsFormats basic(boolean opus) { return new HlsFormats(false, false, false, opus); }

    /** Darf diese Familie ("avc", "hevc", "av1", "vp9", "aac", "opus") übernommen werden? Unbekanntes nie. */
    public boolean allows(String family) {
        if (family == null) return false;
        switch (family) {
            case "avc": case "aac": return true;
            case "hevc": return hevc;
            case "av1": return av1;
            case "vp9": return vp9;
            case "opus": return opus;
            default: return false;
        }
    }

    /** Bildformate für den Status an Kadri, H.264 immer. */
    public List<String> video() {
        List<String> out = new ArrayList<>();
        for (String f : new String[] {"avc", "hevc", "av1", "vp9"}) if (allows(f)) out.add(f);
        return out;
    }

    /**
     * Bildfamilie einer CODECS-Angabe, nur für Profile, die gewöhnliche Decoder kennen (4:2:0, 8 oder 10 Bit); sonst null.
     * {@code avc1.77.30}: ältere Schreibweise mit Dezimalzahlen, in HLS noch üblich. Ein bloßes {@code hvc1} ohne Profil gilt
     * als dieses Format; welche Spuren wirklich in den Stücken stecken, prüft der Remuxer in jedem Fall selbst.
     */
    static String video(String c) {
        if (c.matches("avc[13](\\.[0-9a-f]{6})?") || c.matches("avc1\\.(66|77|88|100)\\.[0-9]{1,2}")) return "avc";
        if (c.matches("(hvc1|hev1)(\\.[12]\\.[0-9a-f]{1,8}\\.[lh][0-9]{1,3}(\\.[0-9a-f]{1,3}){0,6})?")) return "hevc";
        if (c.matches("av01(\\.0\\.[0-9]{2}[mh]\\.(08|10)(\\.[0-9]{1,3}){0,6})?")) return "av1";
        if (c.equals("vp9") || c.matches("vp09(\\.0[02]\\.[0-9]{2}\\.(08|10)(\\.[0-9]{2}){0,5})?")) return "vp9";
        return null;
    }

    /** Tonfamilie: AAC-LC, HE-AAC und HE-AAC v2 bzw. Opus; sonst null. */
    static String audio(String c) {
        if (c.matches("mp4a\\.40\\.0?[25]") || c.equals("mp4a.40.29")) return "aac";
        if (c.equals("opus")) return "opus";
        return null;
    }

    /** Untertitel in der Angabe: werden nie geladen und stören deshalb nicht. */
    static boolean text(String c) { return c.equals("wvtt") || c.equals("stpp") || c.startsWith("stpp."); }

    static List<String> split(String codecs) {
        List<String> out = new ArrayList<>();
        for (String c : codecs.split(",")) out.add(c.trim().toLowerCase(Locale.ROOT));
        return out;
    }

    /** Bildfamilie der ganzen Angabe; null, wenn keine oder mehr als eine genannt ist. */
    public static String videoOf(String codecs) {
        if (codecs == null) return null;
        String v = null;
        for (String c : split(codecs)) {
            String f = video(c);
            if (f == null) continue;
            if (v != null && !v.equals(f)) return null;
            v = f;
        }
        return v;
    }

    /** "ok", "unknown" (keine Angabe – nach dem Laden prüfen) oder "codec" (nicht übernehmbar). */
    public String check(String codecs) {
        if (codecs == null) return "unknown";
        String v = null;
        boolean any = false;
        for (String c : split(codecs)) {
            if (text(c)) continue;
            String f = video(c);
            if (f != null) {
                if (v != null && !v.equals(f)) return "codec";   // zwei verschiedene Bildformate in einer Variante
                v = f;
            } else f = audio(c);
            if (!allows(f)) return "codec";
            any = true;
        }
        return any ? "ok" : "codec";
    }

    /** Grobe Familie nur für die Diagnose: feste Wörter, nie der Text aus der Liste. */
    static String family(String c) {
        String f = video(c);
        if (f == null) f = audio(c);
        if (f != null) return f;
        if (text(c)) return "text";
        String p = c.indexOf('.') < 0 ? c : c.substring(0, c.indexOf('.'));
        switch (p) {
            case "avc1": case "avc3": return "avc_x";
            case "hvc1": case "hev1": return "hevc_x";
            case "av01": return "av1_x";
            case "vp09": return "vp9_x";
            case "vp8": case "vp08": return "vp8";
            case "dvh1": case "dvhe": case "dva1": case "dvav": case "dav1": return "dolby_vision";
            case "ac-3": return "ac3";
            case "ec-3": return "ec3";
            case "ac-4": return "ac4";
            case "flac": return "flac";
            case "mp4a": return "mp4a_x";
            default: return "other";
        }
    }

    /** Formate einer Masterliste für die Diagnose, z. B. "hevc+ec3,none": höchstens sechs verschiedene Zusammenstellungen. */
    public static String summary(HlsPlaylist.Master m) {
        Set<String> all = new LinkedHashSet<>();
        for (HlsPlaylist.Variant v : m.variants) {
            if (all.size() >= 6) break;
            if (v.codecs == null) { all.add("none"); continue; }
            Set<String> one = new LinkedHashSet<>();
            for (String c : split(v.codecs)) if (one.size() < 4) one.add(family(c));
            all.add(String.join("+", one));
        }
        return String.join(",", all);
    }
}
