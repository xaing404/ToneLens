package com.wb.audiotune.model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一套 EQ 方案：preamp（headroom）+ makeup（响度）+ 滤波器级联。
 *
 * <p>字段与 {@code tools/analyze.py::analyze()} 输出的 {@code eq} 段一致：
 * {@code preamp_db} / {@code makeup_db} / {@code loudness_delta_db} /
 * {@code predicted_peak_db} / {@code limiter} / {@code filters}。
 *
 * <p>两个增益的分工不能混（见 deployment/修复文档.md FIX-01）：
 * preamp 只负责给 EQ 的提升留 headroom，makeup 负责把平均响度补回来；
 * 测量链路必须强制 makeup = 0，否则测到的是限幅后的响应，闭环验证失效。
 */
public final class EqPlan {

    public double preampDb;
    public double makeupDb;
    public double loudnessDeltaDb;
    public double predictedPeakDb;
    public boolean limiter;
    public final List<EqFilter> filters = new ArrayList<EqFilter>();

    public EqPlan() {
    }

    public EqPlan copy() {
        EqPlan p = new EqPlan();
        p.preampDb = preampDb;
        p.makeupDb = makeupDb;
        p.loudnessDeltaDb = loudnessDeltaDb;
        p.predictedPeakDb = predictedPeakDb;
        p.limiter = limiter;
        for (EqFilter f : filters) {
            p.filters.add(f.copy());
        }
        return p;
    }

    /** 启用中的滤波器数量（导出与下发都只算这些）。 */
    public int enabledCount() {
        int n = 0;
        for (EqFilter f : filters) {
            if (f.enabled) {
                n++;
            }
        }
        return n;
    }

    /** 完整 JSON（含 makeup），用于导出与播放验证。 */
    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("preamp_db", round(preampDb, 2));
        o.put("makeup_db", round(makeupDb, 2));
        o.put("loudness_delta_db", round(loudnessDeltaDb, 2));
        o.put("predicted_peak_db", round(predictedPeakDb, 2));
        o.put("limiter", limiter);
        JSONArray arr = new JSONArray();
        for (EqFilter f : filters) {
            if (f.enabled) {
                arr.put(f.toJson());
            }
        }
        o.put("filters", arr);
        return o;
    }

    /**
     * 压缩成单行 JSON。
     *
     * <p>与 {@code deployment/run_take.py} 的处理一致：经 adb 下发时必须压缩并加单引号，
     * 否则设备端 shell 会把 JSON 拆成多个 token，应用静默回退 identity（等于没下发）。
     * 端侧进程内调用不经过 shell，但保持同一格式可以让"界面里复制的 JSON"直接粘贴给 adb。
     */
    public String toCompactString() {
        try {
            return toJson().toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    public static EqPlan fromJson(JSONObject o) {
        EqPlan p = new EqPlan();
        if (o == null) {
            return p;
        }
        p.preampDb = o.optDouble("preamp_db", 0.0);
        p.makeupDb = o.optDouble("makeup_db", 0.0);
        p.loudnessDeltaDb = o.optDouble("loudness_delta_db", 0.0);
        p.predictedPeakDb = o.optDouble("predicted_peak_db", 0.0);
        p.limiter = o.optBoolean("limiter", false);
        JSONArray arr = o.optJSONArray("filters");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject fo = arr.optJSONObject(i);
                if (fo != null) {
                    p.filters.add(EqFilter.fromJson(fo));
                }
            }
        }
        return p;
    }

    private static double round(double v, int digits) {
        double p = Math.pow(10, digits);
        return Math.round(v * p) / p;
    }
}
