package com.wb.audiotune.model;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 单个 PEQ 滤波器。
 *
 * <p>JSON 键与 {@code tools/analyze.py::PEQ} 的 {@code asdict} 输出逐字段一致
 * （{@code kind} / {@code freq} / {@code gain_db} / {@code q}），因此端侧导出可以直接
 * 被 {@code deployment/presets.py}、{@code closed_loop.py} 读取，不需要任何转换。
 *
 * <p>{@link #enabled} 只是端侧 UI 的开关状态，<b>不</b>进 JSON：导出与下发时
 * 只包含启用的滤波器，避免"界面上看着有 8 段、实际下发 6 段"这类静默不一致。
 */
public final class EqFilter {

    public String kind;
    public double freq;
    public double gainDb;
    public double q;
    public boolean enabled = true;

    public EqFilter(String kind, double freq, double gainDb, double q) {
        this.kind = kind == null ? "peak" : kind;
        this.freq = freq;
        this.gainDb = gainDb;
        this.q = q;
    }

    public EqFilter copy() {
        EqFilter f = new EqFilter(kind, freq, gainDb, q);
        f.enabled = enabled;
        return f;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("kind", kind);
        o.put("freq", round(freq, 1));
        o.put("gain_db", round(gainDb, 2));
        o.put("q", round(q, 2));
        return o;
    }

    public static EqFilter fromJson(JSONObject o) {
        return new EqFilter(o.optString("kind", "peak"),
                o.optDouble("freq", 1000.0),
                o.optDouble("gain_db", 0.0),
                o.optDouble("q", 1.0));
    }

    private static double round(double v, int digits) {
        double p = Math.pow(10, digits);
        return Math.round(v * p) / p;
    }
}
