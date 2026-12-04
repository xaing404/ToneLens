package com.wb.audiotune;

import java.util.List;

/** PEQ 级联 + preamp，作用于播放链路的每个采样点。 */
public final class EqChain {

    private final Biquad[] stages;
    private final float gain;
    private static final float KNEE = 0.95f;

    public EqChain(List<Biquad> filters, double preampDb, double makeupDb) {
        this.stages = filters.toArray(new Biquad[0]);
        this.gain = (float) Math.pow(10.0, (preampDb + makeupDb) / 20.0);
    }

    public static EqChain identity() {
        return new EqChain(java.util.Collections.<Biquad>emptyList(), 0.0, 0.0);
    }

    public int size() {
        return stages.length;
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
        // 软限幅：makeup 把平均响度补回来之后，峰值可能超过 0 dBFS。
        // 0.95 以上用 tanh 平滑压缩到 1.0，避免硬削产生方波谐波。
        float a = Math.abs(y);
        if (a > KNEE) {
            y = (float) Math.signum(y) * (KNEE + (1.0f - KNEE) * (float) Math.tanh((a - KNEE) / (1.0f - KNEE)));
        }
        return y;
    }
}
