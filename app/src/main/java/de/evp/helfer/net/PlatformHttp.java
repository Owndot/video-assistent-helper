package de.evp.helfer.net;

import java.io.IOException;
import java.util.Map;

/**
 * Netzschicht des Betriebssystems für eine einzelne, vorher geprüfte HTTPS-Anfrage ({@link SafeHttpClient#likeBrowser()}).
 * Folgt keiner Weiterleitung (3xx kommt als Antwort zurück), wiederholt nichts, kennt weder Cookies noch Anmeldung noch Cache.
 * Produktiv {@code EngineHttp} (Android 14 und neuer); in Tests ersetzbar.
 */
interface PlatformHttp {
    /** Jetzt verwendbar? Nein z. B. bei eingetragenem Proxy: der Helfer lädt nie über einen Proxy. */
    boolean usable();

    /** GET mit genau diesen Kopfzeilen. {@code timeoutMs} begrenzt die gesamte Dauer einschließlich Rumpf. */
    Answer get(String url, Map<String, String> headers, long timeoutMs, SafeHttpClient.Cancellation cancellation) throws IOException;
}
