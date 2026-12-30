package com.andrea.rxhome;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The phone as the FireStick's remote, laid out for the thumb: everything sits at the bottom.
 * Holding any key holds it on the TV (down, repeats, up), like the real remote.
 */
public class RemoteActivity extends Activity {

    private static final long REPEAT_AFTER_MS = 450, REPEAT_EVERY_MS = 90;

    private final ExecutorService keys = Executors.newSingleThreadExecutor();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger queued = new AtomicInteger();
    private Runnable repeater;
    private volatile Tv tv; // replaced when a rescan finds the TV at a new IP
    private long scannedAt;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.window(this);
        tv = new Config(this).tv();

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        col.setPadding(p, p, p, Ui.dp(this, 20));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, 0, 0, Ui.dp(this, 8));
        TextView title = Ui.text(this, "Remote", 26, Ui.TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END); // the style switch and SOURCE come first
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView power = Ui.power(this);
        power.setOnClickListener(v -> {
            Ui.haptic(v);
            Ui.burst(v);
            keys.execute(() -> {
                try {
                    tv.togglePower(tv.state());
                } catch (IOException e) {
                    fail(e);
                }
            });
        });
        TextView source = small(tvButton("SOURCE", 178)); // the TV's inputs, whatever the switch says
        LinearLayout.LayoutParams srcLp = new LinearLayout.LayoutParams(-2, -2);
        srcLp.rightMargin = Ui.dp(this, 12);
        if (tv.showSwitch()) top.addView(styleSwitch(), srcLp);
        top.addView(source, srcLp);
        top.addView(power);
        col.addView(top);
        if (tv.canType()) col.addView(typingBar(), barLp());
        col.setFocusableInTouchMode(true); // the screen, not the bar, gets focus: no keyboard until the bar is tapped
        col.requestFocus();


        // The no-look part: a touchpad filling the screen (swipes, taps and shapes, see Gestures).
        TouchpadView pad = new TouchpadView(this, new Gestures.Out() {
            @Override public void press(int code) { send(() -> tv.key(code)); }
            @Override public void down(int code) { send(() -> tv.keyDown(code)); }
            @Override public void repeat(int code, int n) { if (queued.get() < 2) send(() -> tv.keyRepeat(code, n)); }
            @Override public void up(int code) { send(() -> tv.keyUp(code)); }
        });
        LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(-1, 0, 1);
        padLp.topMargin = Ui.dp(this, 4);
        padLp.bottomMargin = Ui.dp(this, 12);
        col.addView(pad, padLp);

        // Home, back and play/pause are gestures on the pad; the rest sit along the bottom edge
        // (BACK too, as a backup if a gesture is misread).
        TextView apps = small(Ui.button(this, "APPS", false));
        apps.setOnClickListener(v -> startActivity(new android.content.Intent(this, TvAppsActivity.class)));
        if (!tv.can("apps")) { // e.g. a Philips without a FireStick: greyed, not silently doing nothing
            apps.setEnabled(false);
            apps.setAlpha(0.4f);
        }
        if (tv.mode().equals("sky")) {
            col.addView(row(small(key("BACK", 4)), small(skyButton("CH +", Sky.CHANNEL_UP, Ui.TEXT)),
                small(skyButton("CH −", Sky.CHANNEL_DOWN, Ui.TEXT)), small(skyButton("i", Sky.INFO, Ui.TEXT)),
                small(skyButton("REC", Sky.RECORD, Ui.RED)), small(tvButton("MUTE", 164))));
            col.addView(row(small(skyButton("●", Sky.RED, 0xFFE53935)), small(skyButton("●", Sky.GREEN, 0xFF43A047)),
                small(skyButton("●", Sky.YELLOW, 0xFFFDD835)), small(skyButton("●", Sky.BLUE, 0xFF1E88E5)),
                small(key("◀◀", 89)), small(key("▶▶", 90))));
        } else {
            col.addView(row(small(key("BACK", 4)), small(key("MENU", 82)), small(key("◀◀", 89)), small(key("▶▶", 90)),
                small(tvButton("MUTE", 164)), apps));
        }

        setContentView(col);
    }

    /** A key for the TV itself (volume / mute: its own API when paired), whatever the switch says. */
    private TextView tvButton(String label, int key) {
        TextView b = Ui.button(this, label, false);
        b.setContentDescription(label);
        b.setOnClickListener(v -> {
            Ui.haptic(v);
            send(() -> tv.volumeKey(key));
        });
        return b;
    }

    /** A Sky-only key (channels, colours, record), by its Sky code. */
    private TextView skyButton(String label, int code, int color) {
        TextView b = Ui.button(this, label, false);
        b.setTextColor(color);
        String[] names = {"red", "green", "yellow", "blue"};
        b.setContentDescription(code >= Sky.RED && code <= Sky.BLUE ? names[code - Sky.RED] + " button" : label);
        b.setOnClickListener(v -> {
            Ui.haptic(v);
            send(() -> tv.skyKey(code));
        });
        return b;
    }

    /**
     * A TV with a FireStick and/or Sky box bound: a small segmented switch for which one the arrows, OK,
     * back, home and touchpad drive (and which buttons show). Volume and power always go to the TV, apps to the FireStick.
     */
    private View styleSwitch() {
        LinearLayout seg = new LinearLayout(this);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Ui.BUTTON);
        bg.setCornerRadius(Ui.dp(this, 18));
        seg.setBackground(bg);
        int pad = Ui.dp(this, 3);
        seg.setPadding(pad, pad, pad, pad);
        for (String m : tv.modes()) {
            boolean on = m.equals(tv.mode());
            String label = m.equals("tv") ? "TV" : m.equals("stick") ? "STICK" : "SKY";
            TextView b = Ui.text(this, label, 11, on ? Ui.TEXT : Ui.DIM, true);
            b.setGravity(Gravity.CENTER);
            b.setLetterSpacing(0.06f);
            b.setPadding(Ui.dp(this, 9), Ui.dp(this, 8), Ui.dp(this, 9), Ui.dp(this, 8));
            if (on) {
                android.graphics.drawable.GradientDrawable sel = new android.graphics.drawable.GradientDrawable();
                sel.setColor(Ui.RED);
                sel.setCornerRadius(Ui.dp(this, 15));
                b.setBackground(sel);
            }
            String who = m.equals("tv") ? "TV" : m.equals("stick") ? "FireStick" : "Sky box";
            b.setContentDescription("Remote controls the " + who + (on ? ", selected" : ""));
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(v -> {
                if (on) return;
                Ui.haptic(v);
                tv.setMode(m);
                new Config(this).setInput(m);
                recreate(); // redraw in the new style
            });
            seg.addView(b, new LinearLayout.LayoutParams(-2, -2));
        }
        return seg;
    }

    private TextView small(TextView b) {
        b.setTextSize(13);
        b.setMinHeight(Ui.dp(this, 56));
        return b;
    }

    // The phone's own volume buttons drive the TV's while the remote is open: found by feel.
    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            int k = keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ? 24 : 25;
            if (queued.get() < 2) send(() -> tv.volumeKey(k));
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Config cfg = new Config(this);
        if (cfg.away(cfg.active())) {
            TunnelWatch.keepOff(this, cfg, "using a TV on this Wi-Fi");
            keys.execute(() -> TunnelWatch.waitOff(this)); // the first keys wait for it
        }
        if (!tv.hasStick() || !tv.mode().equals("stick")) return; // also runs after switching to STICK (recreate)
        io.execute(() -> {
            if (cfg.away(cfg.active())) TunnelWatch.waitOff(this);
            if (tv.state() != State.OFF) return; // with a stick, state() is the stick's own
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("FireStick is off")
                    .setMessage("It's in standby. Wake it up? (The TV is left as it is.)")
                    .setPositiveButton("Wake it", (d, w) -> send(tv::wakeStick))
                    .setNegativeButton("Not now", null)
                    .show();
            });
        });
    }

    @Override
    protected void onPause() {
        TunnelWatch.release();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        keys.shutdownNow();
        io.shutdownNow();
        super.onDestroy();
    }

    /** Finger down: key down now, then repeats while held. */
    private void hold(int code) {
        main.removeCallbacks(repeater);
        send(() -> tv.keyDown(code));
        int[] n = {0};
        repeater = new Runnable() {
            @Override public void run() {
                int k = ++n[0];
                // Skip a beat rather than queue repeats behind a slow network.
                if (queued.get() < 2) send(() -> tv.keyRepeat(code, k));
                main.postDelayed(this, REPEAT_EVERY_MS);
            }
        };
        main.postDelayed(repeater, REPEAT_AFTER_MS);
    }

    private void release(int code) {
        main.removeCallbacks(repeater);
        send(() -> tv.keyUp(code));
    }

    private interface Key {
        void go() throws IOException;
    }

    private String sentText = "";
    private android.widget.EditText bar;
    private final Runnable flushTyping = this::flushTyping;

    /** Typed here, shown on the TV as you go: whatever field is selected there (a search, a login). */
    private View typingBar() {
        bar = new android.widget.EditText(this);
        bar.setHint("Type on the TV…");
        bar.setHintTextColor(Ui.DIM);
        bar.setTextColor(Ui.TEXT);
        bar.setTypeface(Ui.font(this, false));
        bar.setSingleLine(true);
        bar.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        bar.setContentDescription("Type on the TV");
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Ui.TILE);
        bg.setCornerRadius(Ui.dp(this, 10));
        bar.setBackground(bg);
        int p = Ui.dp(this, 14);
        bar.setPadding(p, Ui.dp(this, 10), p, Ui.dp(this, 10));
        bar.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                bar.removeCallbacks(flushTyping);
                bar.postDelayed(flushTyping, 300); // a burst at a time: each "type" takes ~1 s on the TV
            }
        });
        bar.setOnEditorActionListener((v, action, event) -> {
            bar.removeCallbacks(flushTyping);
            String whole = bar.getText().toString();
            if (tv.typesWhole()) {
                send(() -> tv.text(whole, true));
            } else {
                flushTyping();
                send(() -> tv.key(FireTv.ENTER));
            }
            sentText = ""; // a new search starts empty; the TV keeps what it got
            bar.setText("");
            bar.removeCallbacks(flushTyping);
            return true;
        });
        return bar;
    }

    private LinearLayout.LayoutParams barLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Ui.dp(this, 10);
        return lp;
    }

    /** Sends what changed since last time: deletes back to where it differs, then types the rest. */
    private void flushTyping() {
        String now = bar.getText().toString();
        if (tv.typesWhole()) {
            if (!now.equals(sentText)) send(() -> tv.text(now, false));
            sentText = now;
            return;
        }
        String[] c = Typing.change(sentText, now);
        sentText = now;
        int deletes = Integer.parseInt(c[0]);
        String typed = c[1];
        if (deletes > 0) send(() -> { for (int i = 0; i < deletes; i++) tv.key(FireTv.DEL); });
        if (!typed.isEmpty()) send(() -> tv.type(typed));
    }

    private void send(Key k) {
        queued.incrementAndGet();
        keys.execute(() -> {
            try {
                try {
                    k.go();
                } catch (IOException e) {
                    if (!SwitchBot.neverSent(e) || !offTunnel() && !moved()) throw e;
                    k.go(); // never reached the old IP, so not a double press
                }
            } catch (Philips.Unpaired e) {
                repair(k, e);
            } catch (IOException e) {
                fail(e);
            } finally {
                queued.decrementAndGet();
            }
        });
    }

    private final java.util.concurrent.atomic.AtomicBoolean pairing = new java.util.concurrent.atomic.AtomicBoolean();

    /** The Philips forgot rxhome: pair again right here (it shows a PIN), then send the key. */
    private void repair(Key k, IOException why) {
        if (!pairing.compareAndSet(false, true)) return; // one PIN dialog, however many keys pile up
        Config cfg = new Config(this);
        Tvs.Saved s = cfg.active();
        Philips.Pairing p;
        try {
            if (s == null || !s.brand.equals("philips")) throw why;
            p = Philips.pairRequest(s.ip);
        } catch (IOException e) {
            pairing.set(false);
            fail(e);
            return;
        }
        runOnUiThread(() -> {
            if (isFinishing()) {
                pairing.set(false);
                return;
            }
            android.widget.EditText pin = new android.widget.EditText(this);
            pin.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            pin.setHint("PIN");
            new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("The TV forgot rxhome: type the PIN it shows")
                .setView(pin)
                .setPositiveButton("Pair", (d, w) -> keys.execute(() -> {
                    try {
                        Philips.pairGrant(s.ip, p, pin.getText().toString());
                        java.util.List<Tvs.Saved> list = cfg.saved();
                        for (Tvs.Saved t : list) {
                            if (!t.uid.equals(s.uid)) continue;
                            t.auth = p.deviceId;
                            t.pass = p.authKey;
                            t.pin = p.certPin;
                        }
                        cfg.save(list);
                        tv = cfg.tv();
                        toast("Paired with the TV");
                        k.go();
                    } catch (IOException e) {
                        toast(e instanceof Philips.Unpaired ? "Wrong PIN: press the key again to retry" : "Pairing failed: " + e.getMessage());
                    } finally {
                        pairing.set(false);
                    }
                }))
                .setNegativeButton("Cancel", (d, w) -> pairing.set(false))
                .setOnCancelListener(d -> pairing.set(false))
                .show();
        });
    }

    private void toast(String m) {
        runOnUiThread(() -> {
            if (!isDestroyed()) Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
        });
    }

    /** The TV is on this Wi-Fi but rxhome's tunnel carries the keys away: drops it; true once it's down. */
    private boolean offTunnel() {
        Config cfg = new Config(this);
        Tvs.Saved a = cfg.active();
        String me = Discovery.wifiIp();
        if (a == null || me == null || !TunnelWatch.vpnActive(this)) return false;
        if (cfg.away(a)) return TunnelWatch.waitOff(this); // keepOff is at it
        if (!"1".equals(cfg.get(TunnelWatch.OURS))) return false;
        if (!Discovery.sameLan(me, a.ip) && !Discovery.sameLan(me, a.stickIp) && !Discovery.sameLan(me, a.skyIp)) return false;
        TunnelWatch.down(this, cfg, "the TV is on this Wi-Fi");
        return TunnelWatch.waitOff(this);
    }

    /** The TV can't be reached: maybe its IP changed (DHCP). Scans (at most every 30 s); true if it moved. */
    private boolean moved() {
        long now = android.os.SystemClock.elapsedRealtime();
        String me = Discovery.wifiIp();
        if (me == null || now - scannedAt < 30_000) return false;
        scannedAt = now;
        runOnUiThread(() -> Toast.makeText(this, "Can't reach the TV: looking for it on the Wi-Fi…", Toast.LENGTH_SHORT).show());
        Config cfg = new Config(this);
        String before = Tvs.format(cfg.saved());
        cfg.foundTvs(Discovery.findTvs(me, cfg.adbKey()));
        if (before.equals(Tvs.format(cfg.saved()))) return false;
        System.err.println("rxhome: remote: TV found at a new address, retrying");
        tv = cfg.tv();
        return true;
    }

    @SuppressLint("ClickableViewAccessibility") // touch drives hold; a plain click (e.g. TalkBack) still presses
    private TextView key(String label, int code) {
        TextView b = Ui.button(this, label, false);
        b.setTextSize(17);
        b.setMinHeight(Ui.dp(this, 60));
        b.setContentDescription(label);
        b.setOnClickListener(v -> send(() -> tv.key(code)));
        b.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    Ui.haptic(v);
                    hold(code);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    release(code);
                    return true;
                default:
                    return true;
            }
        });
        return b;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER);
        for (int i = 0; i < views.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i < views.length - 1) lp.rightMargin = Ui.dp(this, 8);
            r.addView(views[i], lp);
        }
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
        rp.bottomMargin = Ui.dp(this, 8);
        r.setLayoutParams(rp);
        return r;
    }

    private void fail(IOException e) {
        System.err.println("rxhome: remote key failed: " + e);
        // "...pair again in Settings" and the like say what to do; the rest (dropped connections) mean away.
        boolean ours = e instanceof Lg.Refused || e.getMessage() != null && e.getMessage().contains("in Settings");
        String why = ours ? e.getMessage() : MainActivity.adbError(e);
        runOnUiThread(() -> {
            if (!isDestroyed()) Toast.makeText(this, why, Toast.LENGTH_SHORT).show();
        });
    }
}
