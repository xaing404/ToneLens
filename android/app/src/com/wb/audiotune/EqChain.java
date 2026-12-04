package com.wb.audiotune;

import java.util.List;

/**
 * PEQ 级联 + preamp + makeup，作用于播放链路的每个采样点。
 *
 * 增益拆成两个独立环节（FIX-01）：
 *   preamp —— 只负责 headroom，为 EQ 的最大提升预留余量，恒 ≤ 0；
 *   makeup —— 只负责响度，把 EQ 在可用带内的平均衰减补回来，∈ [0, +6] dB。
 * 早期实现把两者混为一谈，导致校正后响度净损失 7–9 dB。
 *
 * 软限幅只在"播放"链路启用。测量链路必须严格线性：测试音一旦被限幅压缩，
 * 反卷积得到的就是"限幅后"的响应，闭环验证失去意义。因此 linear=true 时
 * 既不加 makeup，也不施加限幅。
 */
public final class EqChain {

    private final Biquad[] stages;
    private final float gain;
    private final boolean linear;
    /** 软限幅拐点（线性幅度）。0.95 以上用 tanh 平滑压到 1.0，避免硬削产生方波谐波。 */
    private static final float KNEE = 0.95f;

    /**
     * @param filters  PEQ 级联
     * @param preampDb headroom 衰减（≤ 0）
     * @param makeupDb 响度补偿（0 表示不补偿）
     * @param linear   true = 测量链路：禁用 makeup 与限幅，保持严格线性
     */
    public EqChain(List<Biquad> filters, double preampDb, double makeupDb, boolean linear) {
        this.stages = filters.toArray(new Biquad[0]);
        this.linear = linear;
        double total = preampDb + (linear ? 0.0 : makeupDb);
        this.gain = (float) Math.pow(10.0, total / 20.0);
    }

    /**
     * @deprecated 保留仅为兼容仍在使用旧三参构造的调用方（如 SessionRunner）。
     * 等价于播放链路（preamp + makeup + 软限幅）。测量链路请改用
     * {@link #forMeasurement}，否则限幅会污染测试音、闭环验证失效（FIX-01）。
     */
    @Deprecated
    public EqChain(List<Biquad> filters, double preampDb, double makeupDb) {
        this(filters, preampDb, makeupDb, false);
    }

    /** 播放链路：preamp + makeup + 软限幅。 */
    public static EqChain forPlayback(List<Biquad> filters, double preampDb, double makeupDb) {
        return new EqChain(filters, preampDb, makeupDb, false);
    }

    /** 测量链路：只有 preamp 与滤波器，严格线性。 */
    public static EqChain forMeasurement(List<Biquad> filters, double preampDb) {
        return new EqChain(filters, preampDb, 0.0, true);
    }

    public static EqChain identity() {
        return new EqChain(java.util.Collections.<Biquad>emptyList(), 0.0, 0.0, true);
    }

    public int size() {
        return stages.length;
    }

    public boolean isLinear() {
        return linear;
    }

    public void reset() {
        for (Biquad b : stages) {
            b.reset();
        }
    }

    public float process(float x) {
        float y = x * gain;
        for (Biquad b : stages) {
            y = b.process(y);
        }
        if (linear) {
            return y;
        }
        // 软限幅：makeup 把平均响度补回来之后，峰值可能超过 0 dBFS。
        // 0.95 以上用 tanh 平滑压缩到 1.0，避免硬削产生方波谐波。
        float a = Math.abs(y);
        if (a > KNEE) {
            y = (float) Math.signum(y) * (KNEE + (1.0f - KNEE) * (float) Math.tanh((a - KNEE) / (1.0f - KNEE)));
        }
        return y;
    }
}
