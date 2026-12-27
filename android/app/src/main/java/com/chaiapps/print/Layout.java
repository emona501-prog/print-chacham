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
        int k;      // מספר המשבצת בדף
        float lw, lh; // מידות הדף כפי שהוא מוצג ישר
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

    /** הסידור הטוב ביותר ל-n משבצות עבור עמוד נתון: {עמודות, שורות, לרוחב(0/1)}. */
    private int[] bestGrid(int n, Doc.Page ref, float m, float gap) {
        float best = -1;
        int bc = 1, br = n, bl = 0, bEmpty = Integer.MAX_VALUE;
        for (int li = 0; li < 2; li++) {
            boolean land = li == 1;
            if (s.orientation.equals("landscape") && !land) continue;
            if (s.orientation.equals("portrait") && land) continue;
            float wl = land ? hp : wp, hl = land ? wp : hp;
            for (int cols = 1; cols <= n; cols++) {
                int rows = (n + cols - 1) / cols;
                float cw = (wl - 2 * m - (cols - 1) * gap) / cols;
                float ch = (hl - 2 * m - (rows - 1) * gap) / rows;
                if (cw <= 0 || ch <= 0) continue;
                float fit = Math.min(cw / ref.w, ch / ref.h);
                int empty = cols * rows - n;
                if (fit > best * 1.001f || (fit > best * 0.999f && empty < bEmpty)) {
                    best = fit; bc = cols; br = rows; bl = li; bEmpty = empty;
                }
            }
        }
        return new int[]{bc, br, bl};
    }

    private Sheet gridSheet(int[] g, float m, float gap, int[] pages, int from, int count, boolean rtl) {
        boolean land = g[2] == 1;
        float wl = land ? hp : wp, hl = land ? wp : hp;
        float cw = (wl - 2 * m - (g[0] - 1) * gap) / g[0];
        float ch = (hl - 2 * m - (g[1] - 1) * gap) / g[1];
        Sheet sh = new Sheet();
        sh.landscape = land;
        for (int k = 0; k < count; k++) {
            int row = k / g[0], col = k % g[0];
            if (rtl) col = g[0] - 1 - col;
            Cell c = new Cell();
            c.page = pages.length == 1 ? pages[0] : pages[from + k];
            float x = m + col * (cw + gap), y = m + row * (ch + gap);
            c.rect = new RectF(x, y, x + cw, y + ch);
            sh.cells.add(c);
        }
        return sh;
    }

    /** קובץ א' מקדימה וקובץ ב' מאחור: כמה דפים יש בכל צד (‎-1 = מצב רגיל). */
    int frontCount = -1, backCount = -1;
    /** זוגות פנים/גב לפי המיקום המקורי בקבצים (גם כשמסירים עמודים). null = לפי הסדר */
    private List<int[]> leafPairs = null;

    private List<int[]> fbPairs() {
        if (leafPairs != null) return leafPairs;
        List<int[]> out = new ArrayList<>();
        int n = Math.max(frontCount, backCount);
        for (int i = 0; i < n; i++) out.add(new int[]{i < frontCount ? i : -1, i < backCount ? frontCount + i : -1});
        return out;
    }

    boolean frontBack() { return frontCount >= 0; }

    private void build() {
        int[] pg = s.pages;
        if (pg.length == 0) return;
        if (s.makeBooklet && !s.frontBack) { buildBooklet(pg); return; }
        if (s.frontBack && !s.duplex.equals("none")) {
            // הקובץ של העמוד הראשון שנבחר = צד קדמי; כל השאר = צד אחורי
            int first = doc.pages.get(pg[0]).srcIndex;
            List<Integer> a = new ArrayList<>(), b = new ArrayList<>();
            for (int p : pg) (doc.pages.get(p).srcIndex == first ? a : b).add(p);
            if (!b.isEmpty() && s.nup <= 1) {
                // כל דף נייר שומר על הזוג המקורי שלו: עמוד n של קובץ א' עם עמוד n של קובץ ב'.
                // הסרת עמוד משאירה את הצד שלו ריק, ודף נייר נעלם רק כששני הצדדים שלו הוסרו.
                List<Integer> aAll = new ArrayList<>(), bAll = new ArrayList<>();
                for (int i = 0; i < doc.pages.size(); i++) (doc.pages.get(i).srcIndex == first ? aAll : bAll).add(i);
                if (s.fbSwap) { List<Integer> t = aAll; aAll = bAll; bAll = t; }
                if (s.fbBackRev) java.util.Collections.reverse(bAll);
                java.util.Set<Integer> sel = new java.util.HashSet<>();
                for (int p : pg) sel.add(p);
                List<Integer> fr = new ArrayList<>(), bk = new ArrayList<>();
                List<int[]> raw = new ArrayList<>();
                int n = Math.max(aAll.size(), bAll.size());
                for (int i = 0; i < n; i++) {
                    int f = i < aAll.size() && sel.contains(aAll.get(i)) ? aAll.get(i) : -1;
                    int k = i < bAll.size() && sel.contains(bAll.get(i)) ? bAll.get(i) : -1;
                    if (f < 0 && k < 0) continue;
                    if (f >= 0) fr.add(f);
                    if (k >= 0) bk.add(k);
                    raw.add(new int[]{f, k});
                }
                buildFor(toArr(fr));
                frontCount = sheets.size();
                buildFor(toArr(bk));
                backCount = sheets.size() - frontCount;
                leafPairs = new ArrayList<>();
                int fi = 0, bi = 0;
                for (int[] r : raw) leafPairs.add(new int[]{r[0] >= 0 ? fi++ : -1, r[1] >= 0 ? frontCount + bi++ : -1});
                return;
            }
            if (!b.isEmpty()) {
                if (s.fbSwap) { List<Integer> t = a; a = b; b = t; }
                if (s.fbBackRev) java.util.Collections.reverse(b);
                buildFor(toArr(a));
                frontCount = sheets.size();
                buildFor(toArr(b));
                backCount = sheets.size() - frontCount;
                return;
            }
        }
        buildFor(pg);
    }

    /**
     * קונטרס מקופל לפי התקן (PRINT-STANDARD.md): משלימים לכפולה של 4,
     * ובדף k: צד א׳ = שמאל 2k+1, ימין m−2k · צד ב׳ = שמאל m−2k−1, ימין 2k+2.
     * הדפים נבנים בזוגות: צד א׳ ואחריו צד ב׳ של אותו דף נייר.
     */
    private void buildBooklet(int[] pg) {
        int n = pg.length, mm = ((n + 3) / 4) * 4;
        boolean land = wp < hp;               // A4 לעומד → מסובבים לרוחב
        float wl = Math.max(wp, hp), hl = Math.min(wp, hp);
        if (s.trim) computeCrop(pg);
        // שוליים לפי התקן: בחוץ לפחות 6 מ"מ (המדפסת לא מדפיסה עד הקצה), ובצד הקיפול רווח רחב להידוק
        float m = mm2pt(Math.max(6f, s.margin)), gut = mm2pt(Math.max(7f, s.margin)), half = wl / 2;
        for (int k = 0; k < mm / 4; k++) {
            int[][] sides = {{2 * k + 1, mm - 2 * k}, {mm - 2 * k - 1, 2 * k + 2}};
            for (int[] sd : sides) {
                Sheet sh = new Sheet();
                sh.landscape = land;
                for (int h = 0; h < 2; h++) {
                    int num = s.bkLtr ? sd[1 - h] : sd[h];
                    if (num < 1 || num > n) continue; // עמוד ריק להשלמה
                    Cell c = new Cell();
                    c.page = pg[num - 1];
                    float x0 = h == 0 ? m : half + gut, x1 = h == 0 ? half - gut : wl - m;
                    c.rect = new RectF(x0, m, x1, hl - m);
                    sh.cells.add(c);
                }
                sheets.add(sh);
            }
        }
    }

    private static int[] toArr(List<Integer> l) {
        int[] r = new int[l.size()];
        for (int i = 0; i < r.length; i++) r[i] = l.get(i);
        return r;
    }

    private void buildFor(int[] pg) {
        float m = mm2pt(s.margin);
        float gap = s.nup > 1 ? mm2pt(3) : 0;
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
        if (s.repeat) {
            // הכפלה: כל עמוד מקבל דף משלו, ובו אותו עמוד חוזר nup פעמים
            for (int p : pg) {
                int[] g = bestGrid(s.nup, doc.pages.get(p), m, gap);
                sheets.add(gridSheet(g, m, gap, new int[]{p}, 0, s.nup, false));
            }
            return;
        }
        int[] g = bestGrid(s.nup, doc.pages.get(pg[0]), m, gap);
        int per = g[0] * g[1];
        for (int i = 0; i < pg.length; i += per)
            sheets.add(gridSheet(g, m, gap, pg, i, Math.min(per, pg.length - i), s.rtl));
    }

    // ---------- סדר ההדפסה ----------

    /** רשימת הדפים לשליחה, לפי עותקים / הפוך / דו-צדדי. -1 = דף ריק. */
    List<Integer> sequence() {
        List<Integer> base = new ArrayList<>();
        boolean auto = s.duplex.equals("long") || s.duplex.equals("short");
        boolean manual = s.duplex.equals("manual");
        if (frontBack()) {
            // זוגות: דף n של קובץ א' + דף n של קובץ ב' על הגב שלו (ריק אם אין)
            List<int[]> pairs = new ArrayList<>(fbPairs());
            if (s.reverse) java.util.Collections.reverse(pairs);
            for (int[] pr : pairs) { base.add(pr[0]); base.add(pr[1]); }
        } else {
            for (int i = 0; i < sheets.size(); i++) base.add(i);
            if (s.reverse) java.util.Collections.reverse(base);
        }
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
        if (frontBack()) return fbPairs().size() * s.copies;
        if (s.duplex.equals("none")) return n * s.copies;
        return ((n + 1) / 2) * s.copies;
    }

    // ---------- ציור ----------

    /** המרה מהדף הלוגי (נקודות) לפיקסלים על הנייר. */
    Matrix sheetMatrix(Sheet sh, float dpi, int bandTop, int backMode) {
        Matrix m = new Matrix();
        if (sh.landscape && !logical) { m.postRotate(90); m.postTranslate(wp, 0); }
        if (backMode == 1) { m.postRotate(180, wp / 2f, hp / 2f); }
        else if (backMode == 2) { m.postScale(1, -1, wp / 2f, hp / 2f); }
        m.postScale(dpi / 72f, dpi / 72f);
        m.postTranslate(0, -bandTop);
        return m;
    }

    /** חיתוך שוליים לקונטרס: מלבן תוכן אחד לכל העמודים (כדי שכולם יהיו באותו גודל), בשברים 0..1 */
    private float[] crop = null;

    private void computeCrop(int[] pg) {
        float l = 1, t = 1, r = 0, b = 0;
        int step = Math.max(1, pg.length / 40); // מספיק מדגם של עד 40 עמודים
        for (int i = 0; i < pg.length; i += step) {
            float[] cb = doc.contentBox(pg[i]);
            if (cb[0] < 0) continue;
            l = Math.min(l, cb[0]); t = Math.min(t, cb[1]); r = Math.max(r, cb[2]); b = Math.max(b, cb[3]);
        }
        if (r <= l || b <= t) return;
        float pad = 0.012f;
        l = Math.max(0, l - pad); t = Math.max(0, t - pad); r = Math.min(1, r + pad); b = Math.min(1, b + pad);
        if ((r - l) > 0.97f && (b - t) > 0.97f) return; // אין שוליים לחתוך
        crop = new float[]{l, t, r, b};
    }

    private float cw(Doc.Page p) { return crop == null ? p.w : p.w * (crop[2] - crop[0]); }
    private float ch(Doc.Page p) { return crop == null ? p.h : p.h * (crop[3] - crop[1]); }

    /** קנה המידה שבו העמוד נכנס בדיוק למשבצת ("התאם לדף"). */
    private float fitOf(Cell c) {
        Doc.Page p = doc.pages.get(c.page);
        return Math.min(c.rect.width() / cw(p), c.rect.height() / ch(p));
    }

    /** קנה המידה בפועל לפי ההגדרה שנבחרה. */
    private float scaleOf(Cell c) {
        Doc.Page p = doc.pages.get(c.page);
        float fit = fitOf(c);
        switch (s.scale) {
            case "fill": return Math.max(c.rect.width() / cw(p), c.rect.height() / ch(p));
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
        if (c.k < s.cellPct.length) sc *= s.cellPct[c.k] / 100f;
        float rot = s.rot + (c.k < s.cellRot.length ? s.cellRot[c.k] : 0);
        Matrix m = new Matrix();
        if (crop != null) m.postTranslate(-p.w * (crop[0] + crop[2]) / 2f, -p.h * (crop[1] + crop[3]) / 2f);
        else m.postTranslate(-p.w / 2f, -p.h / 2f);
        m.postScale(sc, sc);
        if (rot != 0) m.postRotate(rot);
        float dx = s.offX + (c.k < s.cellX.length ? s.cellX[c.k] : 0), dy = s.offY + (c.k < s.cellY.length ? s.cellY[c.k] : 0);
        m.postTranslate(c.rect.centerX() + dx * c.lw, c.rect.centerY() + dy * c.lh);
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
        // סדר הציור לפי שכבות: מי שמלפנים מצויר אחרון
        final int nc = sh.cells.size();
        Integer[] order = new Integer[nc];
        for (int i = 0; i < nc; i++) order[i] = i;
        if (s.cellZ.length > 0)
            java.util.Arrays.sort(order, (a, b) -> Integer.compare(a < s.cellZ.length ? s.cellZ[a] : 0, b < s.cellZ.length ? s.cellZ[b] : 0));
        boolean free = s.rot != 0 || s.offX != 0 || s.offY != 0 || s.cellRot.length > 0;
        for (int oi = 0; oi < nc; oi++) {
            int ci = order[oi];
            Cell c = sh.cells.get(ci);
            c.k = ci;
            c.lw = sh.landscape ? hp : wp;
            c.lh = sh.landscape ? wp : hp;
            Matrix m = cellMatrix(c);
            m.postConcat(sm);
            RectF r = new RectF(c.rect);
            sm.mapRect(r);
            Rect clip = new Rect((int) Math.floor(r.left), (int) Math.floor(r.top), (int) Math.ceil(r.right), (int) Math.ceil(r.bottom));
            // עריכה חופשית (הזזה / סיבוב / גודל לכל עותק): התוכן לא נחתך בגבול המשבצת, ואפשר לשים עותק על עותק
            if (s.rot != 0 || s.offX != 0 || s.offY != 0 || s.cellRot.length > 0) clip = new Rect(bounds);
            else if (!clip.intersect(bounds)) continue;
            try {
                doc.draw(c.page, band, cv, m, clip, forPrint);
            } catch (Exception ignored) {}
            if (s.border) {
                Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
                bp.setStyle(Paint.Style.STROKE);
                bp.setColor(0xFF555555);
                bp.setStrokeWidth(Math.max(1f, dpi / 200f));
                if (free) {
                    // בעריכה חופשית המסגרת צמודה לעותק עצמו – זזה, מסתובבת וגדלה איתו
                    Doc.Page pg = doc.pages.get(c.page);
                    android.graphics.Path path = new android.graphics.Path();
                    path.addRect(0, 0, pg.w, pg.h, android.graphics.Path.Direction.CW);
                    path.transform(m);
                    cv.drawPath(path, bp);
                } else {
                    RectF br = new RectF(c.rect);
                    sm.mapRect(br);
                    cv.drawRect(br, bp);
                }
            }
        }
        if (s.makeBooklet && !s.frontBack) {
            // סימני קיפול קטנים באמצע הגיליון, למעלה ולמטה
            float wl = sh.landscape ? hp : wp, hl = sh.landscape ? wp : hp;
            Paint fp = new Paint(Paint.ANTI_ALIAS_FLAG);
            fp.setColor(0xFF9A9A9A);
            fp.setStrokeWidth(Math.max(1f, dpi / 300f));
            float[] pts = {wl / 2, mm2pt(5), wl / 2, mm2pt(9), wl / 2, hl - mm2pt(9), wl / 2, hl - mm2pt(5)};
            sm.mapPoints(pts);
            cv.drawLines(pts, fp);
        }
    }

    /** תצוגה מקדימה של דף שלם ברוחב נתון. */
    /** לתצוגה בלבד: דף לרוחב מוצג ישר (לא מסובב כמו שהוא נכנס למדפסת) */
    boolean logical = false;

    /** מיקום המשבצות בדף (0..1 מתוך הדף כפי שהוא מוצג ישר) – לבחירת עותק בנגיעה */
    org.json.JSONArray cellRects(int idx) {
        org.json.JSONArray a = new org.json.JSONArray();
        if (idx < 0 || idx >= sheets.size()) return a;
        Sheet sh = sheets.get(idx);
        float lw = sh.landscape ? hp : wp, lh = sh.landscape ? wp : hp;
        try {
            for (Cell c : sh.cells)
            {
                Doc.Page pg = doc.pages.get(c.page);
                float sc = scaleOf(c);
                a.put(new org.json.JSONArray().put(c.rect.left / lw).put(c.rect.top / lh).put(c.rect.width() / lw).put(c.rect.height() / lh)
                        .put(pg.w * sc / lw).put(pg.h * sc / lh));
            }
        } catch (Exception ignored) {}
        return a;
    }

    boolean isLandscape(int idx) { return idx >= 0 && idx < sheets.size() && sheets.get(idx).landscape; }

    /** זוגות פנים/גב של כל דף נייר (בלי עותקים) – לדפדוף בקונטרס. ‎-1 = צד ריק */
    List<int[]> leaves() {
        List<int[]> out = new ArrayList<>();
        if (frontBack()) {
            out.addAll(fbPairs());
        } else {
            for (int i = 0; i < sheets.size(); i += 2) out.add(new int[]{i, i + 1 < sheets.size() ? i + 1 : -1});
        }
        return out;
    }

    Bitmap preview(int idx, int widthPx) {
        boolean land = isLandscape(idx);
        float lw = land ? hp : wp, lh = land ? wp : hp;
        float dpi = widthPx * 72f / lw;
        int h = Math.max(1, Math.round(lh * dpi / 72f));
        Bitmap b = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888);
        logical = true;
        try { drawSheet(idx, b, 0, dpi, false, 0); } finally { logical = false; }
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
