package com.chaiapps.print;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** חיפוש מדפסות ברשת הביתית: קודם בשיטת Bonjour/mDNS, ואם צריך – סריקה של כל הרשת. */
final class Discovery {

    interface Listener {
        void found(JSONObject printer);
        void done(int count);
    }

    private final Context ctx;
    private final Listener l;
    private final Set<String> seen = new HashSet<>();
    private NsdManager nsd;
    private WifiManager.MulticastLock lock;
    private final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
    private boolean resolving = false;
    private final java.util.List<NsdManager.DiscoveryListener> listeners = new java.util.ArrayList<>();
    private int count = 0;

    Discovery(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.l = l;
    }

    void start(boolean scan, int seconds) {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("print-chacham");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (Exception ignored) {}
        nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        for (String type : new String[]{"_ipp._tcp", "_ipps._tcp"}) {
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                public void onStartDiscoveryFailed(String t, int e) {}
                public void onStopDiscoveryFailed(String t, int e) {}
                public void onDiscoveryStarted(String t) {}
                public void onDiscoveryStopped(String t) {}
                public void onServiceFound(NsdServiceInfo info) { enqueue(info); }
                public void onServiceLost(NsdServiceInfo info) {}
            };
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, dl);
                listeners.add(dl);
            } catch (Exception ignored) {}
        }
        new Thread(() -> {
            try { Thread.sleep(seconds * 1000L); } catch (InterruptedException ignored) {}
            stopNsd();
            if (scan || count == 0) scanSubnet();
            l.done(count);
        }).start();
    }

    private void stopNsd() {
        for (NsdManager.DiscoveryListener dl : listeners) {
            try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) {}
        }
        listeners.clear();
        try { if (lock != null) lock.release(); } catch (Exception ignored) {}
    }

    private synchronized void enqueue(NsdServiceInfo info) {
        queue.add(info);
        next();
    }

    @SuppressWarnings("deprecation")
    private synchronized void next() {
        if (resolving || queue.isEmpty()) return;
        resolving = true;
        NsdServiceInfo info = queue.poll();
        try {
            nsd.resolveService(info, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo i, int e) { finish(); }
                public void onServiceResolved(NsdServiceInfo i) {
                    try { resolved(i); } catch (Exception ignored) {}
                    finish();
                }
            });
        } catch (Exception e) {
            resolving = false;
        }
    }

    private synchronized void finish() {
        resolving = false;
        next();
    }

    @SuppressWarnings("deprecation")
    private void resolved(NsdServiceInfo i) throws Exception {
        String host = null;
        if (Build.VERSION.SDK_INT >= 34) {
            for (InetAddress a : i.getHostAddresses()) if (a instanceof Inet4Address) { host = a.getHostAddress(); break; }
            if (host == null && !i.getHostAddresses().isEmpty()) host = i.getHostAddresses().get(0).getHostAddress();
        }
        if (host == null && i.getHost() != null) host = i.getHost().getHostAddress();
        if (host == null) return;
        if (host.contains("%")) host = host.substring(0, host.indexOf('%'));
        Map<String, byte[]> txt = i.getAttributes();
        String rp = txt(txt, "rp");
        boolean secure = i.getServiceType() != null && i.getServiceType().contains("ipps");
        String hostPart = host.contains(":") ? "[" + host + "]" : host;
        String uri = (secure ? "ipps://" : "ipp://") + hostPart + ":" + i.getPort() + "/" + (rp == null ? "ipp/print" : rp);
        JSONObject o = new JSONObject();
        o.put("name", i.getServiceName());
        o.put("model", txt(txt, "ty") == null ? "" : txt(txt, "ty"));
        o.put("host", host);
        o.put("uri", uri);
        o.put("secure", secure);
        o.put("uuid", txt(txt, "UUID") == null ? "" : txt(txt, "UUID"));
        o.put("admin", txt(txt, "adminurl") == null ? "http://" + hostPart + "/" : txt(txt, "adminurl"));
        o.put("note", txt(txt, "note") == null ? "" : txt(txt, "note"));
        o.put("colorHint", "T".equalsIgnoreCase(txt(txt, "Color")));
        o.put("via", "mdns");
        emit(o, host + (secure ? "s" : ""));
    }

    private void emit(JSONObject o, String key) {
        synchronized (seen) {
            // אם כבר נמצאה אותה מדפסת – מעדיפים את החיבור הרגיל (ipp) על המאובטח
            String host = o.optString("host");
            if (seen.contains(host)) return;
            if (key.endsWith("s")) {
                // ממתינים רגע – אולי יגיע גם ipp רגיל
                new Thread(() -> {
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                    synchronized (seen) {
                        if (seen.contains(host)) return;
                        seen.add(host);
                    }
                    count++;
                    l.found(o);
                }).start();
                return;
            }
            seen.add(host);
        }
        count++;
        l.found(o);
    }

    private static String txt(Map<String, byte[]> m, String k) {
        if (m == null) return null;
        for (Map.Entry<String, byte[]> e : m.entrySet()) {
            if (e.getKey().equalsIgnoreCase(k)) return e.getValue() == null ? null : new String(e.getValue(), StandardCharsets.UTF_8);
        }
        return null;
    }

    // ---------- סריקת רשת ----------

    private void scanSubnet() {
        int[] base = myIpv4();
        if (base == null) return;
        ExecutorService ex = Executors.newFixedThreadPool(48);
        for (int last = 1; last < 255; last++) {
            if (last == base[3]) continue;
            final String ip = base[0] + "." + base[1] + "." + base[2] + "." + last;
            ex.submit(() -> {
                synchronized (seen) { if (seen.contains(ip)) return; }
                if (!open(ip, 631, 700)) return;
                JSONObject o = probe(ip);
                if (o != null) emit(o, ip);
            });
        }
        ex.shutdown();
        try { ex.awaitTermination(40, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    private static boolean open(String ip, int port, int timeout) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), timeout);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** בודק אם בכתובת יש מדפסת IPP ומחזיר את פרטיה. */
    static JSONObject probe(String hostOrUri) {
        String input = hostOrUri.trim();
        java.util.List<String> uris = new java.util.ArrayList<>();
        if (input.contains("://")) {
            uris.add(input);
        } else {
            String h = input.contains(":") && !input.matches(".*:\\d+$") ? "[" + input + "]" : input;
            String hp = h.matches(".*:\\d+$") ? h : h + ":631";
            for (String p : new String[]{"/ipp/print", "/ipp", "/", "/ipp/printer", "/printers/print"})
                uris.add("ipp://" + hp + p);
        }
        for (String u : uris) {
            try {
                Ipp.Resp r = Ipp.getPrinterAttributes(u, 4000, "printer-name", "printer-make-and-model",
                        "printer-uuid", "printer-more-info", "color-supported", "printer-info");
                if (!r.ok()) continue;
                JSONObject o = new JSONObject();
                String model = r.firstStr(Ipp.G_PRINTER, "printer-make-and-model");
                String name = r.firstStr(Ipp.G_PRINTER, "printer-info");
                if (name == null || name.isEmpty()) name = r.firstStr(Ipp.G_PRINTER, "printer-name");
                if (name == null || name.isEmpty()) name = model == null ? "מדפסת" : model;
                String host = java.net.URI.create(u).getHost();
                o.put("name", name);
                o.put("model", model == null ? "" : model);
                o.put("host", host == null ? input : host.replace("[", "").replace("]", ""));
                o.put("uri", u);
                o.put("secure", u.startsWith("ipps"));
                String uuid = r.firstStr(Ipp.G_PRINTER, "printer-uuid");
                o.put("uuid", uuid == null ? "" : uuid.replace("urn:uuid:", ""));
                String more = r.firstStr(Ipp.G_PRINTER, "printer-more-info");
                o.put("admin", more == null ? "http://" + (host == null ? input : host) + "/" : more);
                o.put("note", "");
                o.put("colorHint", Boolean.TRUE.equals(r.first(Ipp.G_PRINTER, "color-supported")));
                o.put("via", "scan");
                return o;
            } catch (Exception ignored) {
                if (ignored instanceof java.net.ConnectException || ignored instanceof java.net.SocketTimeoutException) {
                    if (!input.contains("://")) return null; // אין שם כלום – לא מנסים נתיבים נוספים
                }
            }
        }
        return null;
    }

    /** כתובת ה-IPv4 של הטלפון ברשת ה-Wi-Fi. */
    private int[] myIpv4() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp == null) return null;
            List<LinkAddress> la = lp.getLinkAddresses();
            for (LinkAddress a : la) {
                if (a.getAddress() instanceof Inet4Address) {
                    byte[] b = a.getAddress().getAddress();
                    return new int[]{b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF, b[3] & 0xFF};
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}
