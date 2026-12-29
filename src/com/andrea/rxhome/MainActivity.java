package com.andrea.rxhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** The one screen: server, TV, lights, scenes. Paints last-known state at once, then checks each device. */
public class MainActivity extends Activity {

    static final String NOT_HERE = "Not available from here";

    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Config cfg;
    private int generation;

    private TextView serverStatus, serverStats, openJellyfin;
    private final Confirm serverConfirm = new Confirm();
    // This refresh's server and FireStick results: both unreachable = away → WireGuard (see Vpn).
    private State genServer, genStick;
    private Boolean genHome; // homeSeen, for this refresh
    private long vpnTriedAt, scannedAt;
    private boolean splashPending;
    private String vpnNote; // shown on the server card while WireGuard connects, or why it didn't
    private boolean probing; // probeTunnel running
    private boolean tunnelDead; // the tunnel couldn't reach home: the server is off (shown as OFF)
    private final Map<String, LightRow> rows = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.window(this);
        cfg = new Config(this);
        splashPending = state == null; // a fresh start, not a rotation or a return
        setContentView(build()); // once: coming back only redraws what changed (renderParts)
        Ui.cascade(homeCol, splashPending ? Splash.DRAW_MS : 0); // cards rise in as the splash ends
        if (checkSelfPermission(Vpn.PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Vpn.PERMISSION}, 1); // lets rxhome switch on the WireGuard tunnel
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back counts as wanting the tunnel again (TunnelWatch may have switched it off): the
        // once-a-minute limit is only for rxhome's own re-checks.
        vpnTriedAt = -Vpn.RETRY_MS;
        // Watches Wi-Fi changes and which app is in front while you use rxhome or Jellyfin.
        startForegroundService(new Intent(this, TunnelWatch.class));
        renderParts(); // Settings may have changed the lights or scenes
        registerReceiver(timers, new android.content.IntentFilter(SceneTimer.CHANGED));
        showActive(); // a timer may have run while rxhome was away
        showClocks(); // ...or been removed in Settings
        if (!cfg.get(POWER_MODE).isEmpty()) followPower();
        if (splashPending) {
            splashPending = false;
            // Over the whole window (content gets rebuilt while loading); skipped with animations off.
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                new SplashView(this).play((android.view.ViewGroup) getWindow().getDecorView());
            }
        }
        if (tvsAsked) refresh();
        else checkAll();
        tvsAsked = true;
        onScreen = this;
        maybeCheckUpdate();
        main.removeCallbacks(autoUpdate);
        main.postDelayed(autoUpdate, AUTO_MS);
    }

    @Override
    protected void onPause() {
        if (onScreen == this) onScreen = null;
        unregisterReceiver(timers);
        main.removeCallbacks(autoUpdate); // only while rxhome is on screen
        super.onPause();
    }

    static final long AUTO_MS = 5000;

    /** While on screen: the Music card every 5 s, everything every 15 s (the ↻ button still works too). */
    private final Runnable autoUpdate = new Runnable() {
        private int n;

        @Override public void run() {
            if (isDestroyed()) return;
            showActive(); // also catches a timer's run if its broadcast was missed
            showClocks();
            if (++n % 3 == 0) refresh();
            else loadMusic();
            main.postDelayed(this, AUTO_MS);
        }
    };

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private LinearLayout lightsSlot, scenesSlot, musicSlot, homeCol;
    private String shownLights, shownScenes, shownMusic;

    /** Redraws the lights card and the scenes only when their settings changed (keeps scroll, no flash). */
    private void renderParts() {
        String l = cfg.get(Config.LIGHTS), s = cfg.get(Config.SCENES);
        if (!l.equals(shownLights)) {
            shownLights = l;
            lightsSlot.removeAllViews();
            lightsSlot.addView(lightsTile());
        }
        String m = cfg.spotify() == null ? "" : "connected";
        if (!m.equals(shownMusic)) {
            shownMusic = m;
            musicSlot.removeAllViews();
            if (!m.isEmpty()) {
                musicSlot.addView(musicTile());
                loadMusic();
            }
        }
        if (!s.equals(shownScenes)) {
            shownScenes = s;
            scenesSlot.removeAllViews();
            scenesSlot.addView(scenes());
        }
    }

    private View build() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        col.setPadding(p, p, p, p);
        col.addView(header());
        col.addView(serverTile());
        tvBox = new LinearLayout(this);
        tvBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(tvBox);
        tvCards();
        musicSlot = new LinearLayout(this);
        musicSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(musicSlot);
        lightsSlot = new LinearLayout(this);
        lightsSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(lightsSlot);
        scenesSlot = new LinearLayout(this);
        scenesSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(scenesSlot);
        Ui.animateLayout(col);
        homeCol = col;
        shownLights = shownScenes = shownMusic = null;
        renderParts();
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(col);
        return s;
    }

    private View header() {
        LinearLayout h = new LinearLayout(this);
        h.setGravity(Gravity.CENTER_VERTICAL);
        SpannableString t = new SpannableString("rxhome");
        t.setSpan(new ForegroundColorSpan(Ui.RED), 2, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView title = Ui.text(this, t, 26, Ui.TEXT, true);
        h.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextClock clock = new TextClock(this);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("h:mm");
        clock.setTextColor(Ui.DIM);
        clock.setTypeface(Ui.font(this, false));
        clock.setTextSize(14);
        h.addView(clock);
        TextView refresh = Ui.text(this, "  ↻", 22, Ui.TEXT, false);
        refresh.setContentDescription("Refresh");
        refresh.setOnClickListener(v -> { Ui.haptic(v); checkAll(); });
        h.addView(refresh);
        TextView settings = Ui.text(this, "  ⚙", 22, Ui.TEXT, false);
        settings.setContentDescription("Settings");
        settings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        h.addView(settings);
        h.setPadding(0, 0, 0, Ui.dp(this, 16));
        return h;
    }

    // --- server ---

    private View serverTile() {
        LinearLayout tile = Ui.tile(this);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.addView(Ui.text(this, "rexserver", 18, Ui.TEXT, true));
        serverStatus = Ui.text(this, "", 13, Ui.DIM, false);
        serverRing = new StatusRing(this);
        text.addView(statusLine(serverRing, serverStatus));
        serverStats = Ui.text(this, "", 13, Ui.TEXT, false);
        serverStats.setFontFeatureSettings("tnum");
        text.addView(serverStats);
        showStats(null, false); // only fresh stats show: remembered ones flashed up and vanished when the server was off
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        TextView power = Ui.power(this);
        power.setOnClickListener(this::serverPower);
        row.addView(power);
        tile.addView(row);
        // Shown when the server answers and the Jellyfin app is on the phone.
        openJellyfin = Ui.button(this, "OPEN JELLYFIN", false);
        openJellyfin.setOnClickListener(v -> {
            Intent jf = getPackageManager().getLaunchIntentForPackage(Vpn.JELLYFIN);
            if (jf != null) startActivity(jf);
        });
        LinearLayout.LayoutParams jfLp = new LinearLayout.LayoutParams(-1, -2);
        jfLp.topMargin = Ui.dp(this, 12);
        tile.addView(openJellyfin, jfLp);
        paintServer(); // "Checking..." until the first real check (a remembered state could be stale)
        return tile;
    }

    private State shownServer = State.UNREACHABLE;
    private boolean serverFresh;
    private boolean homeSeen; // home devices answer, or Cloudflare lets us through: a silent server is off, not unknown
    private boolean onHomeWifi; // home's devices answer without the tunnel (Cloudflare lets other houses through too)
    private boolean statsSeen; // fresh stats this refresh (not the remembered ones): with Jellyfin silent = starting

    private void showServer(State s, boolean fresh) {
        shownServer = s;
        if (fresh) serverFresh = true; // the button only shows on a real check, not the remembered state
        paintServer();
    }

    private StatusRing serverRing;

    /** A status ring, then its text. */
    private LinearLayout statusLine(StatusRing ring, TextView status) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = Ui.dp(this, 8);
        line.addView(ring, lp);
        line.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        return line;
    }

    static final String POWER_MODE = "power_mode", POWER_AT = "power_at";

    /** While a power-on / shutdown is followed: repaint every second (countdown), check the server every 3 s. */
    private final Runnable powerTick = new Runnable() {
        private int n;

        @Override public void run() {
            if (cfg.get(POWER_MODE).isEmpty() || isDestroyed()) return;
            paintServer();
            if (n++ % 3 == 0) checkServerNow();
            main.postDelayed(this, 1000);
        }
    };

    private void followPower() {
        main.removeCallbacks(powerTick);
        main.post(powerTick);
    }

    /** Just the server (Jellyfin + stats), not a full refresh. */
    private void checkServerNow() {
        String server = cfg.get(Config.SERVER), pub = cfg.get(Config.SERVER_PUBLIC);
        int sid = statusChecks.next(), mid = statsChecks.next();
        io.execute(() -> {
            State st = Server.status(server, pub);
            String stats = stats(server, pub);
            ui(() -> {
                if (statsChecks.current(mid)) showStats(stats, true);
                if (statusChecks.current(sid)) showServer(st, true);
            });
        });
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void paintServer() {
        if (openJellyfin == null) return; // the card is still being built (remembered stats come first)
        State s = shownServer;
        if (s == State.ON) {
            vpnNote = null;
            tunnelDead = false;
        }
        openJellyfin.setVisibility(s == State.ON && serverFresh && getPackageManager().getLaunchIntentForPackage(Vpn.JELLYFIN) != null
            ? View.VISIBLE : View.GONE);
        String mode = cfg.get(POWER_MODE);
        if (!mode.isEmpty()) {
            long elapsed = System.currentTimeMillis() - parseLong(cfg.get(POWER_AT));
            String now = serverFresh ? Server.label(s, statsSeen, homeSeen || tunnelDead) : "";
            if (mode.equals("on") && now.equals("online")) {
                cfg.put(Config.BOOTS, Boot.record(cfg.get(Config.BOOTS), elapsed)); // learn this boot's time
                cfg.put(POWER_MODE, "");
            } else if (mode.equals("off") && (now.equals("off") || now.equals("unknown"))) {
                cfg.put(POWER_MODE, "");
            } else if (Boot.expired(elapsed)) {
                cfg.put(POWER_MODE, "");
            } else {
                serverStatus.setText(mode.equals("on") ? Boot.label(elapsed, Boot.estimate(cfg.get(Config.BOOTS))) : "Shutting down…");
                serverStatus.setTextColor(Ui.TEXT);
                serverStatus.setAlpha(1f);
                serverRing.set(StatusRing.BUSY);
                return;
            }
        }
        if (!serverFresh) {
            serverStatus.setText("Checking…");
            serverStatus.setTextColor(Ui.DIM);
            serverStatus.setAlpha(1f);
            serverRing.set(StatusRing.BUSY);
            return;
        }
        String label = Server.label(s, statsSeen, homeSeen || tunnelDead);
        serverStatus.setText(label.equals("online") ? "ONLINE" : label.equals("starting") ? "STARTING…"
            : label.equals("off") ? "OFF" : vpnNote != null ? vpnNote : "Status unknown: off, or not on home Wi-Fi / WireGuard");
        serverStatus.setTextColor(label.equals("online") ? Ui.GREEN : label.equals("off") ? Ui.RED
            : label.equals("starting") ? Ui.TEXT : Ui.DIM);
        serverRing.set(label.equals("online") ? StatusRing.ON : label.equals("off") ? StatusRing.OFF
            : label.equals("starting") || vpnNote != null && vpnNote.startsWith("Away") ? StatusRing.BUSY : StatusRing.UNKNOWN);
        Ui.reachable(serverStatus, !label.equals("unknown"));
    }

    /** CPU · temp · RAM · uptime line; hidden when node_exporter can't be reached. */
    /** Checks overlap (refresh + every 3 s while booting): only the newest answer counts. */
    private final Steady statusChecks = new Steady(), statsChecks = new Steady();

    private void showStats(String stats, boolean fresh) {
        if (fresh) stats = statsChecks.stats(stats); // one missed reading keeps the line; two hide it
        Ui.setText(serverStats, stats == null ? "" : stats);
        serverStats.setVisibility(stats == null ? View.GONE : View.VISIBLE);
        statsSeen = fresh && stats != null;
        paintServer();
    }

    // shortcut: node_exporter assumed on the Jellyfin LAN host at :9100; make it a setting if it ever moves.
    /** LAN exporter first; away from home, the same metrics through nginx on the public address (/node-metrics). */
    static String stats(String server, String pub) {
        String s = Metrics.fetch(metricsUrl(server));
        if (s != null || pub == null || pub.isEmpty()) return s;
        return Metrics.fetch(pub.replaceAll("/+$", "") + "/node-metrics");
    }

    static String metricsUrl(String jellyfinLan) {
        try {
            return "http://" + new java.net.URL(jellyfinLan).getHost() + ":9100/metrics";
        } catch (java.net.MalformedURLException e) {
            return "";
        }
    }

    private void serverPower(View v) {
        Ui.haptic(v);
        Ui.burst(v);
        SwitchBot sb = cfg.switchBot();
        String bot = cfg.get(Config.SB_BOT);
        if (sb == null || bot.isEmpty()) {
            toast("Add your SwitchBot token, secret and Bot in Settings");
            return;
        }
        // It's a hard press on the power button: ask for a second tap.
        long now = android.os.SystemClock.uptimeMillis();
        boolean wasArmed = serverConfirm.armed(now);
        if (!serverConfirm.tap(now)) {
            if (wasArmed) return; // a jittery double-tap: ignored
            serverStatus.setText("Tap the power button again to press the server's button");
            Ui.reachable(serverStatus, true);
            main.postDelayed(() -> {
                if (!serverConfirm.armed(android.os.SystemClock.uptimeMillis())) {
                    paintServer();
                }
            }, Confirm.MAX_MS + 50);
            return;
        }
        serverStatus.setText("Pressing…");
        boolean wasOnline = serverFresh && shownServer == State.ON;
        io.execute(() -> {
            try {
                try {
                    sb.command(bot, "press");
                } catch (IOException e) {
                    // Away with the server off, the tunnel ends on it and swallows the call to SwitchBot's
                    // cloud: drop the tunnel (whoever started it) and try once more over plain internet.
                    if (!SwitchBot.neverSent(e) || !vpnActive()) throw e;
                    System.err.println("rxhome-vpn: SwitchBot unreachable through the tunnel (" + e + "): switching " + Vpn.TUNNEL + " off");
                    ui(() -> serverStatus.setText("Can't reach SwitchBot through WireGuard: switching it off and retrying…"));
                    sendBroadcast(new Intent(Vpn.ACTION_DOWN).setPackage(Vpn.PACKAGE).putExtra("tunnel", Vpn.TUNNEL));
                    cfg.put(TunnelWatch.OURS, "");
                    for (int i = 0; i < 10 && vpnActive(); i++) android.os.SystemClock.sleep(500);
                    sb.command(bot, "press");
                }
                cfg.put(POWER_MODE, wasOnline ? "off" : "on");
                cfg.put(POWER_AT, Long.toString(System.currentTimeMillis()));
                vpnTriedAt = android.os.SystemClock.elapsedRealtime(); // tunnel again in a minute, once it's booted
                ui(() -> {
                    toast("Pressed the server's power button");
                    followPower();
                });
            } catch (IOException e) {
                ui(() -> toast("SwitchBot: " + e.getMessage()));
            }
            ui(this::refresh);
        });
    }

    // --- TV ---

    // One card per saved TV, in the order set in Settings → TVs → Rename / reorder.
    private LinearLayout tvBox;
    private final java.util.List<TvCard> cards = new java.util.ArrayList<>();
    private String cardsShown;

    /** (Re)builds the TV cards when the saved TVs, their names or their order changed. */
    private void tvCards() {
        java.util.List<Tvs.Saved> list = cfg.saved();
        StringBuilder k = new StringBuilder();
        for (Tvs.Saved t : list) k.append(t.uid).append('|').append(t.name).append(';');
        if (k.toString().equals(cardsShown)) return;
        cardsShown = k.toString();
        tvBox.removeAllViews();
        cards.clear();
        if (list.isEmpty()) {
            TvCard c = new TvCard(null);
            Ui.setText(c.status, "No TV yet: tap here to add one");
            c.status.setTextColor(Ui.DIM);
            c.ring.set(StatusRing.UNKNOWN);
            c.status.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
            tvBox.addView(c.tile);
            return;
        }
        // One TV in view; swipe for the next (order from Settings). The one shown last time comes back.
        Pager pager = new Pager(this);
        LinearLayout dots = new LinearLayout(this);
        dots.setGravity(Gravity.CENTER);
        int shown = 0;
        for (int i = 0; i < list.size(); i++) {
            TvCard c = new TvCard(list.get(i));
            cards.add(c);
            c.tile.setLayoutParams(new android.widget.FrameLayout.LayoutParams(-1, -2));
            pager.add(c.tile);
            if (list.get(i).uid.equals(cfg.get(TV_SHOWN))) shown = i;
            View dot = new View(this);
            int d = Ui.dp(this, 6);
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(d, d);
            dl.setMargins(d / 2, 0, d / 2, 0);
            dots.addView(dot, dl);
        }
        pager.onPage = page -> {
            cfg.put(TV_SHOWN, list.get(page).uid);
            paintDots(dots, page);
        };
        pager.show(shown);
        paintDots(dots, shown);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, -2);
        pl.leftMargin = pl.rightMargin = -pager.gap(); // cards line up with the others; a gap shows while swiping
        tvBox.addView(pager, pl);
        if (list.size() > 1) {
            LinearLayout.LayoutParams dotsLp = new LinearLayout.LayoutParams(-1, -2);
            dotsLp.topMargin = Ui.dp(this, 8);
            tvBox.addView(dots, dotsLp);
        }
        tvBox.addView(new View(this), new LinearLayout.LayoutParams(1, Ui.dp(this, 12))); // the cards' usual gap below
    }

    static final String TV_SHOWN = "tv_shown"; // the TV card in view on the home screen

    /** The pager's dots: the TV in view red, the others dim. */
    private void paintDots(LinearLayout dots, int page) {
        for (int i = 0; i < dots.getChildCount(); i++) {
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            g.setColor(i == page ? Ui.RED : 0xFF3A3A44);
            dots.getChildAt(i).setBackground(g);
        }
        dots.setContentDescription("TV " + (page + 1) + " of " + dots.getChildCount());
    }

    private final class TvCard {
        final Tvs.Saved saved;
        final LinearLayout tile;
        final TextView status;
        final StatusRing ring;
        State last = State.UNREACHABLE;
        boolean here; // silent, but something is at its address on this Wi-Fi: it's in standby

        TvCard(Tvs.Saved saved) {
            this.saved = saved;
            here = saved != null && cfg.away(saved); // seen on this Wi-Fi last time: trusted until checkHere
            tile = Ui.tile(MainActivity.this);
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout text = new LinearLayout(MainActivity.this);
            text.setOrientation(LinearLayout.VERTICAL);
            text.addView(Ui.text(MainActivity.this, saved == null ? "Tv" : saved.name, 18, Ui.TEXT, true));
            status = Ui.text(MainActivity.this, "Checking…", 13, Ui.DIM, false); // a remembered state could be stale
            ring = new StatusRing(MainActivity.this);
            ring.set(StatusRing.BUSY);
            text.addView(statusLine(ring, status));
            row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
            tile.addView(row);
            if (saved == null) return;
            tile.setOnClickListener(v -> startActivity(new Intent(MainActivity.this, TvInfoActivity.class)
                .putExtra(TvInfoActivity.UID, saved.uid))); // the card itself (not its buttons): this TV's settings
            TextView power = Ui.power(MainActivity.this);
            power.setContentDescription("Power " + saved.name);
            power.setOnClickListener(this::power);
            row.addView(power);

            LinearLayout buttons = new LinearLayout(MainActivity.this);
            buttons.setPadding(0, Ui.dp(MainActivity.this, 12), 0, 0);
            TextView remote = Ui.button(MainActivity.this, "REMOTE", false);
            remote.setOnClickListener(v -> open(RemoteActivity.class));
            TextView apps = Ui.button(MainActivity.this, "APPS", false);
            apps.setOnClickListener(v -> open(TvAppsActivity.class));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = Ui.dp(MainActivity.this, 8);
            buttons.addView(remote, lp);
            buttons.addView(apps, new LinearLayout.LayoutParams(0, -2, 1));
            tile.addView(buttons);
            if (!tv().can("apps")) { // e.g. a Sky box alone, or a TV that can't list apps: greyed, not a dead button
                apps.setEnabled(false);
                apps.setAlpha(0.4f);
            }
        }

        Tv tv() {
            return cfg.tv(saved);
        }

        /** We're not where this TV is: never available then, even if the tunnel could reach it. */
        boolean notHere() {
            return saved != null && !cfg.away(saved) && (elsewhere || vpnActive() || !sameWifi(saved));
        }

        /** Remote and Apps work on the TV in use: this one, from now on. */
        void open(Class<?> screen) {
            if (notHere()) {
                toast(NOT_HERE);
                return;
            }
            cfg.setActive(saved.uid);
            startActivity(new Intent(MainActivity.this, screen));
        }

        /** A TV alone goes silent when off (LG, Philips): off if it's on this Wi-Fi, or we're at home. */
        boolean silentMeansOff() {
            Tv tv = tv();
            return last == State.UNREACHABLE && (here || onHomeWifi) && !notHere() && tv.hasScreen() && !tv.hasStick();
        }

        void show(State s) {
            if (notHere()) s = State.UNREACHABLE; // it may have answered through the tunnel
            last = s;
            if (silentMeansOff()) s = State.OFF;
            Tv tv = tv(); // a TV's state is its own; on its own, a FireStick's or Sky box's
            String who = tv.hasScreen() ? "" : tv.hasStick() ? " · FireStick" : " · Sky";
            Ui.setText(status, s == State.ON ? "On" + who
                : s == State.OFF ? (tv.hasScreen() ? "Off" : "Standby" + who) : NOT_HERE);
            status.setTextColor(s == State.ON ? Ui.GREEN : s == State.OFF ? Ui.RED : Ui.DIM);
            ring.set(s == State.ON ? StatusRing.ON : s == State.OFF ? StatusRing.OFF : StatusRing.UNKNOWN);
            Ui.reachable(tile, s != State.UNREACHABLE);
        }

        void power(View v) {
            Ui.haptic(v);
            if (notHere()) {
                toast(NOT_HERE);
                return;
            }
            Ui.burst(v);
            byHand(sc -> Scenes.usesTv(sc, saved.name, !cards.isEmpty() && cards.get(0) == this));
            status.setText("…");
            Tv tv = tv();
            boolean away = here || cfg.away(saved);
            if (away) {
                holdTunnel(11_000); // until the last re-check below
                if (vpnActive()) TunnelWatch.down(MainActivity.this, cfg, "using a TV on this Wi-Fi");
            }
            io.execute(() -> {
                if (away) TunnelWatch.waitOff(MainActivity.this);
                try {
                    tv.togglePower(tv.state());
                } catch (IOException e) {
                    ui(() -> toast(adbError(e)));
                }
                State s = tv.tvState(tv.state());
                ui(() -> {
                    show(s);
                    main.postDelayed(MainActivity.this::refresh, 4000); // the TV takes a few seconds to switch
                    main.postDelayed(MainActivity.this::refresh, 10000);
                });
            });
        }
    }

    static String adbError(IOException e) {
        return e instanceof Adb.AdbAuthException ? "The TV's prompt wasn't accepted. Tap ↻ to show it again" : NOT_HERE;
    }

    // --- lights ---

    private final class LightRow {
        final LinearLayout view;
        final SeekBar bar;
        final Switch toggle;
        final View dot; // the light's colour; tap to change it (colour lights only)
        JSONObject info;
        final Tapo tapo;
        final String name;
        final TextView label;
        boolean updating;
        String problem;

        LightRow(String name, Tapo tapo) {
            this.name = name;
            this.tapo = tapo;
            view = new LinearLayout(MainActivity.this);
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(0, Ui.dp(MainActivity.this, 6), 0, Ui.dp(MainActivity.this, 6));
            label = Ui.text(MainActivity.this, name, 15, Ui.TEXT, false);
            view.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            bar = new SeekBar(MainActivity.this);
            bar.setMax(100);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.RED));
            bar.setThumbTintList(android.content.res.ColorStateList.valueOf(Ui.RED));
            bar.setContentDescription(name + " brightness");
            dot = new View(MainActivity.this);
            dot.setVisibility(View.GONE);
            dot.setContentDescription(name + " colour");
            dot.setOnClickListener(v -> { Ui.haptic(v); pickColor(); });
            int d = Ui.dp(MainActivity.this, 28);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(d, d);
            dotLp.rightMargin = Ui.dp(MainActivity.this, 6);
            view.addView(dot, dotLp);
            view.addView(bar, new LinearLayout.LayoutParams(Ui.dp(MainActivity.this, 120), -2));
            toggle = new Switch(MainActivity.this);
            toggle.setThumbTintList(android.content.res.ColorStateList.valueOf(Ui.TEXT));
            toggle.setTrackTintList(new android.content.res.ColorStateList(
                new int[][] {{android.R.attr.state_checked}, {}}, new int[] {Ui.RED, Ui.BUTTON}));
            toggle.setContentDescription(name);
            view.addView(toggle);

            String last = cfg.prefs.getString("light_" + name, "");
            if (last.contains(",")) show(last.startsWith("1"), Integer.parseInt(last.split(",")[1]), true);
            else Ui.reachable(view, false);

            toggle.setOnCheckedChangeListener((b, on) -> {
                if (!updating) send(on, null);
            });
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int v, boolean user) {}
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {
                    if (!updating) send(true, Math.max(1, s.getProgress()));
                }
            });
        }

        void show(boolean on, int brightness, boolean reachable) {
            updating = true;
            toggle.setChecked(on);
            if (!bar.isPressed()) bar.setProgress(brightness, true);
            updating = false;
            Ui.reachable(view, reachable);
            cfg.prefs.edit().putString("light_" + name, (on ? "1," : "0,") + brightness).apply();
        }

        void send(boolean on, Integer brightness) {
            Ui.haptic(view);
            byHand(sc -> Scenes.usesLight(sc, name));
            io.execute(() -> {
                try {
                    tapo.set(on, brightness, null);
                    load();
                } catch (IOException e) {
                    ui(() -> { Ui.reachable(view, false); toast(name + ": " + e.getMessage()); });
                }
            });
        }

        /** The colour a light shows now: white mode (colour_temp > 0) as warm/cool white, else its hue. */
        int currentColor(JSONObject i) {
            int k = i.optInt("color_temp", 0);
            if (k > 0) return k < 4000 ? 0xFFFFC98A : 0xFFEAF2FF;
            return android.graphics.Color.HSVToColor(new float[] {i.optInt("hue"), i.optInt("saturation") / 100f, 1f});
        }

        /** A colour wheel (drag: the light follows) and warm/cool white. */
        void pickColor() {
            LinearLayout box = new LinearLayout(MainActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            int p = Ui.dp(MainActivity.this, 16);
            box.setPadding(p, p / 2, p, 0);

            ColorWheelView wheel = new ColorWheelView(MainActivity.this);
            if (info != null && info.optInt("color_temp", 0) == 0) wheel.setColor(info.optInt("hue"), info.optInt("saturation", 100));
            java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();
            long[] lastSent = {0};
            wheel.listener = (h, sat, done) -> {
                long now = android.os.SystemClock.uptimeMillis();
                if (done) {
                    send(() -> tapo.color(h, sat)); // the final colour always goes, then the row refreshes
                } else if (now - lastSent[0] > 250 && busy.compareAndSet(false, true)) {
                    // While dragging: one change at a time, so slow lights don't queue up behind the finger.
                    lastSent[0] = now;
                    io.execute(() -> {
                        try {
                            tapo.color(h, sat);
                        } catch (IOException e) {
                            // The final colour on release still goes.
                        } finally {
                            busy.set(false);
                        }
                    });
                }
            };
            box.addView(wheel);

            boolean temp = info != null && info.has("color_temp_range");
            LinearLayout whitesRow = new LinearLayout(MainActivity.this);
            TextView warm = Ui.button(MainActivity.this, "WARM WHITE", false);
            warm.setOnClickListener(v -> send(() -> { if (temp) tapo.set(true, null, 2700); else tapo.color(30, 35); }));
            TextView cool = Ui.button(MainActivity.this, "COOL WHITE", false);
            cool.setOnClickListener(v -> send(() -> { if (temp) tapo.set(true, null, 6500); else tapo.color(210, 8); }));
            LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, -2, 1);
            wl.rightMargin = Ui.dp(MainActivity.this, 8);
            whitesRow.addView(warm, wl);
            whitesRow.addView(cool, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
            rowLp.topMargin = Ui.dp(MainActivity.this, 12);
            box.addView(whitesRow, rowLp);

            new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(name)
                .setView(box)
                .setNegativeButton("Done", null)
                .show();
        }

        private GradientDrawable circle(int color) {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(color);
            g.setStroke(Ui.dp(MainActivity.this, 2), Ui.BUTTON);
            return g;
        }

        private void send(TapoCall call) {
            byHand(sc -> Scenes.usesLight(sc, name));
            io.execute(() -> {
                try {
                    call.run();
                    load();
                } catch (IOException e) {
                    ui(() -> toast(name + ": " + e.getMessage()));
                }
            });
        }

        /** Background: read the light's state. */
        /** Not a light of the house we're at: greyed and off-limits until we're back. */
        void here(boolean yes) {
            Ui.setText(label, yes ? name : name + " · " + NOT_HERE);
            toggle.setEnabled(yes);
            bar.setEnabled(yes);
            dot.setEnabled(yes);
            if (!yes) Ui.reachable(view, false);
        }

        void load() {
            boolean here = !cfg.lightNotHere(name);
            ui(() -> here(here));
            if (!here) {
                problem = NOT_HERE;
                return;
            }
            try {
                JSONObject i = tapo.info();
                info = i;
                boolean on = i.optBoolean("device_on");
                int b = i.optInt("brightness", on ? 100 : 0);
                ui(() -> {
                    show(on, b, true);
                    if (!on) byHand(sc -> Scenes.leavesOn(sc, name)); // switched off elsewhere: not the scene any more
                    bar.setEnabled(i.has("brightness"));
                    if (Tapo.hasColor(i)) {
                        dot.setBackground(circle(currentColor(i)));
                        dot.setVisibility(View.VISIBLE);
                    }
                });
            } catch (IOException e) {
                problem = e.getMessage();
                ui(() -> Ui.reachable(view, false));
            }
        }
    }

    private interface TapoCall {
        void run() throws IOException;
    }

    private View lightsTile() {
        LinearLayout tile = Ui.tile(this);
        tile.addView(Ui.text(this, "Lights", 18, Ui.TEXT, true));
        rows.clear();
        Map<String, Tapo> lights = cfg.lights();
        if (lights.isEmpty()) {
            tile.addView(Ui.text(this, "Looking for Tapo lights on this Wi-Fi…", 13, Ui.DIM, false));
        }
        for (Map.Entry<String, Tapo> e : lights.entrySet()) {
            LightRow r = new LightRow(e.getKey(), e.getValue());
            rows.put(e.getKey(), r);
            r.view.setOnClickListener(v -> toast(r.problem != null ? r.problem : NOT_HERE));
            tile.addView(r.view);
        }
        return tile;
    }

    // --- music (Spotify) ---

    private TextView nowPlaying, speakersButton;
    private List<Spotify.Device> lastDevices = new ArrayList<>();

    /** What's playing, the controls, and (top right) where it plays: tap it to move the music. */
    private View musicTile() {
        LinearLayout tile = Ui.tile(this);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(this, "Music", 18, Ui.TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        speakersButton = Ui.button(this, "🔊 Speakers", false);
        speakersButton.setTextSize(13);
        speakersButton.setSingleLine(true);
        speakersButton.setMaxWidth(Ui.dp(this, 200));
        speakersButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        speakersButton.setContentDescription("Speakers: choose where the music plays");
        speakersButton.setOnClickListener(v -> showSpeakers());
        head.addView(speakersButton);
        tile.addView(head);
        nowPlaying = Ui.text(this, "Checking Spotify…", 13, Ui.DIM, false);
        nowPlaying.setPadding(0, Ui.dp(this, 6), 0, 0);
        tile.addView(nowPlaying);

        // ⏮ ⏯ ⏭, then the playing speaker's volume; shown once something is playing.
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setVisibility(View.GONE);
        LinearLayout row = new LinearLayout(this);
        TextView prev = Ui.button(this, "⏮", false), next = Ui.button(this, "⏭", false);
        playPause = Ui.button(this, "▶", true);
        prev.setContentDescription("Previous");
        next.setContentDescription("Next");
        prev.setOnClickListener(v -> control(v, Spotify::previous));
        next.setOnClickListener(v -> control(v, Spotify::next));
        playPause.setOnClickListener(v -> control(v, playingNow ? Spotify::pause : Spotify::play));
        TextView[] keys = {prev, playPause, next};
        for (int k = 0; k < keys.length; k++) {
            LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(0, -2, 1);
            if (k > 0) kl.leftMargin = Ui.dp(this, 8);
            row.addView(keys[k], kl);
        }
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2);
        rl.topMargin = Ui.dp(this, 12);
        controls.addView(row, rl);
        volume = new android.widget.SeekBar(this);
        volume.setMax(100);
        volume.setContentDescription("Volume");
        volume.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.RED));
        volume.setThumbTintList(android.content.res.ColorStateList.valueOf(Ui.RED));
        volume.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar b, int v, boolean user) {}
            @Override public void onStartTrackingTouch(android.widget.SeekBar b) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar b) {
                int level = b.getProgress();
                control(b, sp -> sp.volume(level));
            }
        });
        LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(-1, Ui.dp(this, 40));
        vl.topMargin = Ui.dp(this, 8);
        controls.addView(volume, vl);
        tile.addView(controls);
        return tile;
    }

    private LinearLayout controls;
    private TextView playPause;
    private android.widget.SeekBar volume;
    private boolean playingNow;

    private interface MusicCall {
        void run(Spotify sp) throws IOException;
    }

    /** A playback control, then the card checks again (Spotify takes a moment to change). */
    private void control(View v, MusicCall call) {
        Spotify sp = cfg.spotify();
        if (sp == null) return;
        byHand(Scenes::usesMusic);
        Ui.haptic(v);
        io.execute(() -> {
            try {
                call.run(sp);
            } catch (IOException e) {
                ui(() -> toast(e.getMessage()));
            }
            ui(() -> main.postDelayed(this::loadMusic, 700));
        });
    }

    /** Your own name for a speaker, shown here and in scenes; Spotify keeps its own. */
    private void renameSpeaker(String spotifyName) {
        String names = cfg.get(Config.SPEAKER_NAMES);
        android.widget.EditText e = new android.widget.EditText(this);
        e.setText(Spotify.label(names, spotifyName));
        e.setHint(spotifyName);
        e.setSelectAllOnFocus(true);
        e.setSingleLine(true);
        e.setContentDescription("Name for " + spotifyName);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        box.addView(e);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Rename " + spotifyName)
            .setMessage("Empty = Spotify's name. Scenes keep working.")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                cfg.put(Config.SPEAKER_NAMES, Spotify.rename(cfg.get(Config.SPEAKER_NAMES), spotifyName, e.getText().toString()));
                loadMusic();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void loadMusic() {
        Spotify sp = cfg.spotify();
        if (sp == null || nowPlaying == null) return;
        io.execute(() -> {
            try {
                Spotify.Playing p = sp.playing();
                ui(() -> paintPlaying(p));
            } catch (IOException e) {
                ui(() -> Ui.setText(nowPlaying, e.getMessage()));
            }
        });
        io.execute(() -> {
            try {
                List<Spotify.Device> ds = sp.devices();
                ui(() -> paintSpeakers(ds));
            } catch (IOException e) {
                System.err.println("rxhome: Spotify speakers: " + e); // the card's text says it, from playing()
            }
        });
    }

    private void paintPlaying(Spotify.Playing p) {
        String names = cfg.get(Config.SPEAKER_NAMES);
        Ui.setText(nowPlaying, p == null ? "Nothing playing · tap a speaker to start"
            : (p.playing ? "▶ " : "Paused · ") + p.title + (p.by.isEmpty() ? "" : " — " + p.by)
                + (p.device.isEmpty() ? "" : " · on " + Spotify.label(names, p.device)));
        controls.setVisibility(p == null ? View.GONE : View.VISIBLE);
        playingNow = p != null && p.playing;
        playPause.setText(playingNow ? "❚❚" : "▶");
        playPause.setContentDescription(playingNow ? "Pause" : "Play");
        volume.setVisibility(p != null && p.volume >= 0 ? View.VISIBLE : View.GONE);
        if (p != null && p.volume >= 0 && !volume.isPressed()) volume.setProgress(p.volume);
    }

    private void paintSpeakers(List<Spotify.Device> ds) {
        String names = cfg.get(Config.SPEAKER_NAMES);
        lastDevices = ds;
        Spotify.Device active = null;
        StringBuilder seen = new StringBuilder();
        for (Spotify.Device d : ds) {
            seen.append(d.name).append('\n');
            if (d.active) active = d;
        }
        if (!ds.isEmpty()) cfg.put(Config.SPOTIFY_SPEAKERS, seen.toString().trim()); // for the scene editor
        speakersButton.setText("🔊 " + (active == null ? "Speakers" : Spotify.label(names, active.name)));
        Ui.style(speakersButton, active != null);
    }

    /** A place the music can go: a Spotify speaker, or this phone (its speaker or what's connected to it). */
    private static final class Target {
        final String key, label; // key: the name renames are kept under
        final Spotify.Device device; // null = this phone
        final boolean active;

        Target(String key, String label, Spotify.Device device, boolean active) {
            this.key = key;
            this.label = label;
            this.device = device;
            this.active = active;
        }
    }

    private String phoneName() {
        String n = android.provider.Settings.Global.getString(getContentResolver(), "device_name");
        return n == null || n.trim().isEmpty() ? android.os.Build.MODEL : n.trim();
    }

    /** Bluetooth / wired speakers and headphones connected to the phone, by name. */
    private List<String> phoneOutputs() {
        List<String> out = new ArrayList<>();
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            boolean wired = t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET;
            boolean bt = t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                || t == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER;
            if (!wired && !bt) continue;
            CharSequence pn = d.getProductName();
            String name = pn == null || pn.toString().trim().isEmpty() || wired && pn.toString().equals(android.os.Build.MODEL)
                ? (wired ? "Headphones" : "Bluetooth audio") : pn.toString().trim();
            if (!out.contains(name)) out.add(name);
        }
        return out;
    }

    /** The speakers: tap = the music goes there, hold = rename. */
    private void showSpeakers() {
        Ui.haptic(speakersButton);
        String names = cfg.get(Config.SPEAKER_NAMES), me = phoneName();
        Spotify.Device phone = Spotify.phone(lastDevices, me);
        List<Target> targets = new ArrayList<>();
        for (Spotify.Device d : lastDevices) {
            if (d != phone) targets.add(new Target(d.name, Spotify.label(names, d.name), d, d.active));
        }
        boolean phoneActive = phone != null && phone.active;
        List<String> outs = phoneOutputs();
        // With something connected, Android plays the phone's music there, not on its own speaker.
        targets.add(new Target(me, Spotify.label(names, me) + (outs.isEmpty() ? " (this phone)" : " (phone speaker)"),
            null, phoneActive && outs.isEmpty()));
        for (String o : outs) targets.add(new Target(o, Spotify.label(names, o) + " · on the phone", null, phoneActive));
        String[] labels = new String[targets.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = (targets.get(i).active ? "● " : "   ") + targets.get(i).label;
        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Play on")
            .setItems(labels, (d, w) -> moveMusic(targets.get(w)))
            .setNegativeButton("Close", null)
            .create();
        dialog.setOnShowListener(d -> dialog.getListView().setOnItemLongClickListener((parent, view, pos, id) -> {
            dialog.dismiss();
            renameSpeaker(targets.get(pos).key);
            return true;
        }));
        dialog.show();
        if (lastDevices.isEmpty()) toast("Speakers show up here once Spotify has played on them");
    }

    private void moveMusic(Target t) {
        Spotify sp = cfg.spotify();
        if (sp == null) return;
        byHand(Scenes::usesMusic);
        speakersButton.setText("🔊 Moving…");
        String me = phoneName();
        io.execute(() -> {
            try {
                Spotify.Device d = t.device;
                if (d == null) {
                    d = Spotify.phone(sp.devices(), me);
                    if (d == null) {
                        // Spotify on the phone is closed, so Spotify doesn't list it: open it, wait for it.
                        Intent open = getPackageManager().getLaunchIntentForPackage("com.spotify.music");
                        if (open == null) throw new IOException("Install Spotify on the phone first");
                        ui(() -> startActivity(open));
                        for (int i = 0; i < 10 && d == null; i++) {
                            Thread.sleep(1000);
                            d = Spotify.phone(sp.devices(), me);
                        }
                        if (d == null) throw new IOException("Spotify on the phone didn't show up: try again");
                    }
                }
                sp.transfer(d.id);
            } catch (IOException e) {
                ui(() -> toast(e.getMessage()));
            } catch (InterruptedException e) {
                return;
            }
            ui(() -> main.postDelayed(this::loadMusic, 1500)); // Spotify takes a moment to switch
        });
    }

    // --- scenes ---

    private final Map<String, TextView> sceneButtons = new java.util.HashMap<>();
    private final Map<String, android.widget.ImageView> sceneClocks = new java.util.HashMap<>();

    /** The yellow clock on each scheduled scene, and when it runs for TalkBack. */
    private void showClocks() {
        Map<String, Long> due = SceneTimer.all(cfg);
        for (Map.Entry<String, android.widget.ImageView> e : sceneClocks.entrySet()) {
            Long at = due.get(e.getKey());
            e.getValue().setVisibility(at == null ? View.GONE : View.VISIBLE);
            TextView b = sceneButtons.get(e.getKey());
            if (b != null) b.setContentDescription(at == null ? null : e.getKey() + ", scheduled " + when(at));
        }
    }

    /** A timer started or finished its scene while rxhome is open. */
    private final android.content.BroadcastReceiver timers = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent i) {
            showActive(); // its run may have switched scenes on or off
            showClocks();
        }
    };

    private java.util.Set<String> activeScenes() {
        return SceneTimer.active(cfg);
    }

    /** The active scene, or null. */
    private Scenes.Scene activeScene() {
        java.util.Set<String> act = activeScenes();
        if (act.isEmpty()) return null;
        try {
            for (Scenes.Scene sc : Scenes.parse(cfg.get(Config.SCENES))) if (act.contains(sc.name)) return sc;
        } catch (ParseException e) {
            // Unreadable scenes: none.
        }
        return null;
    }

    /** Something the active scene controls changed by hand: it's no longer what's on (nothing else is done). */
    private void byHand(java.util.function.Predicate<Scenes.Scene> uses) {
        Scenes.Scene a = activeScene();
        if (a != null && uses.test(a)) saveActive(new java.util.LinkedHashSet<>());
    }

    private void saveActive(java.util.Set<String> s) {
        cfg.put(Config.SCENES_ACTIVE, String.join("\n", s));
        showActive();
    }

    /** Lights the active scenes' buttons from what's saved (a timer may have changed it), saving nothing. */
    private void showActive() {
        java.util.Set<String> s = activeScenes();
        for (Map.Entry<String, TextView> e : sceneButtons.entrySet()) Ui.style(e.getValue(), s.contains(e.getKey()));
    }

    private View scenes() {
        sceneButtons.clear();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        List<Scenes.Scene> list;
        try {
            list = Scenes.parse(cfg.get(Config.SCENES));
        } catch (ParseException e) {
            col.addView(Ui.text(this, "Scenes: " + e.getMessage() + " (fix it in Settings)", 13, Ui.RED, false));
            return col;
        }
        LinearLayout row = null;
        for (int i = 0; i < list.size(); i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
                rp.bottomMargin = Ui.dp(this, 8);
                col.addView(row, rp);
            }
            Scenes.Scene scene = list.get(i);
            boolean toggle = !Scenes.undo(scene).steps.isEmpty();
            TextView b = Ui.button(this, scene.name, toggle && activeScenes().contains(scene.name));
            sceneButtons.put(scene.name, b);
            b.setMinHeight(Ui.dp(this, 64));
            b.setOnClickListener(v -> runScene(b, scene));
            b.setOnLongClickListener(v -> {
                Ui.haptic(v);
                askTimer(scene.name);
                return true;
            });
            // A small yellow clock in the top right corner while the scene has a timer.
            android.widget.FrameLayout cell = new android.widget.FrameLayout(this);
            cell.addView(b, new android.widget.FrameLayout.LayoutParams(-1, -2));
            android.widget.ImageView clock = new android.widget.ImageView(this);
            clock.setImageResource(R.drawable.ic_clock);
            clock.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); // said by the button instead
            int cs = Ui.dp(this, 14), cm = Ui.dp(this, 7);
            android.widget.FrameLayout.LayoutParams clp = new android.widget.FrameLayout.LayoutParams(cs, cs, android.view.Gravity.TOP | android.view.Gravity.END);
            clp.setMargins(0, cm, cm, 0);
            cell.addView(clock, clp);
            sceneClocks.put(scene.name, clock);
            // Own height (min 64 dp), not the row's: an odd last row holds only this and an empty
            // filler, and "as tall as the row" collapsed it to the filler's height.
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i % 2 == 0) lp.rightMargin = Ui.dp(this, 8);
            row.addView(cell, lp);
        }
        // Keep an odd last scene half-width, like the others.
        if (list.size() % 2 == 1) row.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1));
        showClocks();
        return col;
    }

    /**
     * "Choose when run": a card with what the app can open (for RxFilms, every Continue watching and Next up
     * item); waits for a pick on the scene's thread. Null = cancelled or no answer in 2 minutes.
     */
    private String askWhat(String pkg) {
        List<String> labels = new ArrayList<>(), values = new ArrayList<>();
        Jellyfin jf = cfg.jellyfin();
        for (Map.Entry<String, String> c : Scenes.contents(pkg).entrySet()) {
            if (c.getKey().equals("ask")) continue;
            if ((c.getKey().equals("resume") || c.getKey().equals("nextup")) && jf != null) {
                try {
                    String prefix = c.getKey().equals("resume") ? "Continue: " : "Next up: ";
                    for (Jellyfin.Item it : c.getKey().equals("resume") ? jf.resumeAll() : jf.nextUpAll()) {
                        labels.add(prefix + it.label());
                        values.add("item:" + it.id);
                    }
                } catch (IOException e) {
                    // Jellyfin not answering: those items just aren't offered.
                }
                continue;
            }
            if (c.getKey().equals("resume") || c.getKey().equals("nextup")) continue; // not signed in
            labels.add(c.getValue());
            values.add(c.getKey());
        }
        java.util.concurrent.CountDownLatch answered = new java.util.concurrent.CountDownLatch(1);
        String[] pick = {null};
        ui(() -> new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Open " + Scenes.apps().getOrDefault(pkg, pkg) + " on the TV")
            .setItems(labels.toArray(new String[0]), (d, w) -> pick[0] = values.get(w))
            .setOnDismissListener(d -> answered.countDown())
            .show());
        try {
            answered.await(2, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            return null;
        }
        return pick[0];
    }

    /** Long press on a scene: the time on Android's clock dial (and a day, if you want); the alarm runs it with rxhome closed too. */
    private void askTimer(String scene) {
        long due = SceneTimer.due(cfg, scene);
        java.util.Calendar c = java.util.Calendar.getInstance();
        if (due > 0) c.setTimeInMillis(due);
        askTimer(scene, null, c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
    }

    /** day: {year, month (0-based), day of month} picked, or null = the next time it's that hour. */
    private void askTimer(String scene, int[] day, int hour, int minute) {
        long due = SceneTimer.due(cfg, scene);
        android.app.TimePickerDialog d = new android.app.TimePickerDialog(this, (v, h, m) -> {
            long at = Scenes.timerAt(java.util.Calendar.getInstance(), day, h, m);
            if (at <= System.currentTimeMillis()) {
                toast("That time has passed");
                askTimer(scene, day, h, m);
                return;
            }
            SceneTimer.schedule(this, scene, at);
            showClocks();
            toast(scene + " runs " + when(at));
        }, hour, minute, android.text.format.DateFormat.is24HourFormat(this));
        d.setTitle(day == null ? "Run " + scene + " at" : "Run " + scene + " on " + dayLabel(day));
        d.setButton(android.content.DialogInterface.BUTTON_NEUTRAL, day == null ? "Pick day" : "Change day", (x, w) -> {
            java.util.Calendar c = java.util.Calendar.getInstance();
            if (day != null) c.set(day[0], day[1], day[2]);
            android.app.DatePickerDialog dp = new android.app.DatePickerDialog(this,
                (v, y, mo, dd) -> askTimer(scene, new int[] {y, mo, dd}, hour, minute),
                c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH), c.get(java.util.Calendar.DAY_OF_MONTH));
            dp.getDatePicker().setMinDate(System.currentTimeMillis() - 1000);
            dp.show();
        });
        if (due > 0) {
            d.setButton(android.content.DialogInterface.BUTTON_NEGATIVE, "Remove timer (" + when(due) + ")", (x, w) -> {
                SceneTimer.cancel(this, scene);
                showClocks();
                toast(scene + ": timer removed");
            });
        }
        d.show();
    }

    private static String dayLabel(int[] day) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(day[0], day[1], day[2]);
        return android.text.format.DateFormat.format("EEE d MMM", c).toString();
    }

    private String when(long at) {
        return SceneTimer.when(this, at);
    }

    private void runScene(TextView b, Scenes.Scene scene) {
        if (!b.isEnabled()) return;
        Ui.haptic(b);
        b.setEnabled(false);
        java.util.List<Scenes.Scene> all;
        try {
            all = Scenes.parse(cfg.get(Config.SCENES));
        } catch (ParseException e) {
            all = java.util.Collections.singletonList(scene); // unreadable scenes: nothing to swap from
        }
        Scenes.Plan plan = Scenes.plan(scene, all, activeScenes(), cfg.lights().keySet());
        boolean turningOff = plan.turningOff;
        Scenes.Scene todo = plan.todo;
        b.setText(turningOff ? "Turning off…" : plan.before != null ? "Switching…" : "Running…");
        android.animation.ValueAnimator shimmer = Ui.shimmer(b);
        SceneRunner runner = SceneTimer.runner(cfg, plan, this::askWhat, () -> ui(() -> startActivity(new Intent(this, RemoteActivity.class))));
        io.execute(() -> {
            if (SceneTimer.clearTunnel(this, cfg, todo)) ui(() -> holdTunnel(Vpn.RETRY_MS));
            int[] r = runner.run(todo);
            ui(() -> {
                shimmer.cancel();
                Ui.pop(b);
                saveActive(plan.activeAfter);
                b.setText(r[0] == r[1] ? (turningOff ? "Off" : "Done") : r[0] + "/" + r[1] + " done");
                main.postDelayed(() -> { b.setText(scene.name); b.setEnabled(true); }, 3000);
                refresh();
                main.postDelayed(this::loadMusic, 1500); // Spotify takes a moment to switch speakers
                main.postDelayed(this::refresh, 4000); // and the TV a few seconds to turn on or off
            });
        });
    }

    // --- refresh ---

    private boolean elsewhere; // at another house, on the Wi-Fi of a saved TV: home's TVs and lights aren't here
    private int hereChecks; // TVs being looked for on this Wi-Fi (checkHere)
    private boolean tvsAsked; // since this screen opened
    private final java.util.Set<String> tvsLogged = new java.util.HashSet<>(); // then only changes are logged

    /**
     * Everything asked anew. Away from home the TVs of this Wi-Fi answer only with the tunnel off and the server
     * only with it on: so off first, and once the TVs have answered refresh() brings it up for the server.
     */
    private void checkAll() {
        if (!vpnActive() || !cfg.anyAway()) {
            refresh();
            return;
        }
        TunnelWatch.down(this, cfg, "checking the TVs on this Wi-Fi");
        io.execute(() -> {
            TunnelWatch.waitOff(this);
            ui(() -> {
                holdTunnel(0);
                refresh();
            });
        });
    }

    /** The tunnel may come up again in ms from now, not before. */
    private void holdTunnel(long ms) {
        vpnTriedAt = android.os.SystemClock.elapsedRealtime() - Vpn.RETRY_MS + ms;
    }

    private void refresh() {
        int gen = ++generation;
        genServer = genStick = null;
        genHome = null;
        String server = cfg.get(Config.SERVER), pub = cfg.get(Config.SERVER_PUBLIC);
        java.util.List<String> home = cfg.homeAndServer();
        boolean vpn = vpnActive();
        io.execute(() -> {
            boolean lan = Discovery.anyAnswers(home, 1500), h = lan || cfg.atHome(java.util.Collections.emptyList(), vpn);
            ui(() -> {
                if (gen != generation) return;
                genHome = h;
                homeSeen = h;
                boolean was = onHomeWifi;
                onHomeWifi = lan && !vpn && !vpnActive(); // the tunnel may have come up while asking
                boolean left = was && !onHomeWifi; // cards may still say "Off" from home
                paintServer();
                for (TvCard c : cards) if (c.silentMeansOff() || left && c.last == State.UNREACHABLE) c.show(c.last);
                afterChecks();
            });
        });
        int sid = statusChecks.next(), mid = statsChecks.next();
        io.execute(() -> {
            State s = Server.status(server, pub);
            ui(() -> {
                if (gen != generation || !statusChecks.current(sid)) return; // a newer check already answered
                showServer(s, true);
                genServer = s;
                afterChecks();
            });
        });
        io.execute(() -> {
            String stats = stats(server, pub);
            ui(() -> { if (gen == generation && statsChecks.current(mid)) showStats(stats, true); });
        });
        elsewhere = cfg.anyAway();
        tvCards();
        if (cards.isEmpty()) genStick = State.UNREACHABLE; // nothing to ask: home is told by the rest
        int[] pending = {cards.size()};
        State[] best = {State.UNREACHABLE};
        for (TvCard c : cards) {
            Tv tv = c.tv();
            boolean away = cfg.away(c.saved);
            if (c.notHere() && (vpn || !sameWifi(c.saved))) { // same addresses, no tunnel: it may be here too, asked below
                c.show(State.UNREACHABLE);
                if (--pending[0] == 0) genStick = best[0];
                continue;
            }
            if (away && vpn) { // can't be asked through the tunnel: stays as it was before it
                if (c.last != State.UNREACHABLE) best[0] = c.last;
                if (--pending[0] == 0) genStick = best[0];
                continue;
            }
            if (c.notHere()) c.show(State.UNREACHABLE); // most likely: said now, corrected if it answers
            tv.onKeyPrompt(() -> ui(() -> {
                Ui.reachable(c.tile, true);
                c.status.setText("On the TV: tick \"Always allow\", then Allow");
                c.status.setTextColor(Ui.RED);
            }));
            io.execute(() -> {
                State stick;
                State shown;
                String why = null;
                try {
                    stick = tv.checkedState();
                    shown = tv.tvState(stick);
                } catch (IOException e) {
                    // A key prompt means the stick answered: we're home.
                    stick = e instanceof Adb.AdbAuthException ? State.ON : State.UNREACHABLE;
                    shown = State.UNREACHABLE;
                    why = e instanceof Adb.AdbAuthException ? adbError(e) : null; // else show() says it
                }
                State st = stick, sh = shown;
                String w = why;
                ui(() -> {
                    if (gen != generation) return;
                    boolean kept = away && vpnActive(); // the tunnel came up while asking
                    if (sh != c.last || !tvsLogged.contains(c.saved.uid)) {
                        tvsLogged.add(c.saved.uid);
                        System.err.println("rxhome: TV " + c.saved.name + (away ? " (on this Wi-Fi)" : "") + ": " + sh + (kept ? ", ignored: tunnel up" : ""));
                    }
                    if (!kept) c.show(sh);
                    checkHere(c, gen, sh != State.UNREACHABLE);
                    if (w != null) c.status.setText(w);
                    if (st != State.UNREACHABLE) best[0] = st; // home if any TV answers
                    if (--pending[0] == 0) {
                        genStick = best[0];
                        afterChecks();
                    }
                });
            });
        }
        for (LightRow r : rows.values()) io.execute(r::load);
        io.execute(this::findLights);
        loadMusic();
    }

    private static boolean sameWifi(Tvs.Saved t) {
        return Tvs.sameWifi(t, Discovery.wifiIp());
    }

    /**
     * Is this TV on this Wi-Fi (a silent one: in standby, or not here at all?), and is that another house's?
     * Through a tunnel it can't be told: stays as it was.
     */
    private void checkHere(TvCard c, int gen, boolean answered) {
        boolean first = !c.here; // the tunnel would end the check: it waits (a TV already known here needn't be waited for)
        if (first) hereChecks++;
        String me = Discovery.wifiIp(), ip = c.saved.ip;
        boolean same = me != null && Discovery.sameLan(me, ip);
        io.execute(() -> {
            boolean p = same && !vpnActive() && (answered || Discovery.present(ip, 8001));
            ui(() -> {
                if (gen != generation || same && vpnActive() || p == c.here) return;
                System.err.println("rxhome: TV " + c.saved.name + (p ? ": on this Wi-Fi" : ": not on this Wi-Fi"));
                c.here = p;
                if (c.last == State.UNREACHABLE) c.show(c.last);
            });
            boolean changed = same && !vpnActive() && cfg.markAway(c.saved, p);
            ui(() -> {
                if (first) hereChecks--;
                if (changed) {
                    System.err.println("rxhome: TV " + c.saved.name + (cfg.away(c.saved) ? " is at another house" : " is no longer at another house"));
                    refresh(); // what counts as home has changed
                } else if (first && hereChecks == 0) {
                    afterChecks(); // the tunnel may have waited for this
                }
            });
        });
    }

    /**
     * Both home checks are in. Something silent while on Wi-Fi: maybe it moved, so scan for it (at most
     * once a minute) and refresh if found. Nothing new: maybe we're away, so WireGuard (maybeVpn).
     */
    private void afterChecks() {
        if (genServer == null || genStick == null || genHome == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        boolean missing = genServer == State.UNREACHABLE || genStick == State.UNREACHABLE;
        boolean tvHere = genStick != State.UNREACHABLE && cfg.anyAway(); // another house, its TV found: nothing to look for
        if (missing && !tvHere && now - scannedAt > 60_000) {
            scannedAt = now;
            State server = genServer, stick = genStick;
            io.execute(() -> {
                String me = Discovery.wifiIp();
                if (me != null && (cfg.found(Discovery.find(me, cfg.adbKey())) | movedTv(me))) {
                    ui(this::refresh);
                } else {
                    ui(() -> maybeVpn(server, stick));
                }
            });
            return;
        }
        maybeVpn(genServer, genStick);
    }

    /** Scans for saved TVs; true if the active one moved or another saved one is the one here. */
    private boolean movedTv(String me) {
        String before = Tvs.format(cfg.saved()) + cfg.get(Config.TV_ACTIVE);
        java.util.List<Discovery.TvFound> found = Discovery.findTvs(me, cfg.adbKey());
        StringBuilder seen = new StringBuilder();
        for (Discovery.TvFound f : found) seen.append(' ').append(f.brand).append('@').append(f.ip).append(f.id == null ? "(untrusted)" : "");
        System.err.println("rxhome: TV scan found" + seen + "; saved here: " + cfg.foundTvs(found).size());
        return !before.equals(Tvs.format(cfg.saved()) + cfg.get(Config.TV_ACTIVE));
    }

    /** Away from home (server and FireStick both silent): switch on the "rxfilms" WireGuard tunnel. */
    private void maybeVpn(State server, State stick) {
        long now = android.os.SystemClock.elapsedRealtime();
        boolean home = Boolean.TRUE.equals(genHome), on = server == State.ON, vpn = vpnActive();
        if (home || on) return;
        if (vpn) { // up already (TunnelWatch, an earlier try) yet home silent: is it a dead one?
            if (!probing) probeTunnel(0, 0);
            return;
        }
        if (hereChecks > 0 || !Vpn.shouldStart(home, on, now, vpnTriedAt)) return;
        vpnTriedAt = now;
        if (checkSelfPermission(Vpn.PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Vpn.PERMISSION}, 1);
            return;
        }
        // Needs "Allow remote control apps" on in WireGuard's settings, or it's silently ignored.
        System.err.println("rxhome-vpn: asking WireGuard to bring up " + Vpn.TUNNEL);
        sendBroadcast(new Intent(Vpn.ACTION_UP).setPackage(Vpn.PACKAGE).putExtra("tunnel", Vpn.TUNNEL));
        // rxhome's tunnel: TunnelWatch may switch it off again (home Wi-Fi, or rxhome and Jellyfin left).
        cfg.put(TunnelWatch.OURS, "1");
        tunnelDead = false;
        vpnNote = "Away from home: connecting WireGuard (" + Vpn.TUNNEL + ")…";
        showServer(State.UNREACHABLE, false);
        if (!probing) probeTunnel(0, 0);
        main.postDelayed(() -> {
            if (isDestroyed() || vpnActive() || Vpn.keepOff) return;
            System.err.println("rxhome-vpn: no VPN 6 s after asking");
            vpnNote = "WireGuard didn't start: set its battery use to Unrestricted (Settings → Apps → WireGuard → Battery) and turn on \"Allow remote control apps\" in WireGuard";
            showServer(State.UNREACHABLE, false);
        }, 6000);
    }

    /**
     * Every second, while the tunnel comes up: the server or a home device answering = it works (full
     * refresh). Up for Vpn.HANDSHAKE_MS with all silent = dead: the server, WireGuard's end, is off.
     * upAt: when the VPN was first seen up (0 = not yet), so a slow WireGuard start doesn't count.
     */
    private void probeTunnel(int tries, long upAt) {
        probing = tries < 20 && !isDestroyed(); // WireGuard that hasn't come up in 20 s: the 6 s note says why
        if (!probing) return;
        long now = android.os.SystemClock.elapsedRealtime();
        long up = vpnActive() ? (upAt == 0 ? now : upAt) : 0;
        java.util.List<String> home = cfg.homeAndServer();
        io.execute(() -> {
            boolean h = Discovery.anyAnswers(home, 900);
            ui(() -> {
                if (h) {
                    probing = false;
                    refresh();
                } else if (Vpn.dead(up, now)) {
                    probing = false;
                    tunnelDead();
                } else {
                    main.postDelayed(() -> probeTunnel(tries + 1, up), 1000);
                }
            });
        });
    }

    /** The tunnel can't connect: the server is off. Drop it (so the SwitchBot cloud gets through) and say OFF. */
    private void tunnelDead() {
        System.err.println("rxhome-vpn: tunnel up but home silent: the server (WireGuard's end) is off");
        if ("1".equals(cfg.get(TunnelWatch.OURS))) {
            sendBroadcast(new Intent(Vpn.ACTION_DOWN).setPackage(Vpn.PACKAGE).putExtra("tunnel", Vpn.TUNNEL));
            cfg.put(TunnelWatch.OURS, "");
        }
        long now = android.os.SystemClock.elapsedRealtime();
        vpnTriedAt = now + Vpn.DEAD_RETRY_MS - Vpn.RETRY_MS; // next try in 5 min (or on power press / reopening)
        tunnelDead = true;
        vpnNote = null;
        showServer(State.UNREACHABLE, false);
    }

    /** True if Android has a VPN up (any app's). */
    private boolean vpnActive() {
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        for (android.net.Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return true;
        }
        return false;
    }

    /** Background: finds Tapo lights on the Wi-Fi, names them, and redraws if the list changed. */
    private void findLights() {
        try {
            Map<String, String> found = new LinkedHashMap<>();
            for (TapoDiscovery.Found f : TapoDiscovery.discover(1500)) {
                String name = f.fallbackName();
                try {
                    String n = new Tapo(f.ip, cfg.get(Config.TAPO_EMAIL), cfg.get(Config.TAPO_PASSWORD)).info().optString("name");
                    if (!n.trim().isEmpty()) name = n.trim();
                } catch (IOException e) {
                    // Can't log in yet (e.g. Third-Party Compatibility off): keep the placeholder name.
                }
                found.put(f.ip, name);
            }
            String before = cfg.get(Config.LIGHTS);
            String after = TapoDiscovery.merge(before, found);
            if (after.equals(before)) return;
            cfg.put(Config.LIGHTS, after);
            ui(() -> {
                renderParts();
                for (LightRow r : rows.values()) io.execute(r::load);
            });
        } catch (IOException e) {
            // Not on Wi-Fi: nothing to find.
        }
    }

    private void ui(Runnable r) {
        runOnUiThread(() -> {
            if (!isDestroyed()) r.run();
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    // --- Updates (see Updater), as in rxVision ---

    private static final long UPDATE_CHECK_MS = 60 * 60_000, UPDATE_LATER_MS = 12 * 60 * 60_000;
    private static MainActivity onScreen;
    private long lastUpdateCheck;
    private AlertDialog updating; // the progress while an update downloads and installs

    /** At most hourly, when the app shows: asks if GitHub has a newer version (not again for a while after "Later"). */
    private void maybeCheckUpdate() {
        if (updating != null && !Updater.busy) hideUpdating(); // back from the system's install screen without installing
        long now = android.os.SystemClock.elapsedRealtime();
        if (Updater.busy || (lastUpdateCheck != 0 && now - lastUpdateCheck < UPDATE_CHECK_MS)) return;
        lastUpdateCheck = now;
        io.execute(() -> {
            try {
                Updater.Release r = Updater.newer(this);
                if (r == null) return;
                if (r.code == cfg.prefs.getInt("updateLater", 0)
                    && System.currentTimeMillis() - cfg.prefs.getLong("updateLaterAt", 0) < UPDATE_LATER_MS) return;
                runOnUiThread(() -> { if (onScreen == this && !Updater.busy) askUpdate(r); });
            } catch (IOException e) {
                android.util.Log.w("rxhome", "update check", e);
            }
        });
    }

    private void askUpdate(Updater.Release r) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Update available")
            .setMessage("A new version of rxhome (" + r.code + ") is ready. Update now?")
            .setPositiveButton("Update", (x, w) -> startUpdate(r))
            .setNegativeButton("Later", (x, w) -> cfg.prefs.edit().putInt("updateLater", r.code)
                .putLong("updateLaterAt", System.currentTimeMillis()).apply())
            .show();
    }

    private void startUpdate(Updater.Release r) {
        Updater.busy = true;
        updating = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Updating rxhome").setMessage("Downloading…").setCancelable(false).show();
        io.execute(() -> {
            try {
                Updater.install(this, r, pct -> runOnUiThread(() -> {
                    if (updating != null) updating.setMessage(pct < 100 ? "Downloading… " + pct + "%" : "Installing…");
                }));
            } catch (IOException | RuntimeException e) {
                Updater.busy = false;
                runOnUiThread(() -> {
                    hideUpdating();
                    Toast.makeText(this, "Update failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    /** Updater: the install didn't happen (its message is already toasted). */
    static void updateEnded() {
        MainActivity a = onScreen;
        if (a != null) a.hideUpdating();
    }

    private void hideUpdating() {
        if (updating == null) return;
        updating.dismiss();
        updating = null;
    }
}
