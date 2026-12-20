package com.chaiapps.print;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;

/**
 * חיבור ישיר למדפסת (Wi-Fi Direct) – כשהמדפסת לא נמצאת ברשת הביתית.
 * הטלפון נשאר מחובר גם ל-Wi-Fi של הבית; המדפסת מקבלת כתובת משלה בחיבור הישיר.
 */
@SuppressLint("MissingPermission")
class Direct {

    interface Listener {
        void status(String msg);
        void ok(JSONObject printer);
        void fail(String msg, String code);
    }

    private final Context ctx;
    private final ExecutorService net;
    private final Handler h = new Handler(Looper.getMainLooper());
    private WifiP2pManager mgr;
    private WifiP2pManager.Channel ch;
    private BroadcastReceiver rx;
    private Listener l;
    private String ssid, pass, hint;
    private boolean done, connecting, probing;

    Direct(Context ctx, ExecutorService net) {
        this.ctx = ctx.getApplicationContext();
        this.net = net;
    }

    /** חייב לרוץ ב-thread הראשי. */
    void start(String ssid, String pass, String hint, Listener l) {
        this.l = l;
        this.ssid = ssid == null ? "" : ssid.trim();
        this.pass = pass == null ? "" : pass.trim();
        this.hint = hint == null ? "" : hint.toLowerCase();
        mgr = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
        if (mgr == null) { fail("הטלפון לא תומך בחיבור ישיר", "unsupported"); return; }
        ch = mgr.initialize(ctx, Looper.getMainLooper(), () -> fail("החיבור הישיר נותק", "other"));
        rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (done) return;
                String a = i.getAction();
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) {
                    if (!connecting) mgr.requestPeers(ch, list -> {
                        if (done || connecting || list == null) return;
                        for (WifiP2pDevice d : list.getDeviceList()) if (isPrinter(d)) { connectTo(d); return; }
                    });
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                    mgr.requestConnectionInfo(ch, Direct.this::onInfo);
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        else ctx.registerReceiver(rx, f);
        h.postDelayed(() -> fail(connecting ? "המדפסת לא אישרה את החיבור הישיר" : "לא נמצאה מדפסת לחיבור ישיר", connecting ? "timeout" : "notfound"), 45000);
        status("מתחבר ישירות למדפסת…");
        // אולי כבר מחוברים אליה ישירות
        mgr.requestConnectionInfo(ch, info -> {
            if (done) return;
            if (client(info)) onInfo(info);
            else begin();
        });
    }

    private void begin() {
        if (!ssid.isEmpty() && Build.VERSION.SDK_INT >= 29) {
            try {
                WifiP2pConfig cfg = new WifiP2pConfig.Builder()
                        .setNetworkName(ssid)
                        .setPassphrase(pass)
                        .build();
                connect(cfg);
                return;
            } catch (IllegalArgumentException e) {
                fail("שם הרשת הישירה צריך להתחיל ב-DIRECT- והסיסמה באורך 8 תווים לפחות", "badcfg");
                return;
            }
        }
        mgr.discoverPeers(ch, new WifiP2pManager.ActionListener() {
            public void onSuccess() { status("מחפש את המדפסת בקרבת מקום…"); }
            public void onFailure(int r) { fail(r == WifiP2pManager.BUSY ? "החיבור הישיר תפוס כרגע. נסה שוב בעוד רגע" : "צריך להדליק Wi-Fi ומיקום בטלפון", "other"); }
        });
    }

    private boolean isPrinter(WifiP2pDevice d) {
        String n = d.deviceName == null ? "" : d.deviceName.toLowerCase();
        if (d.primaryDeviceType != null && d.primaryDeviceType.startsWith("3-")) return true; // קטגוריית מדפסות
        if (!hint.isEmpty()) {
            String first = hint.split("[\\s]+")[0];
            if (first.length() > 2 && n.contains(first)) return true;
        }
        return n.contains("print") || n.contains("pantum") || n.contains("hp") || n.contains("canon") || n.contains("epson") || n.contains("brother");
    }

    private void connectTo(WifiP2pDevice d) {
        WifiP2pConfig cfg = new WifiP2pConfig();
        cfg.deviceAddress = d.deviceAddress;
        cfg.wps.setup = WpsInfo.PBC;
        status("נמצאה: " + d.deviceName + " – מתחבר…");
        connect(cfg);
    }

    private void connect(WifiP2pConfig cfg) {
        connecting = true;
        try { mgr.stopPeerDiscovery(ch, null); } catch (Exception ignored) {}
        mgr.connect(ch, cfg, new WifiP2pManager.ActionListener() {
            public void onSuccess() { status("ממתין לאישור מהמדפסת…"); }
            public void onFailure(int r) {
                fail(r == WifiP2pManager.BUSY ? "החיבור הישיר תפוס כרגע. נסה שוב בעוד רגע" : "החיבור הישיר נכשל", ssid.isEmpty() ? "needcfg" : "other");
            }
        });
    }

    private static boolean client(WifiP2pInfo i) {
        return i != null && i.groupFormed && !i.isGroupOwner && i.groupOwnerAddress != null;
    }

    private void onInfo(WifiP2pInfo info) {
        if (done || probing || !client(info)) return;
        probing = true;
        final String ip = info.groupOwnerAddress.getHostAddress();
        status("מחובר ישירות – בודק את המדפסת…");
        net.submit(() -> {
            JSONObject o = null;
            for (int k = 0; k < 10 && o == null && !done; k++) {
                o = Discovery.probe(ip);
                if (o == null) try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
            }
            final JSONObject res = o;
            h.post(() -> {
                if (done) return;
                if (res == null) { fail("החיבור הישיר הצליח, אבל המדפסת לא עונה בו", "noipp"); return; }
                try { res.put("direct", true); } catch (Exception ignored) {}
                finish();
                l.ok(res);
            });
        });
    }

    private void status(String m) { if (!done) l.status(m); }

    private void fail(String m, String code) {
        if (done) return;
        finish();
        l.fail(m, code);
    }

    private void finish() {
        done = true;
        h.removeCallbacksAndMessages(null);
        try { ctx.unregisterReceiver(rx); } catch (Exception ignored) {}
        try { if (!probing) mgr.stopPeerDiscovery(ch, null); } catch (Exception ignored) {}
    }

    /** מנתק את החיבור הישיר. */
    static void stop(Context c) {
        try {
            WifiP2pManager m = (WifiP2pManager) c.getSystemService(Context.WIFI_P2P_SERVICE);
            if (m == null) return;
            WifiP2pManager.Channel ch = m.initialize(c.getApplicationContext(), Looper.getMainLooper(), null);
            m.removeGroup(ch, null);
        } catch (Exception ignored) {}
    }
}
