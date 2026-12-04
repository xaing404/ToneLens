package com.wb.audiotune.model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次分析结果的完整镜像，对应 {@code tools/analyze.py::analyze()} 的输出
 * （也是报告 §5.12 的数据契约）。
 *
 * <p>端侧<b>不</b>重算测量与拟合：IR 反卷积、加窗、PEQ 贪心拟合都留在 Python 侧
 * （AGENTS.md §4 明确 MainActivity 不做信号处理）。这里只负责把 JSON 读进内存、
 * 让 UI 能改 EQ 并实时预览，导出时再写回同一套键名。
 */
public final class SessionResult {

    /** 低频模态：20–300 Hz 内的突出峰。 */
    public static final class Mode {
        public double freqHz;
        public double gainDb;
        public double q;
        public double bwHz;

        public static Mode fromJson(JSONObject o) {
            Mode m = new Mode();
            m.freqHz = o.optDouble("freq_hz", 0);
            m.gainDb = o.optDouble("gain_db", 0);
            m.q = o.optDouble("q", 0);
            m.bwHz = o.optDouble("bw_hz", 0);
            return m;
        }
    }

    /** 深窄凹陷：EQ 填不平，必须排除出拟合与评分。 */
    public static final class NullBand {
        public double fLo;
        public double fHi;
        public double depthDb;
        public double widthOct;

        public static NullBand fromJson(JSONObject o) {
            NullBand n = new NullBand();
            n.fLo = o.optDouble("f_lo", 0);
            n.fHi = o.optDouble("f_hi", 0);
            n.depthDb = o.optDouble("depth_db", 0);
            n.widthOct = o.optDouble("width_oct", 0);
            return n;
        }
    }

    /** 提升受限区：需要的提升量超过 max_boost + 3 dB，硬件做不到。 */
    public static final class LimitedBand {
        public double fLo;
        public double fHi;
        public double neededBoostDb;

        public static LimitedBand fromJson(JSONObject o) {
            LimitedBand l = new LimitedBand();
            l.fLo = o.optDouble("f_lo", 0);
            l.fHi = o.optDouble("f_hi", 0);
            l.neededBoostDb = o.optDouble("needed_boost_db", 0);
            return l;
        }
    }

    public String version = "1.0";
    public String tag = "";
    public long mtime = 0L;

    // input
    public String recording = "";
    public String reference = "";
    public String style = "harman_room";
    public String styleName = "";
    public int sampleRate = 48000;

    // quality
    public double snrDb;
    public boolean clipped;
    public double rt60S;
    public double noiseFloorDbfs;
    public String confidence = "medium";
    public double usableLo = 100.0;
    public double usableHi = 8000.0;
    public double micConfidenceMaxHz = 7000.0;
    public Double bandSnrMinDb;

    public final List<Mode> modes = new ArrayList<Mode>();
    public final List<NullBand> nulls = new ArrayList<NullBand>();
    public final List<LimitedBand> limited = new ArrayList<LimitedBand>();

    public EqPlan eq = new EqPlan();

    // metrics
    public double rmsBeforeDb;
    public double rmsAfterDb;
    public double maxAfterDb;
    public int scoreBefore;
    public int scoreAfter;

    // curves
    public double[] freq = new double[0];
    public double[] measured = new double[0];
    public double[] target = new double[0];
    public double[] corrected = new double[0];
    public double[] eqDb = new double[0];

    public static SessionResult fromJson(JSONObject o, String tag, long mtime) {
        SessionResult s = new SessionResult();
        s.tag = tag;
        s.mtime = mtime;
        s.version = o.optString("version", "1.0");

        JSONObject in = o.optJSONObject("input");
        if (in != null) {
            s.recording = in.optString("recording", "");
            s.reference = in.optString("reference", "");
            s.style = in.optString("style", "harman_room");
            s.styleName = in.optString("style_name", "");
            s.sampleRate = in.optInt("sample_rate", 48000);
        }

        JSONObject q = o.optJSONObject("quality");
        if (q != null) {
            s.snrDb = q.optDouble("snr_db", 0);
            s.clipped = q.optBoolean("clipped", false);
            s.rt60S = q.optDouble("rt60_s", 0);
            s.noiseFloorDbfs = q.optDouble("noise_floor_dbfs", 0);
            s.confidence = q.optString("confidence", "medium");
            JSONArray band = q.optJSONArray("usable_band_hz");
            if (band != null && band.length() >= 2) {
                s.usableLo = band.optDouble(0, 100.0);
                s.usableHi = band.optDouble(1, 8000.0);
            }
            s.micConfidenceMaxHz = q.optDouble("mic_confidence_max_hz", 7000.0);
            if (q.has("band_snr_min_db") && !q.isNull("band_snr_min_db")) {
                s.bandSnrMinDb = q.optDouble("band_snr_min_db", 0);
            }
        }

        JSONArray modes = o.optJSONArray("modes");
        if (modes != null) {
            for (int i = 0; i < modes.length(); i++) {
                JSONObject mo = modes.optJSONObject(i);
                if (mo != null) {
                    s.modes.add(Mode.fromJson(mo));
                }
            }
        }
        JSONArray nulls = o.optJSONArray("nulls");
        if (nulls != null) {
            for (int i = 0; i < nulls.length(); i++) {
                JSONObject no = nulls.optJSONObject(i);
                if (no != null) {
                    s.nulls.add(NullBand.fromJson(no));
                }
            }
        }
        JSONArray limited = o.optJSONArray("limited");
        if (limited != null) {
            for (int i = 0; i < limited.length(); i++) {
                JSONObject lo = limited.optJSONObject(i);
                if (lo != null) {
                    s.limited.add(LimitedBand.fromJson(lo));
                }
            }
        }

        s.eq = EqPlan.fromJson(o.optJSONObject("eq"));

        JSONObject m = o.optJSONObject("metrics");
        if (m != null) {
            s.rmsBeforeDb = m.optDouble("rms_error_before_db", 0);
            s.rmsAfterDb = m.optDouble("rms_error_after_db", 0);
            s.maxAfterDb = m.optDouble("max_error_after_db", 0);
            s.scoreBefore = m.optInt("score_before", 0);
            s.scoreAfter = m.optInt("score_after", 0);
        }

        JSONObject c = o.optJSONObject("curves");
        if (c != null) {
            s.freq = toArray(c.optJSONArray("freq_hz"));
            s.measured = toArray(c.optJSONArray("measured_db"));
            s.target = toArray(c.optJSONArray("target_db"));
            s.corrected = toArray(c.optJSONArray("corrected_db"));
            s.eqDb = toArray(c.optJSONArray("eq_db"));
        }
        return s;
    }

    /** 把当前对象写回 analyze.py 的同一套键名，供导出与回灌。 */
    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("version", version);

        JSONObject in = new JSONObject();
        in.put("recording", recording);
        in.put("reference", reference);
        in.put("style", style);
        in.put("style_name", styleName);
        in.put("sample_rate", sampleRate);
        o.put("input", in);

        JSONObject q = new JSONObject();
        q.put("snr_db", snrDb);
        q.put("clipped", clipped);
        q.put("rt60_s", rt60S);
        q.put("noise_floor_dbfs", noiseFloorDbfs);
        q.put("confidence", confidence);
        JSONArray band = new JSONArray();
        band.put(usableLo);
        band.put(usableHi);
        q.put("usable_band_hz", band);
        q.put("mic_confidence_max_hz", micConfidenceMaxHz);
        if (bandSnrMinDb != null) {
            q.put("band_snr_min_db", bandSnrMinDb);
        } else {
            q.put("band_snr_min_db", JSONObject.NULL);
        }
        o.put("quality", q);

        JSONArray modes = new JSONArray();
        for (Mode m : this.modes) {
            JSONObject mo = new JSONObject();
            mo.put("freq_hz", m.freqHz);
            mo.put("gain_db", m.gainDb);
            mo.put("q", m.q);
            mo.put("bw_hz", m.bwHz);
            modes.put(mo);
        }
        o.put("modes", modes);

        JSONArray nulls = new JSONArray();
        for (NullBand n : this.nulls) {
            JSONObject no = new JSONObject();
            no.put("f_lo", n.fLo);
            no.put("f_hi", n.fHi);
            no.put("depth_db", n.depthDb);
            no.put("width_oct", n.widthOct);
            nulls.put(no);
        }
        o.put("nulls", nulls);

        JSONArray limited = new JSONArray();
        for (LimitedBand l : this.limited) {
            JSONObject lo = new JSONObject();
            lo.put("f_lo", l.fLo);
            lo.put("f_hi", l.fHi);
            lo.put("needed_boost_db", l.neededBoostDb);
            limited.put(lo);
        }
        o.put("limited", limited);

        o.put("eq", eq.toJson());

        JSONObject m = new JSONObject();
        m.put("rms_error_before_db", rmsBeforeDb);
        m.put("rms_error_after_db", rmsAfterDb);
        m.put("max_error_after_db", maxAfterDb);
        m.put("score_before", scoreBefore);
        m.put("score_after", scoreAfter);
        o.put("metrics", m);

        JSONObject c = new JSONObject();
        c.put("freq_hz", toJsonArray(freq));
        c.put("measured_db", toJsonArray(measured));
        c.put("target_db", toJsonArray(target));
        c.put("corrected_db", toJsonArray(corrected));
        c.put("eq_db", toJsonArray(eqDb));
        o.put("curves", c);
        return o;
    }

    public boolean hasCurves() {
        return freq.length > 1 && measured.length == freq.length;
    }

    private static double[] toArray(JSONArray a) {
        if (a == null) {
            return new double[0];
        }
        double[] out = new double[a.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.optDouble(i, 0);
        }
        return out;
    }

    private static JSONArray toJsonArray(double[] v) throws JSONException {
        JSONArray a = new JSONArray();
        for (double x : v) {
            a.put(x);
        }
        return a;
    }
}
