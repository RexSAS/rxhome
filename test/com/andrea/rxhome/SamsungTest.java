package com.andrea.rxhome;

import java.net.ServerSocket;
import java.util.List;
import org.json.JSONObject;

public class SamsungTest {

    static final String CONNECTED = "{\"data\":{\"clients\":[],\"id\":\"x\",\"token\":\"12345678\"},\"event\":\"ms.channel.connect\"}";

    /** What went wrong, null = installed. */
    static String sideload(Samsung s, java.io.File wgt) {
        try {
            s.sideload(wgt);
            return null;
        } catch (java.io.IOException e) {
            return e.getMessage();
        }
    }

    static void wgt(java.io.File f, boolean signed) throws Exception {
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(f))) {
            byte[] noise = new byte[150000];
            new java.util.Random(1).nextBytes(noise);
            z.putNextEntry(new java.util.zip.ZipEntry("index.html"));
            z.write(noise);
            if (!signed) return;
            z.putNextEntry(new java.util.zip.ZipEntry("author-signature.xml"));
            z.putNextEntry(new java.util.zip.ZipEntry("signature1.xml"));
        }
    }

    /** A TV's sdbd: takes a pushed file, then answers vd_appinstall without closing the stream. */
    static void sdbd(java.net.Socket c, java.io.ByteArrayOutputStream got, String[] said, java.util.Set<String> there) throws Exception {
        java.io.DataInputStream in = new java.io.DataInputStream(c.getInputStream());
        java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
        while (true) {
            byte[] h = new byte[24];
            in.readFully(h);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            String cmd = new String(h, 0, 4, "US-ASCII");
            int id = b.getInt(4);
            byte[] p = new byte[b.getInt(12)];
            in.readFully(p);
            if (cmd.equals("CNXN")) msg(c, "CNXN", 0x01000000, 4096, "device::".getBytes());
            if (cmd.equals("OPEN")) {
                msg(c, "OKAY", 7, id, new byte[0]);
                String service = new String(p, "UTF-8").trim();
                if (service.startsWith("shell:")) {
                    assert service.equals("shell:0 vd_appinstall RxFilmsTV0 /home/owner/share/tmp/sdk_tools/rxfilms.wgt") : service;
                    if (said[0].contains("completed")) there.add("RxFilmsTV0.RxFilms");
                    msg(c, "WRTE", 7, id, said[0].getBytes("UTF-8"));
                }
            }
            if (cmd.equals("WRTE")) {
                assert p.length <= 4096;
                stream.write(p);
                msg(c, "OKAY", 7, id, new byte[0]);
                byte[] all = stream.toByteArray();
                java.nio.ByteBuffer s = java.nio.ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                got.reset();
                for (int i = 0; i + 8 <= all.length; ) {
                    String what = new String(all, i, 4, "US-ASCII");
                    int n = s.getInt(i + 4);
                    if (what.equals("DONE")) {
                        msg(c, "WRTE", 7, id, "OKAY\0\0\0\0".getBytes());
                        break;
                    }
                    if (i + 8 + n > all.length) break;
                    if (what.equals("DATA")) got.write(all, i + 8, n);
                    i += 8 + n;
                }
            }
        }
    }

    static void msg(java.net.Socket c, String cmd, int a, int b, byte[] data) throws Exception {
        java.nio.ByteBuffer m = java.nio.ByteBuffer.allocate(24 + data.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        m.put(cmd.getBytes("US-ASCII")).putInt(a).putInt(b).putInt(data.length).putInt(0).putInt(0).put(data);
        c.getOutputStream().write(m.array());
        c.getOutputStream().flush();
    }

    public static void main(String[] a) throws Exception {
        JSONObject k = new JSONObject(Samsung.keyMessage(19));
        assert k.getString("method").equals("ms.remote.control");
        assert k.getJSONObject("params").getString("DataOfCmd").equals("KEY_UP");
        assert k.getJSONObject("params").getString("Cmd").equals("Click");
        assert new JSONObject(Samsung.keyMessage(4)).getJSONObject("params").getString("DataOfCmd").equals("KEY_RETURN");
        assert new JSONObject(Samsung.keyMessage(178)).getJSONObject("params").getString("DataOfCmd").equals("KEY_SOURCE");
        boolean unsupported = false;
        try {
            Samsung.keyMessage(999);
        } catch (UnsupportedOperationException e) {
            unsupported = true;
        }
        assert unsupported;

        assert Samsung.channelUrl("1.2.3.4", "T").equals(
            "wss://1.2.3.4:8002/api/v2/channels/samsung.remote.control?name=cnhob21l&token=T") : Samsung.channelUrl("1.2.3.4", "T");
        assert Samsung.channelUrl("1.2.3.4:99", null).endsWith(":99/api/v2/channels/samsung.remote.control?name=cnhob21l");

        assert Samsung.parsePower("{\"device\":{\"PowerState\":\"standby\"}}") == Boolean.FALSE;
        assert Samsung.parsePower("{\"device\":{\"PowerState\":\"on\"}}") == Boolean.TRUE;
        assert Samsung.parsePower("{\"device\":{}}") == Boolean.TRUE; // older models: answering = on
        assert Samsung.parsePower("") == null;
        // Another Samsung at the saved IP (another home): its power isn't ours.
        assert Samsung.power("{\"device\":{\"id\":\"uuid:B\",\"PowerState\":\"on\"}}", "uuid:A") == null;
        assert Samsung.power("{\"device\":{\"id\":\"uuid:A\",\"PowerState\":\"on\"}}", "uuid:A") == Boolean.TRUE;

        String[] info = Samsung.parseInfo("{\"device\":{\"id\":\"uuid:abc\",\"name\":\"[TV] Samsung Q60\",\"wifiMac\":\"aa:bb:cc:dd:ee:ff\"}}");
        assert info[0].equals("uuid:abc") && info[1].equals("[TV] Samsung Q60") && info[2].equals("aa:bb:cc:dd:ee:ff");
        assert Samsung.parseInfo("{\"other\":1}") == null && Samsung.parseInfo("") == null;

        List<String[]> apps = Samsung.parseApps("{\"data\":{\"data\":[{\"appId\":\"111299001912\",\"app_type\":2,\"name\":\"YouTube\"},"
            + "{\"appId\":\"3201907018807\",\"name\":\"Netflix\"}]},\"event\":\"ed.installedApp.get\",\"from\":\"host\"}");
        assert apps.size() == 2 && apps.get(0)[0].equals("111299001912") && apps.get(1)[1].equals("Netflix");

        Object[] tls = WsTest.tls();
        javax.net.ssl.SSLContext ctx = (javax.net.ssl.SSLContext) tls[0];
        String pin = (String) tls[1];

        // Pairing: the TV answers with a token after the user chooses Allow.
        try (ServerSocket ss = WsTest.server(ctx, CONNECTED, false, t -> null)) {
            Samsung.Pairing p = Samsung.pair("127.0.0.1:" + ss.getLocalPort());
            assert p.token.equals("12345678") && p.pin.equals(pin);
        }

        // pairDenied: the user chose Deny.
        try (ServerSocket ss = WsTest.server(ctx, "{\"event\":\"ms.channel.unauthorized\"}", false, t -> null)) {
            boolean denied = false;
            try {
                Samsung.pair("127.0.0.1:" + ss.getLocalPort());
            } catch (java.io.IOException e) {
                denied = e.getMessage().contains("said no");
            }
            assert denied;
        }

        // Keys reuse one connection, carrying the token.
        WsTest.seen.clear();
        try (ServerSocket ss = WsTest.server(ctx, CONNECTED, false, t -> null)) {
            Samsung s = new Samsung("127.0.0.1:" + ss.getLocalPort(), "tok", pin, null);
            s.key(19);
            s.key(23);
            Thread.sleep(200);
            long gets = WsTest.seen.stream().filter(x -> x.startsWith("GET ")).count();
            assert gets == 1 : WsTest.seen;
            assert WsTest.seen.get(0).endsWith("token=tok") : WsTest.seen;
            assert WsTest.seen.stream().anyMatch(x -> x.contains("KEY_ENTER")) : WsTest.seen;
            assert !s.can("volume") && s.can("mute") && s.can("apps");

            // Text: announced once, the whole field each time (accents too), then confirmed.
            WsTest.seen.clear();
            s.text("perch\u00e9", false);
            s.text("perch\u00e9 no", true);
            Thread.sleep(200);
            List<String> got = new java.util.ArrayList<>(WsTest.seen);
            assert got.size() == 4 && got.get(0).contains("custom.remote.textReceived") : got;
            for (int i = 1; i < 3; i++) {
                org.json.JSONObject p = new org.json.JSONObject(got.get(i).substring(4)).getJSONObject("params");
                assert p.getString("TypeOfRemote").equals("SendInputString") && p.getString("DataOfCmd").equals("base64");
                assert new String(java.util.Base64.getDecoder().decode(p.getString("Cmd")), "UTF-8").equals(i == 1 ? "perch\u00e9" : "perch\u00e9 no");
            }
            assert got.get(3).contains("SendInputEnd") : got;
        }

        // Apps by id (http 8001): Netflix (newer id) is there; Spotify can be installed; Plex is refused.
        java.util.Set<String> there = java.util.concurrent.ConcurrentHashMap.newKeySet();
        there.add("3201907018807");
        there.add("RxFilmsTV0.RxFilms"); // put there from a computer
        there.add("JepZAARz4r.Jellyfin");
        List<String> asked = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        com.sun.net.httpserver.HttpServer http = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        http.createContext("/api/v2/applications/", x -> {
            String app = x.getRequestURI().getPath().substring("/api/v2/applications/".length());
            asked.add(x.getRequestMethod() + " " + app);
            boolean put = x.getRequestMethod().equals("PUT");
            if (put && app.equals("3201606009684")) there.add(app);
            byte[] rx = "{\"id\":\"RxFilmsTV0.RxFilms\",\"version\":\"1.0.1\"}".getBytes();
            boolean version = x.getRequestMethod().equals("GET") && there.contains(app) && app.equals("RxFilmsTV0.RxFilms");
            x.sendResponseHeaders(there.contains(app) || put && app.equals("3201805016367") ? 200 : 404, version ? rx.length : -1);
            if (version) x.getResponseBody().write(rx);
            x.close();
        });
        http.start();
        String rest = "http://127.0.0.1:" + http.getAddress().getPort() + "/api/v2/";

        // A newer TV ignores the list request: the known apps are looked up one by one.
        try (ServerSocket ss = WsTest.server(ctx, CONNECTED, false, t -> null)) {
            Samsung s = new Samsung("127.0.0.1:" + ss.getLocalPort(), "tok", pin, null);
            s.rest = rest;
            s.installWaitMs = 100;
            List<String[]> found = s.apps();
            assert found.size() == 3 && found.get(1)[1].equals("RxFilms") && found.get(2)[1].equals("Jellyfin 2") && found.get(0)[0].equals("3201907018807") && found.get(0)[1].equals("Netflix");
            assert s.rxFilmsVersion().equals("1.0.1");
            assert s.addable().contains("Spotify") && !s.addable().contains("Netflix") && !s.addable().contains("Jellyfin") && !s.addable().contains("Jellyfin 2");
            assert s.install("Spotify");
            assert !s.install("TIDAL") : "accepted, but not there yet";
            boolean refused = false;
            try {
                s.install("Plex");
            } catch (java.io.IOException e) {
                refused = true;
            }
            assert refused;
            long t0 = System.currentTimeMillis();
            assert s.apps().size() == 4 && !s.addable().contains("Spotify");
            assert System.currentTimeMillis() - t0 < 3000 : "the ignored request must not be waited for again";
            s.launch("3201907018807");
            assert asked.contains("POST 3201907018807");
            s.launch("RxFilmsTV0.RxFilms");
            assert asked.contains("POST RxFilmsTV0.RxFilms");

            s.rest = "http://127.0.0.1:1/api/v2/"; // TV gone: an error, not an empty list
            boolean gone = false;
            try {
                s.apps();
            } catch (java.io.IOException e) {
                gone = e.getMessage().contains("doesn't answer");
            }
            assert gone;
        }

        // An older TV lists them; a connection that died while idle is reopened.
        String[] drop = {"yes"};
        try (ServerSocket ss = WsTest.server(ctx, CONNECTED, false, t -> {
            if (!t.contains("ed.installedApp.get")) return null;
            if (drop[0] != null) {
                drop[0] = null;
                throw new IllegalStateException("dropped");
            }
            return "{\"data\":{\"data\":[{\"appId\":\"111299001912\",\"app_type\":2,\"name\":\"YouTube\"},"
                + "{\"appId\":\"org.x\",\"app_type\":4,\"name\":\"X\"}]},\"event\":\"ed.installedApp.get\"}";
        })) {
            Samsung s = new Samsung("127.0.0.1:" + ss.getLocalPort(), "tok", pin, null);
            s.rest = rest;
            assert s.apps().size() == 2;
            assert s.addable().contains("Netflix") && !s.addable().contains("YouTube");
            WsTest.seen.clear();
            s.launch("org.x"); // refused over http: the WebSocket, as a native app
            Thread.sleep(200);
            assert WsTest.seen.stream().anyMatch(x -> x.contains("NATIVE_LAUNCH")) : WsTest.seen;
        }

        // RxFilms missing: offered first, then sent over sdb and installed.
        there.remove("RxFilmsTV0.RxFilms");
        try (ServerSocket sdb = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Samsung s = new Samsung("127.0.0.1:1", "tok", pin, null);
            s.rest = rest;
            s.sdbPort = sdb.getLocalPort();
            s.apps();
            assert s.addable().get(0).equals("RxFilms") && s.rxFilmsVersion().isEmpty();

            java.io.File wgt = java.io.File.createTempFile("rxfilms", ".wgt");
            wgt.deleteOnExit();
            wgt(wgt, false);
            assert sideload(s, wgt).contains("isn't signed");
            wgt(wgt, true);
            byte[] sent = java.nio.file.Files.readAllBytes(wgt.toPath());
            assert sent.length > 100000;

            java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
            String[] said = {"app_id[RxFilmsTV0] install failed[118, -12], reason: Check certificate error\nspend time for wascmd is [9]ms\n"};
            Thread t = new Thread(() -> {
                while (!sdb.isClosed()) {
                    try (java.net.Socket c = sdb.accept()) {
                        sdbd(c, got, said, there);
                    } catch (Exception e) {
                        // client gone
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            assert sideload(s, wgt).contains("install failed[118, -12]");
            assert Samsung.certificateRefused(sideload(s, wgt)) && !Samsung.certificateRefused("the TV refused it: install failed[118, 13], reason: no space");
            got.reset();
            said[0] = "app_id[RxFilmsTV0] install completed\nspend time for wascmd is [9]ms\n";
            assert sideload(s, wgt) == null;
            assert java.util.Arrays.equals(got.toByteArray(), sent) : got.size() + " of " + sent.length;
        }
        String dev = "{\"device\":{\"developerMode\":\"1\",\"developerIP\":\"10.0.0.2\"}}";
        assert Samsung.developerIp(dev).equals("10.0.0.2") && Samsung.developerIp("{\"device\":{}}").isEmpty();
        assert Samsung.developerIp(dev.replace("\"1\"", "\"0\"")).isEmpty(); // off: the address left there doesn't count
        http.stop(0);

        // Wake-on-LAN moved to Screen.
        byte[] wol = Screen.magicPacket("aa:BB-cc:dd:ee:FF");
        assert wol.length == 102 && wol[0] == (byte) 0xff && wol[6] == (byte) 0xaa && wol[101] == (byte) 0xff;
    }
}
