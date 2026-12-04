package com.wb.audiotune;

/**
 * RBJ Audio EQ Cookbook 双二阶滤波器（Direct Form II Transposed）。
 * 与 tools/analyze.py 的 biquad_mag_db 使用同一组公式，保证端侧/离线一致。
 */
public final class Biquad {

    private final double b0;
    private final double b1;
    private final double b2;
    private final double a1;
    private final double a2;
    private double z1;
    private double z2;

    private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
        this.b0 = b0 / a0;
        this.b1 = b1 / a0;
        this.b2 = b2 / a0;
        this.a1 = a1 / a0;
        this.a2 = a2 / a0;
    }

    public void reset() {
        z1 = 0;
        z2 = 0;
    }

    public float process(float x) {
        double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return (float) y;
    }

    /**
     * @param kind peak | lowshelf | highshelf
     */
    public static Biquad of(String kind, double f0, double gainDb, double q, double fs) {
        double A = Math.pow(10.0, gainDb / 40.0);
        double w0 = 2.0 * Math.PI * f0 / fs;
        double cw = Math.cos(w0);
        double sw = Math.sin(w0);
        double alpha = sw / (2.0 * q);

        double b0, b1, b2, a0, a1, a2;
        if ("peak".equals(kind)) {
            b0 = 1 + alpha * A;
            b1 = -2 * cw;
            b2 = 1 - alpha * A;
            a0 = 1 + alpha / A;
            a1 = -2 * cw;
            a2 = 1 - alpha / A;
        } else if ("lowshelf".equals(kind)) {
            double s = 2.0 * Math.sqrt(A) * alpha;
            b0 = A * ((A + 1) - (A - 1) * cw + s);
            b1 = 2 * A * ((A - 1) - (A + 1) * cw);
            b2 = A * ((A + 1) - (A - 1) * cw - s);
            a0 = (A + 1) + (A - 1) * cw + s;
            a1 = -2 * ((A - 1) + (A + 1) * cw);
            a2 = (A + 1) + (A - 1) * cw - s;
        } else if ("highshelf".equals(kind)) {
            double s = 2.0 * Math.sqrt(A) * alpha;
            b0 = A * ((A + 1) + (A - 1) * cw + s);
            b1 = -2 * A * ((A - 1) + (A + 1) * cw);
            b2 = A * ((A + 1) + (A - 1) * cw - s);
            a0 = (A + 1) - (A - 1) * cw + s;
            a1 = 2 * ((A - 1) - (A + 1) * cw);
            a2 = (A + 1) - (A - 1) * cw - s;
        } else {
            throw new IllegalArgumentException("unknown kind " + kind);
        }
        return new Biquad(b0, b1, b2, a0, a1, a2);
    }
}
