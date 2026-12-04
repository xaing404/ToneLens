package com.wb.audiotune.export;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import com.wb.audiotune.R;
import com.wb.audiotune.data.SessionStore;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.model.EqFilter;
import com.wb.audiotune.model.EqPlan;
import com.wb.audiotune.model.SessionResult;
import com.wb.audiotune.ui.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Locale;

/**
 * 导出：JSON（可回灌）/ CSV（曲线）/ REW 兼容 txt / 图片。
 *
 * <p>四种格式对应报告 §5.10 的导出清单。键名与单位保持 snake_case + Hz/dB，
 * 与 Python 侧一致，方便直接喂给 {@code deployment/presets.py} 与 {@code closed_loop.py}。
 */
public final class Exporter {

    private Exporter() {
    }

    /** 完整会话 JSON：eq 段换成当前（可能已微调的）方案，指标与曲线按预览重算。 */
    public static File sessionJson(SessionStore store, SessionResult s, EqPlan plan,
                                   EqPreview.Result p, String style, String styleName)
            throws Exception {
        JSONObject o = s.toJson();
        o.put("eq", plan.toJson());

        JSONObject in = o.optJSONObject("input");
        if (in == null) {
            in = new JSONObject();
            o.put("input", in);
        }
        in.put("style", style);
        in.put("style_name", styleName);

        JSONObject m = o.optJSONObject("metrics");
        if (m == null) {
            m = new JSONObject();
            o.put("metrics", m);
        }
        m.put("rms_error_before_db", round(p.rmsBeforeDb, 2));
        m.put("rms_error_after_db", round(p.rmsAfterDb, 2));
        m.put("max_error_after_db", round(p.maxAfterDb, 2));
        m.put("score_before", p.scoreBefore);
        m.put("score_after", p.scoreAfter);

        JSONObject c = o.optJSONObject("curves");
        if (c == null) {
            c = new JSONObject();
            o.put("curves", c);
        }
        c.put("target_db", arr(p.target));
        c.put("corrected_db", arr(p.predicted));
        c.put("eq_db", arr(p.eqDb));

        File out = new File(store.exportDir(), s.tag + "_session.json");
        return store.writeText(out, o.toString(2));
    }

    /** 仅 EQ 方案：与 deployment/takes/eq_<style>.json 同结构。 */
    public static File planJson(SessionStore store, String tag, EqPlan plan) throws Exception {
        File out = new File(store.exportDir(), "eq_" + tag + ".json");
        return store.writeText(out, plan.toJson().toString(2));
    }

    /** 曲线 CSV：freq_hz, measured_db, target_db, predicted_db, eq_db。 */
    public static File curvesCsv(SessionStore store, String tag, EqPreview.Result p)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("freq_hz,measured_db,target_db,predicted_db,eq_db\n");
        for (int i = 0; i < p.freq.length; i++) {
            sb.append(fmt(p.freq[i], 1)).append(',')
                    .append(fmt(val(p.measured, i), 2)).append(',')
                    .append(fmt(val(p.target, i), 2)).append(',')
                    .append(fmt(val(p.predicted, i), 2)).append(',')
                    .append(fmt(val(p.eqDb, i), 2)).append('\n');
        }
        File out = new File(store.exportDir(), tag + "_curves.csv");
        return store.writeText(out, sb.toString());
    }

    /**
     * REW 兼容文本：{@code Filter 1: ON PK Fc 55 Hz Gain -9.0 dB Q 6.0}。
     * preamp / makeup 以注释行给出，REW 读不读都不影响滤波器解析。
     */
    public static File rewTxt(SessionStore store, String tag, EqPlan plan) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("# ToneLens EQ export (REW compatible)\n");
        sb.append("# preamp_db: ").append(fmt(plan.preampDb, 2)).append('\n');
        sb.append("# makeup_db: ").append(fmt(plan.makeupDb, 2)).append('\n');
        int n = 0;
        for (EqFilter f : plan.filters) {
            if (!f.enabled) {
                continue;
            }
            n++;
            String kind;
            if ("lowshelf".equals(f.kind)) {
                kind = "LS";
            } else if ("highshelf".equals(f.kind)) {
                kind = "HS";
            } else {
                kind = "PK";
            }
            sb.append(String.format(Locale.US,
                    "Filter %d: ON %s Fc %.1f Hz Gain %.1f dB Q %.2f%n",
                    n, kind, f.freq, f.gainDb, f.q));
        }
        File out = new File(store.exportDir(), tag + "_rew.txt");
        return store.writeText(out, sb.toString());
    }

    /** 曲线图片：图 + 参数水印，可直接分享。 */
    public static File chartPng(SessionStore store, String tag, View chart, List<String> footer)
            throws Exception {
        int w = Math.max(chart.getWidth(), 480);
        int h = Math.max(chart.getHeight(), 240);
        float density = chart.getResources().getDisplayMetrics().density;
        int lineH = (int) (18 * density);
        int footerH = (int) (16 * density) + footer.size() * lineH;

        Bitmap bmp = Bitmap.createBitmap(w, h + footerH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Ui.color(chart.getContext(), R.color.bg_root));
        canvas.save();
        canvas.translate(0, 0);
        chart.draw(canvas);
        canvas.restore();

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Ui.color(chart.getContext(), R.color.text_primary));
        p.setTextSize(12 * density);
        int y = h + (int) (14 * density);
        for (String s : footer) {
            canvas.drawText(s, 8 * density, y, p);
            y += lineH;
        }

        File out = new File(store.exportDir(), tag + "_chart.png");
        FileOutputStream fos = new FileOutputStream(out);
        try {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        } finally {
            fos.close();
            bmp.recycle();
        }
        return out;
    }

    private static double val(double[] a, int i) {
        return (a != null && i < a.length) ? a[i] : 0.0;
    }

    private static String fmt(double v, int digits) {
        return String.format(Locale.US, "%." + digits + "f", v);
    }

    private static JSONArray arr(double[] v) throws org.json.JSONException {
        JSONArray a = new JSONArray();
        if (v != null) {
            for (double x : v) {
                a.put(x);
            }
        }
        return a;
    }

    private static double round(double v, int digits) {
        double p = Math.pow(10, digits);
        return Math.round(v * p) / p;
    }
}
