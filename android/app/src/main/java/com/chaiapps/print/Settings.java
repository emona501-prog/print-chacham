package com.chaiapps.print;

import org.json.JSONArray;
import org.json.JSONObject;

/** הגדרות ההדפסה שנבחרו במסך. */
final class Settings {
    int[] pages = new int[0];
    float paperW = 210, paperH = 297;   // מ"מ
    String paperName = "iso_a4_210x297mm";
    String mediaType = "";
    String orientation = "auto";        // auto / portrait / landscape
    int nup = 1;
    boolean repeat = false;
    boolean frontBack = false;
    /** יצירת קונטרס מקופל מקובץ רגיל: 2 עמודי A5 בכל צד של A4 לרוחב */
    boolean makeBooklet = false;
    boolean bkLtr = false; // קונטרס שנפתח משמאל
    /** קונטרס: חיתוך השוליים הריקים של עמודי המקור, כדי שהטקסט ימלא את חצי הדף ויהיה גדול יותר */
    boolean trim = true;          // קובץ א' מקדימה, קובץ ב' מאחור
    boolean fbSwap = false;             // החלפה: השני מקדימה
    float rot = 0;                      // סיבוב התוכן במעלות (עם כיוון השעון)
    float offX = 0, offY = 0;           // הזזת התוכן, כחלק מרוחב/גובה הדף
    float[] cellX = new float[0], cellY = new float[0];
    int[] cellZ = new int[0];           // סדר שכבות: גבוה = מלפנים
    float[] cellRot = new float[0];     // סיבוב נוסף לכל משבצת בדף
    float[] cellPct = new float[0];     // גודל יחסי לכל משבצת (100 = רגיל)
    boolean fbBackRev = false;          // עמודי הקובץ האחורי בסדר הפוך             // הכפלה: אותו עמוד ממלא את כל הדף
    boolean rtl = true;
    boolean border = false;
    String scale = "fit";               // fit / fill / actual / custom
    float scalePct = 100;             // אחוז מתוך "התאם לדף"
    float margin = 4;                   // מ"מ
    int copies = 1;
    boolean collate = true;
    boolean color = false;
    int darkness = 0;                   // -2 (חיסכון) .. +2 (כהה)
    int quality = 4;                    // 3 טיוטה, 4 רגיל, 5 גבוה
    boolean flipBack = false;           // דו-צדדי ידני: הצד השני מסובב ב-180°
    String duplex = "none";             // none / long / short / manual
    int manualSide = 1;
    /** המשך הדפסה: כמה דפי נייר כבר יצאו ולא צריך להדפיס שוב */
    int skip = 0;
    boolean manualReverse = true;
    boolean reverse = false;
    String jobName = "מסמך";

    static Settings parse(String json, int pageCount) {
        Settings s = new Settings();
        try {
            JSONObject o = new JSONObject(json);
            JSONArray a = o.optJSONArray("pages");
            if (a != null) {
                int[] p = new int[a.length()];
                int n = 0;
                for (int i = 0; i < a.length(); i++) {
                    int v = a.optInt(i, -1);
                    if (v >= 0 && v < pageCount) p[n++] = v;
                }
                s.pages = java.util.Arrays.copyOf(p, n);
            } else {
                s.pages = new int[pageCount];
                for (int i = 0; i < pageCount; i++) s.pages[i] = i;
            }
            s.paperW = (float) o.optDouble("paperW", 210);
            s.paperH = (float) o.optDouble("paperH", 297);
            s.paperName = o.optString("paperName", "");
            s.mediaType = o.optString("mediaType", "");
            s.orientation = o.optString("orientation", "auto");
            s.nup = Math.max(1, Math.min(100, o.optInt("nup", 1)));
            s.repeat = o.optBoolean("repeat", false) && s.nup > 1;
            s.frontBack = o.optBoolean("frontBack", false);
            s.makeBooklet = o.optBoolean("makeBooklet", false);
            s.bkLtr = o.optBoolean("bkLtr", false);
            s.trim = o.optBoolean("trim", true);
            s.fbSwap = o.optBoolean("fbSwap", false);
            s.fbBackRev = o.optBoolean("fbBackRev", false);
            s.rot = (float) o.optDouble("rot", 0);
            s.offX = (float) o.optDouble("offX", 0);
            s.offY = (float) o.optDouble("offY", 0);
            org.json.JSONArray ca = o.optJSONArray("cells");
            if (ca != null) {
                s.cellX = new float[ca.length()];
                s.cellY = new float[ca.length()];
                s.cellZ = new int[ca.length()];
                s.cellRot = new float[ca.length()];
                s.cellPct = new float[ca.length()];
                for (int i = 0; i < ca.length(); i++) {
                    JSONObject c = ca.optJSONObject(i);
                    s.cellZ[i] = c == null ? 0 : c.optInt("z", 0);
                    s.cellRot[i] = c == null ? 0 : (float) c.optDouble("r", 0);
                    s.cellX[i] = c == null ? 0 : (float) c.optDouble("x", 0);
                    s.cellY[i] = c == null ? 0 : (float) c.optDouble("y", 0);
                    s.cellPct[i] = c == null ? 100 : (float) Math.max(5, Math.min(600, c.optDouble("p", 100)));
                }
            }
            s.flipBack = o.optBoolean("flipBack", false);
            s.rtl = o.optBoolean("rtl", true);
            s.border = o.optBoolean("border", false);
            s.scale = o.optString("scale", "fit");
            s.scalePct = (float) Math.max(5, Math.min(400, o.optDouble("scalePct", 100)));
            s.margin = (float) Math.max(0, Math.min(40, o.optDouble("margin", 4)));
            s.copies = Math.max(1, Math.min(999, o.optInt("copies", 1)));
            s.collate = o.optBoolean("collate", true);
            s.color = o.optBoolean("color", false);
            s.darkness = Math.max(-2, Math.min(2, o.optInt("darkness", 0)));
            s.quality = Math.max(3, Math.min(5, o.optInt("quality", 4)));
            s.duplex = o.optString("duplex", "none");
            s.manualSide = o.optInt("manualSide", 1);
            s.skip = Math.max(0, o.optInt("skip", 0));
            s.manualReverse = o.optBoolean("manualReverse", true);
            s.reverse = o.optBoolean("reverse", false);
            s.jobName = o.optString("jobName", "מסמך");
        } catch (Exception ignored) {}
        if (s.paperW < 30 || s.paperH < 30) { s.paperW = 210; s.paperH = 297; }
        return s;
    }

    /** טבלת המרה של גוון: חיסכון בטונר / הכהיה. קלט ופלט 0..255 (255 = לבן). */
    int[] lut() {
        int[] t = new int[256];
        for (int v = 0; v < 256; v++) {
            double ink = (255 - v) / 255.0;
            switch (darkness) {
                case -2: ink *= 0.45; break;
                case -1: ink *= 0.7; break;
                case 1: ink = Math.pow(ink, 0.75); break;
                case 2: ink = Math.pow(ink, 0.55); break;
                default: break;
            }
            t[v] = (int) Math.round(255 - Math.max(0, Math.min(1, ink)) * 255);
        }
        return t;
    }
}
