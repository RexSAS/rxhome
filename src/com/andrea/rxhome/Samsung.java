package com.andrea.rxhome;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Samsung Tizen TVs (2016+): the remote-control WebSocket on 8002 (TLS, self-signed: pinned), as the
 * open-source samsungtvws does it. The TV shows "Allow" once; its token is kept. Info, and each app by
 * its id (GET = there?, POST = open, PUT = install from Samsung's store), on http 8001.
 */
class Samsung implements Screen {

    static final class Pairing {
        final String token, pin;

        Pairing(String token, String pin) {
            this.token = token;
            this.pin = pin;
        }
    }

    private static final Map<Integer, String> KEYS = new HashMap<>();
    static {
        int[] codes = {19, 20, 21, 22, 23, 3, 4, 82, 85, 89, 90, 24, 25, 164, 178};
        String[] names = {"UP", "DOWN", "LEFT", "RIGHT", "ENTER", "HOME", "RETURN", "MENU", "PLAY", "REWIND", "FF",
            "VOLUP", "VOLDOWN", "MUTE", "SOURCE"};
        for (int i = 0; i < codes.length; i++) KEYS.put(codes[i], "KEY_" + names[i]);
    }

    static final String RXFILMS = "RxFilms";
    private static final String RXFILMS_PACKAGE = "RxFilmsTV0";

    /** Not in Samsung's store: found and opened when there; only RxFilms is offered (see sideload). */
    private static final List<String> SIDELOADED = java.util.Arrays.asList(RXFILMS, "Jellyfin", "Jellyfin 2", "TizenBrew");

    /**
     * {name, id, newer ids...} of apps to look for and offer. Newer TVs won't list their apps, only answer
     * about one id at a time. Ids: samsungtvws' APPLICATIONS.md.
     */
    static final String[][] KNOWN = {
        {"Netflix", "11101200001", "3201907018807"},
        {"YouTube", "111299001912"},
        {"Prime Video", "3201512006785", "3201910019365"},
        {"Disney+", "3201901017640", "3202009021709", "3202204027038"},
        {"Spotify", "3201606009684"},
        {"Apple TV", "3201807016597"},
        {"Apple Music", "3201908019041"},
        {"Amazon Music", "3201710014874"},
        {"HBO Max", "3201601007230", "3202301029760"},
        {"Paramount+", "3201710014981", "3202110025305"},
        {"DAZN", "3201806016390"},
        {"RaiPlay", "111399002034"},
        {"Discovery+", "3201803015944"},
        {"Pluto TV", "3201808016802"},
        {"Rakuten TV", "3201511006428"},
        {"Plex", "3201512006963"},
        {"Emby", "3201606009872"},
        {"Twitch", "3202203026841"},
        {"TikTok", "3202008021577"},
        {"TIDAL", "3201805016367"},
        {"Deezer", "3201608010191"},
        {"TuneIn", "121299000101"},
        {"Steam Link", "3201702011851"},
        {"Xbox", "3202203026799"},
        {"SmartThings", "3201710015016", "3201910019378"},
        {"Internet", "org.tizen.browser", "3201907018784", "3202010022079"},
        {RXFILMS, RXFILMS_PACKAGE + ".RxFilms"},
        {"Jellyfin", "AprZAARz4r.Jellyfin"},
        {"Jellyfin 2", "JepZAARz4r.Jellyfin"}, // jellyfin-tizen-builds' "secondary" build
        {"TizenBrew", "xvvl3S1bvH.TizenBrewStandalone"},
    };

    private static final int PAIR_WAIT_MS = 30000, TIMEOUT_MS = 4000;
    String rest; // the info page; tests point it at a fake
    int installWaitMs = 60000, sdbPort = 26101;
    private boolean wontList; // this TV ignored the app list request once: don't wait for it again
    private volatile List<String> addable = new ArrayList<>();
    private final Map<String, Integer> types = new java.util.concurrent.ConcurrentHashMap<>();
    private final String ip, token, pin, mac, id;
    private Ws ws;

    Samsung(String ip, String token, String pin, String mac) {
        this(ip, token, pin, mac, "");
    }

    /** id: the saved device id, so another home's Samsung at the same IP isn't taken for this one. */
    Samsung(String ip, String token, String pin, String mac, String id) {
        this.id = id == null ? "" : id;
        this.ip = ip;
        this.rest = "http://" + host(ip) + ":8001/api/v2/";
        this.token = token;
        this.pin = pin;
        this.mac = mac;
    }

    /** Asks the TV to trust rxhome: the user chooses Allow on the TV (up to 30 s). */
    static Pairing pair(String ip) throws IOException {
        String pin = Pin.capture(host(ip), port(ip));
        Ws w = Ws.connect(channelUrl(ip, null), Pin.factory(pin, null), TIMEOUT_MS);
        try {
            String token = expectConnect(w, PAIR_WAIT_MS);
            if (token == null) throw new IOException("The TV gave no token: try again");
            return new Pairing(token, pin);
        } finally {
            w.close();
        }
    }

    /** {id, name, mac} from the TV's info page, or null if it's not a Samsung. Never throws. */
    static String[] info(String ip) {
        return parseInfo(fetch("http://" + host(ip) + ":8001/api/v2/"));
    }

    @Override
    public synchronized void key(int keycode) throws IOException {
        send(keyMessage(keycode));
    }

    @Override
    public void setVolume(int level) {
        throw new UnsupportedOperationException("This Samsung can't set an exact volume");
    }

    // shortcut: KEY_MUTE toggles (the remote API has no "mute on"), use UPnP RenderingControl if it matters.
    @Override
    public void mute() throws IOException {
        key(164);
    }

    /** KEY_POWER toggles, so it's only sent while the TV says it's on. */
    @Override
    public void powerOff() throws IOException {
        if (!Boolean.FALSE.equals(isOn())) send(keyMessage("KEY_POWER"));
    }

    @Override
    public void powerOn() throws IOException {
        IOException failed = null;
        if (Boolean.FALSE.equals(isOn())) {
            try {
                send(keyMessage("KEY_POWER")); // standby with the network up: the API still listens
            } catch (IOException e) {
                failed = e;
            }
        }
        if (mac != null && !mac.isEmpty()) Screen.wakeOnLan(mac);
        else if (failed != null) throw failed;
    }

    @Override
    public Boolean isOn() {
        return power(fetch(rest), id);
    }

    /** Its power, if the info page is this TV's (id empty = don't check). */
    static Boolean power(String json, String id) {
        String[] info = parseInfo(json);
        if (!id.isEmpty() && (info == null || !info[0].equals(id))) return null;
        return parsePower(json);
    }

    @Override
    public synchronized List<String[]> apps() throws IOException {
        List<String[]> listed = new ArrayList<>();
        if (!wontList) {
            try {
                listed = list();
                wontList = listed.isEmpty();
            } catch (IOException e) {
                System.err.println("rxhome: Samsung app list failed: " + e); // look for the known ones instead
            }
        }
        if (listed.isEmpty()) return find();
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (String[] a : listed) {
            ids.add(a[0]);
            types.put(a[0], Integer.parseInt(a[2]));
        }
        List<String> missing = new ArrayList<>();
        for (String[] k : KNOWN) {
            if (java.util.Collections.disjoint(ids, java.util.Arrays.asList(k).subList(1, k.length))) missing.add(k[0]);
        }
        boolean rxfilms = missing.contains(RXFILMS);
        missing.removeAll(SIDELOADED);
        if (rxfilms) missing.add(0, RXFILMS);
        addable = missing;
        return listed;
    }

    /** The TV's own list; empty if it ignores the question (newer firmware). A dropped connection is retried once. */
    private List<String[]> list() throws IOException {
        for (int attempt = 0; ; attempt++) {
            send(emit("ed.installedApp.get", null));
            long until = System.currentTimeMillis() + TIMEOUT_MS;
            try {
                for (long left; (left = until - System.currentTimeMillis()) > 0; ) {
                    String m = ws.receive((int) left);
                    if (m.contains("\"ed.installedApp.get\"")) return parseApps(m);
                }
                return new ArrayList<>();
            } catch (IOException e) {
                ws.close(); // idle connections die unnoticed: the send above still "works" on them
                ws = null;
                if (e.getCause() instanceof java.net.SocketTimeoutException) return new ArrayList<>();
                if (attempt == 1) throw e;
            }
        }
    }

    /** The known apps that are on the TV, asked for one by one; the others become addable. */
    private List<String[]> find() throws IOException {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<String>> asked = new ArrayList<>();
            for (String[] k : KNOWN) asked.add(pool.submit(() -> installedId(k)));
            List<String[]> there = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            boolean answered = false, rxfilms = false;
            for (int i = 0; i < KNOWN.length; i++) {
                String found = asked.get(i).get(); // null = no answer, "" = not there
                answered |= found != null;
                if (found != null && !found.isEmpty()) there.add(new String[] {found, KNOWN[i][0]});
                else if (found != null && KNOWN[i][0].equals(RXFILMS)) rxfilms = true;
                else if (found != null && !SIDELOADED.contains(KNOWN[i][0])) missing.add(KNOWN[i][0]);
            }
            if (!answered) throw new IOException("The TV doesn't answer: switch it on, with the phone on its Wi-Fi");
            if (rxfilms) missing.add(0, RXFILMS);
            addable = missing;
            return there;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Stopped", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException(e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /** Which of a known app's ids is on the TV: "" if none, null if the TV didn't answer. */
    private String installedId(String[] known) {
        boolean answered = false;
        for (int i = known.length - 1; i > 0; i--) { // newest id first
            int code = app("GET", known[i]);
            if (code == 200) return known[i];
            answered |= code > 0;
        }
        return answered ? "" : null;
    }

    /** The app page's HTTP answer (200 = done / there, 404 = not there), or -1 if the TV didn't answer. */
    private int app(String method, String appId) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(rest + "applications/" + java.net.URLEncoder.encode(appId, "UTF-8")).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestMethod(method);
            if (!method.equals("GET")) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(0);
                c.getOutputStream().close();
            }
            return c.getResponseCode();
        } catch (IOException e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public List<String> addable() {
        return addable;
    }

    /** Asks the TV to install it from Samsung's store, then waits for it to be there. */
    @Override
    public boolean install(String name) throws IOException {
        for (String[] k : KNOWN) {
            if (!k[0].equals(name)) continue;
            boolean accepted = false;
            for (int i = k.length - 1; i > 0 && !accepted; i--) accepted = app("PUT", k[i]) / 100 == 2;
            if (!accepted) throw new IOException("the TV won't take it from the phone. On the TV, open Apps and search for " + name);
            long until = System.currentTimeMillis() + installWaitMs;
            do {
                String id = installedId(k);
                if (id != null && !id.isEmpty()) return true;
                try {
                    Thread.sleep(Math.min(2000, installWaitMs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } while (System.currentTimeMillis() < until);
            return false;
        }
        throw new IOException("Unknown app: " + name);
    }

    /** The TV takes apps only from the one address set in its Developer mode: throws what to do if that isn't this phone. */
    @Override
    public void checkSideload() throws IOException {
        String json = fetch(rest), me;
        if (parseInfo(json) == null) throw new IOException("the TV doesn't answer: switch it on");
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            s.connect(new java.net.InetSocketAddress(host(ip), 8001)); // sends nothing: only picks the way there
            me = s.getLocalAddress().getHostAddress();
        }
        String set = developerIp(json);
        if (!set.equals(me)) {
            throw new IOException((set.isEmpty() ? "the TV must first accept apps from this phone."
                : "the TV's Developer mode is on, but for another address (" + set + "). This phone is now " + me + ".")
                + "\n\nOn the TV: open Apps, type 12345 on the remote, switch Developer mode On, set Host PC IP to " + me
                + ", then hold the remote's power button until the TV restarts.");
        }
    }

    /** The address Developer mode takes apps from; "" if it's off or has none. */
    static String developerIp(String json) {
        try {
            JSONObject d = new JSONObject(json).getJSONObject("device");
            return d.optString("developerMode").equals("1") ? d.optString("developerIP") : "";
        } catch (JSONException e) {
            return "";
        }
    }

    @Override
    public String rxFilmsVersion() {
        try {
            return new JSONObject(fetch(rest + "applications/" + RXFILMS_PACKAGE + ".RxFilms")).optString("version");
        } catch (JSONException e) {
            return "";
        }
    }

    /** Installs RxFilms' signed package as Tizen Studio does: over sdb (ADB without keys, port 26101). */
    @Override
    public void sideload(java.io.File wgt) throws IOException {
        if (!signed(wgt)) throw new IOException("this RxFilms download isn't signed, and Samsung TVs only take signed apps");
        Adb sdb = new Adb(host(ip), sdbPort, null);
        String said;
        try {
            String path = "/home/owner/share/tmp/sdk_tools/rxfilms.wgt";
            sdb.push(wgt, path, 30000);
            said = sdb.open("shell:0 vd_appinstall " + RXFILMS_PACKAGE + " " + path, 10000)
                .readUntil(x -> x.contains("spend time"), 120000);
        } finally {
            sdb.close();
        }
        if (said.contains("failed")) throw new IOException("the TV refused it: " + refusal(said));
        for (String[] k : KNOWN) {
            if (!k[0].equals(RXFILMS)) continue;
            String id = installedId(k);
            if (id == null || id.isEmpty()) throw new IOException("the TV didn't install it: " + refusal(said));
        }
    }

    /** The line of the installer's output that says why. */
    static String refusal(String said) {
        String last = "no reason given";
        for (String line : said.split("[\\r\\n]+")) {
            if (line.contains("failed")) return line.trim();
            if (!line.trim().isEmpty()) last = line.trim();
        }
        return last;
    }

    /** The TV refused an app for its certificate (another may do), not for something else. */
    static boolean certificateRefused(String why) {
        return why != null && (why.contains("[118, -1") || why.toLowerCase(java.util.Locale.ROOT).contains("certificate"));
    }

    static boolean signed(java.io.File wgt) {
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(wgt)) {
            return z.getEntry("author-signature.xml") != null && z.getEntry("signature1.xml") != null;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void launch(String appId) throws IOException {
        if (app("POST", appId) == 200) return; // says if it worked; the WebSocket never does
        JSONObject data = new JSONObject();
        try {
            data.put("appId", appId).put("action_type", types.getOrDefault(appId, 2) == 2 ? "DEEP_LINK" : "NATIVE_LAUNCH")
                .put("metaTag", "");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        send(emit("ed.apps.launch", data));
    }

    private boolean typing; // the TV was told text is coming (some want that first)

    @Override
    public synchronized void text(String whole, boolean done) throws IOException {
        try {
            if (!typing) send(new JSONObject().put("method", "ms.channel.emit").put("params", new JSONObject()
                .put("event", "custom.remote.textReceived").put("to", "broadcast")).toString());
            typing = !done;
            send(new JSONObject().put("method", "ms.remote.control").put("params", new JSONObject()
                .put("Cmd", java.util.Base64.getEncoder().encodeToString(whole.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .put("DataOfCmd", "base64").put("TypeOfRemote", "SendInputString")).toString());
            if (done) send(new JSONObject().put("method", "ms.remote.control")
                .put("params", new JSONObject().put("TypeOfRemote", "SendInputEnd")).toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean canType() {
        return true;
    }

    @Override
    public boolean can(String what) {
        return !what.equals("volume");
    }

    /** Sends on the open connection; once more on a fresh one if it had dropped. */
    private synchronized void send(String message) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                if (ws == null) open();
                ws.send(message);
                return;
            } catch (IOException e) {
                if (ws != null) ws.close();
                ws = null;
                if (attempt == 1) throw e;
            }
        }
    }

    private void open() throws IOException {
        Ws w = Ws.connect(channelUrl(ip, token), Pin.factory(pin, null), TIMEOUT_MS);
        try {
            expectConnect(w, TIMEOUT_MS);
        } catch (IOException e) {
            w.close();
            throw e;
        }
        ws = w;
    }

    /** Waits for ms.channel.connect; returns its token (null if none). */
    private static String expectConnect(Ws w, int waitMs) throws IOException {
        long until = System.currentTimeMillis() + waitMs;
        while (true) {
            int left = (int) Math.max(1, until - System.currentTimeMillis());
            String m;
            try {
                m = w.receive(left);
            } catch (IOException e) {
                if (System.currentTimeMillis() >= until) throw new IOException("No answer on the TV: tap Add again and choose Allow");
                throw e;
            }
            try {
                JSONObject o = new JSONObject(m);
                String ev = o.optString("event");
                if (ev.equals("ms.channel.unauthorized")) {
                    throw new IOException("The TV said no. Tap Add again and choose Allow");
                }
                if (ev.equals("ms.channel.connect")) {
                    JSONObject d = o.optJSONObject("data");
                    String t = d == null ? "" : d.optString("token");
                    return t.isEmpty() ? null : t;
                }
            } catch (JSONException e) {
                // not JSON: skip
            }
        }
    }

    static String keyMessage(int keycode) {
        String k = KEYS.get(keycode);
        if (k == null) throw new UnsupportedOperationException("No such key on a Samsung: " + keycode);
        return keyMessage(k);
    }

    private static String keyMessage(String key) {
        try {
            return new JSONObject().put("method", "ms.remote.control").put("params", new JSONObject()
                .put("Cmd", "Click").put("DataOfCmd", key).put("Option", "false").put("TypeOfRemote", "SendRemoteKey"))
                .toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String emit(String event, JSONObject data) {
        try {
            JSONObject p = new JSONObject().put("event", event).put("to", "host");
            if (data != null) p.put("data", data);
            return new JSONObject().put("method", "ms.channel.emit").put("params", p).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** name = base64("rxhome"), shown on the TV's Allow prompt. */
    static String channelUrl(String ip, String token) {
        return "wss://" + host(ip) + ":" + port(ip) + "/api/v2/channels/samsung.remote.control?name=cnhob21l"
            + (token == null ? "" : "&token=" + token);
    }

    static Boolean parsePower(String json) {
        try {
            JSONObject d = new JSONObject(json).getJSONObject("device");
            String s = d.optString("PowerState");
            return s.isEmpty() || s.equals("on");
        } catch (JSONException e) {
            return null;
        }
    }

    static String[] parseInfo(String json) {
        try {
            JSONObject d = new JSONObject(json).getJSONObject("device");
            return new String[] {d.getString("id"), d.optString("name", "Samsung TV"), d.optString("wifiMac", "")};
        } catch (JSONException e) {
            return null;
        }
    }

    /** {appId, name, app_type}. */
    static List<String[]> parseApps(String json) {
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray a = new JSONObject(json).getJSONObject("data").getJSONArray("data");
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new String[] {o.getString("appId"), o.optString("name", o.getString("appId")),
                    Integer.toString(o.optInt("app_type", 2))});
            }
        } catch (JSONException e) {
            // none
        }
        return out;
    }

    private static String host(String ip) {
        return ip.contains(":") ? ip.substring(0, ip.indexOf(':')) : ip;
    }

    private static int port(String ip) {
        return ip.contains(":") ? Integer.parseInt(ip.substring(ip.indexOf(':') + 1)) : 8002;
    }

    private static String fetch(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            if (c.getResponseCode() != 200) return "";
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
                return b.toString("UTF-8");
            }
        } catch (IOException e) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
