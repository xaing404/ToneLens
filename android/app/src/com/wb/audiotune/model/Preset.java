package com.wb.audiotune.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 一套风格预设。
 *
 * <p>结构与 {@code tools/analyze.py::TARGETS} 一一对应：预设只改目标曲线，
 * 测量与求解完全复用（报告 §5.8）。{@link #scene} 与 {@link #risk} 来自报告 §5.9 的
 * "适用场景 / 取舍风险"两列——每个预设都必须给出副作用文案，不能只讲好处。
 */
public final class Preset {

    /** 目标曲线的组成滤波器：kind / f0 / gain_db / q。 */
    public static final class Spec {
        public final String kind;
        public final double f0;
        public final double gainDb;
        public final double q;

        public Spec(String kind, double f0, double gainDb, double q) {
            this.kind = kind;
            this.f0 = f0;
            this.gainDb = gainDb;
            this.q = q;
        }
    }

    public final String id;
    public final String name;
    public final String desc;
    public final String scene;
    public final String risk;
    public final double tiltDbPerOct;
    public final List<Spec> filters = new ArrayList<Spec>();

    public Preset(String id, String name, String desc, String scene, String risk,
                  double tiltDbPerOct) {
        this.id = id;
        this.name = name;
        this.desc = desc;
        this.scene = scene;
        this.risk = risk;
        this.tiltDbPerOct = tiltDbPerOct;
    }

    public Preset add(String kind, double f0, double gainDb, double q) {
        filters.add(new Spec(kind, f0, gainDb, q));
        return this;
    }
}
