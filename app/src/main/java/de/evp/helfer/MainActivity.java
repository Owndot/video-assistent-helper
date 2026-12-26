package de.evp.helfer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Die Seite der App im Aussehen der Kadri-Erweiterung (gleiche Farben, gleiches Zeichen): oben Status mit Start/Stopp und
 * dem, was noch fehlt, darunter was gerade geht, die Einrichtung, der gekoppelte Browser, der Speicherort und die
 * Einstellungen. Erledigte Schritte sind eine Zeile mit ✓; ist alles erledigt, klappt die Einrichtung zusammen.
 * Die Seite wird bei jeder Rückkehr neu aufgebaut (Rechte können sich in den Android-Einstellungen geändert haben).
 */
public class MainActivity extends Activity {
    // Farben wie in der Erweiterung (chrome/ui.css), hell und dunkel. TILE = Fläche hinter Symbolen, SEG = Auswahlfeld
    private int BG, CARD, LINE, TXT, SUB, ACC, ACC_TXT, TILE, OK, OK_TILE, WARN, WARN_TILE, SEG;
    // Farbverlauf des Kadri-Zeichens
    private static final int TOP = 0xFF2934A1, BOTTOM = 0xFF6D3EDB;
    private boolean dark;

    /** Design: "auto" (wie das Handy), "light" oder "dark" */
    static String theme(Activity a) { return prefs(a).getString("theme", "auto"); }

    private void palette() {
        String t = theme(this);
        boolean sysDark = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        dark = "dark".equals(t) || (!"light".equals(t) && sysDark);
        if (dark) {
            BG = 0xFF101016; CARD = 0xFF1B1B24; LINE = 0xFF2C2C39; TXT = 0xFFF1F1F6; SUB = 0xFF9A9AAB; ACC = 0xFF8A72FF; ACC_TXT = 0xFF0D0B1A;
            TILE = 0xFF292540; OK = 0xFF43C97F; OK_TILE = 0xFF17342A; WARN = 0xFFF0A33A; WARN_TILE = 0xFF3A2C1A; SEG = 0xFF101016;
        } else {
            BG = 0xFFF4F4F7; CARD = 0xFFFFFFFF; LINE = 0xFFE3E3EA; TXT = 0xFF16161D; SUB = 0xFF6B6B78; ACC = 0xFF5B3FD6; ACC_TXT = 0xFFFFFFFF;
            TILE = 0xFFEEEBFB; OK = 0xFF16803F; OK_TILE = 0xFFE2F4E9; WARN = 0xFFA85B00; WARN_TILE = 0xFFFBEEDC; SEG = 0xFFF4F4F7;
        }
        try {
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
            View d = getWindow().getDecorView();
            int f = dark ? 0 : (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            d.setSystemUiVisibility(f);
        } catch (Exception ignored) {}
        if (sv != null) sv.setBackgroundColor(BG);
    }
    private ScrollView sv;

    private LinearLayout root;

    static SharedPreferences prefs(Activity a) { return a.getSharedPreferences("helfer", MODE_PRIVATE); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Keys.applyLang(this);
        Keys.dropLegacyKey(this);
        sv = new ScrollView(this);
        sv.setFillViewport(true);
        palette();
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int side = Math.max(dp(16), (getResources().getDisplayMetrics().widthPixels - dp(560)) / 2);   // Querformat, Tablet: nicht überbreit
        root.setPadding(side, dp(18), side, dp(28));
        sv.addView(root);
        setContentView(sv);
        // Beim Öffnen gleich starten (solange nicht ausdrücklich gestoppt)
        // P4c-3 (P2): Öffnen der App setzt unterbrochene Downloads mit gespeicherter Quelle fort (auch nach „Stopp erzwingen“)
        if (prefs(this).getBoolean("on", true)) HelferService.startAndResume(this);
        build();
    }

    @Override
    protected void onResume() {
        super.onResume();
        root.postDelayed(this::build, 250);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        // Nur für die Benachrichtigung (1) neu starten; die Speicherberechtigung (2) gilt sofort, laufende Downloads bleiben.
        if (code == 1 && HelferService.running) {   // Benachrichtigung jetzt sichtbar machen
            stopService(new Intent(this, HelferService.class));
            HelferService.start(this);
        }
        build();
    }

    // ---------- Aufbau ----------
    private void build() {
        palette();
        root.removeAllViews();
        boolean ov = Settings.canDrawOverlays(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean bat = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        boolean needNotif = Build.VERSION.SDK_INT >= 33;
        boolean notif = !needNotif || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        HelferService svc = HelferService.instance;
        boolean paired = false;
        int browsers = 0;
        if (svc != null) for (HelferService.Registration r : svc.registrations()) if (r.confirmed) { paired = true; browsers++; }
        boolean on = HelferService.running;
        // Android 8–9: Downloads landen im öffentlichen Ordner Download/Video-Assistent (bleiben nach Deinstallation
        // erhalten) und brauchen dafür die Speicherberechtigung. Android 10+ braucht keine (MediaStore).
        boolean needStorage = Build.VERSION.SDK_INT < 29, storage = !needStorage || Mp4Downloads.legacyWritePermitted(this);

        steps.clear();
        steps.add(new Step(R.drawable.ui_sun, Tr.t("Helligkeit", "Brightness"), ov, Tr.t("Erlaubt", "Allowed"),
                Tr.t("Erlaube „Über anderen Apps einblenden“. Kadri Helper legt dann ein unsichtbares, 1 Pixel kleines Fenster über den Bildschirm, das nur die Helligkeit einstellt.",
                     "Allow “Display over other apps”. Kadri Helper then places an invisible 1-pixel window on the screen that only sets the brightness."),
                Tr.t("Erlauben", "Allow"),
                v -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())))));
        steps.add(new Step(R.drawable.ui_battery, Tr.t("Im Hintergrund bleiben", "Stay in the background"), bat, Tr.t("Vom Akku-Sparen ausgenommen", "Excluded from battery saving"),
                Tr.t("Nimm die App vom Akku-Sparen aus, sonst beendet Android sie nach einer Weile. Sie verbraucht praktisch nichts, sie wartet nur auf den Player.",
                     "Exclude the app from battery saving, otherwise Android stops it after a while. It uses practically nothing: it just waits for the player."),
                Tr.t("Ausnehmen", "Exclude"), v -> {
                    try { startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); }
                    catch (Exception e) { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                }));
        if (needNotif) steps.add(new Step(R.drawable.ui_bell, Tr.t("Benachrichtigung", "Notification"), notif, Tr.t("Erlaubt", "Allowed"),
                Tr.t("Android verlangt für Apps im Hintergrund eine stille Benachrichtigung. Du kannst sie danach in den Android-Einstellungen ausblenden.",
                     "Android requires a silent notification for background apps. You can hide it afterwards in the Android settings."),
                Tr.t("Erlauben", "Allow"), v -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1)));
        steps.add(new Step(R.drawable.ui_link, Tr.t("Mit Kadri koppeln", "Pair with Kadri"), paired, Tr.t("Gekoppelt und verschlüsselt", "Paired and encrypted"),
                Tr.t("Zeigt einen 8-stelligen Code (2 Minuten gültig, ein Versuch). Gib ihn in Kadri unter Einstellungen → „Kadri Helper koppeln“ ein. "
                        + "Danach ist die Verbindung verschlüsselt, und die App nimmt nur gekoppelte Browser an.",
                     "Shows an 8-digit code (valid for 2 minutes, one attempt). Enter it in Kadri under Settings → “Pair Kadri Helper”. "
                        + "The connection is then encrypted and the app only accepts paired browsers."),
                Tr.t("Code anzeigen", "Show code"), v -> showCode()));
        if (needStorage) {
            // Einmal abgelehnt mit „Nicht mehr fragen“: der Dialog erscheint nicht mehr, also die App-Einstellungen öffnen.
            boolean blocked = prefs(this).getBoolean("storageAsked", false)
                    && !shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            steps.add(new Step(R.drawable.ui_download, Tr.t("Downloads speichern", "Save downloads"), storage, Tr.t("Erlaubt", "Allowed"),
                    Tr.t("Nur für Downloads: Android 8 und 9 verlangen dafür den Speicherzugriff, damit Videos dauerhaft in Download/"
                            + Downloads.FOLDER + " landen. Ohne ihn lehnt die App Downloads ab; Steuerung und Kopplung funktionieren weiter.",
                         "Only for downloads: Android 8 and 9 require storage access so videos are kept in Download/"
                            + Downloads.FOLDER + ". Without it the app refuses downloads; control and pairing keep working."),
                    blocked ? Tr.t("Einstellungen", "Settings") : Tr.t("Erlauben", "Allow"), v -> {
                        if (blocked) {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                        } else {
                            prefs(this).edit().putBoolean("storageAsked", true).apply();
                            // READ und WRITE: Android 8+ erteilt nur, was angefragt wird, und ohne READ gäbe es kein Schreibrecht.
                            requestPermissions(Mp4Downloads.LEGACY_STORAGE_PERMISSIONS, 2);
                        }
                    }));
        }

        hero(on, paired);
        if (HelferService.startupError != null) {
            LinearLayout c = card();
            c.setBackground(round(WARN_TILE, dp(18), 0));
            c.setPadding(dp(16), dp(13), dp(16), dp(13));
            c.addView(text(HelferService.startupError, 14, false, WARN));
            addCard(c);
        }
        features(on, paired, ov, storage && (svc == null || svc.savesVideos()));
        setup();

        // Browser und Speicherort
        LinearLayout use = card();
        if (paired) {
            use.addView(item(R.drawable.ui_globe, Tr.t("Verbundene Browser", "Connected browsers"),
                browsers == 1 ? Tr.t("1 Browser gekoppelt", "1 browser paired") : browsers + Tr.t(" Browser gekoppelt", " browsers paired"), chevron(), v -> manageBrowsers()));
            use.addView(line());
        }
        use.addView(item(R.drawable.ui_folder, Tr.t("Gespeicherte Videos", "Saved videos"), "Download/" + Downloads.FOLDER, chevron(), v -> {
            try { startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)); }
            catch (Exception e) {
                Toast.makeText(this, Tr.t("Öffne deine Dateien-App, Ordner Download/", "Open your files app, folder Download/") + Downloads.FOLDER, Toast.LENGTH_LONG).show();
            }
        }));
        addCard(use);

        // Einstellungen
        heading(Tr.t("Einstellungen", "Settings"));
        LinearLayout set = card();
        set.addView(item(R.drawable.ui_language, "Sprache · Language", null, null, null));
        set.addView(segmented(new String[]{"Auto", "Deutsch", "English"}, new String[]{"auto", "de", "en"}, Keys.lang(this), l -> {
            Keys.setLang(this, l);
            if (HelferService.running) {   // Benachrichtigung in der neuen Sprache
                stopService(new Intent(this, HelferService.class));
                HelferService.start(this);
            }
            build();
        }), inset());
        set.addView(line());
        set.addView(item(R.drawable.ui_theme, Tr.t("Design", "Theme"), null, null, null));
        set.addView(segmented(new String[]{"Auto", Tr.t("Hell", "Light"), Tr.t("Dunkel", "Dark")}, new String[]{"auto", "light", "dark"}, theme(this), t -> {
            prefs(this).edit().putString("theme", t).apply();
            build();
        }), inset());
        set.addView(line());
        Switch boot = new Switch(this);
        boot.setChecked(prefs(this).getBoolean("boot", true));
        boot.setContentDescription(Tr.t("Beim Einschalten des Handys starten", "Start when the phone is switched on"));
        GradientDrawable knob = round(0xFFFFFFFF, dp(10), 0);   // eigener Schalter: auf jedem Handy in den Farben der App
        knob.setSize(dp(20), dp(20));
        LayerDrawable thumb = new LayerDrawable(new Drawable[]{knob});   // 3 dp Rand (den Rand eines InsetDrawable rechnet Switch wieder heraus)
        thumb.setLayerInset(0, dp(3), dp(3), dp(3), dp(3));
        boot.setThumbDrawable(thumb);
        StateListDrawable track = new StateListDrawable();
        track.addState(new int[]{android.R.attr.state_checked}, round(ACC, dp(13), 0));
        track.addState(new int[]{}, round(dark ? 0xFF45455A : 0xFFC4C4D0, dp(13), 0));
        boot.setTrackDrawable(track);
        boot.setSwitchMinWidth(dp(46));
        boot.setBackground(null);
        boot.setOnCheckedChangeListener((c, isOn) -> prefs(this).edit().putBoolean("boot", isOn).apply());
        set.addView(item(R.drawable.ui_power, Tr.t("Automatisch starten", "Start automatically"), Tr.t("Beim Einschalten des Handys", "When the phone is switched on"), boot, v -> boot.toggle()));
        set.addView(line());
        set.addView(item(R.drawable.ui_moon, Tr.t("Ausprobieren", "Try it"), Tr.t("Macht den Bildschirm 3 Sekunden dunkel", "Dims the screen for 3 seconds"), chevron(), v -> {
            if (!HelferService.running) HelferService.start(this);
            startForegroundService(new Intent(this, HelferService.class).setAction("test"));
        }));
        addCard(set);

        // Mehr
        heading(Tr.t("Mehr", "More"));
        LinearLayout more = card();
        more.addView(item(R.drawable.ui_export, Tr.t("Einstellungen exportieren", "Export settings"), Tr.t("Sprache, Design und Autostart", "Language, theme and autostart"), chevron(), v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"kadri-helper-settings.txt");
            startActivityForResult(i,1001);
        }));
        more.addView(line());
        more.addView(item(R.drawable.ui_import, Tr.t("Einstellungen importieren", "Import settings"), Tr.t("Kopplungen sind nicht enthalten", "Pairings are not included"), chevron(), v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("text/*").addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i,1002);
        }));
        more.addView(line());
        more.addView(item(R.drawable.ui_reset, Tr.t("Alle Kopplungen zurücksetzen", "Reset all pairings"), Tr.t("Neue Identität, alle Browser koppeln neu", "New identity, all browsers pair again"), chevron(), v -> confirmResetIdentity()));
        addCard(more);

        String version = "";
        try { version = " " + getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        TextView foot = text(getString(R.string.app_name) + version + "\n" + Tr.t("Läuft die App nicht, regelt der Player wie bisher nur das Video. Die Download-Wege des Browsers bleiben.",
                "If the app isn't running, the player only adjusts the video as before. The browser's download options remain."), 12, false, SUB);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(dp(16), dp(10), dp(16), 0);
        root.addView(foot);
    }

    /** Ein Schritt der Einrichtung */
    private static final class Step {
        final int icon; final String title, done, desc, button; final boolean ok; final View.OnClickListener act;
        Step(int icon, String title, boolean ok, String done, String desc, String button, View.OnClickListener act) {
            this.icon = icon; this.title = title; this.ok = ok; this.done = done; this.desc = desc; this.button = button; this.act = act;
        }
    }
    private final java.util.List<Step> steps = new java.util.ArrayList<>();
    private String openStep;          // aufgeklappter offener Schritt (sonst der erste offene)
    private boolean showSetup;        // alles erledigt: Einrichtung trotzdem zeigen

    private int left() { int n = 0; for (Step s : steps) if (!s.ok) n++; return n; }

    /** Kopf mit Farbverlauf: Zeichen, Name, Zustand, Start/Stopp und was noch zu tun ist */
    private void hero(boolean on, boolean paired) {
        LinearLayout h = col();
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{TOP, 0xFF4B39BE, BOTTOM});
        g.setCornerRadius(dp(26));
        h.setBackground(g);
        h.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout r = row();
        ImageView mark = icon(R.drawable.ui_mark, 0xFFFFFFFF);
        mark.setPadding(dp(8), dp(8), dp(8), dp(8));
        mark.setBackground(round(0x2EFFFFFF, dp(16), 0x33FFFFFF));
        r.addView(mark, new LinearLayout.LayoutParams(dp(54), dp(54)));
        LinearLayout t = col();
        t.setPadding(dp(14), 0, dp(8), 0);
        t.addView(text("Kadri Helper", 21, true, 0xFFFFFFFF));
        LinearLayout chip = row();
        View dot = new View(this);
        dot.setBackground(round(on ? 0xFF6BE7A3 : 0xFFFFC46B, dp(4), 0));
        chip.addView(dot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        TextView state = text((on ? Tr.t("Läuft", "Running") : Tr.t("Gestoppt", "Stopped"))
                + (paired ? " · " + Tr.t("Verbunden", "Connected") : ""), 13, true, 0xF2FFFFFF);
        state.setPadding(dp(7), 0, 0, 0);
        chip.addView(state);
        chip.setPadding(0, dp(3), 0, 0);
        t.addView(chip);
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View.OnClickListener toggle = v -> {
            if (HelferService.running) {
                stopService(new Intent(this, HelferService.class));
                prefs(this).edit().putBoolean("on", false).apply();
            } else {
                prefs(this).edit().putBoolean("on", true).apply();
                HelferService.start(this);
            }
            root.postDelayed(this::build, 400);
        };
        if (on) {
            ImageView stop = icon(R.drawable.ui_power, 0xFFFFFFFF);
            stop.setPadding(dp(12), dp(12), dp(12), dp(12));
            stop.setBackground(touch(round(0x2EFFFFFF, dp(24), 0), dp(24), 0x55FFFFFF));
            stop.setContentDescription(Tr.t("Stoppen", "Stop"));
            stop.setOnClickListener(toggle);
            r.addView(stop, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        h.addView(r);

        int open = left();
        String big, small;
        if (!on) {
            big = Tr.t("Kadri Helper ist aus", "Kadri Helper is off");
            small = Tr.t("Starte die App, damit der Player das Handy steuern und Videos speichern kann.", "Start the app so the player can control the phone and save videos.");
        } else if (open == 0) {
            big = Tr.t("Alles bereit", "All set");
            small = Tr.t("Wische im Player links für die Helligkeit und rechts für die Lautstärke des Handys.", "Swipe in the player on the left for the phone's brightness and on the right for its volume.");
        } else {
            big = open == 1 ? Tr.t("Noch 1 Schritt", "1 step left") : Tr.t("Noch " + open + " Schritte", open + " steps left");
            small = Tr.t("Danach steuert der Player Helligkeit und Lautstärke des Handys und speichert Videos.", "Then the player controls the phone's brightness and volume and saves videos.");
        }
        TextView b = text(big, 18, true, 0xFFFFFFFF);
        b.setPadding(0, dp(18), 0, dp(2));
        h.addView(b);
        h.addView(text(small, 14, false, 0xDEFFFFFF));
        if (open > 0) {   // ein Feld je Schritt
            LinearLayout bar = row();
            bar.setPadding(0, dp(14), 0, 0);
            for (int i = 0; i < steps.size(); i++) {
                View f = new View(this);
                f.setBackground(round(i < steps.size() - open ? 0xFFFFFFFF : 0x40FFFFFF, dp(3), 0));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(5), 1f);
                if (i > 0) lp.leftMargin = dp(5);
                bar.addView(f, lp);
            }
            h.addView(bar);
        }
        if (!on) {
            TextView start = text(Tr.t("Starten", "Start"), 16, true, 0xFF4B39BE);
            start.setGravity(Gravity.CENTER);
            start.setPadding(0, dp(12), 0, dp(12));
            start.setBackground(touch(round(0xFFFFFFFF, dp(24), 0), dp(24), 0x335B3FD6));
            start.setOnClickListener(toggle);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(16);
            h.addView(start, lp);
        }
        addCard(h);
    }

    /** Drei Kacheln: was der Player gerade mit dem Handy machen kann (nur „Bereit“, wenn es wirklich geht) */
    private void features(boolean on, boolean paired, boolean overlay, boolean save) {
        LinearLayout r = row();
        r.setGravity(Gravity.FILL_VERTICAL);
        String no = !on ? Tr.t("Gestoppt", "Stopped") : !paired ? Tr.t("Nicht gekoppelt", "Not paired") : null, ask = Tr.t("Nicht erlaubt", "Not allowed");
        r.addView(tile(R.drawable.ui_sun, Tr.t("Helligkeit", "Brightness"), no != null ? no : overlay ? null : ask, false));
        r.addView(tile(R.drawable.ui_volume, Tr.t("Lautstärke", "Volume"), no, true));
        r.addView(tile(R.drawable.ui_download, "Downloads", no != null ? no : save ? null : ask, true));
        addCard(r);
    }

    private View tile(int icon, String title, String missing, boolean gap) {
        LinearLayout c = col();
        c.setBackground(round(CARD, dp(18), LINE));
        c.setPadding(dp(12), dp(12), dp(8), dp(12));
        c.addView(badge(icon, missing == null ? ACC : SUB, missing == null ? TILE : SEG), new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView t = text(title, 14, true, TXT);
        t.setPadding(0, dp(9), 0, 0);
        t.setMaxLines(1);   // große Systemschrift: lieber etwas kleiner als mitten im Wort umbrechen
        t.setAutoSizeTextTypeUniformWithConfiguration(9, 26, 1, TypedValue.COMPLEX_UNIT_DIP);
        c.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(sp(14) * 1.3f) + dp(9)));
        c.addView(text(missing == null ? Tr.t("Bereit", "Ready") : missing, 12, false, missing == null ? OK : SUB));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (gap) lp.leftMargin = dp(10);
        c.setLayoutParams(lp);
        return c;
    }

    /** Einrichtung: erledigt = Zeile mit ✓, der erste offene Schritt ist aufgeklappt, andere auf Antippen */
    private void setup() {
        int open = left();
        LinearLayout c = card();
        if (open == 0) {
            c.addView(item(R.drawable.ui_check, Tr.t("Einrichtung fertig", "Setup complete"), Tr.t("Alles erlaubt und gekoppelt", "Everything allowed and paired"),
                chevron(showSetup ? -90 : 90), v -> { showSetup = !showSetup; build(); }, OK, OK_TILE));
            if (!showSetup) { addCard(c); return; }
        }
        Step wide = null;
        for (Step s : steps) if (!s.ok && s.title.equals(openStep)) wide = s;
        if (wide == null) for (Step s : steps) if (!s.ok) { wide = s; break; }
        boolean first = open > 0;
        for (Step s : steps) {
            if (!first) c.addView(line());
            first = false;
            if (s.ok) { c.addView(item(s.icon, s.title, s.done, tick(), null, OK, OK_TILE)); continue; }
            c.addView(item(s.icon, s.title, s == wide ? null : Tr.t("Fehlt noch", "Still missing"), s == wide ? null : chevron(90), s == wide ? null : v -> { openStep = s.title; build(); }));
            if (s != wide) continue;
            TextView d = text(s.desc, 14, false, SUB);
            d.setPadding(dp(16), 0, dp(16), dp(12));
            c.addView(d);
            LinearLayout.LayoutParams lp = inset();
            c.addView(pill(s.button, true, s.act), lp);
        }
        addCard(c);
    }

    private interface Pick { void on(String v); }

    /** Auswahl wie bei Android-Einstellungen: drei Felder nebeneinander, das gewählte hervorgehoben */
    private View segmented(String[] labels, String[] values, String cur, Pick pick) {
        LinearLayout s = row();
        s.setBackground(round(SEG, dp(14), LINE));
        s.setPadding(dp(3), dp(3), dp(3), dp(3));
        for (int i = 0; i < labels.length; i++) {
            final String val = values[i];
            boolean sel = val.equals(cur);
            TextView o = text(labels[i], 15, sel, sel ? ACC_TXT : TXT);
            o.setGravity(Gravity.CENTER);
            o.setPadding(0, dp(9), 0, dp(9));
            o.setBackground(touch(round(sel ? ACC : 0x00000000, dp(11), 0), dp(11), sel ? 0x33FFFFFF : TILE));
            o.setSelected(sel);
            o.setOnClickListener(v -> pick.on(val));
            s.addView(o, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return s;
    }

    // ---------- Kopplung (sicherer Kanal) ----------
    /** Dienst starten (falls nötig) und warten, bis der Kanal bereit ist; dann act ausführen. */
    private void whenReady(int attempt, Runnable act) {
        if (attempt == 0 && !HelferService.running) HelferService.start(this);
        if (HelferService.instance == null) {
            if (HelferService.startupError != null || attempt >= 20) {
                Toast.makeText(this, HelferService.startupError != null ? HelferService.startupError :
                    Tr.t("Kadri Helper ist nicht bereit. Bitte erneut starten.", "Kadri Helper is not ready. Please restart."), Toast.LENGTH_LONG).show();
                build();
                return;
            }
            root.postDelayed(() -> whenReady(attempt + 1, act), 100);
            return;
        }
        act.run();
    }

    android.app.AlertDialog codeDialog;   // offenes Code-Fenster (ein neuer Code ersetzt es)

    /** Kopplungscode groß anzeigen; das Fenster ist vor Bildschirmfotos und der App-Übersicht geschützt. */
    void showCode() {
        whenReady(0, () -> {
            HelferService svc = HelferService.instance;
            String code = svc == null ? null : svc.openPairingWindow();
            if (code == null) { Toast.makeText(this, Tr.t("Kanal nicht bereit.", "Channel not ready."), Toast.LENGTH_LONG).show(); return; }
            LinearLayout box = col();
            LinearLayout digits = row();
            digits.setGravity(Gravity.CENTER);
            TextView[] cell = new TextView[code.length()];
            for (int i = 0; i < cell.length; i++) {   // zwei Vierergruppen, wie sie in Kadri eingegeben werden
                cell[i] = text(code.substring(i, i + 1), 25, true, TXT);
                cell[i].setGravity(Gravity.CENTER);
                cell[i].setPadding(0, dp(9), 0, dp(9));
                cell[i].setBackground(round(TILE, dp(10), 0));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) lp.leftMargin = i == 4 ? dp(14) : dp(4);
                digits.addView(cell[i], lp);
            }
            digits.setContentDescription(code.replaceAll("(.)", "$1 ").trim());
            box.addView(digits);
            TextView left = text("", 14, true, ACC);
            left.setGravity(Gravity.CENTER);
            left.setPadding(0, dp(12), 0, dp(12));
            box.addView(left);
            box.addView(text(Tr.t("In Kadri: Einstellungen → „Kadri Helper koppeln“ → Code eingeben.", "In Kadri: Settings → “Pair Kadri Helper” → enter the code."), 14, false, SUB));
            android.app.AlertDialog d = sheet(Tr.t("Kopplungscode", "Pairing code"), box);
            box.addView(pill(Tr.t("Fertig", "Done"), true, v -> { d.dismiss(); build(); }), above());
            d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            if (codeDialog != null) codeDialog.dismiss();
            codeDialog = d;
            Runnable tick = new Runnable() {
                @Override public void run() {
                    long s = (svc.codeExpiresAt - android.os.SystemClock.elapsedRealtime()) / 1000;
                    if (!d.isShowing()) return;
                    if (s <= 0) { for (TextView c : cell) c.setText("–"); digits.setContentDescription(null); left.setTextColor(WARN); left.setText(Tr.t("Abgelaufen – bei Bedarf neuen Code anzeigen.", "Expired – show a new code if needed.")); return; }
                    left.setText(Tr.t("noch " + s + " s gültig", "valid for " + s + " s"));
                    root.postDelayed(this, 1000);
                }
            };
            d.show();
            tick.run();
        });
    }

    /** Gekoppelte Browser: einzeln trennen, alle trennen oder einen weiteren koppeln. */
    private void manageBrowsers() {
        whenReady(0, () -> {
            HelferService svc = HelferService.instance;
            if (svc == null) return;
            java.util.List<HelferService.Registration> regs = svc.registrations();
            LinearLayout box = col();
            if (regs.isEmpty()) box.addView(text(Tr.t("Kein Browser gekoppelt.", "No browser paired."), 15, false, SUB));
            android.app.AlertDialog d = sheet(Tr.t("Verbundene Browser", "Connected browsers"), box);
            for (HelferService.Registration r : regs) {
                LinearLayout line = row();
                line.setPadding(0, dp(6), 0, dp(6));
                line.addView(badge(R.drawable.ui_globe, ACC, TILE), new LinearLayout.LayoutParams(dp(36), dp(36)));
                LinearLayout n = col();
                n.setPadding(dp(12), 0, dp(8), 0);
                n.addView(text("Browser " + r.shortId(), 15, true, TXT));
                n.addView(text(r.confirmed ? Tr.t("Verschlüsselt verbunden", "Encrypted") : Tr.t("Kopplung noch nicht bestätigt", "Pairing not yet confirmed"), 13, false, r.confirmed ? OK : WARN));
                line.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                line.addView(pill(Tr.t("Trennen", "Disconnect"), false, v -> {
                    boolean ok = svc.revoke(r.id);
                    Toast.makeText(this, ok ? Tr.t("Getrennt – dieser Browser muss neu koppeln.", "Disconnected – this browser must pair again.")
                        : HelferService.revokeFailedText(), Toast.LENGTH_LONG).show();
                    d.dismiss();
                    build();
                }));
                box.addView(line);
            }
            box.addView(pill(Tr.t("Weiteren Browser koppeln", "Pair another browser"), true, v -> { d.dismiss(); showCode(); }), above());
            LinearLayout two = row();
            if (!regs.isEmpty()) {
                two.addView(pill(Tr.t("Alle trennen", "Disconnect all"), false, v -> {
                    boolean ok = svc.revoke(null);
                    Toast.makeText(this, ok ? Tr.t("Alle Browser getrennt.", "All browsers disconnected.") : HelferService.revokeFailedText(), Toast.LENGTH_LONG).show();
                    d.dismiss();
                    build();
                }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (!regs.isEmpty()) cl.leftMargin = dp(8);
            two.addView(pill(Tr.t("Schließen", "Close"), false, v -> d.dismiss()), cl);
            box.addView(two, above());
            d.show();
        });
    }

    private void confirmResetIdentity() {
        LinearLayout box = col();
        box.addView(text(Tr.t("Neue Identität erzeugen und alle Kopplungen löschen? Alle Browser müssen danach neu koppeln.",
            "Create a new identity and delete all pairings? All browsers must pair again afterwards."), 15, false, SUB));
        android.app.AlertDialog d = sheet(Tr.t("Alle Kopplungen zurücksetzen", "Reset all pairings"), box);
        LinearLayout two = row();
        two.addView(pill(Tr.t("Abbrechen", "Cancel"), false, v -> d.dismiss()), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        two.addView(pill(Tr.t("Zurücksetzen", "Reset"), true, v -> {
            d.dismiss();
            whenReady(0, () -> {
                HelferService svc = HelferService.instance;
                String problem = svc == null ? Tr.t("Kadri Helper ist nicht bereit.", "Kadri Helper is not ready.") : svc.resetIdentity();
                Toast.makeText(this, problem == null ? Tr.t("Zurückgesetzt – bitte neu koppeln.", "Reset – please pair again.") : problem, Toast.LENGTH_LONG).show();
                build();
            });
        }), lp);
        box.addView(two, above());
        d.show();
    }

    /** Fenster in den Farben der App (die Android-Vorlage wäre immer dunkel, auch im hellen Design) */
    private android.app.AlertDialog sheet(String title, LinearLayout body) {
        LinearLayout w = col();
        w.setPadding(dp(20), dp(20), dp(20), dp(18));
        TextView t = text(title, 19, true, TXT);
        t.setPadding(0, 0, 0, dp(14));
        w.addView(t);
        w.addView(body);
        ScrollView s = new ScrollView(this);
        s.addView(w);
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this, dark ? android.R.style.Theme_DeviceDefault_Dialog_Alert
            : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert).setView(s).create();
        d.getWindow().setBackgroundDrawable(new InsetDrawable(round(CARD, dp(26), dark ? LINE : 0), dp(18)));
        return d;
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if ((request!=1001 && request!=1002) || result!=RESULT_OK || data==null || data.getData()==null) return;
        final Uri uri=data.getData();
        final String lang=Keys.lang(this), design=theme(this);
        final boolean boot=prefs(this).getBoolean("boot",true);
        new Thread(() -> {
            try {
                if (request==1001) {
                    byte[] bytes=SettingsTransfer.encode(lang,design,boot).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream out=getContentResolver().openOutputStream(uri,"wt")) {
                        if(out==null) throw new java.io.IOException();
                        out.write(bytes);
                    }
                } else {
                    java.util.Map<String,String> values;
                    try (java.io.InputStream in=getContentResolver().openInputStream(uri)) {
                        if(in==null) throw new java.io.IOException();
                        values=SettingsTransfer.decode(SettingsTransfer.read(in));
                    }
                    SharedPreferences.Editor edit=prefs(this).edit();
                    for(java.util.Map.Entry<String,String> e:values.entrySet()) {
                        if("boot".equals(e.getKey())) edit.putBoolean("boot",Boolean.parseBoolean(e.getValue()));
                        else edit.putString(e.getKey(),e.getValue());
                    }
                    edit.apply();
                }
                runOnUiThread(() -> { if(isFinishing() || isDestroyed()) return;
                    Keys.applyLang(this); build();
                    Toast.makeText(this,Tr.t("Einstellungen übertragen","Settings transferred"),Toast.LENGTH_LONG).show();
                });
            } catch(Exception e) {
                runOnUiThread(() -> { if(!isFinishing() && !isDestroyed())
                    Toast.makeText(this,Tr.t("Datei konnte nicht übertragen werden","Could not transfer settings file"),Toast.LENGTH_LONG).show(); });
            }
        },"settings-transfer").start();
    }

    // ---------- Bausteine ----------
    private LinearLayout card() {
        LinearLayout c = col();
        c.setBackground(round(CARD, dp(18), LINE));
        c.setClipToOutline(true);
        return c;
    }

    private void addCard(View c) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        root.addView(c, lp);
    }

    private void heading(String s) {
        TextView t = text(s, 13, true, SUB);
        t.setPadding(dp(6), dp(6), 0, dp(8));
        root.addView(t);
    }

    /** Zeile: Symbol, Titel, Untertitel, rechts ein Zusatz; mit Aktion ist die ganze Zeile antippbar */
    private View item(int icon, String title, String sub, View end, View.OnClickListener act) { return item(icon, title, sub, end, act, ACC, TILE); }

    private View item(int icon, String title, String sub, View end, View.OnClickListener act, int color, int tile) {
        LinearLayout r = row();
        r.setPadding(dp(14), dp(11), dp(14), dp(11));
        r.setMinimumHeight(dp(60));
        r.addView(badge(icon, color, tile), new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout t = col();
        t.setPadding(dp(13), 0, dp(10), 0);
        t.addView(text(title, 16, true, TXT));
        if (sub != null) t.addView(text(sub, 13, false, SUB));
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (end != null) r.addView(end);
        if (act != null) {
            r.setBackground(touch(null, 0, dark ? 0x22FFFFFF : 0x14000000));
            r.setOnClickListener(act);
        }
        return r;
    }

    private ImageView badge(int icon, int color, int tile) {
        ImageView v = icon(icon, color);
        v.setPadding(dp(8), dp(8), dp(8), dp(8));
        v.setBackground(round(tile, dp(12), 0));
        return v;
    }

    private ImageView icon(int res, int color) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setImageTintList(ColorStateList.valueOf(color));
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return v;
    }

    private View chevron() { return chevron(0); }

    private View chevron(int turn) {
        ImageView v = icon(R.drawable.ui_chevron, SUB);
        v.setRotation(turn);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
        return v;
    }

    private View tick() {
        ImageView v = icon(R.drawable.ui_check, OK);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(22), dp(22)));
        return v;
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.leftMargin = dp(65);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout.LayoutParams inset() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(14), 0, dp(14), dp(14));
        return lp;
    }

    private LinearLayout.LayoutParams above() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        return lp;
    }

    /** Knopf als Kapsel: gefüllt in der Kadri-Farbe (Hauptaktion) oder ruhig auf getönter Fläche */
    private TextView pill(String label, boolean filled, View.OnClickListener l) {
        TextView b = text(label, 15, true, filled ? ACC_TXT : ACC);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        b.setBackground(touch(round(filled ? ACC : TILE, dp(23), 0), dp(23), filled ? 0x33FFFFFF : 0x225B3FD6));
        b.setOnClickListener(l);
        return b;
    }

    /** Fläche mit sichtbarer Rückmeldung beim Antippen */
    private Drawable touch(Drawable face, int radius, int color) {
        return new RippleDrawable(ColorStateList.valueOf(color), face, round(0xFFFFFFFF, radius, 0));
    }

    private GradientDrawable round(int color, int radius, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout col() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    private TextView text(String s, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setLineSpacing(0, 1.12f);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private float sp(int v) { return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, getResources().getDisplayMetrics()); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
