package de.evp.helfer.dashdl;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Manifesttexte, die Kadri in Teilen übergibt ({@code dashmpd}, eine Nachricht des Kanals fasst nur 16 KB). Je Kanal-Sitzung
 * höchstens einer, komprimiert und nur im Arbeitsspeicher. Name ist seine SHA-256; ein Text zählt erst, wenn alle Teile in der
 * Reihenfolge da sind und sie stimmt. {@code dashplan} nimmt ihn genau einmal, unbenutzt verfällt er.
 */
final class GivenTexts {
    static final int MAX_PARTS = 16, MAX_BYTES = 180_000, MAX_PEERS = 4;
    static final long TTL_MS = 120_000L;

    private static final class Entry {
        final byte[] peer; final String name; final int of; final long until;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        int parts;
        Entry(byte[] peer, String name, int of, long until) { this.peer = peer.clone(); this.name = name; this.of = of; this.until = until; }
    }

    private final List<Entry> list = new ArrayList<>();   // unter this, älteste zuerst

    /** Teil {@code part} (ab 0) von {@code of}. Der erste beginnt neu; jeder weitere muss genau anschließen, sonst ist der Text verworfen. */
    synchronized boolean add(byte[] peer, String name, int part, int of, byte[] data, long now) {
        Entry e = remove(peer, now);
        if (part == 0) e = of >= 1 && of <= MAX_PARTS ? new Entry(peer, name, of, now + TTL_MS) : null;
        if (e == null || !e.name.equals(name) || e.of != of || e.parts != part || part >= of || data.length == 0 || e.data.size() + data.length > MAX_BYTES) return false;
        e.data.write(data, 0, data.length);
        e.parts++;
        while (list.size() >= MAX_PEERS) list.remove(0);
        list.add(e);
        return true;
    }

    /** Der vollständige Text, danach vergessen; null: nicht (mehr) da, unvollständig oder verändert. */
    synchronized byte[] take(byte[] peer, String name, long now) {
        Entry e = remove(peer, now);
        if (e == null || e.parts != e.of || !e.name.equals(name)) return null;
        byte[] all = e.data.toByteArray();
        return sha256(all).equals(name) ? all : null;
    }

    private Entry remove(byte[] peer, long now) {
        list.removeIf(x -> x.until <= now);
        for (Entry x : list) if (Arrays.equals(x.peer, peer)) { list.remove(x); return x; }
        return null;
    }

    static String sha256(byte[] b) {
        try {
            StringBuilder s = new StringBuilder(64);
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
