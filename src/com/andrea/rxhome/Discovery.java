package com.andrea.rxhome;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Finds the server, the FireStick and the Philips on the Wi-Fi, so Settings needs no IP addresses:
 * one parallel scan of the /24 for their ports (8096, 5555, 1925), each hit confirmed by what it is.
 * The FireStick counts only if it already trusts our key: a scan never offers the key, so no other
 * device gets an "Allow USB debugging?" prompt.
 */
final class Discovery {

    static final class Found {
        String server;
    }

    /** A TV (or FireStick) on this Wi-Fi. brand: samsung | lg | philips | firetv. id null = can't tell yet. */
    static final class TvFound {
        final String brand, ip, id, name, mac;

        TvFound(String brand, String ip, String id, String name, String mac) {
            this.brand = brand;
            this.ip = ip;
            this.id = id;
            this.name = name;
            this.mac = mac;
        }
    }

    // Measured on a phone hotspot: a scan with 350 ms never saw the TV, 1000 ms did; 1500 leaves margin (scan ~3.6 s).
    private static final int CONNECT_MS = 1500;

    private Discovery() {}

    /**
     * The phone's Wi-Fi IPv4 address, or null when not on Wi-Fi. Wi-Fi interfaces only: mobile data
     * (rmnet) also has private-range addresses (e.g. 10.159.77.117/30), and scanning the carrier's is pointless.
     */
    static String wifiIp() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || !n.getName().startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    // shortcut: assumes a /24 home network (192.168.1.x); read the real prefix if the LAN ever grows.
    static List<String> subnet(String myIp) {
        String prefix = myIp.substring(0, myIp.lastIndexOf('.') + 1);
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            String h = prefix + i;
            if (!h.equals(myIp)) out.add(h);
        }
        return out;
    }

    /** Both addresses on the same /24 (as subnet() assumes). */
    static boolean sameLan(String a, String b) {
        return a.contains(".") && b.contains(".") && a.substring(0, a.lastIndexOf('.')).equals(b.substring(0, b.lastIndexOf('.')));
    }

    /** The hosts with `port` open, in the order given. */
    static List<String> open(List<String> hosts, int port, int timeoutMs) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(128, Math.max(1, hosts.size())));
        try {
            List<Future<Boolean>> f = new ArrayList<>();
            for (String h : hosts) {
                f.add(pool.submit(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(h, port), timeoutMs);
                        return true;
                    } catch (IOException e) {
                        return false;
                    }
                }));
            }
            List<String> out = new ArrayList<>();
            for (int i = 0; i < hosts.size(); i++) {
                try {
                    if (f.get(i).get()) out.add(hosts.get(i));
                } catch (Exception e) {
                    // Treated as closed.
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Something is at this address of the Wi-Fi we're on, even if it ignores us (a Samsung in standby): an empty
     * address fails with "no route" after about 3 s, a silent device times out. Twice, because during a scan an
     * empty one can time out too. Only without a tunnel in between.
     */
    static boolean present(String ip, int port) {
        for (int i = 0; i < 2; i++) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(ip, port), 5000);
                return true;
            } catch (java.net.SocketTimeoutException e) {
                // Silent: once more to be sure.
            } catch (IOException e) {
                return String.valueOf(e.getMessage()).contains("refused");
            }
        }
        return true;
    }

    /** True as soon as any "host:port" accepts a connection (all tried in parallel); false if none does. */
    static boolean anyAnswers(List<String> hostPorts, int timeoutMs) {
        if (hostPorts.isEmpty()) return false;
        ExecutorService pool = Executors.newFixedThreadPool(hostPorts.size());
        java.util.concurrent.ExecutorCompletionService<Boolean> done = new java.util.concurrent.ExecutorCompletionService<>(pool);
        try {
            for (String hp : hostPorts) {
                int c = hp.lastIndexOf(':');
                String host = hp.substring(0, c);
                int port = Integer.parseInt(hp.substring(c + 1));
                done.submit(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(host, port), timeoutMs);
                        return true;
                    } catch (IOException e) {
                        return false;
                    }
                });
            }
            for (int i = 0; i < hostPorts.size(); i++) {
                try {
                    if (done.take().get()) return true;
                } catch (Exception e) {
                    // That one counts as silent.
                }
            }
            return false;
        } finally {
            pool.shutdownNow();
        }
    }

    static boolean isJellyfin(String base) {
        return fetch(base + "/System/Info/Public").contains("Jellyfin");
    }

    static boolean isPhilips(String host) {
        String h = host.contains(":") ? host : host + ":1925";
        String r = fetch("http://" + h + "/6/system");
        return r.contains("\"name\"") && r.contains("featuring");
    }

    static boolean isOurFireStick(String ip, KeyPair key) {
        Adb a = new Adb(ip, 5555, key);
        a.offerKey = false;
        try {
            return a.shell("getprop ro.product.manufacturer", 2000).trim().equals("Amazon");
        } catch (IOException e) {
            return false;
        } finally {
            a.close();
        }
    }

    /** The Jellyfin server on this Wi-Fi (TVs: findTvs). */
    static Found find(String myIp, KeyPair key) {
        Found f = new Found();
        for (String h : open(subnet(myIp), 8096, CONNECT_MS)) {
            if (isJellyfin("http://" + h + ":8096")) {
                f.server = "http://" + h + ":8096";
                break;
            }
        }
        return f;
    }

    /**
     * Every TV and FireStick on this Wi-Fi, each with a lasting id: Samsung's own device id (older ones:
     * their UPnP uuid), LG's and
     * Philips' certificate pin; a FireStick's serial (only if it already trusts our key: the scan
     * never offers it, so nothing gets a prompt).
     */
    static List<TvFound> findTvs(String myIp, KeyPair key) {
        List<String> hosts = subnet(myIp);
        List<TvFound> out = new java.util.ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            Future<List<String>> samsung = pool.submit(() -> open(hosts, 8001, CONNECT_MS));
            Future<List<String>> oldSamsung = pool.submit(() -> open(hosts, 55000, CONNECT_MS));
            Future<List<String>> sky = pool.submit(() -> open(hosts, 49160, CONNECT_MS));
            Future<List<String>> lg = pool.submit(() -> open(hosts, 3001, CONNECT_MS));
            Future<List<String>> philips = pool.submit(() -> open(hosts, 1925, CONNECT_MS));
            Future<List<String>> adb = pool.submit(() -> open(hosts, 5555, CONNECT_MS));
            java.util.Set<String> taken = new java.util.HashSet<>();
            for (String h : samsung.get()) {
                String[] info = Samsung.info(h);
                if (info != null && taken.add(h)) out.add(new TvFound("samsung", h, info[0], info[1], info[2]));
            }
            for (String h : oldSamsung.get()) { // pre-2016 (e.g. F series): remote on 55000, no 8001
                if (taken.contains(h)) continue;
                String uuid = SamsungLegacy.uuid(h);
                taken.add(h);
                out.add(new TvFound("samsung-legacy", h, uuid == null ? null : "uuid:" + uuid, "Samsung TV", null));
            }
            for (String h : sky.get()) { // Sky Q's network remote
                if (taken.contains(h)) continue;
                taken.add(h);
                String uuid = upnpUuid(h, "upnp:rootdevice");
                out.add(new TvFound("sky", h, uuid == null ? null : "uuid:" + uuid, "Sky", null));
            }
            for (String h : lg.get()) {
                if (taken.contains(h)) continue;
                taken.add(h);
                out.add(new TvFound("lg", h, identity(h, 3001), "LG TV", null));
            }
            for (String h : philips.get()) {
                if (taken.contains(h) || !isPhilips(h)) continue;
                taken.add(h);
                String name = "Philips TV";
                try {
                    name = new org.json.JSONObject(fetch("http://" + h + ":1925/6/system")).optString("name", name);
                } catch (org.json.JSONException e) {
                    // keep the default
                }
                out.add(new TvFound("philips", h, identity(h, 1926), name, null));
            }
            for (String h : adb.get()) {
                Adb a = new Adb(h, 5555, key);
                a.offerKey = false;
                try {
                    String serial = a.shell("getprop ro.serialno", 2000).trim();
                    out.add(new TvFound("firetv", h, serial.isEmpty() ? null : serial, "FireStick", null));
                } catch (IOException e) {
                    out.add(new TvFound("firetv", h, null, "FireStick (not paired)", null));
                } finally {
                    a.close();
                }
            }
        } catch (Exception e) {
            // Whatever was found so far.
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    /**
     * A device's lasting id: the uuid it gives when asked directly (a UPnP search sent to it, not to
     * everyone) for service type st; the smallest if it answers for several. Null if it doesn't answer.
     */
    static String upnpUuid(String ip, String st) {
        byte[] m = ("M-SEARCH * HTTP/1.1\r\nHOST: " + ip + ":1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: " + st
            + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        String best = null;
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            s.setSoTimeout(700);
            for (int attempt = 0; attempt < 2 && best == null; attempt++) { // UDP: one retry
                s.send(new java.net.DatagramPacket(m, m.length, java.net.InetAddress.getByName(ip), 1900));
                long until = System.currentTimeMillis() + 1500;
                while (System.currentTimeMillis() < until) {
                    byte[] buf = new byte[2048];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                    try {
                        s.receive(p);
                    } catch (java.net.SocketTimeoutException e) {
                        break;
                    }
                    String u = parseUuid(new String(p.getData(), 0, p.getLength(), java.nio.charset.StandardCharsets.UTF_8));
                    if (u != null && (best == null || u.compareTo(best) < 0)) best = u;
                }
            }
        } catch (IOException e) {
            // no answer
        }
        return best;
    }

    static String parseUuid(String response) {
        for (String line : response.split("\r?\n")) {
            int c = line.indexOf(':');
            if (c < 0 || !line.substring(0, c).trim().equalsIgnoreCase("usn")) continue;
            String v = line.substring(c + 1).trim();
            if (!v.toLowerCase(java.util.Locale.ROOT).startsWith("uuid:")) return null;
            int end = v.indexOf("::");
            return v.substring(5, end < 0 ? v.length() : end);
        }
        return null;
    }

    /** The pin of the TV's certificate on tlsPort (the one it's paired with): the same every scan. */
    private static String identity(String ip, int tlsPort) {
        try {
            return "pin:" + Pin.capture(ip, tlsPort);
        } catch (IOException e) {
            return null;
        }
    }

    private static String fetch(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            if (c.getResponseCode() != 200) return "";
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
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
