package com.chaiapps.print;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** המסמך שנפתח: PDF, תמונות או טקסט – מפורק לרשימת עמודים שאפשר לצייר בכל גודל. */
final class Doc {

    static final float A4_W = 595.28f, A4_H = 841.89f;

    /** עמוד אחד. רוחב וגובה בנקודות (1/72 אינץ'). */
    static final class Page {
        Object src;
        int index;        // מספר העמוד בתוך ה-PDF
        float w, h;
        int lineStart, lineEnd; // לטקסט
        String label;     // שם הקובץ שממנו הגיע
        int srcIndex;     // מספר הקובץ ברשימה
        float[] cb;       // מלבן התוכן (שברים 0..1: שמאל, למעלה, ימין, למטה) – מחושב פעם אחת
    }

    /** מלבן התוכן של עמוד: איפה יש דיו בפועל, בלי השוליים הלבנים. */
    synchronized float[] contentBox(int idx) {
        Page p = pages.get(idx);
        if (p.cb != null) return p.cb;
        float[] r = {0, 0, 1, 1};
        try {
            int W = 220, H = Math.max(1, Math.round(W * p.h / p.w));
            Bitmap b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            b.eraseColor(0xFFFFFFFF);
            Canvas cv = new Canvas(b);
            Matrix m = new Matrix();
            m.postScale(W / p.w, W / p.w);
            draw(idx, b, cv, m, new Rect(0, 0, W, H), false);
            int[] px = new int[W * H];
            b.getPixels(px, 0, W, 0, 0, W, H);
            b.recycle();
            int x0 = W, y0 = H, x1 = -1, y1 = -1;
            for (int y = 0; y < H; y++)
                for (int x = 0; x < W; x++) {
                    int c = px[y * W + x];
                    int g = (((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255)) / 3;
                    if (g < 225) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; }
                }
            if (x1 >= x0 && y1 >= y0) r = new float[]{x0 / (float) W, y0 / (float) H, (x1 + 1) / (float) W, (y1 + 1) / (float) H};
            else r = null; // עמוד ריק
        } catch (Throwable ignored) {}
        p.cb = r == null ? new float[]{-1, -1, -1, -1} : r;
        return p.cb;
    }

    static final class PdfSrc {
        PdfRenderer r;
        ParcelFileDescriptor fd;
    }

    static final class ImgSrc {
        File f;
        int w, h, rot;
        Bitmap cache;
        int cacheSample;
    }

    static final class TextSrc {
        StaticLayout layout;
        float margin, contentW;
    }

    final List<Page> pages = new ArrayList<>();
    /** פרטי כל קובץ: שם מלא, סוג, גודל בבתים */
    final List<String[]> files = new ArrayList<>();
    final List<Object> sources = new ArrayList<>();
    String name = "מסמך";
    int jobsUsing = 0;
    boolean closeWhenFree = false;

    // ---------- טעינה ----------

    static Doc load(Context ctx, List<Uri> uris) throws IOException {
        Doc d = new Doc();
        ContentResolver cr = ctx.getContentResolver();
        File dir = new File(ctx.getCacheDir(), "docs");
        if (!dir.exists()) dir.mkdirs();
        int k = 0;
        List<String> names = new ArrayList<>();
        for (Uri u : uris) {
            String nm = displayName(cr, u);
            String mime = cr.getType(u);
            File f = new File(dir, System.currentTimeMillis() + "_" + (k++));
            try (InputStream in = cr.openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                if (in == null) throw new IOException("לא ניתן לפתוח את " + nm);
                copy(in, out);
            }
            d.addFile(f, mime, nm);
            names.add(nm);
        }
        if (d.pages.isEmpty()) throw new IOException("לא נמצאו עמודים להדפסה");
        d.name = names.size() == 1 ? stripExt(names.get(0)) : names.size() + " קבצים";
        return d;
    }

    /** טוען רשימת מקורות: Uri של קובץ, או String[]{טקסט, כותרת}. */
    static Doc loadSources(Context ctx, List<Object> srcs) throws IOException {
        Doc d = new Doc();
        ContentResolver cr = ctx.getContentResolver();
        File dir = new File(ctx.getCacheDir(), "docs");
        if (!dir.exists()) dir.mkdirs();
        List<String> names = new ArrayList<>();
        for (int k = 0; k < srcs.size(); k++) {
            Object o = srcs.get(k);
            int before = d.pages.size();
            String nm;
            if (o instanceof String[]) {
                String[] t = (String[]) o;
                nm = t[1];
                d.addText(t[0], nm);
                d.files.add(new String[]{nm, "text/plain", String.valueOf(t[0].getBytes(java.nio.charset.StandardCharsets.UTF_8).length)});
            } else {
                Uri u = (Uri) o;
                nm = displayName(cr, u);
                File f = new File(dir, System.currentTimeMillis() + "_" + k);
                try (InputStream in = cr.openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                    if (in == null) throw new IOException("לא ניתן לפתוח את " + nm);
                    copy(in, out);
                } catch (SecurityException e) {
                    throw new IOException("אין הרשאה לפתוח שוב את " + nm + " – בחר אותו מחדש");
                }
                d.addFile(f, cr.getType(u), nm);
                d.files.add(new String[]{nm, cr.getType(u) == null ? "" : cr.getType(u), String.valueOf(f.length())});
            }
            for (int i = before; i < d.pages.size(); i++) d.pages.get(i).srcIndex = k;
            names.add(stripExt(nm));
        }
        if (d.pages.isEmpty()) throw new IOException("לא נמצאו עמודים להדפסה");
        d.name = names.size() == 1 ? names.get(0) : names.get(0) + " ועוד " + (names.size() - 1);
        return d;
    }

    static Doc fromText(String text, String title) {
        Doc d = new Doc();
        d.addText(text, title);
        d.name = title;
        return d;
    }

    static Doc fromPdfFile(File f, String title) throws IOException {
        Doc d = new Doc();
        d.addPdf(f, title);
        d.name = title;
        return d;
    }

    private void addFile(File f, String mime, String nm) throws IOException {
        String low = nm.toLowerCase(java.util.Locale.ROOT);
        byte[] head = new byte[8];
        int hn;
        try (InputStream in = new FileInputStream(f)) { hn = in.read(head); }
        boolean isPdf = (mime != null && mime.contains("pdf")) || low.endsWith(".pdf")
                || (hn >= 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F');
        if (isPdf) { addPdf(f, nm); return; }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth > 0 && o.outHeight > 0) { addImage(f, o.outWidth, o.outHeight, nm); return; }
        boolean isText = (mime != null && mime.startsWith("text/")) || low.endsWith(".txt") || low.endsWith(".csv");
        if (isText) { addText(readText(f), nm); return; }
        if (low.endsWith(".doc") || low.endsWith(".docx") || low.endsWith(".xls") || low.endsWith(".xlsx")
                || low.endsWith(".ppt") || low.endsWith(".pptx") || (mime != null && mime.contains("officedocument")))
            throw new IOException("קובץ אופיס (" + nm + ") – פתח אותו בוורד/גוגל דוקס, בחר \"שתף ← PDF\" ושלח לכאן");
        throw new IOException("סוג הקובץ לא נתמך: " + nm);
    }

    private void addPdf(File f, String nm) throws IOException {
        PdfSrc s = new PdfSrc();
        s.fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            s.r = new PdfRenderer(s.fd);
        } catch (SecurityException e) {
            s.fd.close();
            throw new IOException("הקובץ " + nm + " נעול בסיסמה");
        } catch (IOException e) {
            s.fd.close();
            throw new IOException("הקובץ " + nm + " פגום או לא נתמך");
        }
        sources.add(s);
        for (int i = 0; i < s.r.getPageCount(); i++) {
            PdfRenderer.Page p = s.r.openPage(i);
            Page pg = new Page();
            pg.src = s;
            pg.index = i;
            pg.w = p.getWidth();
            pg.h = p.getHeight();
            pg.label = nm;
            p.close();
            pages.add(pg);
        }
    }

    private void addImage(File f, int w, int h, String nm) {
        ImgSrc s = new ImgSrc();
        s.f = f;
        try {
            android.media.ExifInterface ex = new android.media.ExifInterface(f.getPath());
            int or = ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            s.rot = or == 6 ? 90 : or == 3 ? 180 : or == 8 ? 270 : 0;
        } catch (Exception ignored) {}
        s.w = (s.rot % 180 == 0) ? w : h;
        s.h = (s.rot % 180 == 0) ? h : w;
        sources.add(s);
        Page pg = new Page();
        pg.src = s;
        pg.w = s.w * 72f / 150f;
        pg.h = s.h * 72f / 150f;
        pg.label = nm;
        pages.add(pg);
    }

    private void addText(String text, String nm) {
        TextSrc s = new TextSrc();
        s.margin = 50;
        s.contentW = A4_W - 2 * s.margin;
        TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextSize(12);
        tp.setColor(0xFF000000);
        s.layout = StaticLayout.Builder.obtain(text, 0, text.length(), tp, (int) s.contentW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setLineSpacing(0, 1.3f)
                .setIncludePad(true)
                .build();
        sources.add(s);
        float contentH = A4_H - 2 * s.margin;
        int lines = s.layout.getLineCount();
        int start = 0;
        while (start < lines) {
            float top = s.layout.getLineTop(start);
            int end = start;
            while (end < lines && s.layout.getLineBottom(end) - top <= contentH) end++;
            if (end == start) end = start + 1;
            Page pg = new Page();
            pg.src = s;
            pg.w = A4_W;
            pg.h = A4_H;
            pg.lineStart = start;
            pg.lineEnd = end;
            pg.label = nm;
            pages.add(pg);
            start = end;
        }
        if (lines == 0) {
            Page pg = new Page();
            pg.src = s; pg.w = A4_W; pg.h = A4_H; pg.label = nm;
            pages.add(pg);
        }
    }

    // ---------- ציור ----------

    /**
     * מצייר עמוד לתוך bitmap.
     * @param m    המרה מנקודות העמוד לפיקסלים של ה-bitmap
     * @param clip האזור המותר (בפיקסלים של ה-bitmap)
     */
    synchronized void draw(int idx, Bitmap target, Canvas canvas, Matrix m, Rect clip, boolean forPrint) {
        Page p = pages.get(idx);
        if (p.src instanceof PdfSrc) {
            PdfRenderer.Page rp = ((PdfSrc) p.src).r.openPage(p.index);
            try {
                rp.render(target, clip, m, forPrint ? PdfRenderer.Page.RENDER_MODE_FOR_PRINT : PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            } finally {
                rp.close();
            }
        } else if (p.src instanceof ImgSrc) {
            ImgSrc s = (ImgSrc) p.src;
            float[] v = new float[9];
            m.getValues(v);
            float scale = (float) Math.sqrt(Math.abs(v[0] * v[4] - v[1] * v[3])); // פיקסלים לנקודה
            float needW = p.w * scale;
            Bitmap bm = image(s, needW);
            if (bm == null) return;
            Matrix im = new Matrix();
            // תמונה (לפני סיבוב) → מלבן העמוד
            int bw = bm.getWidth(), bh = bm.getHeight();
            im.postTranslate(-bw / 2f, -bh / 2f);
            im.postRotate(s.rot);
            float rw = (s.rot % 180 == 0) ? bw : bh;
            im.postScale(p.w / rw, p.w / rw);
            im.postTranslate(p.w / 2f, p.h / 2f);
            im.postConcat(m);
            canvas.save();
            canvas.clipRect(clip);
            canvas.drawBitmap(bm, im, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
            canvas.restore();
        } else if (p.src instanceof TextSrc) {
            TextSrc s = (TextSrc) p.src;
            if (s.layout.getLineCount() == 0) return;
            float top = s.layout.getLineTop(p.lineStart);
            float bottom = s.layout.getLineTop(Math.min(p.lineEnd, s.layout.getLineCount()));
            if (p.lineEnd >= s.layout.getLineCount()) bottom = s.layout.getHeight();
            canvas.save();
            canvas.clipRect(clip);
            canvas.concat(m);
            canvas.translate(s.margin, s.margin - top);
            canvas.clipRect(-s.margin, top, s.contentW + s.margin, bottom);
            s.layout.draw(canvas);
            canvas.restore();
        }
    }

    /** תמונה מוקטנת לגודל הדרוש (חוסך זיכרון). */
    private static Bitmap image(ImgSrc s, float needW) {
        int sample = 1;
        while (s.w / (sample * 2) >= needW && s.w / (sample * 2) > 0) sample *= 2;
        // הגבלת זיכרון: עד ~24 מגה-פיקסל
        while ((long) (s.w / sample) * (s.h / sample) > 24_000_000L) sample *= 2;
        if (s.cache != null && !s.cache.isRecycled() && s.cacheSample <= sample) return s.cache;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bm;
        try {
            bm = BitmapFactory.decodeFile(s.f.getPath(), o);
        } catch (OutOfMemoryError e) {
            o.inSampleSize = sample * 2;
            bm = BitmapFactory.decodeFile(s.f.getPath(), o);
        }
        if (s.cache != null && s.cache != bm) s.cache.recycle();
        s.cache = bm;
        s.cacheSample = o.inSampleSize;
        return bm;
    }

    /** תמונה ממוזערת של עמוד – לבחירת עמודים. */
    Bitmap thumb(int idx, int widthPx) {
        Page p = pages.get(idx);
        float s = widthPx / p.w;
        int h = Math.max(1, Math.round(p.h * s));
        Bitmap b = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888);
        b.eraseColor(0xFFFFFFFF);
        Matrix m = new Matrix();
        m.setScale(s, s);
        draw(idx, b, new Canvas(b), m, new Rect(0, 0, widthPx, h), false);
        return b;
    }

    synchronized void close() {
        for (Object o : sources) {
            try {
                if (o instanceof PdfSrc) { ((PdfSrc) o).r.close(); ((PdfSrc) o).fd.close(); }
                if (o instanceof ImgSrc && ((ImgSrc) o).cache != null) ((ImgSrc) o).cache.recycle();
            } catch (Exception ignored) {}
        }
        sources.clear();
    }

    // ---------- עזרים ----------

    static String displayName(ContentResolver cr, Uri u) {
        String nm = null;
        try (Cursor c = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) nm = c.getString(0);
        } catch (Exception ignored) {}
        if (nm == null) nm = u.getLastPathSegment();
        return nm == null ? "קובץ" : nm;
    }

    static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    /** קורא טקסט – UTF-8, ואם לא מצליח: קידוד עברית ישן (Windows-1255). */
    static String readText(File f) throws IOException {
        byte[] all;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            copy(in, bo);
            all = bo.toByteArray();
        }
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            String s = dec.decode(ByteBuffer.wrap(all)).toString();
            return s.startsWith("﻿") ? s.substring(1) : s;
        } catch (Exception e) {
            try { return new String(all, Charset.forName("windows-1255")); }
            catch (Exception e2) { return new String(all, StandardCharsets.ISO_8859_1); }
        }
    }
}
