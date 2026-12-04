package com.wb.audiotune.model;

import org.json.JSONObject;

/**
 * 一次 take 的采集元数据，对应设备端写出的 {@code meta_<tag>.json}。
 *
 * <p>键名与 {@code MainActivity} 写盘时完全一致，控制端 {@code deployment/run_take.py}
 * 直接按这些键读取，因此这里只做"读"，不改结构。
 */
public final class SessionMeta {

    public String tag = "";
    public String signal = "";
    public double signalDurationS;
    public String source = "?";
    public int sampleRate;
    public int frames;
    public double durationS;
    public double peak;
    public double peakDbfs;
    public double rmsDbfs;
    public boolean clipped;
    public long elapsedMs;
    public String eq = "{}";
    public String model = "";
    public int sdk;
    public int volume;
    public int volumeMax;
    public long ts;

    public static SessionMeta fromJson(JSONObject o, String tag) {
        SessionMeta m = new SessionMeta();
        m.tag = o.optString("tag", tag);
        m.signal = o.optString("signal", "");
        m.signalDurationS = o.optDouble("signal_duration_s", 0);
        m.source = o.optString("source", "?");
        m.sampleRate = o.optInt("sample_rate", 48000);
        m.frames = o.optInt("frames", 0);
        m.durationS = o.optDouble("duration_s", 0);
        m.peak = o.optDouble("peak", 0);
        m.peakDbfs = o.optDouble("peak_dbfs", 0);
        m.rmsDbfs = o.optDouble("rms_dbfs", 0);
        m.clipped = o.optBoolean("clipped", false);
        m.elapsedMs = o.optLong("elapsed_ms", 0);
        m.eq = o.optString("eq", "{}");
        m.model = o.optString("model", "");
        m.sdk = o.optInt("sdk", 0);
        m.volume = o.optInt("volume", -1);
        m.volumeMax = o.optInt("volume_max", -1);
        m.ts = o.optLong("ts", 0L);
        return m;
    }
}
