#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
refine.py — 提升有效性检测 + 二轮重拟合。

原理：第一轮 EQ 在某个频段要求了 +g dB 的提升，复测发现实际只兑现了不到一半，
说明该频段受扬声器行程/压缩限制，继续提升没有意义。把这些频段标为"提升无效"，
第二轮排除后重新拟合（通常转为纯衰减），可降低残差并避免"假校正"。

用法:
  python deployment/refine.py base1 eq_harman2 deployment/takes/eq_harman_room.json
"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import (TARGETS, analyze, biquad_mag_db,  # noqa: E402
                     frac_octave_grid)

TAKES = os.path.join(ROOT, "deployment", "takes")
REF = os.path.join(ROOT, "android", "app", "assets", "tones", "sweep_full.wav")


def curve(tag: str) -> tuple[np.ndarray, np.ndarray]:
    with open(os.path.join(TAKES, f"{tag}_result.json"), encoding="utf-8") as fh:
        d = json.load(fh)
    return np.array(d["curves"]["freq_hz"]), np.array(d["curves"]["measured_db"])


def ineffective_bands(f, base, after, model, thresh_model=1.5, ratio=0.5):
    # 复测曲线在 500–2000 Hz 重新归零，EQ 在该段有增益时会带来常数偏移；
    # 必须先去掉这个偏移，否则"实际兑现量"会被整体抬高，检测失效。
    band = (f >= 500) & (f <= 7000)
    offset = float(np.median((after - base - model)[band]))
    applied = after - base - offset
    bad = (model > thresh_model) & (applied < model * ratio)
    bands, i = [], 0
    while i < f.size:
        if bad[i]:
            j = i
            while j + 1 < f.size and bad[j + 1]:
                j += 1
            if f[j] / f[i] >= 1 / 12:          # 至少 1/12 倍频程才算一段
                bands.append((round(float(f[i]), 1), round(float(f[j]), 1)))
            i = j + 1
        else:
            i += 1
    return bands


def main() -> None:
    base_tag, eq_tag, eq_path = sys.argv[1], sys.argv[2], sys.argv[3]
    style = sys.argv[4] if len(sys.argv) > 4 else "harman_room"
    max_freq = float(sys.argv[5]) if len(sys.argv) > 5 else 7000.0

    f, m0 = curve(base_tag)
    _, m1 = curve(eq_tag)
    plan = json.load(open(eq_path, encoding="utf-8"))
    model = np.zeros_like(f)
    for x in plan["filters"]:
        model += biquad_mag_db(f, x["kind"], x["freq"], x["gain_db"], x["q"], 48000)

    bands = ineffective_bands(f, m0, m1, model)
    print("提升无效频段:", bands)

    res = analyze(os.path.join(TAKES, f"{base_tag}.wav"), REF, style=style,
                  max_freq=max_freq, exclude_bands=bands)
    out = os.path.join(TAKES, f"eq_{style}_v2.json")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(res["eq"], fh, ensure_ascii=False, indent=2)

    print(json.dumps({"v2_filters": len(res["eq"]["filters"]),
                      "preamp": res["eq"]["preamp_db"],
                      "makeup": res["eq"]["makeup_db"],
                      "loudness_delta": res["eq"]["loudness_delta_db"],
                      "predicted_rms": res["metrics"]["rms_error_after_db"],
                      "limited": res.get("limited", [])},
                     ensure_ascii=False))
    print("saved", out)


if __name__ == "__main__":
    main()
