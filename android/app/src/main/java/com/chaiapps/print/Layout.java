package com.chaiapps.print;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import java.util.ArrayList;
import java.util.List;

/** סידור העמודים על הדפים: כמה עמודים בדף, כיוון, קנה מידה, שוליים, עותקים ודו-צדדי. */
final class Layout {

    static float mm2pt(float mm) { return mm * 72f / 25.4f; }

    /** משבצת אחת בדף: איזה עמוד ואיפה (בנקודות, ביחס לדף ה"לוגי"). */
    static final class Cell {
        int page;
        RectF rect;
    }

    /** דף נייר אחד. landscape = התוכן מסובב 90° על הנייר. */
    static final class Sheet {
        boolean landscape;
        final List<Cell> cells = new ArrayList<>();
    }

    final Settings s;
    final Doc doc;
    final float wp, hp;    // מידות הנייר בנקודות
    final List<Sheet> sheets = new ArrayList<>();

    Layout(Doc doc, Settings s) {
        this.doc = doc;
        this.s = s;
        wp = mm2pt(s.paperW);
        hp = mm2pt(s.paperH);
        build();
    }

    private static int[][] grids(int n) {
        switch (n) {
            case 2: return new int[][]{{2, 1}, {1, 2}};
            case 4: return new int[][]{{2, 2}};
            case 6: return new int[][]{{3, 2}, {2, 3}};
            case 8: return new int[][]{{4, 2}, {2, 4}};
            case 9: return new int[][]{{3, 3}};
            case 16: return new int[][]{{4, 4}};
            default: return new int[][]{{1, 1}};
        }
    }

    private void build() {
        float m = mm2pt(s.margin);
        float gap = s.nup > 1 ? mm2pt(3) : 0;
        int[] pg = s.pages;
        if (pg.length == 0) return;
        if (s.nup <= 1) {
            for (int p : pg) {
                Doc.Page dp = doc.pages.get(p);
                boolean land;
                if (s.orientation.equals("landscape")) land = true;
                else if (s.orientation.equals("portrait")) land = false;
                else land = (dp.w > dp.h) != (wp > hp);
                Sheet sh = new Sheet();
                sh.landscape = land;
                float wl = land ? hp : wp, hl = land ? wp : hp;
                Cell c = new Cell();
                c.page = p;
                c.rect = new RectF(m, m, wl - m, hl - m);
                sh.cells.add(c);
                sheets.add(sh);
            }
            return;
        }
        Doc.Page ref = doc.pages.get(pg[0]);
        float best = -1;
        boolean bestLand = false;
        int bc = 1, br = 1;
        for (int li = 0; li < 2; li++) {
            boolean land = li == 1;
            if (s.orientation.equals("landscape") && !land) continue;
            if (s.orientation.equals("portrait") && land) continue;
            float wl = land ? hp : wp, hl = land ? wp : hp;
            for (int[] g : grids(s.nup)) {
                float cw = (wl - 2 * m - (g[0] - 1) * gap) / g[0];
                float ch = (hl - 2 * m - (g[1] - 1) * gap) / g[1];
                float fit = Math.min(cw / ref.w, ch / ref.h);
                if (fit > best + 1e-4f) { best = fit; bestLand = land; bc = g[0]; br = g[1]; }
            }
        }
        float wl = bestLand ? hp : wp, hl = bestLand ? wp : hp;
        float cw = (wl - 2 * m - (bc - 1) * gap) / bc;
        float ch = (hl - 2 * m - (br - 1) * gap) / br;
        int per = bc * br;
        for (int i = 0; i < pg.length; i += per) {
            Sheet sh = new Sheet();
            sh.landscape = bestLand;
            for (int k = 0; k < per && i + k < pg.length; k++) {
                int row = k / bc, col = k % bc;
                if (s.rtl) col = bc - 1 - col;
                Cell c = new Cell();
                c.page = pg[i + k];
                float x = m + col * (cw + gap), y = m + row * (ch + gap);
                c.rect = new RectF(x, y, x + cw, y + ch);
                sh.cells.add(c);
            }
            sheets.add(sh);
        }
    }

    // ---------- סדר ההדפסה ----------

    /** רשימת הדפים לשליחה, לפי עותקים / הפוך / דו-צדדי. -1 = דף ריק. */
    List<Integer> sequence() {
        List<Integer> base = new ArrayList<>();
        for (int i = 0; i < sheets.size(); i++) base.add(i);
        if (s.reverse) java.util.Collections.reverse(base);
        boolean auto = s.duplex.equals("long") || s.duplex.equals("short");
        boolean manual = s.duplex.equals("manual");
        if ((auto || manual) && base.size() % 2 == 1) base.add(-1); // כל עותק מתחיל בדף חדש
        List<Integer> all = new ArrayList<>();
        if (auto || manual) {
            // עותקים לפי זוגות (פנים+גב)
            int leaves = base.size() / 2;
            if (s.collate) {
                for (int c = 0; c < s.copies; c++) all.addAll(base);
            } else {
                for (int l = 0; l < leaves; l++)
                    for (int c = 0; c < s.copies; c++) { all.add(base.get(2 * l)); all.add(base.get(2 * l + 1)); }
            }
        } else if (s.collate) {
            for (int c = 0; c < s.copies; c++) all.addAll(base);
        } else {
            for (int b : base) for (int c = 0; c < s.copies; c++) all.add(b);
        }
        if (!manual) return all;
        List<Integer> side = new ArrayList<>();
        for (int i = s.manualSide == 2 ? 1 : 0; i < all.size(); i += 2) side.add(all.get(i));
        if (s.manualSide == 2 && s.manualReverse) java.util.Collections.reverse(side);
        return side;
    }

    /** כמה דפי נייר יצאו בסך הכול. */
    int paperCount() {
        int n = sheets.size();
        if (s.duplex.equals("none")) return n * s.copies;
        return ((n + 1) / 2) * s.copies;
    }

    // ---------- ציור ----------

    /** המרה מהדף הלוגי (נקודות) לפיקסלים על הנייר. */
    Matrix sheetMatrix(Sheet sh, float dpi, int bandTop, int backMode) {
        Matrix m = new Matrix();
        if (sh.landscape) { m.postRotate(90); m.postTranslate(wp, 0); }
        if (backMode == 1) { m.postRotate(180, wp / 2f, hp / 2f); }
        else if (backMode == 2) { m.postScale(1, -1, wp / 2f, hp / 2f); }
        m.postScale(dpi / 72f, dpi / 72f);
        m.postTranslate(0, -bandTop);
        return m;
    }

    /** קנה המידה שבו העמוד נכנס בדיוק למשבצת ("התאם לדף"). */
    private float fitOf(Cell c) {
        Doc.Page p = doc.pages.get(c.page);
        return Math.min(c.rect.width() / p.w, c.rect.height() / p.h);
    }

    /** קנה המידה בפועל לפי ההגדרה שנבחרה. */
    private float scaleOf(Cell c) {
        Doc.Page p = doc.pages.get(c.page);
        float fit = fitOf(c);
        switch (s.scale) {
            case "fill": return Math.max(c.rect.width() / p.w, c.rect.height() / p.h);
            case "actual": return 1f;
            case "custom": return fit * s.scalePct / 100f;
            default: return fit;
        }
    }

    /**
     * מידות התוכן בדף נתון: רוחב וגובה (מ"מ) במצב "התאם לדף", והאחוז בפועל ביחס אליו.
     * משמש את המסך לקביעת גודל חופשי במ"מ ובצביטה.
     */
    float[] fitInfo(int idx) {
        if (idx < 0 || idx >= sheets.size() || sheets.get(idx).cells.isEmpty()) return null;
        Cell c = sheets.get(idx).cells.get(0);
        Doc.Page p = doc.pages.get(c.page);
        float fit = fitOf(c);
        if (fit <= 0) return null;
        float k = 25.4f / 72f;
        return new float[]{p.w * fit * k, p.h * fit * k, scaleOf(c) / fit * 100f};
    }

    /** המרה מעמוד המקור למשבצת (בנקודות הדף הלוגי). */
    Matrix cellMatrix(Cell c) {
        Doc.Page p = doc.pages.get(c.page);
        float sc = scaleOf(c);
        Matrix m = new Matrix();
        m.postTranslate(-p.w / 2f, -p.h / 2f);
        m.postScale(sc, sc);
        m.postTranslate(c.rect.centerX(), c.rect.centerY());
        return m;
    }

    /** מצייר רצועה של דף (או את כולו) לתוך band. */
    void drawSheet(int idx, Bitmap band, int bandTop, float dpi, boolean forPrint, int backMode) {
        band.eraseColor(0xFFFFFFFF);
        if (idx < 0 || idx >= sheets.size()) return;
        Sheet sh = sheets.get(idx);
        Canvas cv = new Canvas(band);
        Matrix sm = sheetMatrix(sh, dpi, bandTop, backMode);
        Rect bounds = new Rect(0, 0, band.getWidth(), band.getHeight());
        for (Cell c : sh.cells) {
            Matrix m = cellMatrix(c);
            m.postConcat(sm);
            RectF r = new RectF(c.rect);
            sm.mapRect(r);
            Rect clip = new Rect((int) Math.floor(r.left), (int) Math.floor(r.top), (int) Math.ceil(r.right), (int) Math.ceil(r.bottom));
            if (!clip.intersect(bounds)) continue;
            try {
                doc.draw(c.page, band, cv, m, clip, forPrint);
            } catch (Exception ignored) {}
            if (s.border) {
                Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
                bp.setStyle(Paint.Style.STROKE);
                bp.setColor(0xFF555555);
                bp.setStrokeWidth(Math.max(1f, dpi / 200f));
                RectF br = new RectF(c.rect);
                sm.mapRect(br);
                cv.drawRect(br, bp);
            }
        }
    }

    /** תצוגה מקדימה של דף שלם ברוחב נתון. */
    Bitmap preview(int idx, int widthPx) {
        float dpi = widthPx * 72f / wp;
        int h = Math.max(1, Math.round(hp * dpi / 72f));
        Bitmap b = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888);
        drawSheet(idx, b, 0, dpi, false, 0);
        int[] lut = s.lut();
        int[] px = new int[widthPx * h];
        b.getPixels(px, 0, widthPx, 0, 0, widthPx, h);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, bl = c & 0xFF;
            if (!s.color) {
                int y = lut[(r * 299 + g * 587 + bl * 114) / 1000];
                px[i] = 0xFF000000 | (y << 16) | (y << 8) | y;
            } else {
                px[i] = 0xFF000000 | (lut[r] << 16) | (lut[g] << 8) | lut[bl];
            }
        }
        b.setPixels(px, 0, widthPx, 0, 0, widthPx, h);
        return b;
    }
}
