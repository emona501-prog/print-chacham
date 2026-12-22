package com.chaiapps.print;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.pdf.PdfDocument;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** עבודת הדפסה אחת: הכנת הקובץ, שליחה למדפסת ומעקב עד שהדף יוצא. */
final class PrintJob {

    interface Listener {
        void update(JSONObject status);
    }

    /** היכולות של המדפסת, כפי שהיא דיווחה. */
    static final class Caps {
        String format;          // image/pwg-raster / image/urf / application/pdf
        int dpi = 300;
        boolean color;
        boolean duplex;
        int backMode = 0;       // 0 רגיל, 1 מסובב, 2 הפוך
        List<String> sides = new ArrayList<>();
        List<String> colorModes = new ArrayList<>();
        List<String> media = new ArrayList<>();
        List<String> mediaTypes = new ArrayList<>();
        List<Integer> qualities = new ArrayList<>();
        int version = 0x0200;
    }

    static List<String> strs(Map<String, List<Object>> a, String name) {
        List<String> out = new ArrayList<>();
        List<Object> l = a.get(name);
        if (l != null) for (Object o : l) out.add(String.valueOf(o));
        return out;
    }

    static Caps caps(Ipp.Resp r) {
        Map<String, List<Object>> a = r.merged(Ipp.G_PRINTER);
        Caps c = new Caps();
        c.version = r.version >= 0x0200 ? 0x0200 : 0x0101;
        List<String> fmts = strs(a, "document-format-supported");
        c.sides = strs(a, "sides-supported");
        c.colorModes = strs(a, "print-color-mode-supported");
        c.media = strs(a, "media-supported");
        c.mediaTypes = strs(a, "media-type-supported");
        for (Object o : a.getOrDefault("print-quality-supported", new ArrayList<>()))
            if (o instanceof Integer) c.qualities.add((Integer) o);
        c.duplex = c.sides.contains("two-sided-long-edge");
        Object colorSup = r.first(Ipp.G_PRINTER, "color-supported");
        boolean colorFlag = colorSup instanceof Boolean ? (Boolean) colorSup : c.colorModes.contains("color");
        if (fmts.contains("image/pwg-raster")) {
            c.format = "image/pwg-raster";
            c.dpi = pickDpi(resList(strs(a, "pwg-raster-document-resolution-supported")));
            List<String> types = strs(a, "pwg-raster-document-type-supported");
            c.color = colorFlag && (types.isEmpty() || types.contains("srgb_8"));
            String back = r.firstStr(Ipp.G_PRINTER, "pwg-raster-document-sheet-back");
            c.backMode = "rotated".equals(back) ? 1 : "flipped".equals(back) ? 2 : 0;
        } else if (fmts.contains("image/urf")) {
            c.format = "image/urf";
            List<String> urf = strs(a, "urf-supported");
            List<Integer> rs = new ArrayList<>();
            for (String u : urf) {
                if (u.startsWith("RS")) for (String p : u.substring(2).split("-")) try { rs.add(Integer.parseInt(p)); } catch (Exception ignored) {}
                if (u.equals("DM2")) c.backMode = 2;
                if (u.equals("DM3")) c.backMode = 1;
            }
            c.dpi = pickDpi(rs);
            c.color = colorFlag && (urf.isEmpty() || urf.contains("SRGB24"));
        } else if (fmts.contains("application/pdf")) {
            c.format = "application/pdf";
            c.color = colorFlag;
        } else {
            c.format = null;
            c.color = colorFlag;
        }
        return c;
    }

    private static List<Integer> resList(List<String> res) {
        List<Integer> out = new ArrayList<>();
        Pattern p = Pattern.compile("^(\\d+)x(\\d+)");
        for (String s : res) {
            Matcher m = p.matcher(s);
            if (m.find()) out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }

    /** 300 אם יש; אחרת הקרוב ביותר מעליו; אחרת הגבוה ביותר. */
    private static int pickDpi(List<Integer> l) {
        if (l.isEmpty() || l.contains(300)) return 300;
        int best = -1;
        for (int d : l) if (d >= 300 && (best < 0 || d < best)) best = d;
        if (best > 0) return best;
        for (int d : l) best = Math.max(best, d);
        return best > 0 ? best : 300;
    }

    // ---------- הכנת הקובץ ----------

    interface Progress {
        void at(int done, int total);
    }

    static void writeRaster(Layout lay, List<Integer> seq, Caps caps, File out, Progress pr) throws IOException {
        Settings s = lay.s;
        boolean color = s.color && caps.color;
        float dpi = caps.dpi;
        int w = Math.round(lay.wp / 72f * dpi), h = Math.round(lay.hp / 72f * dpi);
        int bpp = color ? 3 : 1;
        int bandH = Math.max(32, Math.min(h, 40_000_000 / (w * 4)));
        Bitmap band = Bitmap.createBitmap(w, bandH, Bitmap.Config.ARGB_8888);
        int[] row = new int[w];
        byte[] line = new byte[w * bpp];
        int[] lut = s.lut();
        boolean duplex = s.duplex.equals("long") || s.duplex.equals("short");
        int dmode = !duplex ? 0 : s.duplex.equals("short") ? 2 : 1;
        String sizeName = s.paperName == null || s.paperName.isEmpty() ? null : s.paperName;
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 1 << 16)) {
            Raster r = new Raster(os, "image/urf".equals(caps.format) ? Raster.URF : Raster.PWG, seq.size());
            for (int i = 0; i < seq.size(); i++) {
                int idx = seq.get(i);
                int back = (duplex && i % 2 == 1) ? (dmode == 1 ? caps.backMode : (caps.backMode == 1 ? 0 : caps.backMode == 2 ? 1 : 0)) : 0;
                if (s.duplex.equals("manual") && s.manualSide == 2 && s.flipBack) back = 1;
                r.startPage(w, h, (int) dpi, color, lay.wp, lay.hp, sizeName, dmode, s.quality, seq.size());
                for (int top = 0; top < h; top += bandH) {
                    int rows = Math.min(bandH, h - top);
                    if (idx < 0) band.eraseColor(0xFFFFFFFF);
                    else lay.drawSheet(idx, band, top, dpi, true, back);
                    for (int y = 0; y < rows; y++) {
                        band.getPixels(row, 0, w, 0, y, w, 1);
                        if (color) {
                            for (int x = 0, o = 0; x < w; x++) {
                                int c = row[x];
                                line[o++] = (byte) lut[(c >> 16) & 0xFF];
                                line[o++] = (byte) lut[(c >> 8) & 0xFF];
                                line[o++] = (byte) lut[c & 0xFF];
                            }
                        } else {
                            for (int x = 0; x < w; x++) {
                                int c = row[x];
                                line[x] = (byte) lut[(((c >> 16) & 0xFF) * 299 + ((c >> 8) & 0xFF) * 587 + (c & 0xFF) * 114) / 1000];
                            }
                        }
                        r.writeLine(line);
                    }
                }
                r.endPage();
                if (pr != null) pr.at(i + 1, seq.size());
            }
        } finally {
            band.recycle();
        }
    }

    /** קובץ PDF של הדפים (לשמירה, שיתוף, או מדפסת שמקבלת רק PDF). */
    static void writePdf(Layout lay, List<Integer> seq, File out, int dpi, Progress pr) throws IOException {
        Settings s = lay.s;
        PdfDocument pdf = new PdfDocument();
        int pw = Math.round(lay.wp), ph = Math.round(lay.hp);
        int w = Math.round(lay.wp / 72f * dpi), h = Math.round(lay.hp / 72f * dpi);
        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (!s.color) {
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(0);
            paint.setColorFilter(new ColorMatrixColorFilter(cm));
        }
        int[] lut = s.lut();
        boolean adjust = s.darkness != 0;
        int[] px = adjust ? new int[w] : null;
        try {
            for (int i = 0; i < seq.size(); i++) {
                PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(pw, ph, i + 1).create());
                int idx = seq.get(i);
                if (idx >= 0) {
                    lay.drawSheet(idx, bm, 0, dpi, true, (s.duplex.equals("manual") && s.manualSide == 2 && s.flipBack) ? 1 : 0);
                    if (adjust) {
                        for (int y = 0; y < h; y++) {
                            bm.getPixels(px, 0, w, 0, y, w, 1);
                            for (int x = 0; x < w; x++) {
                                int c = px[x];
                                px[x] = 0xFF000000 | (lut[(c >> 16) & 0xFF] << 16) | (lut[(c >> 8) & 0xFF] << 8) | lut[c & 0xFF];
                            }
                            bm.setPixels(px, 0, w, 0, y, w, 1);
                        }
                    }
                    Canvas c = page.getCanvas();
                    c.drawBitmap(bm, new Rect(0, 0, w, h), new Rect(0, 0, pw, ph), paint);
                }
                pdf.finishPage(page);
                if (pr != null) pr.at(i + 1, seq.size());
            }
            try (OutputStream os = new FileOutputStream(out)) { pdf.writeTo(os); }
        } finally {
            pdf.close();
            bm.recycle();
        }
    }

    // ---------- שליחה ----------

    private static void attrs(Ipp.Req r, Settings s, Caps c, boolean minimal) {
        r.group(Ipp.G_JOB);
        if (!minimal && c.sides.size() > 0) {
            String side = s.duplex.equals("long") ? "two-sided-long-edge" : s.duplex.equals("short") ? "two-sided-short-edge" : "one-sided";
            if (c.sides.contains(side)) r.str(Ipp.T_KEYWORD, "sides", side);
        }
        if (!minimal && c.colorModes.size() > 0) {
            String cm = s.color && c.color ? "color" : "monochrome";
            if (c.colorModes.contains(cm)) r.str(Ipp.T_KEYWORD, "print-color-mode", cm);
        }
        if (!minimal && c.qualities.contains(s.quality)) r.integer(Ipp.T_ENUM, "print-quality", s.quality);
        boolean custom = s.paperName == null || s.paperName.isEmpty() || (!c.media.isEmpty() && !c.media.contains(s.paperName));
        boolean typed = !s.mediaType.isEmpty() && c.mediaTypes.contains(s.mediaType);
        if (!minimal && (custom || typed)) {
            r.beginCollection("media-col")
                    .memberBeginCollection("media-size")
                    .memberInt("x-dimension", Math.round(s.paperW * 100))
                    .memberInt("y-dimension", Math.round(s.paperH * 100))
                    .endCollection();
            if (typed) r.memberKeyword("media-type", s.mediaType);
            r.endCollection();
        } else if (!custom) {
            r.str(Ipp.T_KEYWORD, "media", s.paperName);
        }
    }

    private static Ipp.Req request(String uri, Settings s, Caps c, String format, boolean minimal) {
        Ipp.Req r = Ipp.Req.standard(c.version, Ipp.OP_PRINT_JOB, uri)
                .str(Ipp.T_NAME, "requesting-user-name", "print-chacham")
                .str(Ipp.T_NAME, "job-name", s.jobName.isEmpty() ? "מסמך" : s.jobName)
                .str(Ipp.T_MIME, "document-format", format);
        attrs(r, s, c, minimal);
        return r;
    }

    volatile boolean cancelled = false;
    volatile int jobId = -1;
    volatile int printedTo = 0, totalSheets = 0;

    private String partial() {
        return printedTo > 0 && printedTo < totalSheets ? " (יצאו " + printedTo + " מתוך " + totalSheets + " דפים)" : "";
    }
    String uri;
    int version = 0x0200;

    /** הכנה, שליחה ומעקב. רץ ברקע. */
    void run(Doc doc, Settings s, String printerUri, File work, Listener l0) {
        uri = printerUri;
        // כל עדכון נושא כמה דפים כבר יצאו – כדי שאפשר יהיה להמשיך משם
        final Listener l = st -> {
            try { st.put("printed", printedTo); st.put("total", totalSheets); } catch (Exception ignored) {}
            l0.update(st);
        };
        File file = new File(work, "job.bin");
        try {
            say(l, "connect", "מתחבר למדפסת…", 0);
            Ipp.Resp pr = Ipp.getPrinterAttributes(uri, 12000, "all");
            if (!pr.ok()) throw new IOException(Ipp.statusText(pr.status));
            Caps c = caps(pr);
            version = c.version;
            if (c.format == null) throw new IOException("NOFORMAT");
            Layout lay = new Layout(doc, s);
            List<Integer> seq = lay.sequence();
            if (seq.isEmpty()) throw new IOException("לא נבחרו עמודים להדפסה");
            // מדפסות קטנות נתקעות לפעמים בקובץ ארוך – שולחים במנות של כמה דפים, ומחכים שכל מנה תצא לפני הבאה
            boolean pdf = c.format.equals("application/pdf");
            final int total = seq.size();
            // המדפסת מדפיסה תמיד את הדף הראשון של עבודה – לכן כל דף נשלח כעבודה קטנה משלו
            final int batch = pdf ? total : (s.duplex.equals("long") || s.duplex.equals("short") ? 2 : 1);
            final int skip = s.skip > 0 && s.skip < total ? s.skip : 0;
            final int chunks = (total - skip + batch - 1) / batch;
            totalSheets = total;
            printedTo = skip;
            // הדפסה קודמת שנקטעה עלולה לתפוס את המדפסת – מבטלים אותה לפני ששולחים
            List<Integer> old = Ipp.ourOpenJobs(uri, version);
            if (!old.isEmpty()) {
                say(l, "send", "מנקה הדפסה קודמת שנתקעה…", 0);
                for (int id : old) try { Ipp.cancelJob(uri, id, version); } catch (Exception ignored) {}
                Thread.sleep(3000);
            }
            if (cancelled) { say(l, "cancelled", "ההדפסה בוטלה", 0); return; }
            for (int ci0 = 0; ci0 < chunks; ci0++) {
                final int ci = ci0, from = skip + ci * batch, to = Math.min(total, from + batch);
                List<Integer> part = seq.subList(from, to);
                say(l, "prepare", chunks > 1 ? "מכין דפים " + (from + 1) + "–" + to + " מתוך " + total : "מכין את הדפים…", 0);
                Progress p = (d, t) -> say(l, "prepare", "מכין דף " + (from + d) + " מתוך " + total, d * 100 / t);
                if (pdf) writePdf(lay, part, file, 300, p);
                else writeRaster(lay, part, c, file, p);
                if (cancelled) { say(l, "cancelled", "ההדפסה בוטלה", 0); return; }
                say(l, "send", "שולח למדפסת…", 0);
                Ipp.Resp resp = null;
                for (int attempt = 0; attempt < 6; attempt++) {
                    boolean minimal = resp != null && (resp.status == 0x040B || resp.status == 0x0400);
                    // אחרי שהכל נשלח, המדפסת לפעמים לא עונה עד שהיא מסיימת – בינתיים מראים מה קורה בה (נייר, תקיעה, מכסה)
                    final boolean[] sentAll = {false}, waiting = {true};
                    final String puri = uri;
                    Thread poll = new Thread(() -> {
                        try {
                            while (waiting[0]) {
                                Thread.sleep(4000);
                                if (!waiting[0] || !sentAll[0]) continue;
                                try {
                                    Ipp.Resp pollResp = Ipp.getPrinterAttributes(puri, 5000, "printer-state", "printer-state-reasons");
                                    JSONObject o = new JSONObject();
                                    int st = pollResp.firstInt(Ipp.G_PRINTER, "printer-state", 0);
                                    o.put("stage", "send");
                                    o.put("pct", 100);
                                    o.put("waitEnd", true);
                                    o.put("reasons", android.text.TextUtils.join(",", strs(pollResp.merged(Ipp.G_PRINTER), "printer-state-reasons")));
                                    o.put("msg", st == 5 ? "המדפסת עצרה" : st == 3 ? "הכל נשלח – המדפסת סיימה להדפיס" : "הכל נשלח, המדפסת מדפיסה…");
                                    if (waiting[0]) emitJson(l, o);
                                } catch (Exception e) {
                                    JSONObject o = new JSONObject();
                                    o.put("stage", "send"); o.put("pct", 100); o.put("waitEnd", true);
                                    o.put("msg", "הכל נשלח – אין כרגע קשר עם המדפסת");
                                    if (waiting[0]) emitJson(l, o);
                                }
                            }
                        } catch (Exception ignored) {}
                    });
                    poll.setDaemon(true);
                    poll.start();
                    try {
                    try {
                    resp = Ipp.send(uri, request(uri, s, c, c.format, minimal).bytes(), file, 300000, new Ipp.Upload() {
                        public void at(long sent, long total) {
                            int pct = (int) (sent * 100 / Math.max(1, total));
                            if (pct >= 100) sentAll[0] = true;
                            String m = pct >= 100 ? (ci + 1 < chunks ? "חלק " + (ci + 1) + " נשלח, המדפסת מדפיסה…" : "הכל נשלח, המדפסת מסיימת…")
                                    : "שולח למדפסת… " + (chunks > 1 ? "חלק " + (ci + 1) + " מתוך " + chunks + " · " : "") + pct + "%" + (total > 1 ? " (בערך דף " + Math.min(total, from + 1 + (int) ((long) pct * (to - from) / 100)) + " מתוך " + total + ")" : "");
                            say(l, "send", m, pct);
                        }
                        public boolean abort() { return cancelled; }
                    });
                    } catch (IOException se) {
                        if (!Ipp.SENT.equals(se.getMessage())) throw se;
                        resp = null; // הכל נשלח והמדפסת לא ענתה – ממשיכים
                    }
                    } finally {
                        waiting[0] = false;
                        poll.interrupt();
                    }
                    if (resp == null) break;
                    if (resp.status == 0x0507 || resp.status == 0x0502) { // עסוקה
                        say(l, "send", "המדפסת עסוקה, מנסה שוב…", 0);
                        Thread.sleep(4000);
                        continue;
                    }
                    if ((resp.status == 0x040B || resp.status == 0x0400) && !minimal) continue;
                    break;
                }
                if (resp != null && !resp.ok()) throw new IOException(Ipp.statusText(resp.status));
                jobId = resp == null ? -1 : resp.firstInt(Ipp.G_JOB, "job-id", -1);
                if (!watch(l, ci + 1 == chunks, to, total)) return;
                printedTo = to;
            }
        } catch (InterruptedException e) {
            say(l, "cancelled", "ההדפסה בוטלה", 0);
        } catch (Exception e) {
            String msg = e.getMessage();
            if (Ipp.ABORT.equals(msg) || cancelled) {
                say(l, "cancelled", "ההדפסה בוטלה", 0);
            } else if (Ipp.SENT.equals(msg)) {
                say(l, "done", "נשלח למדפסת", 100);
            } else if (Ipp.STALL.equals(msg)) {
                emit(l, "error", "המדפסת הפסיקה לקבל את הדפים באמצע" + partial(), 0, "stall");
            } else if ("NOFORMAT".equals(msg)) {
                emit(l, "error", "המדפסת לא מקבלת הדפסה ישירה. נסה \"הדפסה דרך מערכת אנדרואיד\"", 0, "noformat");
            } else if (e instanceof java.net.SocketTimeoutException || e instanceof java.net.ConnectException
                    || e instanceof java.net.NoRouteToHostException || e instanceof java.net.UnknownHostException) {
                emit(l, "error", "אין חיבור למדפסת. ודא שהיא דולקת ושהטלפון באותה רשת Wi-Fi" + partial(), 0, printedTo > 0 ? "stall" : "network");
            } else {
                emit(l, "error", msg == null ? "תקלה לא ידועה" : msg, 0, "other");
            }
        } catch (OutOfMemoryError e) {
            emit(l, "error", "אין מספיק זיכרון. נסה פחות עמודים בכל פעם", 0, "memory");
        } finally {
            file.delete();
        }
    }

    /** מחכה שהעבודה תצא מהמדפסת. מחזיר false אם צריך לעצור את כל ההדפסה. */
    private boolean watch(Listener l, boolean last, int to, int total) throws InterruptedException {
        String partMsg = total > 1 ? "הודפסו " + to + " מתוך " + total : "נשלח למדפסת";
        if (jobId < 0) {
            if (last) say(l, "done", "נשלח למדפסת", 100);
            else { say(l, "printing", partMsg, to * 100 / total); Thread.sleep(1500); }
            return true;
        }
        long until = System.currentTimeMillis() + 15 * 60 * 1000;
        long lastMove = System.currentTimeMillis();
        int fails = 0, lastImp = -1, lastSt = -1;
        while (System.currentTimeMillis() < until) {
            if (cancelled) {
                try { Ipp.cancelJob(uri, jobId, version); } catch (Exception ignored) {}
                say(l, "cancelled", "ההדפסה בוטלה", 0);
                return false;
            }
            try {
                Ipp.Resp r = Ipp.getJob(uri, jobId, version);
                fails = 0;
                int st = r.firstInt(Ipp.G_JOB, "job-state", 0);
                int done = r.firstInt(Ipp.G_JOB, "job-impressions-completed", -1);
                if (done != lastImp || st != lastSt) { lastImp = done; lastSt = st; lastMove = System.currentTimeMillis(); }
                String printerReasons = "";
                try {
                    Ipp.Resp p = Ipp.getPrinterAttributes(uri, 6000, "printer-state", "printer-state-reasons");
                    printerReasons = android.text.TextUtils.join(",", strs(p.merged(Ipp.G_PRINTER), "printer-state-reasons"));
                } catch (Exception ignored) {}
                JSONObject o = new JSONObject();
                o.put("jobState", st);
                o.put("reasons", printerReasons);
                o.put("jobReasons", android.text.TextUtils.join(",", strs(r.merged(Ipp.G_JOB), "job-state-reasons")));
                if (st == 9) {
                    if (last) { o.put("stage", "done"); o.put("msg", "ההדפסה הסתיימה"); o.put("pct", 100); emitJson(l, o); }
                    else { o.put("stage", "printing"); o.put("msg", partMsg); emitJson(l, o); }
                    return true;
                }
                if (st == 7) { o.put("stage", "cancelled"); o.put("msg", "ההדפסה בוטלה" + partial()); emitJson(l, o); return false; }
                if (st == 8) { o.put("stage", "error"); o.put("msg", "המדפסת הפסיקה את ההדפסה" + partial()); emitJson(l, o); return false; }
                if (System.currentTimeMillis() - lastMove > 180000) {
                    try { Ipp.cancelJob(uri, jobId, version); } catch (Exception ignored) {}
                    o.put("stage", "error"); o.put("code", "stuckprint");
                    o.put("msg", "המדפסת נתקעה באמצע" + partial());
                    emitJson(l, o);
                    return false;
                }
                o.put("stage", st == 6 ? "stopped" : "printing");
                o.put("msg", st == 6 ? "המדפסת עצרה" : total > 1 ? "מדפיס דף " + to + " מתוך " + total + "…" : "מדפיס…");
                o.put("pct", Math.max(1, (to - 1) * 100 / total));
                emitJson(l, o);
            } catch (Exception e) {
                // חלק מהמדפסות מוחקות את העבודה מיד כשהיא מסתיימת
                if (++fails >= 3) {
                    if (last) say(l, "done", "נשלח למדפסת", 100);
                    else say(l, "printing", partMsg, to * 100 / total);
                    return true;
                }
            }
            Thread.sleep(2000);
        }
        if (last) say(l, "done", "נשלח למדפסת", 100);
        return true;
    }

    private static void say(Listener l, String stage, String msg, int pct) {
        emit(l, stage, msg, pct, null);
    }

    private static void emit(Listener l, String stage, String msg, int pct, String code) {
        try {
            JSONObject o = new JSONObject();
            o.put("stage", stage);
            o.put("msg", msg);
            o.put("pct", pct);
            if (code != null) o.put("code", code);
            l.update(o);
        } catch (Exception ignored) {}
    }

    private static void emitJson(Listener l, JSONObject o) {
        try { l.update(o); } catch (Exception ignored) {}
    }

    // ---------- המרת תכונות ל-JSON (למסך מידע) ----------

    static Object toJson(Object v) {
        if (v instanceof Map) {
            JSONObject o = new JSONObject();
            for (Object e : ((Map<?, ?>) v).entrySet()) {
                Map.Entry<?, ?> en = (Map.Entry<?, ?>) e;
                try { o.put(String.valueOf(en.getKey()), toJson(en.getValue())); } catch (Exception ignored) {}
            }
            return o;
        }
        if (v instanceof List) {
            JSONArray a = new JSONArray();
            for (Object x : (List<?>) v) a.put(toJson(x));
            return a;
        }
        return v;
    }

    static JSONObject printerJson(Ipp.Resp r) {
        JSONObject o = (JSONObject) toJson(r.merged(Ipp.G_PRINTER));
        try {
            Caps c = caps(r);
            JSONObject cj = new JSONObject();
            cj.put("format", c.format == null ? JSONObject.NULL : c.format);
            cj.put("dpi", c.dpi);
            cj.put("color", c.color);
            cj.put("duplex", c.duplex);
            cj.put("media", new JSONArray(c.media));
            cj.put("mediaTypes", new JSONArray(c.mediaTypes));
            cj.put("qualities", new JSONArray(c.qualities));
            o.put("_caps", cj);
        } catch (Exception ignored) {}
        return o;
    }
}
