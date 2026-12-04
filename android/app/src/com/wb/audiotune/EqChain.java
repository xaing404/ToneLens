package com.wb.audiotune;

import java.util.List;

/** PEQ 级联 + preamp，作用于播放链路的每个采样点。 */
public final class EqChain {

    private final Biquad[] stages;
    private final float preamp;

    public EqChain(List<Biquad> filters, double preampDb) {
        this.stages = filters.toArray(new Biquad[0]);
        this.preamp = (float) Math.pow(10.0, preampDb / 20.0);
    }

    public static EqChain identity() {
        return new EqChain(java.util.Collections.<Biquad>emptyList(), 0.0);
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
        float y = x * preamp;
        for (Biquad b : stages) {
            y = b.process(y);
        }
        return y;
    }
}
