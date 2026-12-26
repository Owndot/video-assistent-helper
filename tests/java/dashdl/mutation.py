#!/usr/bin/env python3
# S3b: Mutationsproben für den DASH-Koordinator (de.evp.helfer.dashdl), Fmp4Inspect und die DASH-Kanalbefehle. Jede
# abgeschwächte Kopie muss die JVM-Tests rot machen (strenge Bewertung: tests/java/mutation_verdict.py).
#   python3 -I tests/java/dashdl/mutation.py FIXTURES_DIR [CACHE_DIR]
import os, shutil, sys, tempfile
here = os.path.dirname(os.path.abspath(__file__)); root = os.path.join(here, '..', '..', '..'); src = os.path.join(root, 'app', 'src', 'main', 'java')
E = 'de/evp/helfer/dashdl/DashEngine.java'
I = 'de/evp/helfer/dashdl/Fmp4Inspect.java'
C = 'de/evp/helfer/ControlCommands.java'
W = 'de/evp/helfer/dashdl/Webm.java'
R = 'de/evp/helfer/dashdl/WebmRemux.java'
P = 'de/evp/helfer/dash/DashPlan.java'
F = 'de/evp/helfer/dashdl/DashFetch.java'
Y = 'de/evp/helfer/dashdl/Ways.java'
T = 'de/evp/helfer/dashdl/GivenTexts.java'
M = [
    # Fingerabdruck und Sitzungsbindung
    (E, 'if (!src.fp.equals(fp)) return planFail("manifest_mismatch", phase);', ''),
    (E, 'if (!src.fp.equals(p.fp)) throw new Stop(HlsJournal.State.FAILED, "plan_changed");', ''),
    (E, '|| !Arrays.equals(plan.peer, peer) ', ''),
    (E, ' || !plan.bind.equals(bind)) return reject(id, "plan_stale");', ') return reject(id, "plan_stale");'),
    (E, 'plan.expires <= clock.nowMs() || ', ''),
    (E, '            plans.remove(planId);\n            running.incrementAndGet();\n            if (job == null) {', '            running.incrementAndGet();\n            if (job == null) {'),
    (E, 'if (fp == null || !fp.matches("[0-9a-f]{64}")) return planFail("fingerprint_missing", null);', ''),
    # Profil-/Plangrenzen
    (E, 'if (p.audio.isEmpty()) throw new Stop(HlsJournal.State.FAILED, "dash_no_audio");', ''),
    (E, 'if (res > HlsPlan.MAX_PLAN_SEGMENTS + 2 || o.estimatedBytes > HlsPlan.MAX_MEDIA_BYTES) continue;', ''),
    # Prüfung der Ressourcen
    (E, '            Object vInfo = inspectInit(job, \'v\', "video", c.video.rep.codecs, c.webm);\n', '            Object vInfo = c.webm ? inspectInit(job, \'v\', "video", c.video.rep.codecs, true) : new Fmp4Inspect.Info(12800, 0);\n'),
    (E, 'else Fmp4Inspect.segment(part); }', '}'),
    # Wiederaufnahme, Journal, Veröffentlichung, Abbruch
    (E, 'try { ok = way.now((h, c) -> new HlsFetch(h, job.cancel, c).unchanged(url, known.length, known.etag)); }', 'try { ok = true; }'),
    (E, '                job.journal.state = HlsJournal.State.PUBLISHING;\n', ''),
    (E, 'if (j.cancelRequested && j.state != HlsJournal.State.DONE && j.state != HlsJournal.State.CANCELLED) {', 'if (false) {'),
    (E, 'boolean published = j.ref != null && j.total > 0 && isPublished(j.ref, j.total);', 'boolean published = j.ref != null;'),
    (E, '                    throw new Stop(HlsJournal.State.FAILED, "remux_io");', '                    throw e;'),
    (E, 'if (c.estimate > 0 && free() < 2 * c.estimate + SPACE_RESERVE_BYTES) throw new Stop(HlsJournal.State.FAILED, "no_space");', ''),
    (E, '|| r.startsWith("http_5") || r.equals("http_403") || r.equals("http_404") || r.equals("http_410") || r.equals("http_429")', '|| r.startsWith("http_5")'),
    # Fmp4Inspect
    (I, '            if (ENCRYPTION.contains(e.type)) throw new DashException("encrypted");   // encv/enca\n', ''),
    (I, 'if (!got.equals(c.substring(5).toLowerCase(Locale.ROOT))) throw new DashException("codec_mismatch");', ''),
    (I, 'if (!handler.equals(kind.equals("video") ? "vide" : "soun")) throw new DashException("init_track");', ''),
    (I, 'if (fourcc(g).equals("seig")) throw new DashException("encrypted");', ''),
    (I, 'if (PIFF.contains(sb.toString())) throw new DashException("encrypted");', ''),
    (I, '            if (!allowed.contains(b.type)) throw new DashException(unknown);', ''),
    (I, 'trexDuration(f, one(boxes(f, mvex.body(), mvex.end(), budget), "trex"))', '0L'),
    (I, 'for (Box b : vk) if (ENCRYPTION.contains(b.type)) throw new DashException("encrypted");', ''),
    (I, 'if (oti(f, esds) != 0x40) throw new DashException("codec_mismatch");', 'oti(f, esds);'),
    (I, 'if (file.length() <= 0 || file.length() > MAX_INIT_BYTES) throw new DashException("init_size");', ''),
    (I, 'if (!moof || !mdat) throw new DashException("segment_box");', ''),
    # Fix 1 (P1 AAC): nur AAC-LC, AudioSpecificConfig geprüft
    (I, 'if (!c.equals("mp4a.40.2")) throw new DashException("codec_mismatch");   // nur AAC-LC', 'if (!c.startsWith("mp4a.40.")) throw new DashException("codec_mismatch");'),
    (I, '                aacLc(f, esds);\n', ''),
    (I, 'if (aot != 2) throw new DashException("codec_mismatch");', ''),
    (I, 'if (ch < 1 || ch > 7) throw new DashException("codec_mismatch");', ''),
    (I, 'if (r.read(5) != 5 || r.read(1) != 0) throw new DashException("codec_mismatch");', 'r.read(5); r.read(1);'),
    (I, 'while (r.left() > 0) if (r.read(1) != 0) throw new DashException("codec_mismatch");   // nur Füllbits 0', ''),
    (E, 'if (!o.webm() && !AAC_LC.equals(o.audio.rep.codecs.trim())) continue;', ''),
    (E, 'if (out.isEmpty() && onlyHeAac) throw new Stop(HlsJournal.State.FAILED, "audio_codec");', ''),
    # Fix 1 (P1 Dauer): Vollständigkeit vor dem Zusammenbau, enge Ausgabeprüfung
    (E, "                checkDuration(job, 'v', vActual, c.video);\n", ''),
    (E, "                checkDuration(job, 'a', aActual, c.audio);\n", ''),
    (E, 'if (actual < planned - joints - DURATION_TOLERANCE_SECONDS || ', 'if ('),
    (E, ' || actual > planned + joints + outsidePeriod(t) + DURATION_TOLERANCE_SECONDS) {', ') {'),
    (E, 'mux.verify(out, r, vActual, aActual, tolerance, ', 'mux.verify(out, r, vActual, aActual, Math.max(1.0, 4.0), '),
    # Fix 2: kein Periodenanteil als Ausgabetoleranz
    (E, 'mux.verify(out, r, vActual, aActual, tolerance, ', 'mux.verify(out, r, vActual, aActual, tolerance + Math.max(outsidePeriod(c.video), outsidePeriod(c.audio)), '),
    (I, 'if (count > 0 && def == 0) throw new DashException("segment_timing");', ''),
    (I, 'long def = (flags & 0x08) != 0 ? f.readInt() & 0xffffffffL : init.defaultDuration;', 'long def = init.defaultDuration;'),
    # Kanalbefehle
    (C, '                fp = p.hex(64);', '                fp = p.printable(80);'),
    (C, '                for (int k = 0; k < i; k++) if (out[k] == out[i]) throw new IllegalArgumentException("indices");', ''),
    (C, 'if (!"dlstart".equals(op) && !"hlsplan".equals(op) && !"dashplan".equals(op)) throw new IllegalArgumentException("context field");', 'if (!"dlstart".equals(op) && !"hlsplan".equals(op) && !op.startsWith("dash")) throw new IllegalArgumentException("context field");'),
    (C, 'if ((fp != null || played != null || alt != null || mpd != null) && !"dashplan".equals(op)) throw new IllegalArgumentException("dash field");', ''),
    (C, '            if (dash == null || downloads == null || peer == null) return REJECTED;', '            if (downloads == null || peer == null) return REJECTED;'),
    (C, ' || (hls != null && hls.knows(r.id)))\n', ')\n'),
    (C, '            if (dash != null && dash.knows(r.id)) return "{\\"ok\\":false,\\"id\\":\\"" + r.id + "\\",\\"state\\":\\"rejected\\",\\"reason\\":\\"id_in_use\\"}";\n', ''),
    (C, 'boolean isDash = !isHls && dash != null && dash.knows(r.id);', 'boolean isDash = false;'),
    # S4b-6: dashplan v2 (Auswahl unter mehreren BaseURL), frühe Netzprüfung, Abdruck vor der Auswahl
    (E, 'try { sel = BaseSelection.parse(alt); } catch (DashException e) { return planFail("alt_invalid", null); }', 'sel = null;'),
    (E, 'if (sel != null && expectFp != null && !fp.equals(expectFp)) { if (phase != null) phase.at = "fingerprint"; throw new Stop(HlsJournal.State.FAILED, mismatch); }', ''),
    (E, 'if (http.blockedStatically(t.initUrl()) || http.blockedStatically(t.segment(0).url)) return planFail("blocked_host", phase);', ''),
    (E, 'if (p.alt != null) { try { sel = BaseSelection.parse(p.alt); } catch (DashException e) { throw new Stop(HlsJournal.State.FAILED, "plan_changed"); } }', ''),
    (C, ' || (!v3 && v2 != (alt != null))) throw new IllegalArgumentException("dash fields");', ') throw new IllegalArgumentException("dash fields");'),
    (C, 'if (!alt.matches("[mpsr0-9:;]+")) throw new IllegalArgumentException("alt");', ''),
    # S4b-8: Fähigkeit urlq
    (C, '\\"alt\\":1,\\"urlq\\":1,', '\\"alt\\":1,'),
    # dashplan v3: mitgegebener Manifesttext – dieselben Prüfungen wie beim eigenen Abruf, feste Grenzen, nur mit v3
    (F, 'if (out.size() + n > DashLimits.MAX_MANIFEST_BYTES) throw new DashException("manifest_size");', ''),
    (F, 'if (z.getRemaining() != 0 || out.size() == 0) throw new DashException("mpd_given");', ''),
    (F, 'if (n == 0 && !z.finished()) throw new DashException("mpd_given");', 'if (n == 0 && !z.finished()) break;'),
    (F, '        try { HlsUri.check(url, "manifest"); } catch (HlsException e) { throw new DashException(e.reason); }\n        Inflater', '        Inflater'),
    (E, 'loadSource(p.sourceUrl, p.mpd, ', 'loadSource(p.sourceUrl, null, '),
    (E, 'loadSource(url, mpd, cancel', 'loadSource(url, null, cancel'),
    (E, 'if (mpd != null && text == null) return planFail("mpd_missing", null);', ''),
    (T, ' || !e.name.equals(name) || e.of != of || e.parts != part', ' || !e.name.equals(name) || e.of != of'),
    (T, ' || !e.name.equals(name) || e.of != of || e.parts != part', ' || !e.name.equals(name) || e.parts != part'),
    (T, ' || !e.name.equals(name) || e.of != of || e.parts != part', ' || e.of != of || e.parts != part'),
    (T, ' || e.data.size() + data.length > MAX_BYTES', ''),
    (T, 'of >= 1 && of <= MAX_PARTS ? ', 'of >= 1 ? '),
    (T, 'while (list.size() >= MAX_PEERS) list.remove(0);', ''),
    (T, 'e.parts != e.of || ', ''),
    (T, 'return sha256(all).equals(name) ? all : null;', 'return all;'),
    (T, 'list.removeIf(x -> x.until <= now);', ''),
    (T, 'if (Arrays.equals(x.peer, peer)) { list.remove(x); return x; }', 'if (Arrays.equals(x.peer, peer)) return x;'),
    (T, 'if (Arrays.equals(x.peer, peer)) { list.remove(x); return x; }', '{ list.remove(x); return x; }'),
    (C, 'if (raw.length > MAX_DOWNLOAD_REQUEST && !"dashmpd".equals(op)) throw new IllegalArgumentException("size");', ''),
    (C, ' || part >= of || data == null', ' || data == null'),
    (C, ' || option != null || bind != null || context != RequestContext.NONE || fp != null || played != null || alt != null) throw new IllegalArgumentException("mpd fields");', ') throw new IllegalArgumentException("mpd fields");'),
    (C, 'if (part >= 0 || of >= 0 || data != null) throw new IllegalArgumentException("mpd field");', ''),
    (C, 'end - start > max || ', ''),
    (C, 'v3 != (mpd != null)', '(v3 && mpd == null)'),
    (C, '|| alt != null || mpd != null) && !"dashplan".equals(op))', '|| alt != null) && !"dashplan".equals(op))'),
    (C, ',\\"joint\\":1,\\"mpd\\":1}}";', ',\\"joint\\":1}}";'),
    # Weitere Anfrageformen nach 403 (Ways): je Quelle einmal, nur nach 403, Netzregeln beenden sofort
    (Y, 'if (!"http_403".equals(reason(e))) throw e;', ''),
    (Y, 'if (asked) throw first;', ''),
    (Y, 'if (form != used) return in(form, get);', ''),
    (Y, '                form = f;\n', ''),
    (Y, '                throw e;\n            } catch (HlsException | DashException e) {', '                why = "io";\n            } catch (HlsException | DashException e) {'),
    (Y, 'if (Retry.transientStatus(code)) break;', ''),
    (Y, 'f == Form.OWN_NAME ? http : f.system()', 'f == Form.OWN_NAME ? http : false'),
    # WebM (VP9 + Opus): Fähigkeit, Paarung, Leser
    (C, ',\\"urlq\\":1,\\"joint\\":1,', ',\\"urlq\\":1,'),
    (C, '\\"fmp4-avc-aac\\",\\"webm-vp9-opus\\"],\\"fp\\"', '\\"fmp4-avc-aac\\"],\\"fp\\"'),
    (P, 'if (DashProfile.family(vt.rep) != DashProfile.family(at.rep)) continue;', ''),
    (W, 'case ID_ENCODINGS: throw bad("encrypted");', 'case ID_ENCODINGS: break;'),
    (W, 'else if (e.id == ID_ENCRYPTED) throw bad("encrypted");', 'else if (e.id == ID_ENCRYPTED) { }'),
    (W, 'if ((x >> 6) != 2 || ', 'if ('),
    (W, '(t.profile >= 0 && profile != t.profile)', 'false'),
    (W, 'if ((flags & 0x06) != 0) throw bad("segment_box");', ''),
    (W, '|| (n & 0x7f) != t.number', ''),
    (W, 'else if (b.timeNs < s.last) throw bad("segment_timing");', ''),
    (W, 'if (t != null) throw bad("init_track"); t = track(in, k, codecs);', 't = track(in, k, codecs);'),
    (W, 'if (!"webm".equals(type)) throw bad("init_box");', ''),
    (W, 'case 0x55EE: if (in.uint(e) != 0) throw bad("init_track"); break;', 'case 0x55EE: break;'),
    (W, 'if (in.uint(e) != 0) throw bad("init_track"); }', '}'),
    (W, 'if (v > limit - pos) throw bad("webm_structure");', ''),
    (W, 'if (r.codecDelayNs < 0) r.codecDelayNs = Math.round(skip * 1e9 / 48000);', ''),
    # WebM: Zusammenbau und seine Prüfung
    (R, 'if (fresh ? ms < lastMs - JOINT_MS : ms < lastMs) throw new HlsException("webm-time");', ''),
    (R, 'if (!track.video) continue;      // doppelter Ton an der Fuge', ''),
    (R, 'v.baseNs = a.baseNs = Math.min(fv.timeNs, fa.timeNs);', 'v.baseNs = fv.timeNs; a.baseNs = fa.timeNs;'),
    (R, 'if (!fv.key) throw new HlsException("no-keyframe");', ''),
    (R, 'fixed(g, Webm.ID_DISCARD, b.discardNs, 8);', ''),
    (R, 'if (cue) cues.add(new long[] {clusterMs, pos});', 'if (cue) cues.add(new long[] {clusterMs, 0});'),
    (R, 'v.n != expected.videoSamples || ', ''),
    # WebM: jedes Stück liegt dort, wo das MPD es nennt
    (E, 'if (Math.abs(s.first / 1e9 - offset - from) > DURATION_TOLERANCE_SECONDS || Math.abs(end - offset - to) > DURATION_TOLERANCE_SECONDS) {', 'if (false) {'),
    (E, 'if (Math.abs(pto(c.video) - pto(c.audio)) > SYNC_TOLERANCE_SECONDS) throw new Stop(HlsJournal.State.FAILED, "media_duration");', ''),
    (E, 'if (webm != null) Webm.segment(part, webm); else', 'if (webm == null)'),
    (E, 'c.webm ? "webm" : "mp4"), c.webm ? "video/webm" : "video/mp4")', '"mp4"), "video/mp4")'),
]
sys.path.insert(0, os.path.join(here, '..'))
import mutation_verdict as mv  # noqa: E402
KILLED = [r'^FAIL ', r'RESULT passed=\d+ failed=[1-9]']
fx = sys.argv[1]; cache = sys.argv[2] if len(sys.argv) > 2 else ''
tally = mv.Tally('dashdl-mutations')
for f, a, b in M:
    name = f.split('/')[-1] + ': ' + a[:70].replace('\n', ' ')
    if a == b:
        continue   # Platzhalter
    with tempfile.TemporaryDirectory() as t:
        shutil.copytree(src, os.path.join(t, 'java'))
        p = os.path.join(t, 'java', f); s = open(p).read()
        if s.count(a) != 1:
            tally.add('%s (fragment found %d times)' % (name, s.count(a)), 'STALE'); continue
        open(p, 'w').write(s.replace(a, b))
        v, out = mv.run(['bash', os.path.join(here, 'run.sh'), fx] + ([cache] if cache else []), dict(os.environ, APP_SRC=os.path.join(t, 'java')), 600, KILLED)
        tally.add(name, v, out)
sys.exit(tally.finish())
