package com.chaiapps.print;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.print.PrintJobInfo;
import android.printservice.PrintService;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

/** "עוד אפשרויות" במסך ההדפסה של אנדרואיד: עמודים בדף, הכפלה, גודל התוכן, שוליים וכהות. */
public class SvcOptionsActivity extends Activity {

    static final String K_NUP = "sp_nup", K_REPEAT = "sp_repeat", K_PCT = "sp_pct", K_MARGIN = "sp_margin", K_DARK = "sp_dark";

    private PrintJobInfo info;
    private int nup = 1, pct = 100, margin = 0, dark = 0;
    private boolean repeat = false;
    private TextView nupV, pctV, marV;
    private Switch repeatSw;

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private int opt(String k, int def) {
        try { return info != null && info.hasAdvancedOption(k) ? info.getAdvancedIntOption(k) : def; } catch (Exception e) { return def; }
    }

    private TextView label(String t, boolean bold) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(bold ? 16 : 13);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(0, dp(bold ? 16 : 2), 0, dp(4));
        return v;
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("הדפסה חכמה – עוד אפשרויות");
        info = getIntent().getParcelableExtra(PrintService.EXTRA_PRINT_JOB_INFO);
        nup = Math.max(1, Math.min(100, opt(K_NUP, 1)));
        repeat = opt(K_REPEAT, 0) == 1;
        pct = Math.max(10, Math.min(100, opt(K_PCT, 100)));
        margin = Math.max(0, Math.min(25, opt(K_MARGIN, 0)));
        dark = Math.max(-2, Math.min(2, opt(K_DARK, 0)));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setPadding(dp(22), dp(6), dp(22), dp(16));

        // עמודים בכל דף
        root.addView(label("עמודים בכל דף", true));
        LinearLayout step = new LinearLayout(this);
        step.setOrientation(LinearLayout.HORIZONTAL);
        step.setGravity(Gravity.CENTER_VERTICAL);
        Button minus = new Button(this);
        minus.setText("−");
        Button plus = new Button(this);
        plus.setText("+");
        nupV = new TextView(this);
        nupV.setTextSize(20);
        nupV.setTypeface(Typeface.DEFAULT_BOLD);
        nupV.setGravity(Gravity.CENTER);
        step.addView(plus, new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
        step.addView(nupV, new LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT));
        step.addView(minus, new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(step);
        plus.setOnClickListener(v -> { nup = Math.min(100, nup + 1); show(); });
        minus.setOnClickListener(v -> { nup = Math.max(1, nup - 1); show(); });

        // הכפלה
        repeatSw = new Switch(this);
        repeatSw.setText("הכפלה – אותו עמוד חוזר וממלא את הדף");
        repeatSw.setTextSize(15);
        repeatSw.setPadding(0, dp(12), 0, dp(4));
        repeatSw.setChecked(repeat);
        repeatSw.setOnCheckedChangeListener((v, on) -> { repeat = on; if (on && nup < 2) nup = 2; show(); });
        root.addView(repeatSw);

        // גודל התוכן
        pctV = label("", true);
        root.addView(pctV);
        SeekBar ps = new SeekBar(this);
        ps.setMax(90);
        ps.setProgress(pct - 10);
        ps.setOnSeekBarChangeListener(new Seek() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { pct = p + 10; show(); }
        });
        root.addView(ps);
        root.addView(label("100% = התוכן ממלא את הדף. פחות מזה – התוכן קטן יותר, במרכז הדף.", false));

        // שוליים
        marV = label("", true);
        root.addView(marV);
        SeekBar ms = new SeekBar(this);
        ms.setMax(25);
        ms.setProgress(margin);
        ms.setOnSeekBarChangeListener(new Seek() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { margin = p; show(); }
        });
        root.addView(ms);

        // כהות
        root.addView(label("כהות ההדפסה", true));
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"חיסכון גדול בטונר", "חיסכון בטונר", "רגיל", "כהה", "כהה מאוד"});
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setSelection(dark + 2);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { dark = pos - 2; }
            public void onNothingSelected(AdapterView<?> p) {}
        });
        root.addView(sp);

        // כפתורים
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(20), 0, 0);
        Button ok = new Button(this);
        ok.setText("אישור");
        Button cancel = new Button(this);
        cancel.setText("ביטול");
        btns.addView(ok, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        btns.addView(cancel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(btns);
        ok.setOnClickListener(v -> done());
        cancel.setOnClickListener(v -> { setResult(RESULT_CANCELED); finish(); });

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
        getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        show();
    }

    private void show() {
        nupV.setText(String.valueOf(nup));
        pctV.setText("גודל התוכן: " + pct + "%");
        marV.setText("שוליים: " + margin + " מ\"מ");
        if (repeatSw.isChecked() != repeat) repeatSw.setChecked(repeat);
    }

    private void done() {
        if (info == null) { setResult(RESULT_CANCELED); finish(); return; }
        try {
            PrintJobInfo.Builder b = new PrintJobInfo.Builder(info);
            b.putAdvancedOption(K_NUP, nup);
            b.putAdvancedOption(K_REPEAT, repeat && nup > 1 ? 1 : 0);
            b.putAdvancedOption(K_PCT, pct);
            b.putAdvancedOption(K_MARGIN, margin);
            b.putAdvancedOption(K_DARK, dark);
            Intent res = new Intent();
            res.putExtra(PrintService.EXTRA_PRINT_JOB_INFO, b.build());
            setResult(RESULT_OK, res);
        } catch (Exception e) {
            setResult(RESULT_CANCELED);
        }
        finish();
    }

    private abstract static class Seek implements SeekBar.OnSeekBarChangeListener {
        public void onStartTrackingTouch(SeekBar s) {}
        public void onStopTrackingTouch(SeekBar s) {}
    }
}
