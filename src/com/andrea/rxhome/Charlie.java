package com.andrea.rxhome;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** What Charlie (the assistant in rxManager, on this phone) can do here. Nobody else can call it: see call(). */
public class Charlie extends ContentProvider {

    private static final String MANAGER = "com.andrea.rxmanager",
        MANAGER_CERT = "0a352c22d6aab44b9682e547fef8e9f4d08829ad7a7c95a8eb1c716c67ab7a66"; // SHA-256 of the certificate it's signed with

    /** Answers with "text", errors too: most exceptions don't survive the way to another app. */
    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (android.os.Build.VERSION.SDK_INT < 28 || !MANAGER.equals(getCallingPackage())
                || !getContext().getPackageManager().hasSigningCertificate(MANAGER, bytes(MANAGER_CERT), PackageManager.CERT_INPUT_SHA256)) {
            throw new SecurityException("Only for rxManager");
        }
        String text;
        try {
            Config cfg = new Config(getContext());
            switch (method) {
                case "state": text = state(cfg); break;
                case "scene": text = scene(cfg, arg, !"off".equals(extras == null ? null : extras.getString("extra"))); break;
                case "do": text = steps(cfg, arg); break;
                case "films": text = films(cfg, arg); break;
                case "apps": text = apps(cfg, arg); break;
                default: text = "This version of rxhome can't do that";
            }
        } catch (Exception e) {
            text = "That didn't work: " + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        Bundle b = new Bundle();
        b.putString("text", text);
        return b;
    }

    private String state(Config cfg) throws Exception {
        JSONArray scenes = new JSONArray(), tvs = new JSONArray();
        for (Scenes.Scene s : Scenes.parse(cfg.get(Config.SCENES))) {
            scenes.put(Scenes.format(java.util.Collections.singletonList(s)).trim());
        }
        for (Tvs.Saved s : cfg.saved()) {
            Tv tv = cfg.tv(s);
            tvs.put(new JSONObject().put("name", s.name).put("power", tv.tvState(tv.state()).name().toLowerCase())
                .put("firestick", tv.hasStick()).put("volume", tv.can("volume")));
        }
        return new JSONObject().put("lights", new JSONArray(cfg.lights().keySet())).put("tvs", tvs).put("scenes", scenes)
            .put("scenes_on", new JSONArray(SceneTimer.active(cfg))).toString();
    }

    /** A saved scene, on or off as asked (a tap toggles it instead). */
    private String scene(Config cfg, String name, boolean on) throws Exception {
        List<Scenes.Scene> all = Scenes.parse(cfg.get(Config.SCENES));
        for (Scenes.Scene s : all) {
            if (!s.name.equalsIgnoreCase(name.trim())) continue;
            if (Scenes.cutsServer(s)) return s.name + " presses the server's power button, so only the user can run it, in rxhome";
            Set<String> active = new LinkedHashSet<>(SceneTimer.active(cfg));
            if (on) active.remove(s.name);
            else active.add(s.name);
            Scenes.Plan p = Scenes.plan(s, all, active, cfg.lights().keySet());
            if (!on && !p.turningOff) return s.name + " has nothing to switch off";
            int[] r = SceneTimer.perform(getContext(), cfg, p);
            getContext().sendBroadcast(new Intent(SceneTimer.CHANGED).setPackage(getContext().getPackageName()));
            return s.name + (p.turningOff ? " off" : " on") + done(r);
        }
        return "There is no scene called " + name;
    }

    private String steps(Config cfg, String steps) throws Exception {
        Scenes.Scene s = Scenes.parse("Charlie: " + steps.replace('\n', ';')).get(0);
        for (String[] step : s.steps) if (step[0].equals("server")) return "The server's power button is only for the user, in rxhome";
        return "Ran" + done(SceneTimer.perform(getContext(), cfg, new Scenes.Plan(s, null, false, SceneTimer.active(cfg))));
    }

    private static String done(int[] r) {
        return ": " + r[0] + " of " + r[1] + " steps done" + (r[0] == r[1] ? "" : ". The rest couldn't be reached (is the phone at home?) or don't exist");
    }

    private String films(Config cfg, String search) throws Exception {
        Jellyfin jf = cfg.jellyfin();
        if (jf == null) return "rxhome isn't signed in to RxFilms: the user can do that in rxhome's Settings";
        if (search != null && !search.trim().isEmpty()) return new JSONObject().put("found", list(jf.search(search.trim()))).toString();
        return new JSONObject().put("playing_now", jf.playing()).put("continue_watching", list(jf.resumeAll())).put("next_up", list(jf.nextUpAll())).toString();
    }

    private static JSONArray list(List<Jellyfin.Item> items) throws Exception {
        JSONArray a = new JSONArray();
        for (Jellyfin.Item i : items) a.put(new JSONObject().put("title", i.label()).put("item", i.id));
        return a;
    }

    private String apps(Config cfg, String tvName) throws Exception {
        List<Tvs.Saved> saved = cfg.saved();
        Tv tv = tvName != null && !tvName.trim().isEmpty() ? cfg.tvNamed(tvName.trim()) : saved.isEmpty() ? null : cfg.tv(saved.get(0));
        if (tv == null) return "There is no such TV";
        List<String> out = new ArrayList<>();
        for (String[] app : tv.apps()) out.add(app[0].equals(app[1]) ? app[0] : app[0] + " (" + app[1] + ")");
        return String.join("\n", out);
    }

    private static byte[] bytes(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // Only call() is used.
    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
