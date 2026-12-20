package com.chaiapps.print;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * לקוח IPP – השפה האחידה של המדפסות (AirPrint / Mopria / IPP Everywhere).
 * בלי תלות באנדרואיד, כדי שאפשר לבדוק אותו גם מחוץ לטלפון.
 */
final class Ipp {
    private Ipp() {}

    // פעולות
    static final int OP_PRINT_JOB = 0x0002;
    static final int OP_VALIDATE_JOB = 0x0004;
    static final int OP_CANCEL_JOB = 0x0008;
    static final int OP_GET_JOB_ATTRS = 0x0009;
    static final int OP_GET_PRINTER_ATTRS = 0x000B;
    static final int OP_GET_JOBS = 0x000A;

    // קבוצות
    static final int G_OPERATION = 0x01, G_JOB = 0x02, G_END = 0x03, G_PRINTER = 0x04, G_UNSUPPORTED = 0x05;

    // סוגי ערכים
    static final int T_INTEGER = 0x21, T_BOOLEAN = 0x22, T_ENUM = 0x23;
    static final int T_OCTET = 0x30, T_DATETIME = 0x31, T_RESOLUTION = 0x32, T_RANGE = 0x33;
    static final int T_BEGCOL = 0x34, T_TEXTLANG = 0x35, T_NAMELANG = 0x36, T_ENDCOL = 0x37;
    static final int T_TEXT = 0x41, T_NAME = 0x42, T_KEYWORD = 0x44, T_URI = 0x45, T_URISCHEME = 0x46;
    static final int T_CHARSET = 0x47, T_LANG = 0x48, T_MIME = 0x49, T_MEMBER = 0x4A;

    private static int reqCounter = 1;

    static synchronized int nextId() { return reqCounter++; }

    /** בונה בקשת IPP. */
    static final class Req {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();
        private final DataOutputStream d = new DataOutputStream(b);

        Req(int version, int op) {
            try {
                d.writeShort(version);
                d.writeShort(op);
                d.writeInt(nextId());
            } catch (IOException ignored) {}
        }

        /** פותח בקשה רגילה עם שדות החובה (קידוד, שפה, כתובת מדפסת). */
        static Req standard(int version, int op, String printerUri) {
            Req r = new Req(version, op);
            r.group(G_OPERATION)
                    .str(T_CHARSET, "attributes-charset", "utf-8")
                    .str(T_LANG, "attributes-natural-language", "en")
                    .str(T_URI, "printer-uri", printerUri);
            return r;
        }

        Req group(int tag) { return u8(tag); }

        private Req u8(int v) { try { d.writeByte(v); } catch (IOException ignored) {} return this; }

        private Req head(int tag, String name) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            try { d.writeByte(tag); d.writeShort(n.length); d.write(n); } catch (IOException ignored) {}
            return this;
        }

        private Req val(byte[] v) {
            try { d.writeShort(v.length); d.write(v); } catch (IOException ignored) {}
            return this;
        }

        Req str(int tag, String name, String value) {
            return head(tag, name).val(value.getBytes(StandardCharsets.UTF_8));
        }

        /** ערך מרובה: הערך הראשון עם שם, השאר עם שם ריק. */
        Req strs(int tag, String name, String... values) {
            for (int i = 0; i < values.length; i++) str(tag, i == 0 ? name : "", values[i]);
            return this;
        }

        Req integer(int tag, String name, int value) {
            return head(tag, name).val(new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
        }

        Req bool(String name, boolean value) {
            return head(T_BOOLEAN, name).val(new byte[]{(byte) (value ? 1 : 0)});
        }

        Req resolution(String name, int x, int y) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            DataOutputStream od = new DataOutputStream(o);
            try { od.writeInt(x); od.writeInt(y); od.writeByte(3); } catch (IOException ignored) {}
            return head(T_RESOLUTION, name).val(o.toByteArray());
        }

        Req beginCollection(String name) { return head(T_BEGCOL, name).val(new byte[0]); }

        Req member(String memberName) { return head(T_MEMBER, "").val(memberName.getBytes(StandardCharsets.UTF_8)); }

        /** ערך בתוך אוסף – בלי שם. */
        Req memberInt(String memberName, int value) { member(memberName); return integer(T_INTEGER, "", value); }

        Req memberKeyword(String memberName, String value) { member(memberName); return str(T_KEYWORD, "", value); }

        Req memberBeginCollection(String memberName) { member(memberName); return beginCollection(""); }

        Req endCollection() { return head(T_ENDCOL, "").val(new byte[0]); }

        byte[] bytes() {
            u8(G_END);
            return b.toByteArray();
        }
    }

    /** תשובה מהמדפסת. */
    static final class Resp {
        int version, status, requestId;
        final List<Integer> groupTags = new ArrayList<>();
        final List<Map<String, List<Object>>> groups = new ArrayList<>();

        boolean ok() { return status < 0x0100; }

        /** כל התכונות מקבוצה מסוג מסוים, מאוחדות. */
        Map<String, List<Object>> merged(int tag) {
            Map<String, List<Object>> m = new LinkedHashMap<>();
            for (int i = 0; i < groups.size(); i++) if (groupTags.get(i) == tag) m.putAll(groups.get(i));
            return m;
        }

        Object first(int tag, String name) {
            List<Object> l = merged(tag).get(name);
            return l == null || l.isEmpty() ? null : l.get(0);
        }

        int firstInt(int tag, String name, int def) {
            Object o = first(tag, name);
            return o instanceof Integer ? (Integer) o : def;
        }

        String firstStr(int tag, String name) {
            Object o = first(tag, name);
            return o == null ? null : String.valueOf(o);
        }
    }

    static Resp parse(byte[] data) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(data));
        Resp r = new Resp();
        r.version = in.readUnsignedShort();
        r.status = in.readUnsignedShort();
        r.requestId = in.readInt();
        Map<String, List<Object>> cur = null;
        List<Object> last = null;
        try {
        while (true) {
            int tag;
            try { tag = in.readUnsignedByte(); } catch (EOFException e) { break; }
            if (tag == G_END) break;
            if (tag < 0x10) {
                cur = new LinkedHashMap<>();
                r.groupTags.add(tag);
                r.groups.add(cur);
                last = null;
                continue;
            }
            String name = readStr(in);
            byte[] v = readBytes(in);
            if (tag == 0x7F && v.length >= 4) { // תג מורחב – מדלגים על ארבעת הבתים של התג
                byte[] nv = new byte[v.length - 4];
                System.arraycopy(v, 4, nv, 0, nv.length);
                v = nv;
                tag = 0x30;
            }
            Object value = tag == T_BEGCOL ? readCollection(in) : decode(tag, v);
            if (cur == null) { cur = new LinkedHashMap<>(); r.groupTags.add(G_OPERATION); r.groups.add(cur); }
            if (!name.isEmpty()) {
                last = new ArrayList<>();
                cur.put(name, last);
            }
            if (last != null && value != null) last.add(value);
        }
        } catch (IOException | RuntimeException e) {
            // יש מדפסות ששולחות תשובה לא תקנית בסוף – שומרים את מה שכבר נקרא
            if (r.groups.isEmpty()) throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
        return r;
    }

    private static Map<String, List<Object>> readCollection(DataInputStream in) throws IOException {
        Map<String, List<Object>> m = new LinkedHashMap<>();
        List<Object> last = null;
        while (true) {
            int tag = in.readUnsignedByte();
            readStr(in); // השם תמיד ריק בתוך אוסף
            byte[] v = readBytes(in);
            if (tag == T_ENDCOL) return m;
            if (tag == T_MEMBER) {
                last = new ArrayList<>();
                m.put(new String(v, StandardCharsets.UTF_8), last);
                continue;
            }
            Object value = tag == T_BEGCOL ? readCollection(in) : decode(tag, v);
            if (last != null && value != null) last.add(value);
        }
    }

    private static String readStr(DataInputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int n = in.readUnsignedShort();
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    private static int be32(byte[] v, int o) {
        return ((v[o] & 0xFF) << 24) | ((v[o + 1] & 0xFF) << 16) | ((v[o + 2] & 0xFF) << 8) | (v[o + 3] & 0xFF);
    }

    private static Object decode(int tag, byte[] v) {
        switch (tag) {
            case 0x10: case 0x12: case 0x13: // unsupported / unknown / no-value
                return null;
            case T_INTEGER: case T_ENUM:
                return v.length >= 4 ? be32(v, 0) : null;
            case T_BOOLEAN:
                return v.length >= 1 && v[0] != 0;
            case T_RESOLUTION:
                if (v.length < 9) return null;
                return be32(v, 0) + "x" + be32(v, 4) + (v[8] == 4 ? "dpcm" : "dpi");
            case T_RANGE:
                if (v.length < 8) return null;
                return be32(v, 0) + "-" + be32(v, 4);
            case T_DATETIME:
                if (v.length < 7) return null;
                return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d",
                        ((v[0] & 0xFF) << 8) | (v[1] & 0xFF), v[2], v[3], v[4], v[5], v[6]);
            case T_TEXTLANG: case T_NAMELANG: {
                try {
                    DataInputStream d = new DataInputStream(new java.io.ByteArrayInputStream(v));
                    readBytes(d);
                    return new String(readBytes(d), StandardCharsets.UTF_8);
                } catch (IOException e) { return null; }
            }
            default:
                return new String(v, StandardCharsets.UTF_8);
        }
    }

    // ---------- תקשורת ----------

    /** ipp://host:port/path → http://host:port/path */
    static URL httpUrl(String printerUri) throws IOException {
        URI u = URI.create(printerUri);
        String scheme = u.getScheme() == null ? "ipp" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
        boolean secure = scheme.equals("ipps") || scheme.equals("https");
        int port = u.getPort() > 0 ? u.getPort() : (scheme.startsWith("http") ? (secure ? 443 : 80) : 631);
        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        String host = u.getHost();
        if (host != null && host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        return new URL((secure ? "https" : "http") + "://" + host + ":" + port + path);
    }

    static Resp send(String printerUri, byte[] request, int timeoutMs) throws IOException {
        return send(printerUri, request, null, timeoutMs);
    }

    /** שולח בקשה (ואם יש – גם קובץ הדפסה אחריה) ומחזיר את התשובה. */
    static Resp send(String printerUri, byte[] request, File doc, int timeoutMs) throws IOException {
        return send(printerUri, request, doc, timeoutMs, null);
    }

    /** מעקב אחרי שליחה: כמה נשלח, והאם לעצור. */
    interface Upload {
        void at(long sent, long total);
        boolean abort();
    }

    static final String STALL = "STALL", ABORT = "ABORT", SENT = "SENT";

    static Resp send(String printerUri, byte[] request, File doc, int timeoutMs, Upload up) throws IOException {
        URL url = httpUrl(printerUri);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        if (c instanceof HttpsURLConnection) trustLocal((HttpsURLConnection) c);
        try {
            c.setConnectTimeout(Math.min(timeoutMs, 8000));
            c.setReadTimeout(timeoutMs);
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/ipp");
            c.setRequestProperty("Accept", "application/ipp");
            long len = request.length + (doc == null ? 0 : doc.length());
            c.setFixedLengthStreamingMode(len);
            // שומר: כתיבה לרשת יכולה להיתקע בלי סוף אם המדפסת מפסיקה לקבל נתונים
            final long[] last = {System.currentTimeMillis()};
            final String[] why = {null};
            final boolean[] writing = {true};
            Thread dog = null;
            if (up != null) {
                dog = new Thread(() -> {
                    try {
                        while (writing[0]) {
                            Thread.sleep(1000);
                            if (!writing[0]) break;
                            String w = up.abort() ? ABORT : System.currentTimeMillis() - last[0] > 90000 ? STALL : null;
                            if (w != null) { why[0] = w; c.disconnect(); break; }
                        }
                    } catch (InterruptedException ignored) {}
                });
                dog.setDaemon(true);
                dog.start();
            }
            try (OutputStream out = c.getOutputStream()) {
                out.write(request);
                long sent = request.length;
                if (doc != null) {
                    try (InputStream fi = new FileInputStream(doc)) {
                        byte[] buf = new byte[16384];
                        int n;
                        long lastEmit = 0;
                        while ((n = fi.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            sent += n;
                            last[0] = System.currentTimeMillis();
                            if (up != null && last[0] - lastEmit > 400) { lastEmit = last[0]; up.at(sent, len); }
                        }
                    }
                }
                out.flush();
                if (up != null) up.at(len, len);
            } catch (IOException e) {
                if (why[0] != null) throw new IOException(why[0]);
                throw e;
            } finally {
                writing[0] = false;
                if (dog != null) dog.interrupt();
            }
            try {
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("HTTP " + code);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                }
                return parse(bo.toByteArray());
            } catch (java.net.SocketTimeoutException e) {
                // הכל כבר נשלח – לא שולחים שוב (זה היה מדפיס פעמיים)
                if (doc != null) throw new IOException(SENT);
                throw e;
            }
        } finally {
            c.disconnect();
        }
    }

    /** מדפסות ביתיות משתמשות בתעודת אבטחה עצמית – סומכים עליה רק בחיבור המקומי הזה. */
    private static void trustLocal(HttpsURLConnection c) {
        try {
            TrustManager[] all = {new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] a, String b) {}
                public void checkServerTrusted(X509Certificate[] a, String b) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, all, new java.security.SecureRandom());
            c.setSSLSocketFactory(ctx.getSocketFactory());
            c.setHostnameVerifier((h, s) -> true);
        } catch (Exception ignored) {}
    }

    // ---------- פעולות נוחות ----------

    static Resp getPrinterAttributes(String uri, int timeoutMs, String... requested) throws IOException {
        IOException lastErr = null;
        for (int version : new int[]{0x0200, 0x0101}) {
            Req r = Req.standard(version, OP_GET_PRINTER_ATTRS, uri)
                    .str(T_NAME, "requesting-user-name", "print-chacham");
            if (requested.length > 0) r.strs(T_KEYWORD, "requested-attributes", requested);
            try {
                Resp resp = send(uri, r.bytes(), timeoutMs);
                if (resp.status == 0x0503 && version == 0x0200) continue; // גרסה לא נתמכת
                return resp;
            } catch (IOException e) {
                lastErr = e;
                if (e instanceof java.net.SocketTimeoutException || e instanceof java.net.ConnectException) throw e;
            }
        }
        throw lastErr != null ? lastErr : new IOException("no response");
    }

    static Resp getJob(String uri, int jobId, int version) throws IOException {
        Req r = Req.standard(version, OP_GET_JOB_ATTRS, uri)
                .integer(T_INTEGER, "job-id", jobId)
                .str(T_NAME, "requesting-user-name", "print-chacham")
                .strs(T_KEYWORD, "requested-attributes", "job-state", "job-state-reasons",
                        "job-impressions-completed", "job-media-sheets-completed", "job-state-message");
        return send(uri, r.bytes(), 10000);
    }

    /** עבודות ישנות שלנו שנתקעו במדפסת (למשל הדפסה שנקטעה באמצע). */
    static List<Integer> ourOpenJobs(String uri, int version) {
        List<Integer> ids = new ArrayList<>();
        try {
            Req r = Req.standard(version, OP_GET_JOBS, uri)
                    .str(T_NAME, "requesting-user-name", "print-chacham")
                    .str(T_KEYWORD, "which-jobs", "not-completed")
                    .strs(T_KEYWORD, "requested-attributes", "job-id", "job-originating-user-name", "job-state");
            Resp resp = send(uri, r.bytes(), 8000);
            if (!resp.ok()) return ids;
            for (int i = 0; i < resp.groups.size(); i++) {
                if (resp.groupTags.get(i) != G_JOB) continue;
                Map<String, List<Object>> m = resp.groups.get(i);
                List<Object> id = m.get("job-id"), user = m.get("job-originating-user-name");
                if (id == null || id.isEmpty() || !(id.get(0) instanceof Integer)) continue;
                if (user == null || user.isEmpty() || !"print-chacham".equals(String.valueOf(user.get(0)))) continue;
                ids.add((Integer) id.get(0));
            }
        } catch (Exception ignored) {}
        return ids;
    }

    static Resp cancelJob(String uri, int jobId, int version) throws IOException {
        Req r = Req.standard(version, OP_CANCEL_JOB, uri)
                .integer(T_INTEGER, "job-id", jobId)
                .str(T_NAME, "requesting-user-name", "print-chacham");
        return send(uri, r.bytes(), 10000);
    }

    /** תיאור קצר בעברית של קוד תשובה. */
    static String statusText(int s) {
        switch (s) {
            case 0x0000: case 0x0001: case 0x0002: return "בוצע";
            case 0x0400: return "המדפסת לא הבינה את הבקשה";
            case 0x0401: return "אין הרשאה להדפיס במדפסת הזאת";
            case 0x0402: case 0x0403: return "המדפסת דורשת סיסמה או חוסמת הדפסה";
            case 0x0404: return "לא נמצאה מדפסת בכתובת הזאת";
            case 0x0406: return "העבודה כבר לא קיימת";
            case 0x0408: return "הקובץ גדול מדי למדפסת";
            case 0x040A: return "המדפסת לא תומכת בסוג הקובץ";
            case 0x040B: return "המדפסת לא תומכת באחת ההגדרות";
            case 0x0500: return "תקלה פנימית במדפסת";
            case 0x0502: return "המדפסת לא זמינה כרגע";
            case 0x0503: return "המדפסת לא תומכת בגרסת התקשורת";
            case 0x0506: return "המדפסת לא מקבלת עבודות כרגע";
            case 0x0507: return "המדפסת עסוקה – נסה שוב בעוד רגע";
            default: return String.format(java.util.Locale.ROOT, "קוד 0x%04X", s);
        }
    }
}
