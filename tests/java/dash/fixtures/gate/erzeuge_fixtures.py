# S4b-5: erzeugt die neutralen MPD-Fixtures der Golden-Vektoren dash-gate/1 (dieselben Dateien liegen byte-gleich im Helfer
# unter tests/java/dash/fixtures/gate). Die ERWARTUNGEN stehen von Hand in gate-v1-vectors.tsv (mit Rechenweg) – sie werden
# weder von Kadri noch vom Helfer erzeugt. Ein neues Fixture: hier ergänzen, Erwartung von Hand eintragen, SHA-256 eintragen.
#   python3 erzeuge_fixtures.py ZIELORDNER
import os, sys
OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))
NS = 'urn:mpeg:dash:schema:mpd:2011'
def mpd(body, dur='PT20S', typ='static', extra=''):
    d = ' mediaPresentationDuration="%s"' % dur if dur else ''
    return ('<?xml version="1.0" encoding="UTF-8"?>\n<MPD xmlns="%s" type="%s"%s profiles="urn:mpeg:dash:profile:isoff-live:2011" minBufferTime="PT2S">\n%s'
            '%s</MPD>\n') % (NS, typ, d, extra, body)
def period(sets, attrs=''): return '  <Period id="0"%s>\n%s  </Period>\n' % (attrs, sets)
def tl(entries): return '<SegmentTimeline>' + ''.join('<S %s/>' % e for e in entries) + '</SegmentTimeline>'
V_TL = tl(['t="0" d="51200" r="4"'])            # 5 × 4 s bei 12800
A_TL = tl(['t="0" d="192000" r="4"'])           # 5 × 4 s bei 48000
def vtpl(timeline=V_TL, media='v/$RepresentationID$/$Number%05d$.m4s', init='v/$RepresentationID$/init.mp4', extra='', ts=12800):
    i = ' initialization="%s"' % init if init else ''
    return '<SegmentTemplate timescale="%d"%s media="%s" startNumber="1"%s>%s</SegmentTemplate>' % (ts, i, media, extra, timeline)
def atpl(timeline=A_TL, media='a/$RepresentationID$/$Number%05d$.m4s', init='a/$RepresentationID$/init.mp4', extra='', ts=48000):
    return '<SegmentTemplate timescale="%d" initialization="%s" media="%s" startNumber="1"%s>%s</SegmentTemplate>' % (ts, init, media, extra, timeline)
def vrep(i, codecs, bw, w, h, inner=''): return '      <Representation id="%s" mimeType="video/mp4" codecs="%s" bandwidth="%d" width="%d" height="%d">%s</Representation>\n' % (i, codecs, bw, w, h, inner)
def arep(i, codecs='mp4a.40.2', bw=48000, inner='', mime='audio/mp4'): return '      <Representation id="%s" mimeType="%s" codecs="%s" bandwidth="%d" audioSamplingRate="48000">%s</Representation>\n' % (i, mime, codecs, bw, inner)
def vset(tpl=None, reps=None, extra=''):
    reps = reps if reps is not None else vrep('v0', 'avc1.4d400c', 90000, 320, 180) + vrep('v1', 'avc1.4d401e', 320000, 640, 360)
    return '    <AdaptationSet id="0" contentType="video">\n%s      %s\n%s    </AdaptationSet>\n' % (extra, tpl if tpl is not None else vtpl(), reps)
def aset(tpl=None, reps=None, sid='1', lang='de', extra=''):
    reps = reps if reps is not None else arep('a0')
    return '    <AdaptationSet id="%s" contentType="audio" lang="%s">\n%s      %s\n%s    </AdaptationSet>\n' % (sid, lang, extra, tpl if tpl is not None else atpl(), reps)
def slist(n, ts, d=None, timeline='', prefix='x'):
    du = ' duration="%d"' % d if d else ''
    return '<SegmentList timescale="%d"%s><Initialization sourceURL="%s/init.mp4"/>%s%s</SegmentList>' % (ts, du, prefix, timeline,
        ''.join('<SegmentURL media="%s/seg-%05d.m4s"/>' % (prefix, k) for k in range(1, n + 1)))
def vlist_reps(n, d=None, timeline=''):   # SegmentList je Darstellung (eigene Adressen)
    return vrep('v0', 'avc1.4d400c', 90000, 320, 180, slist(n, 12800, d, timeline, 'v/v0')) + vrep('v1', 'avc1.4d401e', 320000, 640, 360, slist(n, 12800, d, timeline, 'v/v1'))
F = {}
B = vset() + aset()
# ---------- angeboten ----------
F['g01-number-timeline'] = mpd(period(B))
F['g02-number-duration'] = mpd(period(vset(vtpl(timeline='', extra=' duration="51200"')) + aset(atpl(timeline='', extra=' duration="192000"'))))
F['g03-time-timeline'] = mpd(period(vset(vtpl(media='v/$RepresentationID$/$Time$.m4s')) + aset(atpl(media='a/$RepresentationID$/$Time$.m4s'))))
F['g04-list-timeline'] = mpd(period(vset('', vlist_reps(5, None, V_TL)) + aset('', arep('a0', inner=slist(5, 48000, None, A_TL, 'a/a0')))))
F['g05-list-duration'] = mpd(period(vset('', vlist_reps(5, 51200)) + aset('', arep('a0', inner=slist(5, 48000, 192000, '', 'a/a0')))))
F['g06-packager-tail'] = mpd(period(vset() + aset(atpl(timeline=tl(['t="0" d="192000" r="4"', 'd="2544"'])))), dur='PT20.053S')
F['g07-audio-beyond-end'] = mpd(period(vset() + aset(atpl(timeline=tl(['t="0" d="192000" r="5"'])))))
F['g08-lc-and-he-aac'] = mpd(period(vset() + aset() + aset(sid='2', lang='en', reps=arep('a1', 'mp4a.40.5'))))
F['g09-baseurl-chain'] = mpd(period(B, '').replace('<Period id="0">', '<Period id="0">\n    <BaseURL>p/</BaseURL>'), extra='  <BaseURL>https://cdn.example/root/</BaseURL>\n')
F['g10-avc-and-hevc'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180) + vrep('v1', 'hvc1.1.6.L93.B0', 320000, 640, 360)) + aset()))
# ---------- abgelehnt ----------
F['n01-list-audio-24s'] = mpd(period(vset('', vlist_reps(5, 51200)) + aset('', arep('a0', inner=slist(6, 48000, 192000, '', 'a/a0')))))
F['n02-timeline-gap'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51200" r="1"', 't="128000" d="51200" r="2"']))) + aset()))
F['n03-timeline-overlap'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51200" r="1"', 't="89600" d="51200" r="2"']))) + aset()))
F['n04-video-12s'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51200" r="2"']))) + aset()))
F['n05-audio-16s'] = mpd(period(vset() + aset(atpl(timeline=tl(['t="0" d="192000" r="3"'])))))
F['n06-init-missing'] = mpd(period(vset(vtpl(init=None)) + aset()))
F['n07-segmentbase'] = mpd(period(vset('', vrep('v0', 'avc1.4d400c', 90000, 320, 180, '<BaseURL>v0.mp4</BaseURL><SegmentBase indexRange="800-900"><Initialization range="0-799"/></SegmentBase>')
                                      + vrep('v1', 'avc1.4d401e', 320000, 640, 360, '<BaseURL>v1.mp4</BaseURL><SegmentBase indexRange="800-900"><Initialization range="0-799"/></SegmentBase>')) + aset()))
F['n08-time-without-timeline'] = mpd(period(vset(vtpl(timeline='', media='v/$RepresentationID$/$Time$.m4s', extra=' duration="51200"')) + aset()))
F['n09-hevc'] = mpd(period(vset(reps=vrep('v0', 'hvc1.1.6.L93.B0', 90000, 320, 180) + vrep('v1', 'hvc1.1.6.L93.B0', 320000, 640, 360)) + aset()))
F['n10-opus-in-mp4'] = mpd(period(vset() + aset(reps=arep('a0', 'opus'))))
F['n11-muxed'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c,mp4a.40.2', 90000, 320, 180) + vrep('v1', 'avc1.4d401e,mp4a.40.2', 320000, 640, 360)) + aset()))
F['n12-he-aac-only'] = mpd(period(vset() + aset(reps=arep('a0', 'mp4a.40.5'))))
F['n13-no-audio'] = mpd(period(vset()))
F['n14-dynamic'] = mpd(period(B), typ='dynamic')
F['n15-multiperiod'] = mpd(period(B, ' duration="PT10S"') + period(B, ' duration="PT10S"').replace('<Period id="0"', '<Period id="1"'))
F['n16-drm'] = mpd(period(vset(extra='      <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>\n') + aset()))
F['n17-duration-and-timeline'] = mpd(period(vset(vtpl(extra=' duration="51200"')) + aset()))
F['n18-addressing-mixed'] = mpd(period(vset(slist(5, 12800, 51200, '', 'v/shared'), vrep('v0', 'avc1.4d400c', 90000, 320, 180, vtpl())) + aset()))
F['n19-baseurl-multiple'] = mpd(period(B), extra='  <BaseURL>https://cdn-a.example/v/</BaseURL>\n  <BaseURL>https://cdn-b.example/v/</BaseURL>\n')
F['n20-segments-per-track'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="128" r="20000"']))) + aset(atpl(timeline=tl(['t="0" d="192000" r="49"'])))), dur='PT200S')
F['n21-expansion-limit'] = mpd(period(vset('', ''.join(vrep('v%d' % i, 'avc1.4d400c', 90000, 320, 180,
        vtpl(timeline=tl(['t="0" d="1" r="19999"']), ts=1)) for i in range(51)))
    + aset(atpl(timeline=tl(['t="0" d="1" r="19999"']), ts=1))), dur='PT20000S')
F['n22-zero-duration'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="0" r="4"']))) + aset()))
F['n23-timeline-repeat'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51200" r="-1"', 't="100000" d="51200" r="1"']))) + aset()))
F['n24-segment-over-1h'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="92160000"']))) + aset(atpl(timeline=tl(['t="0" d="192000" r="1799"'])))), dur='PT7200S')
F['n25-track-collision'] = mpd(period(vset(vtpl(media='v/seg-$Number%05d$.m4s')) + aset()))
F['n26-options-limit'] = mpd(period(vset(reps=''.join(vrep('v%d' % i, 'avc1.4d400c', 90000 + i, 320, 180) for i in range(17)))
    + aset(reps=''.join(arep('a%d' % i, bw=48000 + i) for i in range(16)))))
F['n27-size-limit'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51200" r="49"'])), reps=vrep('v0', 'avc1.4d400c', 1000000000, 320, 180) + vrep('v1', 'avc1.4d401e', 1000000000, 640, 360))
    + aset(atpl(timeline=tl(['t="0" d="192000" r="49"'])))), dur='PT200S')
F['n28-journal-limit'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="1" r="19999"']), ts=1), reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180))
    + aset(atpl(timeline=tl(['t="0" d="1" r="19999"']), ts=1))), dur='PT20000S')
F['n29-duration-unknown'] = mpd(period(B), dur=None)
F['n30-type-unknown'] = mpd(period(B), typ='vod')
F['n31-essential-unknown'] = mpd(period(vset(extra='      <EssentialProperty schemeIdUri="urn:example:unbekannt" value="1"/>\n') + aset()))
# ---------- S4b-6: mehrere BaseURL (CDN-Alternativen) ----------
def bu(*xs, ind='  '): return ''.join('%s<BaseURL>%s</BaseURL>\n' % (ind, x) for x in xs)
def per_b(sets, bases): return '  <Period id="0">\n' + bu(*bases, ind='    ') + sets + '  </Period>\n'
def vset_b(bases, tpl=None, reps=None):
    reps = reps if reps is not None else vrep('v0', 'avc1.4d400c', 90000, 320, 180) + vrep('v1', 'avc1.4d401e', 320000, 640, 360)
    return '    <AdaptationSet id="0" contentType="video">\n' + bu(*bases, ind='      ') + '      %s\n%s    </AdaptationSet>\n' % (tpl if tpl is not None else vtpl(), reps)
def aset_b(bases, sid='1'):
    return '    <AdaptationSet id="%s" contentType="audio" lang="de">\n' % sid + bu(*bases, ind='      ') + '      %s\n%s    </AdaptationSet>\n' % (atpl(), arep('a0'))
CA, CB = 'https://cdn-a.example/v/', 'https://cdn-b.example/v/'
F['b01-mpd-two-cdn'] = mpd(period(B), extra=bu(CA, CB))
F['b02-period-two'] = mpd(per_b(B, ['a/', 'b/']))
F['b03-set-two'] = mpd(period(vset_b([CA + 'video/', CB + 'video/']) + aset_b([CA + 'audio/', CB + 'audio/'])))
F['b04-rep-two'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180) + vrep('v1', 'avc1.4d401e', 320000, 640, 360, '<BaseURL>%s</BaseURL><BaseURL>%s</BaseURL>' % (CA + 'hd/', CB + 'hd/')))
    + aset(reps=arep('a0', inner='<BaseURL>%s</BaseURL><BaseURL>%s</BaseURL>' % (CA + 'au/', CB + 'au/')))))
F['b05-nested'] = mpd(per_b(B, ['p1/', 'p2/']), extra=bu(CA, CB))
F['b06-absolute-override'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180, '<BaseURL>https://fix.example/v0/</BaseURL>')
    + vrep('v1', 'avc1.4d401e', 320000, 640, 360, '<BaseURL>https://fix.example/v1/</BaseURL>')) + aset()), extra=bu(CA, CB))
F['b07-duplicate'] = mpd(period(B), extra=bu(CA, CA))
F['b08-too-many-per-element'] = mpd(period(B), extra=bu(*['https://cdn-%d.example/v/' % i for i in range(9)]))
F['b09-too-many-combinations'] = mpd(per_b(B, ['p%d/' % i for i in range(5)]), extra=bu(*['https://cdn-%d.example/v/' % i for i in range(4)]))
F['b10-invalid-alternative'] = mpd(period(B), extra=bu(CA, 'https://cdn-b.example/v/^bad/'))
F['b11-empty-alternative'] = mpd(period(B), extra=bu(CA, ' '))
F['b12-different-paths'] = mpd(period(B), extra=bu(CA, 'https://cdn-b.example/ganz/anderer/pfad/'))
F['b13-relative-and-absolute'] = mpd(period(B), extra=bu('alt/', CB))
F['b14-private-target'] = mpd(period(B), extra=bu(CA, 'https://10.0.0.1/v/'))
F['b15-local-name'] = mpd(period(B), extra=bu(CA, 'https://intranet/v/'))
# ---------- S4b-8: Annex I (UrlQueryInfo) ----------
UPS, UPN = 'urn:mpeg:dash:urlparam:2014', 'urn:mpeg:dash:schema:urlparam:2014'
def up(kind='EssentialProperty', scheme=UPS, inner=None, attrs='', ind='  ', qi='queryTemplate="$querypart$" useMPDUrlQuery="true"', el='UrlQueryInfo'):
    body = inner if inner is not None else '<up:%s xmlns:up="%s" %s/>' % (el, UPN, qi)
    return '%s<%s schemeIdUri="%s"%s>%s</%s>\n' % (ind, kind, scheme, attrs, body, kind)
def vset_x(extra, tpl=None, reps=None): return vset(tpl=tpl, reps=reps, extra=extra)
F['u01-mpd-essential'] = mpd(period(B), extra=up())
F['u02-mpd-supplemental'] = mpd(period(B), extra=up('SupplementalProperty'))
F['u03-no-descriptor'] = mpd(period(B))
F['u04-period-supplemental'] = mpd('  <Period id="0">\n' + up('SupplementalProperty', ind='    ') + B + '  </Period>\n')
F['u05-period-essential'] = mpd('  <Period id="0">\n' + up(ind='    ') + B + '  </Period>\n')
F['u06-set-video-only'] = mpd(period(vset_x(up(ind='      ')) + aset()))
F['u07-rep-level'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180, up(ind='')) + vrep('v1', 'avc1.4d401e', 320000, 640, 360)) + aset()))
F['u08-template-query'] = mpd(period(vset(tpl=vtpl(media='v/$RepresentationID$/$Number%05d$.m4s?v=1', init='v/$RepresentationID$/init.mp4?v=1')) + aset()), extra=up())
F['u09-duplicate-param'] = mpd(period(vset(tpl=vtpl(media='v/$RepresentationID$/$Number%05d$.m4s?tok=old', init='v/$RepresentationID$/init.mp4?tok=old')) + aset()), extra=up())
F['u10-segmentlist'] = mpd(period(vset(tpl='', reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180, '<SegmentList timescale="12800" duration="51200"><Initialization sourceURL="v/v0/init.mp4?k=1"/>'
    + ''.join('<SegmentURL media="v/v0/s%d.m4s%s"/>' % (k, '?k=1' if k % 2 else '') for k in range(1, 6)) + '</SegmentList>')) + aset()), extra=up())
F['u11-order-percent'] = mpd(period(B), extra=up())
F['u12-query-bad-percent'] = mpd(period(B), extra=up())
F['u13-template-query-param'] = mpd(period(B), extra=up(qi='queryTemplate="$query:tok$" useMPDUrlQuery="true"'))
F['u14-template-missing'] = mpd(period(B), extra=up(qi='useMPDUrlQuery="true"'))
F['u15-usempd-false'] = mpd(period(B), extra=up(qi='queryTemplate="$querypart$" useMPDUrlQuery="false"'))
F['u16-querystring'] = mpd(period(B), extra=up(qi='queryTemplate="$querypart$" useMPDUrlQuery="true" queryString="a=1"'))
F['u17-ext-2016'] = mpd(period(B), extra=up(scheme='urn:mpeg:dash:urlparam:2016', el='ExtUrlQueryInfo', qi='queryTemplate="$querypart$" useMPDUrlQuery="true" includeInRequests="segment"'))
F['u18-no-child'] = mpd(period(B), extra=up(inner=''))
F['u19-two-levels'] = mpd(period(vset_x(up(ind='      ')) + aset()), extra=up())
F['u20-two-on-element'] = mpd(period(B), extra=up() + up('SupplementalProperty'))
F['u21-too-many'] = mpd(period(B), extra=''.join(up() for _ in range(17)))
F['u22-many-params'] = mpd(period(B), extra=up())
F['u23-multi-baseurl'] = mpd(period(B), extra=bu(CA, CB) + up())
F['u24-value-attr'] = mpd(period(B), extra=up(attrs=' value="1"'))
F['u25-foreign-attr'] = mpd(period(B), extra=up(qi='queryTemplate="$querypart$" useMPDUrlQuery="true" xmlns:x="urn:example:x" x:mode="a"'))
F['u26-xlink'] = mpd(period(B), extra=up(qi='queryTemplate="$querypart$" useMPDUrlQuery="true" xmlns:xlink="http://www.w3.org/1999/xlink" xlink:href="https://x.example/q.xml"'))
F['u27-state-scheme'] = mpd(period(B), extra=up(scheme='urn:mpeg:dash:state:2025', inner=''))
F['u28-subrepresentation'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180, '<SubRepresentation level="0" bandwidth="1">' + up(ind='') + '</SubRepresentation>')
    + vrep('v1', 'avc1.4d401e', 320000, 640, 360)) + aset()))
F['u29-empty-query'] = mpd(period(B), extra=up())
F['u30-too-long'] = mpd(period(vset(tpl=vtpl(media='v/' + 'p' * 2100 + '/$RepresentationID$/$Number%05d$.m4s', init='v/$RepresentationID$/init.mp4')) + aset()), extra=up())
F['u31-scheme-2016-urlqueryinfo'] = mpd(period(B), extra=up(scheme='urn:mpeg:dash:urlparam:2016'))
F['u32-two-children'] = mpd(period(B), extra=up(inner='<up:UrlQueryInfo xmlns:up="%s" queryTemplate="$querypart$" useMPDUrlQuery="true"/><up:UrlQueryInfo xmlns:up="%s" queryTemplate="$querypart$" useMPDUrlQuery="true"/>' % (UPN, UPN)))
F['u33-ext-child-2014'] = mpd(period(B), extra=up(el='ExtUrlQueryInfo'))
F['u34-foreign-sibling'] = mpd(period(B), extra=up(inner='<up:UrlQueryInfo xmlns:up="%s" queryTemplate="$querypart$" useMPDUrlQuery="true"/><x:note xmlns:x="urn:example:x"/>' % UPN))
F['u35-query-too-long'] = mpd(period(B), extra=up())
F['u36-shared-list'] = mpd(period(vset(tpl='<SegmentList timescale="12800" duration="51200"><Initialization sourceURL="v/init.mp4"/>' + ''.join('<SegmentURL media="v/s%d.m4s"/>' % k for k in range(1, 6)) + '</SegmentList>',
    reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180, up(ind='')) + vrep('v1', 'avc1.4d401e', 320000, 640, 360)) + aset()))
F['u37-long-init'] = mpd(period(vset(tpl=vtpl(init='v/' + 'p' * 2100 + '/$RepresentationID$/init.mp4')) + aset()), extra=up())
F['u38-child-of-queryinfo'] = mpd(period(B), extra=up(inner='<up:UrlQueryInfo xmlns:up="%s" queryTemplate="$querypart$" useMPDUrlQuery="true"><x:note xmlns:x="urn:example:x"/></up:UrlQueryInfo>' % UPN))
# ---------- Rundungsfugen der Zeitleiste (S@t weicht vom Ende des vorigen Stücks um höchstens ⌊timescale/15⌋ Ticks ab) ----------
def tl_step(step, d, n=5): return tl(['t="%d" d="%d"' % (i * step, d) for i in range(n)])
def ms(timeline): return vtpl(timeline=timeline, media='v/$RepresentationID$/$Time$.m4s', ts=1000)
F['j01-overlap-1ms'] = mpd(period(vset(ms(tl_step(4000, 4001))) + aset()))
F['j02-gap-1ms'] = mpd(period(vset(ms(tl_step(4000, 3999))) + aset()))
F['j03-overlap-limit'] = mpd(period(vset(ms(tl_step(4000, 4066))) + aset()))
F['j04-overlap-over-limit'] = mpd(period(vset(ms(tl_step(4000, 4067))) + aset()))
F['j05-gap-over-limit'] = mpd(period(vset(ms(tl_step(4000, 3933))) + aset()))
F['j06-run-then-overlap'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="51300" r="1"', 't="102400" d="51200" r="2"']))) + aset()))
F['j07-overlap-swallows-segment'] = mpd(period(vset(ms(tl(['t="0" d="4000"', 't="4000" d="30"', 't="3990" d="4000" r="3"']))) + aset()))
F['j08-coarse-timescale'] = mpd(period(vset(vtpl(timeline=tl(['t="0" d="4"', 't="4" d="5"', 't="8" d="4" r="2"']), ts=1)) + aset()))
# ---------- WebM (VP9 + Opus) ----------
def wv(i, codecs='vp09.00.31.08', bw=320000, w=640, h=360): return vrep(i, codecs, bw, w, h).replace('video/mp4', 'video/webm')
def wa(i, codecs='opus', bw=48000): return arep(i, codecs, bw, mime='audio/webm')
F['w01-webm-vp9-opus'] = mpd(period(vset(reps=wv('v0', 'vp9', 90000, 320, 180) + wv('v1')) + aset(reps=wa('a0'))))
F['w02-webm-and-mp4'] = mpd(period(vset(reps=vrep('v0', 'avc1.4d400c', 90000, 320, 180) + wv('v1')) + aset() + aset(sid='2', lang='en', reps=wa('a1'))))
F['w03-vp9-webm-aac-mp4'] = mpd(period(vset(reps=wv('v0') + wv('v1', 'vp09.02.31.10')) + aset()))
F['w04-vp9-in-mp4'] = mpd(period(vset(reps=vrep('v0', 'vp09.00.31.08', 90000, 320, 180)) + aset()))
F['w05-av1-webm'] = mpd(period(vset(reps=wv('v0', 'av01.0.04M.08')) + aset(reps=wa('a0'))))
F['w06-vp9-profile1'] = mpd(period(vset(reps=wv('v0', 'vp09.01.31.08')) + aset(reps=wa('a0'))))
F['w07-vorbis'] = mpd(period(vset(reps=wv('v0')) + aset(reps=wa('a0', 'vorbis'))))
F['w08-webm-rounding'] = mpd(period(vset(ms(tl_step(4000, 4001)), wv('v0', 'vp9', 90000, 320, 180) + wv('v1', 'vp9') + wv('v2', 'vp9', 900000, 1920, 800))
    + ''.join(aset(atpl(timeline=tl_step(4000, 4001), media='a/$RepresentationID$/$Time$.webm', ts=1000), wa('a%d' % i), sid=str(i + 1), lang='und') for i in range(10))))
F['w09-webm-drm'] = mpd(period(vset(reps=wv('v0'), extra='      <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>\n') + aset(reps=wa('a0'))))
os.makedirs(OUT, exist_ok=True)
for k, v in F.items():
    with open(os.path.join(OUT, k + '.mpd'), 'w', encoding='utf-8', newline='\n') as f: f.write(v)
print(len(F), 'Fixtures nach', OUT)
