package de.evp.helfer.net;

import java.io.Closeable;
import java.io.InputStream;

/** Antwort auf genau eine Anfrage: Status, Kopfzeilen, einmal lesbarer Rumpf – gleich, welche Netzschicht sie geholt hat. */
interface Answer extends Closeable {
    int code();
    /** Wert einer Kopfzeile (Name ohne Beachtung der Schreibung), bei mehreren der letzte; sonst null. */
    String header(String name);
    /** Umfang aller Kopfzeilen in Bytes. */
    long headerBytes();
    /** Länge laut Server, -1 wenn unbekannt. */
    long contentLength();
    InputStream stream();
    @Override void close();
}
