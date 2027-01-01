package com.andrea.rxhome;

import java.text.ParseException;
import java.util.Arrays;
import java.util.List;

public class ScenesTest {
    static String undo(String scene) throws Exception {
        StringBuilder s = new StringBuilder();
        for (String[] step : Scenes.undo(Scenes.parse(scene).get(0)).steps) {
            if (s.length() > 0) s.append("; ");
            s.append(Scenes.formatStep(step));
        }
        return s.toString();
    }

    static String swap(String from, String to, java.util.List<String> lights) throws Exception {
        StringBuilder s = new StringBuilder();
        for (String[] step : Scenes.swap(Scenes.parse(from).get(0), Scenes.parse(to).get(0), lights).steps) {
            if (s.length() > 0) s.append("; ");
            s.append(Scenes.formatStep(step));
        }
        return s.toString();
    }

    public static void main(String[] a) throws Exception {
        // A RxFilms title by its id (Charlie): only ids, only in RxFilms.
        Scenes.Scene title = Scenes.parse("X: tv app org.rxfilms.tv item:0f3a9b6c1d2e4f5a8b7c6d5e4f3a2b1c").get(0);
        assert Scenes.describe(title.steps.get(0)).equals("RxFilms: a title on the TV");
        for (String bad : new String[] {"tv app org.rxfilms.tv item:1", "tv app com.spotify.tv.android item:0f3a9b6c1d2e4f5a8b7c6d5e4f3a2b1c"}) {
            boolean refused = false;
            try { Scenes.parse("X: " + bad); } catch (ParseException e) { refused = true; }
            assert refused : bad;
        }
        assert Scenes.cutsServer(Scenes.parse("X: server press").get(0)) && Scenes.cutsServer(Scenes.parse("X: server off").get(0));
        assert !Scenes.cutsServer(Scenes.parse("X: server on; tv on").get(0));

        // plan: a tap and a timer do the same: start, toggle off, or swap from the active one.
        List<Scenes.Scene> two = Scenes.parse("A: light all on 50\nB: light all on 80\nOff: light all off");
        java.util.Set<String> none = java.util.Collections.emptySet(), aOn = java.util.Collections.singleton("A");
        java.util.List<String> lights = java.util.Collections.singletonList("Lamp");
        Scenes.Plan p = Scenes.plan(two.get(0), two, none, lights);
        assert !p.turningOff && p.before == null && p.todo == two.get(0) && p.activeAfter.equals(aOn);
        p = Scenes.plan(two.get(0), two, aOn, lights);
        assert p.turningOff && p.activeAfter.isEmpty();
        p = Scenes.plan(two.get(1), two, aOn, lights);
        assert !p.turningOff && p.before == two.get(0) && p.activeAfter.equals(java.util.Collections.singleton("B"));
        p = Scenes.plan(two.get(2), two, aOn, lights); // a plain button: clears the active one
        assert !p.turningOff && p.before == null && p.activeAfter.isEmpty();

        // Timer times: no day = next time it's that hour; a picked day = that day (passed = in the past, refused).
        java.util.Calendar now = java.util.Calendar.getInstance();
        now.set(2026, 10, 26, 20, 0, 0);
        now.set(java.util.Calendar.MILLISECOND, 0);
        long h = 3_600_000L;
        assert Scenes.timerAt(now, null, 21, 30) - now.getTimeInMillis() == 90 * 60_000L;
        assert Scenes.timerAt(now, null, 19, 0) - now.getTimeInMillis() == 23 * h;   // passed: tomorrow
        assert Scenes.timerAt(now, null, 20, 0) - now.getTimeInMillis() == 24 * h;   // now: tomorrow
        assert Scenes.timerAt(now, new int[] {2026, 10, 28}, 20, 0) - now.getTimeInMillis() == 48 * h;
        assert Scenes.timerAt(now, new int[] {2026, 10, 26}, 19, 0) < now.getTimeInMillis();

        List<Scenes.Scene> s = Scenes.parse(Scenes.DEFAULT);
        assert s.size() == 4 : s.size();
        assert s.get(0).name.equals("Movie night");
        assert s.get(0).steps.size() == 4;
        assert Arrays.equals(s.get(0).steps.get(0), new String[] {"light", "all", "on", "20"});
        assert Arrays.equals(s.get(2).steps.get(1), new String[] {"light", "LED strip", "on", "100"});
        assert Arrays.equals(s.get(1).steps.get(0), new String[] {"light", "all", "on", "60", "warm"});

        // Comments and blank lines are ignored; errors carry the 1-based line number.
        assert Scenes.parse("# hi\n\nA: tv on").size() == 1;
        failsOnLine("X: lamp on", 1);
        failsOnLine("A: tv on\nBad", 2);
        failsOnLine("A: light all on 150", 1);
        failsOnLine("A: wait soon", 1);
        failsOnLine("A: tv dance", 1);
        failsOnLine("A: light \"Desk on", 1);

        // The visual editor writes the same format back: a round trip changes nothing.
        assert Scenes.format(Scenes.parse(Scenes.DEFAULT)).equals(Scenes.DEFAULT) : Scenes.format(Scenes.parse(Scenes.DEFAULT));
        assert Scenes.formatStep(new String[] {"light", "LED strip", "on", "100"}).equals("light \"LED strip\" on 100");
        // Names can't carry the format's own separators.
        assert Scenes.cleanName("Movie: night;\n") .equals("Movie night");
        assert Scenes.cleanName("   ").equals("Scene");

        // What each step says in the editor and in Settings' scene rows.
        assert Scenes.describe(new String[] {"light", "all", "on", "20"}).equals("All lights on · 20%");
        assert Scenes.describe(new String[] {"light", "all", "on", "60", "warm"}).equals("All lights on · 60% · warm white");
        assert Scenes.describe(new String[] {"light", "Desk", "off"}).equals("Desk off");
        assert Scenes.describe(new String[] {"tv", "on"}).equals("TV on");
        assert Scenes.describe(new String[] {"tv", "app", "org.rxfilms.tv"}).equals("Open RxFilms on the TV");
        assert Scenes.describe(new String[] {"tv", "app", "com.example"}).equals("Open com.example on the TV");
        assert Scenes.describe(new String[] {"tv", "music"}).equals("Claude FM on the TV");
        assert Scenes.describe(new String[] {"server", "press"}).equals("Press the server's power button");
        assert Scenes.describe(new String[] {"wait", "5"}).equals("Wait 5 s");
        assert Scenes.summary(Scenes.parse(Scenes.DEFAULT).get(0)).equals("4 steps · All lights on · 20%, …")
            : Scenes.summary(Scenes.parse(Scenes.DEFAULT).get(0));

        // Colour in a light step: color:<hue 0-360>,<saturation 0-100>, named in words.
        assert Arrays.equals(Scenes.parse("A: light all on 80 color:210,80").get(0).steps.get(0),
            new String[] {"light", "all", "on", "80", "color:210,80"});
        failsOnLine("A: light all on 80 color:400,10", 1);
        failsOnLine("A: light all on 80 color:red", 1);
        assert Scenes.describe(new String[] {"light", "all", "on", "80", "color:210,80"}).equals("All lights on · 80% · blue");
        assert Scenes.describe(new String[] {"light", "Desk", "on", "50", "color:0,100"}).equals("Desk on · 50% · red");
        assert Scenes.describe(new String[] {"light", "Desk", "on", "50", "color:120,20"}).equals("Desk on · 50% · pale green");
        assert Arrays.equals(Scenes.color("color:210,80"), new int[] {210, 80});
        assert Scenes.color("warm") == null;

        // "Server must be on/off" (the old "server press" still reads).
        assert Scenes.parse("A: server on; server off; server press").get(0).steps.size() == 3;
        failsOnLine("A: server sideways", 1);
        assert Scenes.describe(new String[] {"server", "on"}).equals("Server must be on");
        assert Scenes.describe(new String[] {"server", "off"}).equals("Server must be off");

        // Open an app, and what in it: just the app, chosen when the scene runs, or something specific.
        assert Scenes.parse("A: tv app com.spotify.tv.android liked; tv app org.rxfilms.tv ask; tv app org.smarttube.stable claudefm")
            .get(0).steps.size() == 3;
        failsOnLine("A: tv app com.spotify.tv.android claudefm", 1); // not a Spotify thing
        failsOnLine("A: tv app com.example liked", 1);              // only the known apps have extras
        assert Scenes.describe(new String[] {"tv", "app", "com.spotify.tv.android", "liked"}).equals("Spotify: Liked Songs on the TV");
        assert Scenes.describe(new String[] {"tv", "app", "org.rxfilms.tv", "ask"}).equals("Open RxFilms on the TV · choose when run");
        assert Scenes.describe(new String[] {"tv", "app", "org.smarttube.stable", "claudefm"}).equals("YouTube: Claude FM on the TV");
        assert Scenes.contents("org.rxfilms.tv").keySet().toString().equals("[, ask, resume, nextup]");
        assert Scenes.contents("com.spotify.tv.android").get("djx").equals("DJ X");
        assert Scenes.contents("com.example").keySet().toString().equals("[]");
        // The default Music scene plays Claude FM through YouTube now.
        assert Scenes.DEFAULT.contains("Music: light all on 60 warm; tv on; wait 5; tv app org.smarttube.stable claudefm");

        // Open the remote on the phone.
        assert Scenes.parse("A: tv on; phone remote").get(0).steps.size() == 2;
        failsOnLine("A: phone dance", 1);
        assert Scenes.describe(new String[] {"phone", "remote"}).equals("Open the remote on the phone");

        // Remote keys: a sequence pressed on the TV, by name.
        assert Arrays.equals(Scenes.parse("A: keys home down down ok").get(0).steps.get(0),
            new String[] {"keys", "home", "down", "down", "ok"});
        failsOnLine("A: keys home jump", 1);
        failsOnLine("A: keys", 1);
        assert Scenes.describe(new String[] {"keys", "home", "down", "down", "ok"}).equals("Remote: Home ↓ ↓ OK");
        assert Scenes.KEYS.get("ok") == 23 && Scenes.KEYS.get("back") == 4 && Scenes.KEYS.get("play") == 85;

        // TV volume: a level on the TV's own 0-60 scale, or mute.
        assert Scenes.parse("A: tv volume 20; tv volume mute; tv volume 0").get(0).steps.size() == 3;
        failsOnLine("A: tv volume 61", 1);
        failsOnLine("A: tv volume loud", 1);
        assert Scenes.describe(new String[] {"tv", "volume", "20"}).equals("TV volume 20");
        assert Scenes.describe(new String[] {"tv", "volume", "mute"}).equals("TV muted");

        // Music: move Spotify to a speaker, by its name.
        assert Scenes.parse("A: music Cucina; music \"Echo Dot\"").get(0).steps.size() == 2;
        failsOnLine("A: music", 1);
        assert Scenes.describe(new String[] {"music", "Cucina"}).equals("Music → Cucina");

        // Tapping an active scene again turns off what it turned on: music first, then the TV, then the
        // lights it left on. The server, waits, keys, volume and app steps are left alone.
        assert undo("Movie night: light all on 20; tv on; wait 5; tv app org.rxfilms.tv; server on")
            .equals("tv off; light all off") : undo("M: light all on 20; tv on");
        assert undo("M: light Desk on 60 warm; light \"LED strip\" on 30 color:200,50; music Cucina; tv on; tv volume 20")
            .equals("music-pause; tv off; light Desk off; light \"LED strip\" off") : undo("M: light Desk on; music Cucina");
        assert undo("M: light Desk on; light Desk off; tv on; tv off").isEmpty();       // left off: nothing to undo
        assert undo("M: tv off; tv on; light Desk off; light Desk on 50").equals("tv off; light Desk off");
        assert undo("All off: tv off; light all off; server off").isEmpty();
        assert undo("M: tv app org.rxfilms.tv; keys home; phone remote; wait 3; server press").isEmpty();

        // Several TVs: a TV step may end with "@Name"; without it, it's the first TV.
        assert Scenes.parse("A: tv on @Camera; tv app org.rxfilms.tv resume \"@Living room\"; keys home ok @Camera; tv volume 20 @Camera")
            .get(0).steps.size() == 4;
        failsOnLine("A: tv on @", 1);
        failsOnLine("A: tv dance @Camera", 1);
        failsOnLine("A: light all on @Camera", 1);       // only TV steps name a TV
        String[] named = Scenes.parse("A: tv on @Camera").get(0).steps.get(0);
        assert "Camera".equals(Scenes.tvTarget(named)) && Scenes.tvTarget(new String[] {"tv", "on"}) == null;
        assert Arrays.equals(Scenes.untargeted(named), new String[] {"tv", "on"});
        assert Scenes.describe(named).equals("TV on · Camera") : Scenes.describe(named);
        assert Scenes.describe(new String[] {"keys", "home", "@Camera"}).equals("Remote: Home · Camera");
        // Swapping scenes: the old one switches off only what the new one won't use, then the new one runs.
        java.util.List<String> lightNames = Arrays.asList("Desk", "Strip");
        assert swap("A: light all on 20; tv on; tv app org.rxfilms.tv", "B: light Desk on 80 color:210,80; music Cucina", lightNames)
            .equals("tv off; light Strip off; light Desk on 80 color:210,80; music Cucina")
            : swap("A: light all on 20; tv on", "B: light Desk on 80", lightNames);
        assert swap("A: light Desk on; music Cucina; tv on", "B: tv on; tv app org.smarttube.stable; light Strip on 50", lightNames)
            .equals("music-pause; light Desk off; tv on; tv app org.smarttube.stable; light Strip on 50");
        assert swap("A: light Desk on; tv on", "B: light all on 30", lightNames).equals("tv off; light all on 30");
        assert swap("A: tv on", "B: tv app org.rxfilms.tv", lightNames).equals("tv app org.rxfilms.tv");   // the TV stays on
        assert swap("A: tv on @Camera; music Cucina", "B: tv on; music Bagno", lightNames)
            .equals("tv off @Camera; tv on; music Bagno");                                                   // another TV
        assert swap("A: light all on", "B: light Desk on", java.util.Collections.<String>emptyList())
            .equals("light all off; light Desk on");                                                         // lights unknown: all off

        // What a scene controls (a change by hand there means it's no longer active).
        Scenes.Scene uses = Scenes.parse("M: light Desk on 50; tv on @Camera; keys home; music Cucina").get(0);
        assert Scenes.usesLight(uses, "Desk") && !Scenes.usesLight(uses, "Strip");
        assert Scenes.usesLight(Scenes.parse("M: light all off").get(0), "Strip");
        assert Scenes.usesTv(uses, "Camera", false) && Scenes.usesTv(uses, "Salotto", true) && !Scenes.usesTv(uses, "Studio", false);
        assert !Scenes.usesTv(Scenes.parse("M: light Desk on").get(0), "Salotto", true);
        assert Scenes.usesMusic(uses) && !Scenes.usesMusic(Scenes.parse("M: tv on").get(0));
        // Lights it leaves on (found off later = no longer active).
        assert Scenes.leavesOn(uses, "Desk") && !Scenes.leavesOn(uses, "Strip");
        assert Scenes.leavesOn(Scenes.parse("M: light all on 30; light Strip off").get(0), "Desk");
        assert !Scenes.leavesOn(Scenes.parse("M: light all on 30; light Strip off").get(0), "Strip");

        // The TV stays on whenever the new scene uses it at all: remote keys, volume, the phone remote too.
        assert swap("A: tv on", "B: keys home ok", lightNames).equals("keys home ok");
        assert swap("A: tv on", "B: tv volume 20", lightNames).equals("tv volume 20");
        assert swap("A: tv on", "B: phone remote", lightNames).equals("phone remote");
        assert swap("A: tv on @Camera", "B: keys home @camera", lightNames).equals("keys home @camera"); // any case
        assert swap("A: tv on", "B: tv off", lightNames).equals("tv off");                                // its own off

        // Renaming a TV renames it in the scenes too; other steps and TVs stay as they are.
        String renamed = Scenes.renameTv("A: tv on @Camera; keys home @camera; tv on @Studio; light Desk on\nB: tv off @Camera\n",
            "Camera", "Bedroom TV");
        assert renamed.equals("A: tv on \"@Bedroom TV\"; keys home \"@Bedroom TV\"; tv on @Studio; light Desk on\nB: tv off \"@Bedroom TV\"\n")
            : renamed;
        assert Scenes.renameTv("not: valid: [", "A", "B").equals("not: valid: [");   // unreadable: left alone

        // Turning off: each TV the scene turned on.
        assert undo("M: tv on; tv on @Camera; tv off @Studio; light Desk on").equals("tv off; tv off @Camera; light Desk off")
            : undo("M: tv on; tv on @Camera");

        // Lights setting: "Name=IP" per line, order kept, junk lines ignored.
        java.util.Map<String, String> l = Scenes.lights("Ceiling=192.168.1.20\n LED strip = 192.168.1.21 \n\nnonsense\n");
        assert l.size() == 2;
        assert l.get("LED strip").equals("192.168.1.21");
        assert l.keySet().iterator().next().equals("Ceiling");
    }

    static void failsOnLine(String text, int line) {
        try {
            Scenes.parse(text);
        } catch (ParseException e) {
            assert e.getErrorOffset() == line : text + " -> line " + e.getErrorOffset();
            return;
        }
        throw new AssertionError("no error for: " + text);
    }
}
