package com.chaiapps.print;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintAttributes.MediaSize;
import android.print.PrintJobInfo;
import android.print.PrinterCapabilitiesInfo;
import android.print.PrinterId;
import android.print.PrinterInfo;
import android.printservice.PrintService;
import android.printservice.PrinterDiscoverySession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * שירות הדפסה של אנדרואיד: מאפשר לבחור את "הדפסה חכמה" בהגדרות ההדפסה של הטלפון,
 * ואז להדפיס למדפסת מכל אפליקציה שיש בה "הדפס".
 */
public class SmartPrintService extends PrintService {

    static final String PREFS = "svc_printers";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newCachedThreadPool();
    private final ExecutorService jobExec = Executors.newSingleThreadExecutor();
    /** מדפסות מוכרות: כתובת (host) ← פרטים */
    private final Map<String, JSONObject> known = new ConcurrentHashMap<>();
    /** עבודות פעילות: מזהה העבודה במערכת ← העבודה שלנו */
    private final Map<String, PrintJob> running = new ConcurrentHashMap<>();

    private static final String[] IPP_MEDIA = {
            "iso_a4_210x297mm", "iso_a5_148x210mm", "iso_a6_105x148mm", "iso_a3_297x420mm",
            "iso_b5_176x250mm", "jis_b5_182x257mm", "na_letter_8.5x11in", "na_legal_8.5x14in",
            "na_index-4x6_4x6in", "iso_dl_110x220mm", "iso_c5_162x229mm"};
    private static final MediaSize[] AND_MEDIA = {
            MediaSize.ISO_A4, MediaSize.ISO_A5, MediaSize.ISO_A6, MediaSize.ISO_A3,
            MediaSize.ISO_B5, MediaSize.JIS_B5, MediaSize.NA_LETTER, MediaSize.NA_LEGAL,
            MediaSize.NA_INDEX_4X6, MediaSize.ISO_DL, MediaSize.ISO_C5};

    /** שמירת רשימת המדפסות מהמסך הראשי, כדי שהשירות יכיר אותן מיד. */
    static void savePrinters(Context c, String listJson, String curUri) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("list", listJson == null ? "[]" : listJson)
                .putString("cur", curUri == null ? "" : curUri).apply();
    }

    private List<JSONObject> saved() {
        List<JSONObject> out = new ArrayList<>();
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = sp.getString("cur", "");
            JSONArray a = new JSONArray(sp.getString("list", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null || o.optString("host").isEmpty() || o.optString("uri").isEmpty()) continue;
                if (o.optString("uri").equals(cur)) out.add(0, o); else out.add(o);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String uriFor(String host) {
        JSONObject o = known.get(host);
        if (o != null) return o.optString("uri");
        for (JSONObject s : saved()) if (host.equals(s.optString("host"))) { known.put(host, s); return s.optString("uri"); }
        String h = host.contains(":") ? "[" + host + "]" : host;
        return "ipp://" + h + ":631/ipp/print";
    }

    private String nameFor(String host) {
        JSONObject o = known.get(host);
        String n = o == null ? "" : o.optString("name");
        return n.isEmpty() ? "מדפסת " + host : n;
    }

    // ---------- חיפוש מדפסות ----------

    @Override
    protected PrinterDiscoverySession onCreatePrinterDiscoverySession() {
        return new Session();
    }

    private final class Session extends PrinterDiscoverySession {
        private boolean dead = false;

        private void add(JSONObject o) {
            if (dead || isDestroyed()) return;
            String host = o.optString("host");
            if (host.isEmpty()) return;
            boolean isNew = !known.containsKey(host);
            known.put(host, o);
            if (!isNew) {
                for (PrinterInfo pi : getPrinters()) if (host.equals(pi.getId().getLocalId())) return;
            }
            try {
                PrinterInfo info = new PrinterInfo.Builder(generatePrinterId(host), nameFor(host), PrinterInfo.STATUS_IDLE)
                        .setDescription(host).build();
                addPrinters(Collections.singletonList(info));
            } catch (Exception ignored) {}
        }

        @Override
        public void onStartPrinterDiscovery(List<PrinterId> priorityList) {
            for (JSONObject o : saved()) add(o);
            try {
                new Discovery(SmartPrintService.this, new Discovery.Listener() {
                    public void found(JSONObject p) { main.post(() -> add(p)); }
                    public void done(int count) {}
                }).start(false, 6);
            } catch (Exception ignored) {}
        }

        @Override
        public void onStopPrinterDiscovery() {}

        @Override
        public void onValidatePrinters(List<PrinterId> printerIds) {}

        @Override
        public void onStartPrinterStateTracking(PrinterId printerId) {
            final String host = printerId.getLocalId();
            final String uri = uriFor(host);
            netExec.submit(() -> {
                PrinterInfo info;
                try {
                    Ipp.Resp r = Ipp.getPrinterAttributes(uri, 8000, "all");
                    if (!r.ok()) throw new java.io.IOException("bad");
                    info = describe(printerId, host, r);
                } catch (Throwable e) {
                    info = new PrinterInfo.Builder(printerId, nameFor(host), PrinterInfo.STATUS_UNAVAILABLE)
                            .setDescription("המדפסת לא עונה – ודא שהיא דולקת ובאותה רשת Wi-Fi").build();
                }
                final PrinterInfo fi = info;
                main.post(() -> {
                    if (dead || isDestroyed()) return;
                    try { addPrinters(Collections.singletonList(fi)); } catch (Exception ignored) {}
                });
            });
        }

        @Override
        public void onStopPrinterStateTracking(PrinterId printerId) {}

        @Override
        public void onDestroy() { dead = true; }
    }

    /** תיאור המדפסת ויכולותיה, כפי שהמערכת צריכה כדי להציג את מסך ההדפסה. */
    private PrinterInfo describe(PrinterId id, String host, Ipp.Resp r) {
        PrintJob.Caps c = PrintJob.caps(r);
        if (c.format == null) {
            return new PrinterInfo.Builder(id, nameFor(host), PrinterInfo.STATUS_UNAVAILABLE)
                    .setDescription("המדפסת לא מקבלת הדפסה ישירה").build();
        }
        PrinterCapabilitiesInfo.Builder b = new PrinterCapabilitiesInfo.Builder(id);
        List<MediaSize> sizes = new ArrayList<>();
        for (int i = 0; i < IPP_MEDIA.length; i++) if (c.media.contains(IPP_MEDIA[i])) sizes.add(AND_MEDIA[i]);
        if (sizes.isEmpty()) { sizes.add(MediaSize.ISO_A4); sizes.add(MediaSize.ISO_A5); sizes.add(MediaSize.NA_LETTER); }
        MediaSize def = sizes.contains(MediaSize.ISO_A4) ? MediaSize.ISO_A4 : sizes.get(0);
        for (MediaSize m : sizes) b.addMediaSize(m, m == def);
        int dpi = c.dpi > 0 ? c.dpi : 300;
        b.addResolution(new PrintAttributes.Resolution("std", dpi + " dpi", dpi, dpi), true);
        if (c.color) b.setColorModes(PrintAttributes.COLOR_MODE_COLOR | PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_COLOR);
        else b.setColorModes(PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_MONOCHROME);
        if (c.duplex) b.setDuplexModes(PrintAttributes.DUPLEX_MODE_NONE | PrintAttributes.DUPLEX_MODE_LONG_EDGE | PrintAttributes.DUPLEX_MODE_SHORT_EDGE, PrintAttributes.DUPLEX_MODE_NONE);
        else b.setDuplexModes(PrintAttributes.DUPLEX_MODE_NONE, PrintAttributes.DUPLEX_MODE_NONE);
        b.setMinMargins(new PrintAttributes.Margins(160, 160, 160, 160)); // כ-4 מ"מ
        int st = r.firstInt(Ipp.G_PRINTER, "printer-state", 3);
        String model = r.firstStr(Ipp.G_PRINTER, "printer-make-and-model");
        return new PrinterInfo.Builder(id, nameFor(host), st == 3 ? PrinterInfo.STATUS_IDLE : PrinterInfo.STATUS_BUSY)
                .setDescription(model == null || model.isEmpty() ? host : model)
                .setCapabilities(b.build()).build();
    }

    // ---------- הדפסה ----------

    private static String settingsJson(PrintJobInfo info) throws Exception {
        PrintAttributes at = info.getAttributes();
        MediaSize ms = at == null ? null : at.getMediaSize();
        if (ms == null) ms = MediaSize.ISO_A4;
        float w = ms.getWidthMils() * 0.0254f, h = ms.getHeightMils() * 0.0254f;
        String name = "";
        for (int i = 0; i < AND_MEDIA.length; i++) if (AND_MEDIA[i].getId().equals(ms.getId())) name = IPP_MEDIA[i];
        int nup = opt(info, SvcOptionsActivity.K_NUP, 1);
        int pct = opt(info, SvcOptionsActivity.K_PCT, 100);
        JSONObject o = new JSONObject();
        o.put("paperW", Math.min(w, h));
        o.put("paperH", Math.max(w, h));
        o.put("paperName", name);
        o.put("orientation", "auto");
        o.put("nup", nup);
        o.put("repeat", opt(info, SvcOptionsActivity.K_REPEAT, 0) == 1 && nup > 1);
        o.put("rtl", true);
        o.put("scale", pct == 100 ? "fit" : "custom");
        o.put("scalePct", pct);
        o.put("margin", opt(info, SvcOptionsActivity.K_MARGIN, 0));
        o.put("copies", Math.max(1, info.getCopies()));
        o.put("collate", true);
        o.put("color", at != null && at.getColorMode() == PrintAttributes.COLOR_MODE_COLOR);
        o.put("darkness", opt(info, SvcOptionsActivity.K_DARK, 0));
        int dm = at == null ? 0 : at.getDuplexMode();
        o.put("duplex", dm == PrintAttributes.DUPLEX_MODE_LONG_EDGE ? "long" : dm == PrintAttributes.DUPLEX_MODE_SHORT_EDGE ? "short" : "none");
        String label = info.getLabel();
        o.put("jobName", label == null || label.isEmpty() ? "מסמך" : label);
        return o.toString();
    }

    private static int opt(PrintJobInfo info, String key, int def) {
        try { return info.hasAdvancedOption(key) ? info.getAdvancedIntOption(key) : def; } catch (Exception e) { return def; }
    }

    @Override
    protected void onPrintJobQueued(final android.printservice.PrintJob job) {
        final PrintJobInfo info;
        final ParcelFileDescriptor pfd;
        final String key;
        try {
            if (!job.isQueued()) return;
            info = job.getInfo();
            key = String.valueOf(job.getId());
            pfd = job.getDocument().getData();
            if (pfd == null || info.getPrinterId() == null) { job.fail("לא התקבל קובץ להדפסה"); return; }
            job.start();
        } catch (Exception e) {
            try { job.fail("ההדפסה לא התחילה"); } catch (Exception ignored) {}
            return;
        }
        final String uri = uriFor(info.getPrinterId().getLocalId());
        final PrintJob pj = new PrintJob();
        running.put(key, pj);
        jobExec.submit(() -> {
            File dir = new File(getCacheDir(), "svc");
            if (!dir.exists()) dir.mkdirs();
            File pdf = new File(dir, "in-" + System.nanoTime() + ".pdf");
            Doc d = null;
            try {
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
                     OutputStream out = new FileOutputStream(pdf)) {
                    Doc.copy(in, out);
                }
                d = Doc.fromPdfFile(pdf, "מסמך");
                Settings s = Settings.parse(settingsJson(info), d.pages.size());
                pj.run(d, s, uri, dir, st -> main.post(() -> status(job, st)));
            } catch (Throwable e) {
                main.post(() -> { try { if (!job.isCompleted() && !job.isFailed() && !job.isCancelled()) job.fail("הכנת הקובץ להדפסה נכשלה"); } catch (Exception ignored) {} });
            } finally {
                if (d != null) d.close();
                pdf.delete();
                running.remove(key);
            }
        });
    }

    /** עדכון מצב העבודה במערכת (רץ בתהליך הראשי). */
    private void status(android.printservice.PrintJob job, JSONObject st) {
        try {
            String stage = st.optString("stage");
            String msg = st.optString("msg");
            if (job.isCompleted() || job.isFailed() || job.isCancelled()) return;
            switch (stage) {
                case "done": job.complete(); break;
                case "error": job.fail(msg.isEmpty() ? "ההדפסה נכשלה" : msg); break;
                case "cancelled": job.cancel(); break;
                default:
                    if (Build.VERSION.SDK_INT >= 26 && job.isStarted()) {
                        if (!msg.isEmpty()) job.setStatus(msg);
                        if ("prepare".equals(stage) && st.optInt("pct", 0) > 0)
                            job.setProgress(Math.min(1f, st.optInt("pct", 0) / 100f));
                    }
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onRequestCancelPrintJob(android.printservice.PrintJob job) {
        try {
            PrintJob pj = running.get(String.valueOf(job.getId()));
            if (pj != null) pj.cancelled = true;
            else job.cancel();
        } catch (Exception ignored) {}
    }
}
