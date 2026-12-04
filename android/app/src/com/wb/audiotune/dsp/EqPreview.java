package com.wb.audiotune.dsp;

import com.wb.audiotune.model.EqFilter;
import com.wb.audiotune.model.EqPlan;
import com.wb.audiotune.model.SessionResult;

import java.util.ArrayList;
import java.util.List;

/**
 * EQ 方案的<b>预览与校验</b>：把"当前 EQ + 当前风格目标"重新算成曲线、指标与约束结论。
 *
 * <p>口径全部照抄 {@code tools/analyze.py} 与 {@code deployment/presets.py}：
 * <ul>
 *   <li>preamp = {@code floor(min(0, −max(EQ) − 0.5) × 10)/10}，只做 headroom；</li>
 *   <li>makeup = {@code floor(clip(−avg(EQ) − preamp, 0, +6) × 10)/10}，只做响度；</li>
 *   <li>评分 = {@code 100 − 4 × RMS}，频段掩码必须是"可用频段 ∩ 非排除带"；</li>
 *   <li>约束 C1–C5 与 D5（数字峰值 ≤ −0.5 dBFS）逐条判定，不放宽。</li>
 * </ul>
 *
 * <p>本类不改测量、不拟合、不下发，只回答"如果按这套参数播，会是什么样子"。
 * 真正的拟合仍在 Python 侧；界面允许的只有"在硬约束内微调"。
 */
public final class EqPreview {

    public static final int FS = 48000;

    // ---- 硬约束（AGENTS.md §10 / deployment/acceptance.md C1–C5、D5）----
    public static final double GAIN_MIN_DB = -12.0;
    public static final double GAIN_MAX_DB = 3.0;
    public static final double Q_MIN = 0.5;
    public static final double Q_MAX = 6.0;
    public static final double FREQ_MIN_HZ = 30.0;
    public static final double FREQ_MAX_HZ = 16000.0;
    public static final int MAX_FILTERS = 10;
    public static final double PREAMP_MIN_DB = -6.0;
    public static final double PREAMP_MAX_DB = 0.0;
    public static final double HEADROOM_LIMIT_DB = -0.5;
    public static final double MAKEUP_MAX_DB = 6.0;

    /** 报告 §5.10：80 Hz 以下用斜纹标注"参考"。 */
    public static final double LOW_REF_HZ = 80.0;

    /** refine.py 的无效带判定阈值：模型要求 &gt;1.5 dB 且兑现 &lt;50%。 */
    private static final double INEFFECTIVE_MODEL_DB = 1.5;
    private static final double INEFFECTIVE_RATIO = 0.5;
    /** 连续段最小宽度（倍频程），与 deployment/refine.py::MIN_BAND_WIDTH_OCT 一致。 */
    private static final double MIN_BAND_WIDTH_OCT = 1.0 / 12.0;

    private EqPreview() {
    }

    /** 一次预览的全部结论，页面直接读取，不再各自重算。 */
    public static final class Result {
        public double[] freq = new double[0];
        public double[] measured = new double[0];
        public double[] target = new double[0];
        public double[] predicted = new double[0];
        public double[] eqDb = new double[0];
        public boolean[] band = new boolean[0];

        public double preampDb;
        /** 公式原值（未夹取）：与 {@link #preampDb} 不等即说明触碰了 C2 下限。 */
        public double preampRawDb;
        public double makeupDb;
        public double loudnessDeltaDb;
        public double predictedPeakDb;
        public double digitalPeakDb;
        public double avgEqDb;
        public boolean limiter;

        public double rmsBeforeDb;
        public double rmsAfterDb;
        public double maxAfterDb;
        public int scoreBefore;
        public int scoreAfter;

        public int nFilters;
        public boolean gainOk = true;
        public boolean qOk = true;
        public boolean freqOk = true;
        public boolean preampOk = true;
        public boolean nOk = true;
        public boolean headroomOk = true;

        public double usableLo;
        public double usableHi;
        public boolean hasBand;

        public boolean allConstraintsOk() {
            return gainOk && qOk && freqOk && preampOk && nOk && headroomOk;
        }
    }

    /** 闭环对比结论（closed_loop.py 口径：先扣中位偏移再比形状）。 */
    public static final class ClosedLoop {
        public double bandLo;
        public double bandHi;
        public double levelOffsetDb;
        public double rmsDb;
        public double maxDb;
        public double correlation;
        public double targetRmsBeforeDb;
        public double targetRmsAfterDb;
        public double improvementPct;
        public final List<double[]> points = new ArrayList<double[]>();
        public double[] freq = new double[0];
        public double[] predicted = new double[0];
        public double[] measuredAfter = new double[0];
        public double[] diff = new double[0];
    }

    public static boolean[] usableMask(SessionResult s) {
        int n = s.freq.length;
        boolean[] m = new boolean[n];
        for (int i = 0; i < n; i++) {
            m[i] = s.freq[i] >= s.usableLo && s.freq[i] <= s.usableHi;
        }
        return m;
    }

    /** 深窄凹陷 ∪ 提升受限区：既不参与拟合，也不计入误差统计。 */
    public static boolean[] excludeMask(SessionResult s) {
        int n = s.freq.length;
        boolean[] m = new boolean[n];
        for (SessionResult.NullBand nb : s.nulls) {
            for (int i = 0; i < n; i++) {
                if (s.freq[i] >= nb.fLo && s.freq[i] <= nb.fHi) {
                    m[i] = true;
                }
            }
        }
        for (SessionResult.LimitedBand lb : s.limited) {
            for (int i = 0; i < n; i++) {
                if (s.freq[i] >= lb.fLo && s.freq[i] <= lb.fHi) {
                    m[i] = true;
                }
            }
        }
        return m;
    }

    public static Result compute(SessionResult s, EqPlan plan, String style, boolean bypass) {
        Result r = new Result();
        if (s == null || !s.hasCurves()) {
            return r;
        }
        int n = s.freq.length;
        r.freq = s.freq;
        r.measured = s.measured;
        r.target = BiquadMag.targetCurve(s.freq, style, FS);
        r.eqDb = bypass ? new double[n] : BiquadMag.eqSum(s.freq, plan.filters, FS);
        r.predicted = new double[n];
        for (int i = 0; i < n; i++) {
            r.predicted[i] = s.measured[i] + r.eqDb[i];
        }

        boolean[] usable = usableMask(s);
        boolean[] excl = excludeMask(s);
        r.band = new boolean[n];
        int bandCount = 0;
        for (int i = 0; i < n; i++) {
            r.band[i] = usable[i] && !excl[i];
            if (r.band[i]) {
                bandCount++;
            }
        }
        r.hasBand = bandCount > 0;
        r.usableLo = s.usableLo;
        r.usableHi = s.usableHi;

        double maxEq = 0.0;
        for (int i = 0; i < n; i++) {
            maxEq = Math.max(maxEq, r.eqDb[i]);
        }
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            if (r.band[i]) {
                sum += r.eqDb[i];
            }
        }
        r.avgEqDb = bandCount > 0 ? sum / bandCount : 0.0;

        // preamp 只做 headroom：向下取整，保证数字峰值 ≤ −0.5 dBFS。
        // 但 preamp 同时受 C2（−6…0 dB）约束：多段提升叠加会把公式值推到 −20 dB 之类的
        // 越界值，此时必须夹到底限并如实标记 preampOk=false，而不是把越界参数导出去。
        r.preampRawDb = Math.floor(Math.min(0.0, -maxEq - 0.5) * 10.0) / 10.0;
        r.preampDb = Math.max(PREAMP_MIN_DB, Math.min(PREAMP_MAX_DB, r.preampRawDb));
        // makeup 只做响度：把可用带内的平均衰减补回来，上限 +6 dB
        double mk = Math.min(Math.max(-r.avgEqDb - r.preampDb, 0.0), MAKEUP_MAX_DB);
        r.makeupDb = Math.floor(mk * 10.0) / 10.0;
        r.loudnessDeltaDb = r.preampDb + r.makeupDb + r.avgEqDb;
        r.predictedPeakDb = r.preampDb + r.makeupDb + maxEq;
        r.digitalPeakDb = r.preampDb + maxEq;
        r.limiter = r.predictedPeakDb > HEADROOM_LIMIT_DB;

        double e0 = 0.0;
        double e1 = 0.0;
        double mx = 0.0;
        for (int i = 0; i < n; i++) {
            if (!r.band[i]) {
                continue;
            }
            double before = r.target[i] - s.measured[i];
            double after = r.target[i] - r.predicted[i];
            e0 += before * before;
            e1 += after * after;
            mx = Math.max(mx, Math.abs(after));
        }
        r.rmsBeforeDb = bandCount > 0 ? Math.sqrt(e0 / bandCount) : 0.0;
        r.rmsAfterDb = bandCount > 0 ? Math.sqrt(e1 / bandCount) : 0.0;
        r.maxAfterDb = mx;
        r.scoreBefore = score(r.rmsBeforeDb);
        r.scoreAfter = score(r.rmsAfterDb);

        // ---- 约束校验（presets.py::check）----
        r.nFilters = plan == null ? 0 : plan.enabledCount();
        r.nOk = r.nFilters <= MAX_FILTERS;
        r.gainOk = true;
        r.qOk = true;
        r.freqOk = true;
        if (plan != null) {
            for (EqFilter f : plan.filters) {
                if (!f.enabled) {
                    continue;
                }
                if (f.gainDb < GAIN_MIN_DB - 1e-9 || f.gainDb > GAIN_MAX_DB + 1e-9) {
                    r.gainOk = false;
                }
                if (f.q < Q_MIN - 1e-9 || f.q > Q_MAX + 1e-9) {
                    r.qOk = false;
                }
                if (f.freq < FREQ_MIN_HZ - 1e-9 || f.freq > FREQ_MAX_HZ + 1e-9) {
                    r.freqOk = false;
                }
            }
        }
        r.preampOk = Math.abs(r.preampRawDb - r.preampDb) < 1e-9
                && r.preampDb >= PREAMP_MIN_DB - 1e-9 && r.preampDb <= PREAMP_MAX_DB + 1e-9;
        r.headroomOk = r.digitalPeakDb <= HEADROOM_LIMIT_DB;
        return r;
    }

    /** 0–100 的粗略听感评分，仅用于前后对比。 */
    public static int score(double rmsDb) {
        int v = (int) Math.round(100.0 - 4.0 * rmsDb);
        return Math.max(0, Math.min(100, v));
    }

    /**
     * 闭环对比：预测 = 基线实测 + EQ 合成响应；实测 = 下发同一 EQ 后复测的曲线。
     *
     * <p>复测曲线在 500–2000 Hz 重新归零，而 EQ 在该段有增益，会带来常数偏移；
     * 比较"形状"前必须先扣掉中位偏移（修复文档 FIX-03），偏移本身单独报告为
     * {@link ClosedLoop#levelOffsetDb}。
     */
    public static ClosedLoop closedLoop(SessionResult base, SessionResult after, EqPlan plan,
                                        String style, double lo, double hi) {
        ClosedLoop c = new ClosedLoop();
        if (base == null || after == null || !base.hasCurves() || !after.hasCurves()) {
            return c;
        }
        int n = base.freq.length;
        double[] f = base.freq;
        double[] m0 = base.measured;
        double[] m1 = BiquadMag.interp(after.freq, after.measured, f);
        double[] eq = BiquadMag.eqSum(f, plan == null ? new ArrayList<EqFilter>() : plan.filters, FS);
        double[] pred = new double[n];
        for (int i = 0; i < n; i++) {
            pred[i] = m0[i] + eq[i];
        }
        boolean[] band = new boolean[n];
        int cnt = 0;
        for (int i = 0; i < n; i++) {
            band[i] = f[i] >= lo && f[i] <= hi;
            if (band[i]) {
                cnt++;
            }
        }
        c.bandLo = lo;
        c.bandHi = hi;
        c.freq = f;
        c.predicted = pred;
        c.measuredAfter = m1;
        if (cnt == 0) {
            return c;
        }

        double[] raw = new double[n];
        for (int i = 0; i < n; i++) {
            raw[i] = m1[i] - pred[i];
        }
        double offset = BiquadMag.median(raw, band);
        c.levelOffsetDb = offset;

        double[] diff = new double[n];
        double sq = 0.0;
        double mx = 0.0;
        for (int i = 0; i < n; i++) {
            diff[i] = raw[i] - offset;
            if (band[i]) {
                sq += diff[i] * diff[i];
                mx = Math.max(mx, Math.abs(diff[i]));
            }
        }
        c.diff = diff;
        c.rmsDb = Math.sqrt(sq / cnt);
        c.maxDb = mx;
        c.correlation = pearson(pred, m1, band);

        double[] tgt = BiquadMag.targetCurve(f, style, FS);
        double s0 = 0.0;
        double s1 = 0.0;
        for (int i = 0; i < n; i++) {
            if (!band[i]) {
                continue;
            }
            double d0 = tgt[i] - m0[i];
            double d1 = tgt[i] - m1[i];
            s0 += d0 * d0;
            s1 += d1 * d1;
        }
        c.targetRmsBeforeDb = Math.sqrt(s0 / cnt);
        c.targetRmsAfterDb = Math.sqrt(s1 / cnt);
        c.improvementPct = c.targetRmsBeforeDb > 0
                ? (c.targetRmsBeforeDb - c.targetRmsAfterDb) / c.targetRmsBeforeDb * 100.0 : 0.0;

        double[] probe = {400, 630, 1000, 1600, 2500, 4000, 6300};
        for (double pf : probe) {
            int idx = nearest(f, pf);
            if (idx >= 0) {
                c.points.add(new double[]{f[idx], m0[idx], pred[idx], m1[idx], diff[idx]});
            }
        }
        return c;
    }

    /**
     * 提升无效带检测（refine.py::ineffective_bands）：
     * 模型要求提升 &gt;1.5 dB 而实际兑现 &lt;50% 的连续频段（≥1/12 oct）。
     * 这类频段继续加增益没有意义，应当在下一轮拟合中排除。
     */
    public static List<double[]> ineffectiveBands(SessionResult base, SessionResult after,
                                                  EqPlan plan) {
        List<double[]> out = new ArrayList<double[]>();
        if (base == null || after == null || !base.hasCurves() || !after.hasCurves()) {
            return out;
        }
        int n = base.freq.length;
        double[] f = base.freq;
        double[] m0 = base.measured;
        double[] m1 = BiquadMag.interp(after.freq, after.measured, f);
        double[] model = BiquadMag.eqSum(f, plan == null ? new ArrayList<EqFilter>() : plan.filters, FS);

        boolean[] band = new boolean[n];
        double[] resid = new double[n];
        for (int i = 0; i < n; i++) {
            band[i] = f[i] >= 500.0 && f[i] <= 7000.0;
            resid[i] = m1[i] - m0[i] - model[i];
        }
        double offset = BiquadMag.median(resid, band);

        boolean[] bad = new boolean[n];
        for (int i = 0; i < n; i++) {
            double applied = m1[i] - m0[i] - offset;
            bad[i] = model[i] > INEFFECTIVE_MODEL_DB && applied < model[i] * INEFFECTIVE_RATIO;
        }
        int i = 0;
        while (i < n) {
            if (!bad[i]) {
                i++;
                continue;
            }
            int j = i;
            while (j + 1 < n && bad[j + 1]) {
                j++;
            }
            // 宽度必须按倍频程（log2 比值）判定。refine.py 踩过的坑：
            // 写成 f[j]/f[i] >= 1/12 时该比值恒 >= 1，单点会被误判成无效带。
            if (Math.log(f[j] / f[i]) / Math.log(2.0) >= MIN_BAND_WIDTH_OCT) {
                out.add(new double[]{f[i], f[j]});
            }
            i = j + 1;
        }
        return out;
    }

    private static int nearest(double[] f, double target) {
        int idx = -1;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < f.length; i++) {
            double d = Math.abs(f[i] - target);
            if (d < best) {
                best = d;
                idx = i;
            }
        }
        return idx;
    }

    private static double pearson(double[] a, double[] b, boolean[] mask) {
        int n = 0;
        double sa = 0.0;
        double sb = 0.0;
        for (int i = 0; i < a.length; i++) {
            if (mask[i]) {
                sa += a[i];
                sb += b[i];
                n++;
            }
        }
        if (n < 2) {
            return 0.0;
        }
        double ma = sa / n;
        double mb = sb / n;
        double cov = 0.0;
        double va = 0.0;
        double vb = 0.0;
        for (int i = 0; i < a.length; i++) {
            if (mask[i]) {
                double da = a[i] - ma;
                double db = b[i] - mb;
                cov += da * db;
                va += da * da;
                vb += db * db;
            }
        }
        if (va <= 1e-12 || vb <= 1e-12) {
            return 0.0;
        }
        return cov / Math.sqrt(va * vb);
    }
}
