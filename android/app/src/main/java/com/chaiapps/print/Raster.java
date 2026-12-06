package com.chaiapps.print;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * כותב קובץ "ראסטר" – התמונה המוכנה של כל דף, בפורמט שהמדפסת מבינה ישירות:
 * PWG Raster (של Mopria / IPP Everywhere) או URF (של AirPrint).
 * בלי תלות באנדרואיד.
 */
final class Raster {
    static final int PWG = 0, URF = 1;

    private final OutputStream out;
    private final int fmt;
    private int width, height, bpp, rowsLeft;
    private byte[] prev;
    private int repeat;

    Raster(OutputStream out, int fmt, int pageCount) throws IOException {
        this.out = out;
        this.fmt = fmt;
        if (fmt == PWG) {
            out.write("RaS2".getBytes(StandardCharsets.US_ASCII));
        } else {
            out.write("UNIRAST".getBytes(StandardCharsets.US_ASCII));
            out.write(0);
            be32(out, pageCount);
        }
    }

    /**
     * @param color      true = sRGB 24 ביט, false = אפור 8 ביט
     * @param duplex     0 = צד אחד, 1 = דו-צדדי לאורך, 2 = דו-צדדי לרוחב
     * @param quality    3 טיוטה, 4 רגיל, 5 גבוה
     */
    void startPage(int w, int h, int dpi, boolean color, double wPt, double hPt, String sizeName,
                   int duplex, int quality, int totalPages) throws IOException {
        width = w;
        height = h;
        bpp = color ? 3 : 1;
        rowsLeft = h;
        prev = null;
        repeat = 0;
        if (fmt == PWG) {
            byte[] hd = new byte[1796];
            putStr(hd, 0, "PwgRaster");
            put32(hd, 272, duplex != 0 ? 1 : 0);
            put32(hd, 276, dpi);
            put32(hd, 280, dpi);
            put32(hd, 340, 1); // NumCopies
            put32(hd, 352, (int) Math.round(wPt));
            put32(hd, 356, (int) Math.round(hPt));
            put32(hd, 368, duplex == 2 ? 1 : 0); // Tumble
            put32(hd, 372, w);
            put32(hd, 376, h);
            put32(hd, 384, 8);             // bits per color
            put32(hd, 388, bpp * 8);       // bits per pixel
            put32(hd, 392, w * bpp);       // bytes per line
            put32(hd, 396, 0);             // chunky
            put32(hd, 400, color ? 19 : 18); // sRGB / sGray
            put32(hd, 420, bpp);           // num colors
            put32(hd, 452, totalPages);    // TotalPageCount
            put32(hd, 456, 1);             // CrossFeedTransform
            put32(hd, 460, 1);             // FeedTransform
            put32(hd, 464, 0);
            put32(hd, 468, 0);
            put32(hd, 472, w);
            put32(hd, 476, h);
            put32(hd, 480, 0x00FFFFFF);    // AlternatePrimary (לבן)
            put32(hd, 484, quality);       // PrintQuality
            if (sizeName != null) putStr(hd, 1732, sizeName);
            out.write(hd);
        } else {
            byte[] hd = new byte[32];
            hd[0] = (byte) (bpp * 8);
            hd[1] = (byte) (color ? 1 : 0);             // 1 = sRGB, 0 = sGray
            hd[2] = (byte) (duplex == 0 ? 1 : duplex == 2 ? 2 : 3);
            hd[3] = (byte) quality;
            put32(hd, 12, w);
            put32(hd, 16, h);
            put32(hd, 20, dpi);
            out.write(hd);
        }
    }

    /** שורת פיקסלים אחת (w*bpp בתים). */
    void writeLine(byte[] line) throws IOException {
        if (rowsLeft <= 0) return;
        rowsLeft--;
        if (prev != null && repeat < 256 && Arrays.equals(prev, line)) {
            repeat++;
            return;
        }
        flush();
        prev = line.clone();
        repeat = 1;
    }

    void endPage() throws IOException {
        if (rowsLeft > 0) { // השלמת שורות לבנות אם חסרות
            byte[] white = new byte[width * bpp];
            Arrays.fill(white, (byte) 0xFF);
            while (rowsLeft > 0) writeLine(white);
        }
        flush();
    }

    private void flush() throws IOException {
        if (prev == null) return;
        out.write(repeat - 1);
        encodeLine(prev);
        prev = null;
        repeat = 0;
    }

    private boolean same(byte[] l, int a, int b) {
        int pa = a * bpp, pb = b * bpp;
        for (int k = 0; k < bpp; k++) if (l[pa + k] != l[pb + k]) return false;
        return true;
    }

    private void encodeLine(byte[] l) throws IOException {
        int n = width;
        int i = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && j - i < 128 && same(l, i, j)) j++;
            if (j - i > 1) {
                out.write(j - i - 1);
                out.write(l, i * bpp, bpp);
                i = j;
                continue;
            }
            int start = i;
            i++;
            while (i < n && i - start < 128 && !(i + 1 < n && same(l, i, i + 1))) i++;
            int count = i - start;
            if (count == 1) out.write(0);
            else out.write(257 - count);
            out.write(l, start * bpp, count * bpp);
        }
    }

    private static void be32(OutputStream o, int v) throws IOException {
        o.write(v >>> 24); o.write(v >>> 16); o.write(v >>> 8); o.write(v);
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24); b[off + 1] = (byte) (v >>> 16); b[off + 2] = (byte) (v >>> 8); b[off + 3] = (byte) v;
    }

    private static void putStr(byte[] b, int off, String s) {
        byte[] x = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(x, 0, b, off, Math.min(63, x.length));
    }
}
