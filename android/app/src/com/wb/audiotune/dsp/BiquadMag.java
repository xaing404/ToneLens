package com.wb.audiotune.dsp;

import com.wb.audiotune.data.PresetRepo;
import com.wb.audiotune.model.EqFilter;
import com.wb.audiotune.model.Preset;

import java.util.List;

/**
 * 幅度响应与目标曲线的<b>预览</b>实现，逐字镜像 {@code tools/analyze.py} 的
 * {@code biquad_mag_db} / {@code target_curve} / {@code smooth_frac_octave}。
 *
 * <p>为什么必须逐字一致：界面上的"预测校正"曲线、preamp/makeup 与约束校验都是拿这套
 * 公式算的；只要与 Python 侧差一个系数，用户在 UI 上微调出来的结果导出后就会与
 * {@code deployment/presets.py} 的校验结论不符。
 *
 * <p>注意这里<b>不</b>参与播放链路：实际滤波仍由 {@code Biquad}/{@code EqChain} 完成
 * （AGENTS.md §10：改一侧必须同步另一侧并用 dsptest 验证 0.000 dB）。本类只做
 * 频域幅度计算，不碰采样点，也不进音频线程。
 */
public final class BiquadMag {

    private static final double LN2 = Math.log(2.0);

    private BiquadMag() {
    }

    /**
     * 以 2 为底的对数。
     *
     * <p>Android 的 {@code java.lang.Math} 没有 {@code log2}（这是与桌面 JDK 的一个差异），
     * 因此这里用换底公式实现；数值上与 {@code numpy.log2} 一致。
     */
    private static double log2(double v) {
        return Math.log(v) / LN2;
    }

    /**
     * RBJ Audio EQ Cookbook 双二阶滤波器的幅度响应（dB）。
     *
     * @param kind peak | lowshelf | highshelf
     */
    public static double[] magDb(double[] f, String kind, double f0, double gainDb,
                                 double q, int fs) {
        double[] out = new double[f.length];
        if (Math.abs(gainDb) < 1e-9) {
            return out;
        }
        double a = Math.pow(10.0, gainDb / 40.0);
        double w0 = 2.0 * Math.PI * f0 / fs;
        double cw = Math.cos(w0);
        double sw = Math.sin(w0);
        double alpha = sw / (2.0 * q);

        double b0;
        double b1;
        double b2;
        double a0;
        double a1;
        double a2;
        if ("peak".equals(kind)) {
            b0 = 1 + alpha * a;
            b1 = -2 * cw;
            b2 = 1 - alpha * a;
            a0 = 1 + alpha / a;
            a1 = -2 * cw;
            a2 = 1 - alpha / a;
        } else if ("lowshelf".equals(kind)) {
            double s = 2.0 * Math.sqrt(a) * alpha;
            b0 = a * ((a + 1) - (a - 1) * cw + s);
            b1 = 2 * a * ((a - 1) - (a + 1) * cw);
            b2 = a * ((a + 1) - (a - 1) * cw - s);
            a0 = (a + 1) + (a - 1) * cw + s;
            a1 = -2 * ((a - 1) + (a + 1) * cw);
            a2 = (a + 1) + (a - 1) * cw - s;
        } else if ("highshelf".equals(kind)) {
            double s = 2.0 * Math.sqrt(a) * alpha;
            b0 = a * ((a + 1) + (a - 1) * cw + s);
            b1 = -2 * a * ((a - 1) + (a + 1) * cw);
            b2 = a * ((a + 1) + (a - 1) * cw - s);
            a0 = (a + 1) - (a - 1) * cw + s;
            a1 = 2 * ((a - 1) - (a + 1) * cw);
            a2 = (a + 1) - (a - 1) * cw - s;
        } else {
            throw new IllegalArgumentException("unknown kind " + kind);
        }

        for (int i = 0; i < f.length; i++) {
            double th = 2.0 * Math.PI * f[i] / fs;
            // z = e^{-jθ}，z² = e^{-j2θ}
            double c1 = Math.cos(th);
            double s1 = -Math.sin(th);
            double c2 = Math.cos(2.0 * th);
            double s2 = -Math.sin(2.0 * th);
            double nr = b0 + b1 * c1 + b2 * c2;
            double ni = b1 * s1 + b2 * s2;
            double dr = a0 + a1 * c1 + a2 * c2;
            double di = a1 * s1 + a2 * s2;
            double mag = Math.sqrt(nr * nr + ni * ni) / Math.max(Math.sqrt(dr * dr + di * di), 1e-12);
            out[i] = 20.0 * Math.log10(Math.max(mag, 1e-12));
        }
        return out;
    }

    /** 目标曲线：预设滤波器叠加 + tilt，最后在 1 kHz 处归零（analyze.py::target_curve）。 */
    public static double[] targetCurve(double[] f, String style, int fs) {
        Preset p = PresetRepo.byId(style);
        double[] out = new double[f.length];
        for (Preset.Spec s : p.filters) {
            add(out, magDb(f, s.kind, s.f0, s.gainDb, s.q, fs));
        }
        if (p.tiltDbPerOct != 0.0) {
            for (int i = 0; i < f.length; i++) {
                out[i] += p.tiltDbPerOct * log2(Math.max(f[i], 1.0) / 1000.0);
            }
        }
        if (f.length == 0) {
            return out;
        }
        int idx = 0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < f.length; i++) {
            double d = Math.abs(f[i] - 1000.0);
            if (d < best) {
                best = d;
                idx = i;
            }
        }
        double ref = out[idx];
        for (int i = 0; i < f.length; i++) {
            out[i] -= ref;
        }
        return out;
    }

    /** 启用中的滤波器合成响应（analyze.py::eq_sum）。 */
    public static double[] eqSum(double[] f, List<EqFilter> filters, int fs) {
        double[] out = new double[f.length];
        for (EqFilter flt : filters) {
            if (!flt.enabled) {
                continue;
            }
            add(out, magDb(f, flt.kind, flt.freq, flt.gainDb, flt.q, fs));
        }
        return out;
    }

    /**
     * 分数倍频程平滑（对数域矩形窗）。
     *
     * <p>variable=true 时低频自动收窄（f&lt;120 Hz 用 1/12 oct，f&lt;300 Hz 用 1/6 oct），
     * 避免把房间模态抹平——与 analyze.py::smooth_frac_octave 一致。
     */
    public static double[] smoothFracOctave(double[] f, double[] db, double frac,
                                            boolean variable) {
        int n = Math.min(f.length, db.length);
        double[] out = new double[n];
        double[] lf = new double[n];
        for (int i = 0; i < n; i++) {
            lf[i] = log2(Math.max(f[i], 1e-6));
        }
        for (int i = 0; i < n; i++) {
            double local = frac;
            if (variable) {
                if (f[i] < 120.0) {
                    local = 12.0;
                } else if (f[i] < 300.0) {
                    local = 6.0;
                }
            }
            double half = 1.0 / (2.0 * local);
            double sum = 0.0;
            int cnt = 0;
            for (int j = 0; j < n; j++) {
                if (Math.abs(lf[j] - lf[i]) <= half) {
                    sum += db[j];
                    cnt++;
                }
            }
            out[i] = cnt > 0 ? sum / cnt : db[i];
        }
        return out;
    }

    /** 线性插值：把 (x,y) 重采样到 xq 网格，用于两条长度不同的曲线对齐。 */
    public static double[] interp(double[] x, double[] y, double[] xq) {
        double[] out = new double[xq.length];
        if (x.length == 0 || y.length == 0) {
            return out;
        }
        int j = 0;
        for (int i = 0; i < xq.length; i++) {
            double v = xq[i];
            while (j < x.length - 2 && x[j + 1] < v) {
                j++;
            }
            if (v <= x[0]) {
                out[i] = y[0];
            } else if (v >= x[x.length - 1]) {
                out[i] = y[y.length - 1];
            } else {
                double x0 = x[j];
                double x1 = x[j + 1];
                double t = x1 > x0 ? (v - x0) / (x1 - x0) : 0.0;
                out[i] = y[j] + t * (y[j + 1] - y[j]);
            }
        }
        return out;
    }

    /** 中位数（闭环比较与无效带判定都要先扣掉整体偏移）。 */
    public static double median(double[] v, boolean[] mask) {
        int n = 0;
        for (int i = 0; i < v.length; i++) {
            if (mask == null || mask[i]) {
                n++;
            }
        }
        if (n == 0) {
            return 0.0;
        }
        double[] tmp = new double[n];
        int k = 0;
        for (int i = 0; i < v.length; i++) {
            if (mask == null || mask[i]) {
                tmp[k++] = v[i];
            }
        }
        java.util.Arrays.sort(tmp);
        return (n % 2 == 1) ? tmp[n / 2] : (tmp[n / 2 - 1] + tmp[n / 2]) / 2.0;
    }

    public static double[] add(double[] a, double[] b) {
        for (int i = 0; i < a.length && i < b.length; i++) {
            a[i] += b[i];
        }
        return a;
    }
}
