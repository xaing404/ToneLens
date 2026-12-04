#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
refine.py — 提升有效性检测 + 二轮重拟合。

原理：第一轮 EQ 在某个频段要求了 +g dB 的提升，复测发现实际只兑现了不到一半，
说明该频段受扬声器行程/压缩限制，继续提升没有意义。把这些频段标为"提升无效"，
第二轮排除后重新拟合（通常转为纯衰减），可降低残差并避免"假校正"。

关键区分（FIX-02）："提升不兑现"有两种成因，处理方式完全不同——
  * 扬声器压缩：物理上做不到，必须放弃提升；
  * 该频段 SNR 偏低：偏差里混着噪声，应重测或平均，而不是判定为压缩。
因此判定为"压缩"前必须要求复测在该频段的 SNR 达标；未达标的频段只报告、
不排除，交给下一轮重测。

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
from analyze import (DEFAULT_MAX_FREQ_HZ, LOW_CONFIDENCE_BAND_SNR_DB,  # noqa: E402
                     analyze, biquad_mag_db, frac_octave_grid, load_wav_mono,
                     measure)

TAKES = os.path.join(ROOT, "deployment", "takes")
REF = os.path.join(ROOT, "android", "app", "assets", "tones", "sweep_full.wav")

# "提升无效"判定阈值：模型要求提升 >1.5 dB 且实际兑现 <50%。
# 50% 的依据是测量重复性 σ≈0.7 dB，低于半幅兑现已超出噪声可解释范围。
MODEL_BOOST_MIN_DB = 1.5
APPLIED_RATIO = 0.5
# 连续段最小宽度（倍频程）。注意必须用 log2 比值，写成 f_hi/f_lo >= 1/12 时
# 该比值恒 >= 1，条件永远成立，单点会被误判成一段。
MIN_BAND_WIDTH_OCT = 1.0 / 12.0


def curve(tag: str) -> tuple[np.ndarray, np.ndarray]:
    with open(os.path.join(TAKES, f"{tag}_result.json"), encoding="utf-8") as fh:
        d = json.load(fh)
    return np.array(d["curves"]["freq_hz"]), np.array(d["curves"]["measured_db"])


def band_snr(tag: str, f: np.ndarray) -> np.ndarray:
    """复测 take 的逐频段 SNR（原始值，未平滑），用于区分压缩与噪声。"""
    fs, x = load_wav_mono(os.path.join(TAKES, f"{tag}.wav"))
    _, ref = load_wav_mono(REF)
    return measure(x, ref, fs, f).snr_band_db


def ineffective_bands(f, base, after, model, snr=None,
                      thresh_model=MODEL_BOOST_MIN_DB, ratio=APPLIED_RATIO,
                      snr_min_db=LOW_CONFIDENCE_BAND_SNR_DB):
    """
    返回 (确认无效带, 待定带)。

    确认无效带：模型要求提升且兑现不足，同时该频段 SNR 达标 —— 偏差只能由压缩解释。
    待定带：同样"不兑现"，但 SNR 不达标 —— 偏差可能来自噪声，不排除，提示重测。
    """
    # 复测曲线在 500–2000 Hz 重新归零，EQ 在该段有增益时会带来常数偏移；
    # 必须先去掉这个偏移，否则"实际兑现量"会被整体抬高，检测失效。
    band = (f >= 500) & (f <= 7000)
    offset = float(np.median((after - base - model)[band]))
    applied = after - base - offset
    bad = (model > thresh_model) & (applied < model * ratio)

    confirmed, pending, i = [], [], 0
    while i < f.size:
        if bad[i]:
            j = i
            while j + 1 < f.size and bad[j + 1]:
                j += 1
            # 宽度按倍频程判定（log2），至少 1/12 oct 才算一段
            if np.log2(f[j] / f[i]) >= MIN_BAND_WIDTH_OCT:
                seg = (round(float(f[i]), 1), round(float(f[j]), 1))
                if snr is None:
                    confirmed.append(seg)
                else:
                    seg_snr = float(np.min(snr[i:j + 1]))
                    if seg_snr >= snr_min_db:
                        confirmed.append(seg)
                    else:
                        pending.append({"f_lo": seg[0], "f_hi": seg[1],
                                        "band_snr_min_db": round(seg_snr, 1)})
            i = j + 1
        else:
            i += 1
    return confirmed, pending


def main() -> None:
    base_tag, eq_tag, eq_path = sys.argv[1], sys.argv[2], sys.argv[3]
    style = sys.argv[4] if len(sys.argv) > 4 else "harman_room"
    max_freq = float(sys.argv[5]) if len(sys.argv) > 5 else DEFAULT_MAX_FREQ_HZ

    f, m0 = curve(base_tag)
    _, m1 = curve(eq_tag)
    plan = json.load(open(eq_path, encoding="utf-8"))
    model = np.zeros_like(f)
    for x in plan["filters"]:
        model += biquad_mag_db(f, x["kind"], x["freq"], x["gain_db"], x["q"], 48000)

    snr = band_snr(eq_tag, f)
    bands, pending = ineffective_bands(f, m0, m1, model, snr=snr)
    print("提升无效频段（SNR 达标，判定为压缩）:", bands)
    if pending:
        print("待定频段（SNR 不达标，偏差可能来自噪声，建议重测而非排除）:")
        for p in pending:
            print("   ", p)

    res = analyze(os.path.join(TAKES, f"{base_tag}.wav"), REF, style=style,
                  max_freq=max_freq, exclude_bands=bands)
    out = os.path.join(TAKES, f"eq_{style}_v2.json")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(res["eq"], fh, ensure_ascii=False, indent=2)

    print(json.dumps({"v2_filters": len(res["eq"]["filters"]),
                      "preamp": res["eq"]["preamp_db"],
                      "makeup": res["eq"]["makeup_db"],
                      "loudness_delta": res["eq"]["loudness_delta_db"],
                      "limiter": res["eq"]["limiter"],
                      "predicted_rms": res["metrics"]["rms_error_after_db"],
                      "excluded_bands": bands,
                      "pending_bands": pending,
                      "limited": res.get("limited", [])},
                     ensure_ascii=False))
    print("saved", out)


if __name__ == "__main__":
    main()
