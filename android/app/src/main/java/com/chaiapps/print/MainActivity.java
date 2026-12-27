package com.chaiapps.print;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** הדפסה חכמה – המסך הראשי (ממשק HTML) והגשר בינו לבין המדפסת. */
public class MainActivity extends Activity {

    private WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService docExec = Executors.newSingleThreadExecutor();
    private final ExecutorService netExec = Executors.newCachedThreadPool();
    private final ExecutorService jobExec = Executors.newSingleThreadExecutor();
    private volatile Doc doc;
    /** רשימת הקבצים שנבחרו (Uri או String[]{טקסט, כותרת}) */
    private final List<Object> sources = new ArrayList<>();
    private List<Object> lastCleared = null;
    private List<Uri> pendingShare = null;
    private String pendingText = null;
    // ההדפסה שייכת לתהליך ולא למסך: אם המסך נבנה מחדש, היא ממשיכה והמסך החדש מתחבר אליה
    private static volatile MainActivity live;
    private static volatile PrintJob job;
    private static volatile String jobLast, jobTitle;
    private static volatile boolean jobSeen = true;
    private volatile int previewSeq = 0;
    private boolean pageReady = false;
    private Intent pendingIntent;

    private static final int REQ_PICK = 41;
    private static final int REQ_SCAN = 42;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        live = this;
        getWindow().setStatusBarColor(0xFFF4F1EA);
        getWindow().setNavigationBarColor(0xFFFFFFFF);
        if (android.os.Build.VERSION.SDK_INT >= 23)
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#F4F1EA"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                openExternal(r.getUrl().toString());
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                // המערכת סגרה את תצוגת הדף ברקע – בונים את המסך מחדש במקום לקרוס
                pageReady = false;
                main.post(MainActivity.this::recreate);
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                pageReady = true;
                resumeJobUi();
                if (pendingIntent != null) { Intent i = pendingIntent; pendingIntent = null; handleIntent(i); }
            }
        });
        // מרווח לשורת המצב ולסרגל הניווט (אנדרואיד 15 ומעלה מצייר מתחתיהם)
        // ה-WebView עטוף במסגרת: הריווח (padding) על המסגרת באמת מזיז את התוכן מתחת לשורת המצב ולסרגל הניווט
        final android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#F4F1EA"));
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets in = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                top = in.top; bottom = in.bottom;
            } else {
                top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });
        setContentView(root);
        web.loadUrl("file:///android_asset/www/index.html");
        pendingIntent = getIntent();
        netExec.submit(() -> {
            try { Thread.sleep(4000); } catch (InterruptedException ignored) {}
            int latest = Updater.latestBuild();
            if (latest > BuildConfig.VERSION_CODE) emit("update", "{\"available\":true}");
        });
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        if (pageReady) handleIntent(i); else pendingIntent = i;
    }

    @Override
    protected void onResume() {
        super.onResume();
        Updater.resume(this);
    }

    // ---------- קבלת קבצים מבחוץ ----------

    private void handleIntent(Intent i) {
        if (i == null) return;
        String a = i.getAction();
        List<Uri> uris = new ArrayList<>();
        String text = null;
        if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
            else text = i.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) uris.addAll(l);
        } else if (Intent.ACTION_VIEW.equals(a) && i.getData() != null) {
            uris.add(i.getData());
        }
        boolean hasText = text != null && !text.trim().isEmpty();
        if (doc != null && (!uris.isEmpty() || hasText)) {
            // כבר יש קבצים – שואלים אם להוסיף או להחליף
            pendingShare = uris.isEmpty() ? null : uris;
            pendingText = uris.isEmpty() ? text : null;
            emit("shareAsk", "{\"count\":" + Math.max(1, uris.size()) + "}");
        } else if (!uris.isEmpty()) openUris(uris, false);
        else if (hasText) openText(text, "הודעה", false);
        i.setAction(Intent.ACTION_MAIN);
    }

    private void openUris(List<Uri> uris, boolean append) {
        List<Object> next = new ArrayList<>();
        if (append) next.addAll(sources);
        next.addAll(uris);
        loadSources(next, append);
    }

    private void openText(String text, String title, boolean append) {
        List<Object> next = new ArrayList<>();
        if (append) next.addAll(sources);
        next.add(new String[]{text, title});
        loadSources(next, append);
    }

    // ---------- פרויקטים שמורים ----------
    private volatile boolean keepProject = false;
    private volatile JSONObject pendingProject = null;

    private File projectsDir() {
        File f = new File(getFilesDir(), "projects");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }

    private static String readFile(File f) throws java.io.IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            Doc.copy(in, bo);
            return bo.toString("UTF-8");
        }
    }

    /** שומר את הקבצים וההגדרות של העבודה הנוכחית בתיקיית הפרויקט. רץ ב-docExec. */
    private void saveProjectNow(String id, String metaJson) {
        try {
            if (!id.matches("[A-Za-z0-9_-]{1,40}")) return;
            List<Object> cur;
            synchronized (sources) { cur = new ArrayList<>(sources); }
            if (cur.isEmpty()) return;
            File dir = new File(projectsDir(), id);
            dir.mkdirs();
            String base = dir.getCanonicalPath() + File.separator;
            org.json.JSONArray files = new org.json.JSONArray();
            java.util.Set<String> used = new java.util.HashSet<>();
            List<Object> replaced = new ArrayList<>();
            int n = 0;
            for (Object o : cur) {
                if (o instanceof String[]) {
                    String[] t = (String[]) o;
                    files.put(new JSONObject().put("text", t[0]).put("title", t[1]));
                    replaced.add(o);
                    continue;
                }
                Uri u = (Uri) o;
                File in = "file".equals(u.getScheme()) && u.getPath() != null ? new File(u.getPath()) : null;
                if (in != null && in.getCanonicalPath().startsWith(base)) {
                    String sub = in.getParentFile().getName();
                    used.add(sub);
                    files.put(new JSONObject().put("dir", sub).put("name", in.getName()));
                    replaced.add(o);
                    continue;
                }
                String sub;
                do { sub = "f" + (n++); } while (new File(dir, sub).exists());
                File sd = new File(dir, sub);
                sd.mkdirs();
                String nm = Doc.displayName(getContentResolver(), u).replaceAll("[/\\\\]", "_");
                if (nm.isEmpty()) nm = "file";
                File out = new File(sd, nm);
                try (InputStream is = getContentResolver().openInputStream(u); OutputStream os = new FileOutputStream(out)) {
                    if (is == null) throw new java.io.IOException("no stream");
                    Doc.copy(is, os);
                }
                used.add(sub);
                files.put(new JSONObject().put("dir", sub).put("name", nm));
                replaced.add(Uri.fromFile(out));
            }
            File[] subs = dir.listFiles();
            if (subs != null) for (File f : subs) if (f.isDirectory() && !used.contains(f.getName())) deleteTree(f);
            JSONObject meta = new JSONObject(metaJson);
            meta.put("id", id);
            meta.put("files", files);
            File tmp = new File(dir, "meta.tmp");
            try (OutputStream os = new FileOutputStream(tmp)) { os.write(meta.toString().getBytes("UTF-8")); }
            tmp.renameTo(new File(dir, "meta.json"));
            // מעכשיו העבודה נשענת על העותקים השמורים (ולא על הרשאות זמניות של אפליקציות אחרות)
            synchronized (sources) { if (sources.size() == replaced.size()) { sources.clear(); sources.addAll(replaced); } }
        } catch (Throwable ignored) {}
    }

    private void loadSources(List<Object> next, boolean append) {
        emit("loading", "{\"append\":" + append + "}");
        docExec.submit(() -> {
            try {
                Doc d = Doc.loadSources(this, next);
                synchronized (sources) { sources.clear(); sources.addAll(next); }
                setDoc(d, append);
            } catch (Exception e) {
                emitErr("docError", e.getMessage());
                if (doc != null) emitDoc(doc, true);
            } catch (OutOfMemoryError e) {
                emitErr("docError", "הקובץ גדול מדי לזיכרון הטלפון");
            }
        });
    }

    private void setDoc(Doc d, boolean append) {
        Doc old = doc;
        doc = d;
        if (old != null) {
            synchronized (old) {
                if (old.jobsUsing > 0) old.closeWhenFree = true; else old.close();
            }
        }
        if (d != null) emitDoc(d, append);
    }

    private void emitDoc(Doc d, boolean append) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", d.name);
            org.json.JSONArray pages = new org.json.JSONArray();
            for (Doc.Page p : d.pages) {
                JSONObject po = new JSONObject();
                po.put("w", p.w);
                po.put("h", p.h);
                po.put("label", p.label);
                po.put("src", p.srcIndex);
                pages.put(po);
            }
            o.put("pages", pages);
            org.json.JSONArray files = new org.json.JSONArray();
            for (String[] fi : d.files) {
                JSONObject fo = new JSONObject();
                fo.put("name", fi[0]);
                fo.put("mime", fi[1]);
                fo.put("size", Long.parseLong(fi[2]));
                files.put(fo);
            }
            o.put("files", files);
            o.put("append", append);
            o.put("keep", append || keepProject);
            keepProject = false;
            if (pendingProject != null) { o.put("project", pendingProject); pendingProject = null; }
            emit("doc", o.toString());
        } catch (Exception ignored) {}
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_SCAN) { scanResult(res, data); return; }
        if (req != REQ_PICK) return;
        if (res != RESULT_OK || data == null) { emit("pickCancel", "{}"); return; }
        List<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) for (int k = 0; k < cd.getItemCount(); k++) uris.add(cd.getItemAt(k).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (!uris.isEmpty()) openUris(uris, pickAppend);
    }

    private boolean pickAppend = false;

    // ---------- סורק ----------
    private final List<File> scanFiles = new ArrayList<>();

    private void startScan() {
        try {
            com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions o =
                    new com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
                            .setGalleryImportAllowed(true)
                            .setPageLimit(20)
                            .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                            .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                            .build();
            com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(o)
                    .getStartScanIntent(this)
                    .addOnSuccessListener(sender -> {
                        try { startIntentSenderForResult(sender, REQ_SCAN, null, 0, 0, 0); }
                        catch (Exception e) { emitErr("scanError", "לא הצלחתי לפתוח את הסורק"); }
                    })
                    .addOnFailureListener(e -> emitErr("scanError", "הסורק לא זמין בטלפון הזה. ודא ש\"שירותי Google Play\" מעודכנים"));
        } catch (Throwable e) {
            emitErr("scanError", "הסורק לא זמין בטלפון הזה");
        }
    }

    private void scanResult(int res, Intent data) {
        if (res != RESULT_OK || data == null) { emit("scanCancel", "{}"); return; }
        try {
            com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult r =
                    com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(data);
            if (r == null || r.getPages() == null || r.getPages().isEmpty()) { emit("scanCancel", "{}"); return; }
            File dir = new File(getCacheDir(), "scan");
            if (!dir.exists()) dir.mkdirs();
            for (File f : dir.listFiles() == null ? new File[0] : dir.listFiles()) if (f.getName().startsWith("p")) f.delete();
            scanFiles.clear();
            org.json.JSONArray pages = new org.json.JSONArray();
            int k = 0;
            for (com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.Page p : r.getPages()) {
                File f = new File(dir, "p" + (k++) + ".jpg");
                try (java.io.InputStream in = getContentResolver().openInputStream(p.getImageUri());
                     java.io.OutputStream out = new java.io.FileOutputStream(f)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                android.graphics.BitmapFactory.Options bo = new android.graphics.BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
                scanFiles.add(f);
                pages.put(new org.json.JSONArray().put(bo.outWidth).put(bo.outHeight));
            }
            JSONObject o = new JSONObject();
            o.put("pages", pages);
            emit("scanned", o.toString());
        } catch (Exception e) {
            emitErr("scanError", "לא הצלחתי לקרוא את הסריקה");
        }
    }

    /** בונה מהסריקות קובץ PDF בגודל A4, כשכל סריקה בגודל האמיתי שלה (או מותאמת לדף) */
    private void scanBuild(String json) {
        final List<File> fs = new ArrayList<>(scanFiles);
        if (fs.isEmpty()) return;
        docExec.submit(() -> {
            android.graphics.pdf.PdfDocument pdf = new android.graphics.pdf.PdfDocument();
            try {
                JSONObject o = new JSONObject(json);
                String type = o.optString("type", "fit");
                float mm = 72f / 25.4f, PW = 595.28f, PH = 841.89f;
                float wmm = (float) o.optDouble("w", 0), hmm = (float) o.optDouble("h", 0);
                boolean both = o.optBoolean("both", false), append = o.optBoolean("append", false);
                android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG | android.graphics.Paint.ANTI_ALIAS_FLAG);
                int i = 0, no = 1;
                while (i < fs.size()) {
                    android.graphics.pdf.PdfDocument.Page pg = pdf.startPage(new android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, no++).create());
                    Canvas c = pg.getCanvas();
                    if (type.equals("fit") || wmm <= 0 || hmm <= 0) {
                        Bitmap b = scanBitmap(fs.get(i++), 2600);
                        float m = 8 * mm, k = Math.min((PW - 2 * m) / b.getWidth(), (PH - 2 * m) / b.getHeight());
                        float w = b.getWidth() * k, h = b.getHeight() * k;
                        c.drawBitmap(b, null, new RectF((PW - w) / 2, (PH - h) / 2, (PW + w) / 2, (PH + h) / 2), paint);
                        b.recycle();
                    } else {
                        float tw = wmm * mm, th = hmm * mm;
                        int per = both && (2 * Math.min(tw, th) + 12 * mm + 40 * mm <= PH) && Math.max(tw, th) <= PW ? 2 : 1;
                        float y = per == 2 ? 25 * mm : (th >= PH - 1 ? 0 : 20 * mm);
                        for (int k = 0; k < per && i < fs.size(); k++) {
                            File f = fs.get(i++);
                            Bitmap b = scanBitmap(f, Math.round(Math.max(tw, th) / 72f * 300f));
                            float w = tw, h = th;
                            boolean imgLand = b.getWidth() > b.getHeight();
                            if (imgLand != (w > h)) { float t = w; w = h; h = t; } // לפי כיוון הסריקה
                            if (w > PW) { float s2 = PW / w; w *= s2; h *= s2; }
                            if (h > PH) { float s2 = PH / h; w *= s2; h *= s2; }
                            float x = (PW - w) / 2;
                            float yy = per == 1 && h >= PH - 1 ? 0 : y;
                            if (per == 1 && h < PH - 1 && h > PH - 40 * mm) yy = (PH - h) / 2;
                            c.drawBitmap(b, null, new RectF(x, yy, x + w, yy + h), paint);
                            b.recycle();
                            y = yy + h + 12 * mm;
                        }
                    }
                    pdf.finishPage(pg);
                }
                java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("dd.MM HH-mm", java.util.Locale.US);
                File out = new File(new File(getCacheDir(), "scan"), "סריקה " + df.format(new java.util.Date()) + ".pdf");
                try (java.io.FileOutputStream fo = new java.io.FileOutputStream(out)) { pdf.writeTo(fo); }
                pdf.close();
                List<Uri> l = new ArrayList<>();
                l.add(Uri.fromFile(out));
                openUris(l, append);
            } catch (Throwable e) {
                try { pdf.close(); } catch (Exception ignored) {}
                emitErr("docError", "לא הצלחתי להכין את הסריקה");
            }
        });
    }

    private static Bitmap scanBitmap(File f, int maxSide) {
        android.graphics.BitmapFactory.Options bo = new android.graphics.BitmapFactory.Options();
        bo.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
        int s = 1;
        while (Math.max(bo.outWidth, bo.outHeight) / (s * 2) >= maxSide) s *= 2;
        bo = new android.graphics.BitmapFactory.Options();
        bo.inSampleSize = s;
        return android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
    }

    // ---------- חיבור ישיר (Wi-Fi Direct) ----------

    private static final int REQ_DIRECT = 77;
    private String[] directArgs;
    private boolean directBusy;

    private String[] directPerms() {
        return android.os.Build.VERSION.SDK_INT >= 33
                ? new String[]{"android.permission.NEARBY_WIFI_DEVICES"}
                : new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasDirectPerms() {
        for (String p : directPerms())
            if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private void directGo(String ssid, String pass, String hint) {
        if (directBusy) return;
        if (!hasDirectPerms()) {
            directArgs = new String[]{ssid, pass, hint};
            requestPermissions(directPerms(), REQ_DIRECT);
            return;
        }
        directBusy = true;
        new Direct(this, netExec).start(ssid, pass, hint, new Direct.Listener() {
            public void status(String msg) { emitErr("directStatus", msg); }
            public void ok(JSONObject printer) {
                directBusy = false;
                emit("printer", printer.toString());
                emit("directOk", printer.toString());
            }
            public void fail(String msg, String code) {
                directBusy = false;
                try {
                    JSONObject o = new JSONObject();
                    o.put("msg", msg);
                    o.put("code", code);
                    emit("directFail", o.toString());
                } catch (Exception ignored) {}
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_DIRECT) return;
        String[] a = directArgs;
        directArgs = null;
        if (a != null && hasDirectPerms()) directGo(a[0], a[1], a[2]);
        else {
            try {
                JSONObject o = new JSONObject();
                o.put("msg", "בלי ההרשאה \"מכשירים בקרבת מקום\" אי אפשר להתחבר ישירות למדפסת");
                o.put("code", "perm");
                emit("directFail", o.toString());
            } catch (Exception ignored) {}
        }
    }

    // ---------- תקשורת עם הממשק ----------

    private void emit(String ev, String json) {
        main.post(() -> web.evaluateJavascript("window.App&&App.on(" + JSONObject.quote(ev) + "," + json + ")", null));
    }

    private void emitErr(String ev, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("msg", msg == null ? "תקלה לא ידועה" : msg);
            emit(ev, o.toString());
        } catch (Exception ignored) {}
    }

    private static String b64(Bitmap b, int q) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, q, bo);
        return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
    }

    private void openExternal(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
    }

    private File work() {
        File f = new File(getCacheDir(), "work");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    private final class Bridge {

        @JavascriptInterface
        public String version() { return BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")"; }

        @JavascriptInterface
        public void pick(boolean append) {
            pickAppend = append && doc != null;
            main.post(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*", "text/plain"});
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(i, REQ_PICK); } catch (Exception e) { emitErr("docError", "לא נמצא בוחר קבצים"); }
            });
        }

        @JavascriptInterface
        public void text(String t, String title, boolean append) {
            openText(t, title == null || title.isEmpty() ? "טקסט" : title, append && doc != null);
        }

        /** הקובץ ששותף מבחוץ: להוסיף לרשימה או להחליף */
        @JavascriptInterface
        public void acceptShare(boolean append) {
            List<Uri> u = pendingShare;
            String t = pendingText;
            pendingShare = null;
            pendingText = null;
            if (u != null) openUris(u, append);
            else if (t != null) openText(t, "הודעה", append);
        }

        @JavascriptInterface
        public void removeSource(int i) {
            List<Object> next = new ArrayList<>(sources);
            if (i < 0 || i >= next.size()) return;
            next.remove(i);
            if (next.isEmpty()) { clearDoc(); return; }
            keepProject = true;
            loadSources(next, false);
        }

        /** סידור מחדש של הקבצים: order = רשימת המספרים הקיימים בסדר החדש */
        @JavascriptInterface
        public void reorderSources(String order) {
            try {
                org.json.JSONArray a = new org.json.JSONArray(order);
                List<Object> cur = new ArrayList<>(sources);
                if (a.length() != cur.size()) return;
                List<Object> next = new ArrayList<>();
                for (int k = 0; k < a.length(); k++) next.add(cur.get(a.getInt(k)));
                keepProject = true;
                loadSources(next, false);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void clearDoc() {
            lastCleared = new ArrayList<>(sources);
            sources.clear();
            docExec.submit(() -> setDoc(null, false));
            emit("cleared", "{}");
        }

        @JavascriptInterface
        public void restoreDoc() {
            List<Object> l = lastCleared;
            lastCleared = null;
            if (l != null && !l.isEmpty()) { keepProject = true; loadSources(l, false); }
        }

        @JavascriptInterface
        public void saveProject(String id, String meta) {
            docExec.submit(() -> saveProjectNow(id, meta));
        }

        /** רשימת הפרויקטים. הדפסות שבארכיון יותר משבוע נמחקות כאן. */
        @JavascriptInterface
        public String listProjects() {
            org.json.JSONArray out = new org.json.JSONArray();
            try {
                File[] dirs = projectsDir().listFiles();
                long now = System.currentTimeMillis();
                if (dirs != null) for (File d : dirs) {
                    File m = new File(d, "meta.json");
                    if (!m.exists()) { if (now - d.lastModified() > 3600_000L) deleteTree(d); continue; }
                    try {
                        JSONObject o = new JSONObject(readFile(m));
                        if ("printed".equals(o.optString("state")) && now - o.optLong("printedAt", now) > 7L * 24 * 3600_000L) { deleteTree(d); continue; }
                        org.json.JSONArray fs = o.optJSONArray("files");
                        if (fs != null) for (int i = 0; i < fs.length(); i++) fs.getJSONObject(i).remove("text");
                        out.put(o);
                    } catch (Exception e) { /* קובץ פגום – מדלגים */ }
                }
            } catch (Throwable ignored) {}
            return out.toString();
        }

        @JavascriptInterface
        public void deleteProject(String id) {
            if (!id.matches("[A-Za-z0-9_-]{1,40}")) return;
            docExec.submit(() -> deleteTree(new File(projectsDir(), id)));
        }

        @JavascriptInterface
        public void openProject(String id) {
            if (!id.matches("[A-Za-z0-9_-]{1,40}")) return;
            try {
                File dir = new File(projectsDir(), id);
                JSONObject meta = new JSONObject(readFile(new File(dir, "meta.json")));
                org.json.JSONArray fs = meta.getJSONArray("files");
                List<Object> next = new ArrayList<>();
                for (int i = 0; i < fs.length(); i++) {
                    JSONObject f = fs.getJSONObject(i);
                    if (f.has("text")) next.add(new String[]{f.getString("text"), f.optString("title", "טקסט")});
                    else {
                        File file = new File(new File(dir, f.getString("dir")), f.getString("name"));
                        if (file.exists()) next.add(Uri.fromFile(file));
                    }
                }
                if (next.isEmpty()) { emitErr("docError", "קבצי הפרויקט לא נמצאו"); return; }
                for (int i = 0; i < fs.length(); i++) fs.getJSONObject(i).remove("text");
                pendingProject = meta;
                loadSources(next, false);
            } catch (Exception e) {
                emitErr("docError", "לא ניתן לפתוח את הפרויקט");
            }
        }

        @JavascriptInterface
        public void thumbs(int width) {
            final Doc d = doc;
            if (d == null) return;
            docExec.submit(() -> {
                for (int i = 0; i < d.pages.size(); i++) {
                    if (doc != d) return;
                    try {
                        Bitmap b = d.thumb(i, width);
                        JSONObject o = new JSONObject();
                        o.put("i", i);
                        o.put("src", b64(b, 70));
                        b.recycle();
                        emit("thumb", o.toString());
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void preview(String settings, int sheet, int width, int seq) {
            previewSeq = seq;
            final Doc d = doc;
            if (d == null) return;
            docExec.submit(() -> {
                if (seq != previewSeq) return;
                try {
                    Settings s = Settings.parse(settings, d.pages.size());
                    Layout lay = new Layout(d, s);
                    JSONObject o = new JSONObject();
                    o.put("seq", seq);
                    o.put("sheets", lay.sheets.size());
                    o.put("paper", lay.paperCount());
                    o.put("front", lay.frontCount);
                    o.put("land", lay.isLandscape(Math.max(0, Math.min(sheet, lay.sheets.size() - 1))));
                    int idx = Math.max(0, Math.min(sheet, lay.sheets.size() - 1));
                    o.put("sheet", idx);
                    o.put("cells", lay.cellRects(idx));
                    if (!lay.sheets.isEmpty()) {
                        float[] fi = lay.fitInfo(idx);
                        if (fi != null) {
                            o.put("fitW", Math.round(fi[0] * 10) / 10.0);
                            o.put("fitH", Math.round(fi[1] * 10) / 10.0);
                            o.put("effPct", Math.round(fi[2] * 10) / 10.0);
                        }
                        Bitmap b = lay.preview(idx, width);
                        o.put("src", b64(b, 80));
                        b.recycle();
                    }
                    emit("preview", o.toString());
                } catch (Throwable e) {
                    emitErr("previewError", String.valueOf(e.getMessage()));
                }
            });
        }

        /** זכוכית מגדלת: תמונה חדה של דף אחד, כדי לקרוא מקרוב */
        @JavascriptInterface
        public void zoomSheet(String settings, int sheet, int width, int tag) {
            final Doc d = doc;
            if (d == null) return;
            docExec.submit(() -> {
                try {
                    Settings s = Settings.parse(settings, d.pages.size());
                    Layout lay = new Layout(d, s);
                    if (lay.sheets.isEmpty()) return;
                    int idx = Math.max(0, Math.min(sheet, lay.sheets.size() - 1));
                    Bitmap b = lay.preview(idx, Math.max(600, Math.min(3000, width)));
                    JSONObject o = new JSONObject();
                    o.put("tag", tag);
                    o.put("sheet", idx);
                    o.put("src", b64(b, 88));
                    b.recycle();
                    emit("zoomImg", o.toString());
                } catch (Throwable e) {
                    emitErr("zoomError", String.valueOf(e.getMessage()));
                }
            });
        }

        /** דפדוף בקונטרס: זוגות פנים/גב + תמונה ישרה של כל דף */
        @JavascriptInterface
        public void booklet(String settings, int width, int tag) {
            final Doc d = doc;
            if (d == null) return;
            docExec.submit(() -> {
                try {
                    Settings s = Settings.parse(settings, d.pages.size());
                    Layout lay = new Layout(d, s);
                    JSONObject o = new JSONObject();
                    o.put("tag", tag);
                    org.json.JSONArray lv = new org.json.JSONArray();
                    for (int[] p : lay.leaves()) lv.put(new org.json.JSONArray().put(p[0]).put(p[1]));
                    o.put("leaves", lv);
                    o.put("sheets", lay.sheets.size());
                    emit("booklet", o.toString());
                    for (int i = 0; i < lay.sheets.size(); i++) {
                        Bitmap b = lay.preview(i, width);
                        JSONObject im = new JSONObject();
                        im.put("tag", tag);
                        im.put("i", i);
                        im.put("land", lay.isLandscape(i));
                        im.put("src", b64(b, 82));
                        b.recycle();
                        emit("sheetImg", im.toString());
                    }
                } catch (Throwable e) {
                    emitErr("bookletError", String.valueOf(e.getMessage()));
                }
            });
        }

        @JavascriptInterface
        public void discover(boolean scan) {
            new Discovery(MainActivity.this, new Discovery.Listener() {
                public void found(JSONObject p) { emit("printer", p.toString()); }
                public void done(int count) { emit("discoverDone", "{\"count\":" + count + "}"); }
            }).start(scan, scan ? 4 : 6);
        }

        @JavascriptInterface
        public void directConnect(String ssid, String pass, String hint) {
            main.post(() -> directGo(ssid, pass, hint));
        }

        @JavascriptInterface
        public void directStop() { Direct.stop(MainActivity.this); }

        @JavascriptInterface
        public void scan() { main.post(MainActivity.this::startScan); }

        @JavascriptInterface
        public void scanBuild(String json) { MainActivity.this.scanBuild(json); }

        @JavascriptInterface
        public void probe(String host) {
            netExec.submit(() -> {
                JSONObject o = Discovery.probe(host);
                if (o != null) {
                    try { o.put("manual", true); } catch (Exception ignored) {}
                    emit("printer", o.toString());
                    emit("probeOk", o.toString());
                } else {
                    emitErr("probeFail", "לא נמצאה מדפסת בכתובת " + host);
                }
            });
        }

        @JavascriptInterface
        public void info(String uri) {
            netExec.submit(() -> {
                try {
                    Ipp.Resp r = Ipp.getPrinterAttributes(uri, 10000, "all", "media-col-default", "marker-names",
                            "marker-levels", "marker-colors", "marker-types", "marker-low-levels", "marker-high-levels");
                    if (!r.ok()) { emitErr("infoError", Ipp.statusText(r.status)); return; }
                    JSONObject o = PrintJob.printerJson(r);
                    o.put("_uri", uri);
                    emit("info", o.toString());
                } catch (Exception e) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("uri", uri);
                        o.put("msg", "המדפסת לא עונה. ודא שהיא דולקת ומחוברת לאותה רשת");
                        emit("infoError", o.toString());
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void print(String uri, String settings) {
            final Doc d = doc;
            if (d == null) { emitErr("docError", "לא נבחר קובץ"); return; }
            startJob(d, uri, settings);
        }

        @JavascriptInterface
        public void cancel() {
            PrintJob j = job;
            if (j != null) j.cancelled = true;
        }

        @JavascriptInterface
        public void testPage(String uri, String printerName) {
            docExec.submit(() -> {
                try {
                    File f = new File(work(), "test.pdf");
                    makeTestPage(f, printerName);
                    Doc t = Doc.fromPdfFile(f, "דף ניסיון");
                    startJob(t, uri, "{\"jobName\":\"דף ניסיון\",\"margin\":0}");
                } catch (Exception e) {
                    emitErr("docError", e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void systemPrint(String settings) {
            final Doc d = doc;
            if (d == null) return;
            buildPdf(d, settings, f -> main.post(() -> {
                PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                Settings s = Settings.parse(settings, d.pages.size());
                PrintAttributes.Builder ab = new PrintAttributes.Builder()
                        .setColorMode(s.color ? PrintAttributes.COLOR_MODE_COLOR : PrintAttributes.COLOR_MODE_MONOCHROME)
                        .setMediaSize(new PrintAttributes.MediaSize("custom", "נייר",
                                Math.round(s.paperW / 25.4f * 1000), Math.round(s.paperH / 25.4f * 1000)));
                pm.print(s.jobName, new FileAdapter(f, s.jobName), ab.build());
            }));
        }

        @JavascriptInterface
        public void sharePdf(String settings) {
            final Doc d = doc;
            if (d == null) return;
            buildPdf(d, settings, f -> main.post(() -> {
                try {
                    Uri u = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fp", f);
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("application/pdf");
                    i.putExtra(Intent.EXTRA_STREAM, u);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "שמירה / שיתוף של הקובץ המוכן"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "השיתוף נכשל", Toast.LENGTH_LONG).show();
                }
            }));
        }

        @JavascriptInterface
        public void open(String url) { main.post(() -> openExternal(url)); }

        @JavascriptInterface
        public void whatsapp(String text) {
            main.post(() -> openExternal("https://wa.me/972546137202?text=" + Uri.encode(text)));
        }

        @JavascriptInterface
        public void toast(String msg) { main.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show()); }

        @JavascriptInterface
        public void update() {
            Updater.checkAndUpdate(MainActivity.this, msg -> {
                try {
                    JSONObject o = new JSONObject();
                    o.put("msg", msg);
                    emit("updateMsg", o.toString());
                } catch (Exception ignored) {}
            }, false);
        }

        /** רשימת המדפסות מהמסך – נשמרת גם עבור שירות ההדפסה של אנדרואיד */
        @JavascriptInterface
        public void syncPrinters(String listJson, String curUri) {
            SmartPrintService.savePrinters(MainActivity.this, listJson, curUri);
        }

        /** פתיחת הגדרות ההדפסה של הטלפון, כדי להפעיל שם את "הדפסה חכמה" */
        @JavascriptInterface
        public void printSettings() {
            main.post(() -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_PRINT_SETTINGS)); }
                catch (Exception e) { Toast.makeText(MainActivity.this, "פתח: הגדרות ← חיבורים ← הגדרות חיבור נוספות ← הדפסה", Toast.LENGTH_LONG).show(); }
            });
        }

        @JavascriptInterface
        public void exit() { main.post(MainActivity.this::finish); }
    }

    /** המסך נטען מחדש בזמן הדפסה (או אחריה) – מחזירים את חלון ההדפסה למצב שבו הוא היה. */
    private void resumeJobUi() {
        if (job == null && (jobSeen || jobLast == null)) return;
        try {
            JSONObject o = new JSONObject();
            o.put("title", jobTitle == null ? "" : jobTitle);
            o.put("running", job != null);
            o.put("last", jobLast == null ? new JSONObject() : new JSONObject(jobLast));
            emit("jobResume", o.toString());
            jobSeen = true;
        } catch (Exception ignored) {}
    }

    private static void jobEmit(String st) {
        jobLast = st;
        MainActivity a = live;
        if (a != null && a.pageReady && !a.isFinishing()) { a.emit("job", st); jobSeen = true; }
        else jobSeen = false;
    }

    private void startJob(Doc d, String uri, String settings) {
        PrintJob j = new PrintJob();
        job = j;
        jobLast = null;
        jobSeen = true;
        synchronized (d) { d.jobsUsing++; }
        final android.content.Context app = getApplicationContext();
        jobExec.submit(() -> {
            try {
                Settings s = Settings.parse(settings, d.pages.size());
                jobTitle = s.jobName;
                KeepAlive.start(app, s.jobName);
                j.run(d, s, uri, work(), st -> jobEmit(st.toString()));
            } finally {
                KeepAlive.stop(app);
                synchronized (d) {
                    d.jobsUsing--;
                    if (d.jobsUsing == 0 && d.closeWhenFree) d.close();
                }
                if (job == j) job = null;
            }
        });
    }

    interface FileReady { void ready(File f); }

    private void buildPdf(Doc d, String settings, FileReady cb) {
        emit("job", "{\"stage\":\"prepare\",\"msg\":\"מכין קובץ PDF…\",\"pct\":0,\"local\":true}");
        docExec.submit(() -> {
            try {
                Settings s = Settings.parse(settings, d.pages.size());
                s.copies = 1;
                if (s.duplex.equals("manual")) s.duplex = "none";
                Layout lay = new Layout(d, s);
                File f = new File(work(), safeName(s.jobName) + ".pdf");
                PrintJob.writePdf(lay, lay.sequence(), f, 200, (done, total) ->
                        emit("job", "{\"stage\":\"prepare\",\"local\":true,\"msg\":\"מכין דף " + done + " מתוך " + total + "\",\"pct\":" + (done * 100 / total) + "}"));
                emit("job", "{\"stage\":\"localDone\",\"local\":true,\"msg\":\"הקובץ מוכן\",\"pct\":100}");
                cb.ready(f);
            } catch (Throwable e) {
                emit("job", "{\"stage\":\"error\",\"local\":true,\"msg\":\"הכנת הקובץ נכשלה\"}");
            }
        });
    }

    private static String safeName(String n) {
        String s = n == null ? "" : n.replaceAll("[^\\p{L}\\p{N} _.-]", "").trim();
        return s.isEmpty() ? "מסמך" : s;
    }

    /** מעביר קובץ PDF מוכן למערכת ההדפסה של אנדרואיד. */
    private static final class FileAdapter extends PrintDocumentAdapter {
        final File f;
        final String name;

        FileAdapter(File f, String name) { this.f = f; this.name = name; }

        @Override
        public void onLayout(PrintAttributes o, PrintAttributes n, CancellationSignal c, LayoutResultCallback cb, Bundle e) {
            if (c.isCanceled()) { cb.onLayoutCancelled(); return; }
            cb.onLayoutFinished(new PrintDocumentInfo.Builder(safeName(name) + ".pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), true);
        }

        @Override
        public void onWrite(PageRange[] pages, ParcelFileDescriptor dest, CancellationSignal c, WriteResultCallback cb) {
            try (InputStream in = new FileInputStream(f); OutputStream out = new FileOutputStream(dest.getFileDescriptor())) {
                Doc.copy(in, out);
                cb.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
            } catch (Exception e) {
                cb.onWriteFailed(e.getMessage());
            }
        }
    }

    /** דף ניסיון: כותרת בעברית, פרטי המדפסת, סולם גוונים וקווים דקים. */
    private void makeTestPage(File out, String printerName) throws Exception {
        PdfDocument pdf = new PdfDocument();
        PdfDocument.Page p = pdf.startPage(new PdfDocument.PageInfo.Builder(595, 842, 1).create());
        Canvas c = p.getCanvas();
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setTextAlign(Paint.Align.CENTER);
        t.setColor(0xFF000000);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextSize(34);
        c.drawText("דף ניסיון", 297, 110, t);
        t.setTypeface(Typeface.DEFAULT);
        t.setTextSize(16);
        c.drawText("הדפסה חכמה – חי אפליקציות", 297, 140, t);
        t.setTextSize(13);
        c.drawText(printerName == null ? "" : printerName, 297, 175, t);
        c.drawText(new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ROOT).format(new Date()), 297, 195, t);
        Paint f = new Paint();
        for (int i = 0; i <= 10; i++) {
            int v = 255 - i * 255 / 10;
            f.setColor(Color.rgb(v, v, v));
            c.drawRect(72 + i * 41, 240, 72 + (i + 1) * 41, 300, f);
        }
        Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
        st.setStyle(Paint.Style.STROKE);
        st.setColor(0xFF000000);
        c.drawRect(72, 240, 523, 300, st);
        t.setTextSize(11);
        c.drawText("סולם גוונים: מלבן – עד שחור מלא", 297, 318, t);
        for (int i = 0; i < 8; i++) {
            st.setStrokeWidth(0.25f * (i + 1));
            c.drawLine(72, 360 + i * 22, 523, 360 + i * 22, st);
        }
        int[] colors = {0xFFE53935, 0xFF43A047, 0xFF1E88E5, 0xFFFDD835, 0xFF000000};
        for (int i = 0; i < colors.length; i++) {
            f.setColor(colors[i]);
            c.drawCircle(137 + i * 80, 580, 28, f);
        }
        t.setTextSize(11);
        c.drawText("עיגולים צבעוניים (במדפסת שחור-לבן הם יוצאו בגווני אפור)", 297, 630, t);
        st.setStrokeWidth(1);
        c.drawRect(14, 14, 581, 828, st);
        t.setTextSize(10);
        c.drawText("המסגרת הדקה מסמנת 5 מ\"מ מקצה הדף", 297, 815, t);
        pdf.finishPage(p);
        try (OutputStream os = new FileOutputStream(out)) { pdf.writeTo(os); }
        pdf.close();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("window.App?App.back():false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (live == this) live = null;
        Doc d = doc;
        if (d != null && d.jobsUsing == 0) d.close();
    }
}
