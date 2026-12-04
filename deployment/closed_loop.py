#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
closed_loop.py — 闭环验证：预测曲线 vs 实测曲线。

预测 = 基线实测 + EQ 合成响应；实测 = 下发同一 EQ 后重新测量的曲线。
两者之差即"模型可信度"，与麦克风是否校准无关（同一支麦、同一位置）。

用法: python deployment/closed_loop.py base1 eq_harman
"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import biquad_mag_db, frac_octave_grid, target_curve  # noqa: E402

TAKES = os.path.join(ROOT, "deployment", "takes")


def load(tag: str) -> dict:
    with open(os.path.join(TAKES, f"{tag}_result.json"), encoding="utf-8") as fh:
        return json.load(fh)


def main() -> None:
    base_tag, eq_tag = sys.argv[1], sys.argv[2]
    style = sys.argv[3] if len(sys.argv) > 3 else "harman_room"
    eq_path = sys.argv[4] if len(sys.argv) > 4 else os.path.join(TAKES, f"eq_{style}.json")

    b, e = load(base_tag), load(eq_tag)
    f = np.array(b["curves"]["freq_hz"])
    m0 = np.array(b["curves"]["measured_db"])
    m1 = np.array(e["curves"]["measured_db"])
    plan = json.load(open(eq_path, encoding="utf-8"))

    eq_db = np.zeros_like(f)
    for x in plan["filters"]:
        eq_db += biquad_mag_db(f, x["kind"], x["freq"], x["gain_db"], x["q"], 48000)
    pred = m0 + eq_db

    lo = float(sys.argv[5]) if len(sys.argv) > 5 else 700.0
    hi = float(sys.argv[6]) if len(sys.argv) > 6 else 7000.0
    band = (f >= lo) & (f <= hi)
    # 复测曲线在 500–2 kHz 重新归零，而 EQ 在该段内有增益，会带来一个常数偏移；
    # 比较"形状"时必须先去掉这个整体偏移，否则会把电平差误判成模型误差。
    raw = m1 - pred
    offset = float(np.median(raw[band]))
    diff = raw - offset
    rms = float(np.sqrt(np.mean(diff[band] ** 2)))
    mx = float(np.max(np.abs(diff[band])))
    corr = float(np.corrcoef(pred[band], m1[band])[0, 1])

    tgt = target_curve(f, style, 48000)
    err0 = float(np.sqrt(np.mean((tgt - m0)[band] ** 2)))
    err1 = float(np.sqrt(np.mean((tgt - m1)[band] ** 2)))

    # 每个 1/3 oct 的实际变化 vs 预期变化
    idx = [int(np.argmin(np.abs(f - x))) for x in
           [400, 630, 1000, 1600, 2500, 4000, 6300]]
    rows = [(round(float(f[i]), 0), round(float(m0[i]), 2), round(float(pred[i]), 2),
             round(float(m1[i]), 2), round(float(diff[i]), 2)) for i in idx]

    out = {
        "baseline": base_tag, "eq_take": eq_tag, "style": style,
        "band_hz": [lo, hi],
        "level_offset_db": round(offset, 2),
        "predicted_vs_measured_rms_db": round(rms, 2),
        "predicted_vs_measured_max_db": round(mx, 2),
        "correlation": round(corr, 4),
        "target_rms_before_db": round(err0, 2),
        "target_rms_after_db": round(err1, 2),
        "improvement_pct": round((err0 - err1) / err0 * 100, 1) if err0 > 0 else 0.0,
        "points": [{"f": r[0], "measured_base": r[1], "predicted": r[2],
                    "measured_eq": r[3], "delta": r[4]} for r in rows],
    }
    print(json.dumps(out, ensure_ascii=False, indent=2))
    with open(os.path.join(TAKES, f"closed_loop_{style}.json"), "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
