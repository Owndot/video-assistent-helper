package de.evp.helfer.dashdl;

import java.io.IOException;

import de.evp.helfer.dash.DashException;
import de.evp.helfer.dl.DirectDownloads.Form;
import de.evp.helfer.dl.Retry;
import de.evp.helfer.hls.HlsException;
import de.evp.helfer.net.NetBlockedException;
import de.evp.helfer.net.RequestContext;
import de.evp.helfer.net.SafeHttpClient;

/**
 * Wie eine DASH-Quelle (das Manifest, die Bild- oder die Tonspur) abgerufen wird. Weist ihr Server die erste Anfrage mit 403 ab,
 * folgt dieselbe Adresse je Quelle genau einmal in den weiteren Formen, die auch MP4-Downloads kennen ({@link Form}), hier ohne
 * Bereichsangabe – ein Stück wird immer ganz geholt. Die Form, die etwas bringt, gilt für den Rest dieser Quelle. Bringt keine
 * etwas, bleibt es beim ersten Grund. Adress-, Socket- und Weiterleitungsregeln sind in jeder Form dieselben; eine Ablehnung
 * durch sie beendet den Versuch sofort. Nie Cookies oder Anmeldung.
 */
final class Ways {
    interface Get<T> { T by(SafeHttpClient http, RequestContext context) throws Exception; }

    private final SafeHttpClient http, player;
    private final RequestContext given;
    private Form form;                // unter this; null = erste Form
    private boolean asked;            // unter this
    private volatile String tries = "";

    Ways(SafeHttpClient http, SafeHttpClient player, RequestContext given) { this.http = http; this.player = player; this.given = given; }

    /** Antwortcodes je Form nach einer Abweisung wie bei MP4 ("403,403,200"), 0 = keine Antwort; sonst leer. */
    String tries() { return tries; }

    /** In der geltenden Form, ohne weitere Versuche. */
    <T> T now(Get<T> get) throws Exception { return in(form(), get); }

    <T> T get(String url, SafeHttpClient.Cancellation cancel, Get<T> get) throws Exception {
        Form used = form();
        try { return in(used, get); }
        catch (HlsException | DashException e) {
            if (!"http_403".equals(reason(e))) throw e;
            return others(url, cancel, used, get, e);
        }
    }

    private synchronized Form form() { return form; }

    /** Ein Versuch nach dem anderen: Ein zweiter Abruf derselben Quelle wartet und nimmt dann die gefundene Form. */
    private synchronized <T> T others(String url, SafeHttpClient.Cancellation cancel, Form used, Get<T> get, Exception first) throws Exception {
        if (form != used) return in(form, get);
        if (asked) throw first;
        asked = true;
        String seen = "403";
        for (Form f : Form.values()) {
            SafeHttpClient by = f.differs(given, url) ? client(f) : null;
            if (by == null) continue;   // nichts Neues oder auf diesem Gerät nicht vorhanden
            String why;
            try {
                T got = get.by(by, f.context(given));
                form = f;
                tries = seen + ",200";
                return got;
            } catch (NetBlockedException e) {
                throw e;
            } catch (HlsException | DashException e) {
                why = reason(e);
            } catch (IOException e) {
                why = "io";
            }
            if (cancel.isCancelled()) throw first;
            int code = why.matches("http_[0-9]{3}") ? Integer.parseInt(why.substring(5)) : 0;
            seen += "," + code;
            tries = seen;
            if (Retry.transientStatus(code)) break;   // Überlastung oder „zu viele Anfragen“: sofort Schluss
        }
        throw first;
    }

    private <T> T in(Form f, Get<T> get) throws Exception {
        SafeHttpClient by = client(f);
        if (by == null) throw new HlsException("io");   // Netzschicht des Systems gerade nicht nutzbar: später erneut
        return get.by(by, f == null ? given : f.context(given));
    }

    private SafeHttpClient client(Form f) { return f == null || f == Form.OWN_NAME ? http : f.system() ? http.likeBrowser() : player; }

    private static String reason(Exception e) { return e instanceof HlsException ? ((HlsException) e).reason : ((DashException) e).reason; }
}
