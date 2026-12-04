#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
noise_study.py — 噪声对测量结果影响的量化研究。

产出三组对比：
  1. 单次 vs 三次功率平均：噪声底、可用频段、重复性
  2. SNR 加权开/关：在低 SNR 录音上的拟合差异
  3. 环境噪声水平 vs 闭环误差：把已有 take 按 SNR 排序后对照

用法: python deployment/noise_study.py
"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import (MIN_USABLE_WIDTH_OCT, SNR_USABLE_MIN_DB, TARGETS,  # noqa: E402
                     analyze, frac_octave_grid, measure, load_wav_mono,
                     target_curve)

TAKES = os.path.join(ROOT, "deployment", "takes")
REF = os.path.join(ROOT, "android", "app", "assets", "tones", "sweep_full.wav")
F = frac_octave_grid(20, 20000, 24)


def load_meas(tag: str):
    fs, x = load_wav_mono(os.path.join(TAKES, f"{tag}.wav"))
    _, ref = load_wav_mono(REF)
    return measure(x, ref, fs, F)


def power_avg(ms):
    p = np.mean([10 ** (m.db / 10.0) for m in ms], axis=0)
    db = 10 * np.log10(np.maximum(p, 1e-30))
    db -= float(np.mean(db[(F >= 500) & (F <= 2000)]))
    snr = np.mean([m.snr_band_db for m in ms], axis=0)
    base = ms[0]
    base.db = db
    base.snr_band_db = snr
    return base


def rms_vs_target(db, style="harman_room", lo=700, hi=7000):
    tgt = target_curve(F, style)
    m = (F >= 500) & (F <= 2000)
    y = db - float(np.mean((db - tgt)[m]))
    b = (F >= lo) & (F <= hi)
    return round(float(np.sqrt(np.mean((y - tgt)[b] ** 2))), 2)


def usable_band(snr, thr=SNR_USABLE_MIN_DB):
    from analyze import smooth_frac_octave
    s = smooth_frac_octave(F, snr, 3.0, variable=False)
    ok = s >= thr
    runs, start = [], None
    for i, v in enumerate(ok):
        if v and start is None:
            start = i
        elif not v and start is not None:
            runs.append((start, i - 1)); start = None
    if start is not None:
        runs.append((start, len(ok) - 1))
    # 宽度按倍频程判定。写成 F[hi]/F[lo] >= 0.5 时该比值恒 >= 1，条件永远成立，
    # 过滤退化为空操作 —— 必须用 log2。
    runs = [r for r in runs if np.log2(F[r[1]] / F[r[0]]) >= MIN_USABLE_WIDTH_OCT]
    if not runs:
        return None
    a, b = max(runs, key=lambda r: np.log2(F[r[1]] / F[r[0]]))
    return [round(float(F[a]), 1), round(float(F[b]), 1)]


def main() -> None:
    out = {}
    ms = [load_meas(t) for t in ("base1", "base2", "base3")]

    print("== 单次测量 ==")
    single = []
    for t, m in zip(("base1", "base2", "base3"), ms):
        row = {"take": t, "snr_db": float(m.snr_db),
               "noise_dbfs": float(m.noise_floor_db),
               "usable": usable_band(m.snr_band_db),
               "rms_target": rms_vs_target(m.db)}
        single.append(row)
        print(row)

    print("\n== 三次功率平均 ==")
    avg = power_avg(ms)
    avg_row = {"snr_db": round(float(np.mean([m.snr_db for m in ms])), 1),
               "usable": usable_band(avg.snr_band_db),
               "rms_target": rms_vs_target(avg.db)}
    print(avg_row)

    # 重复性：单次曲线之间的 σ vs 平均后与单次的 σ
    C = np.vstack([m.db for m in ms])
    band = (F >= 400) & (F <= 8000)
    Cn = C - C[:, band].mean(axis=1, keepdims=True)
    sd_single = float(np.mean(Cn[:, band].std(axis=0, ddof=1)))
    # 平均只能压随机噪声：3 次平均的标准误 = σ/√3
    sem = sd_single / np.sqrt(len(ms))
    spread = max(rms_vs_target(m.db) for m in ms) - min(rms_vs_target(m.db) for m in ms)
    print(f"重复性 σ（单次）{sd_single:.2f} dB → 3 次平均标准误 {sem:.2f} dB")
    print(f"但各次相对目标的 RMS 极差 {spread:.2f} dB —— 这是系统性漂移，平均消不掉")

    # SNR 加权开关对比（用噪声较大的 eq_harman3）
    print("\n== SNR 加权开关 ==")
    on = analyze(os.path.join(TAKES, "eq_harman3.wav"), REF, max_freq=7000.0, snr_weight=True)
    off = analyze(os.path.join(TAKES, "eq_harman3.wav"), REF, max_freq=7000.0, snr_weight=False)
    print({"on": on["metrics"]["rms_error_after_db"], "off": off["metrics"]["rms_error_after_db"],
           "usable_on": on["quality"]["usable_band_hz"], "usable_off": off["quality"]["usable_band_hz"]})

    out = {"single": single, "average": avg_row,
           "repeatability": {"single_sigma": round(sd_single, 2),
                             "sem_3avg": round(float(sd_single / np.sqrt(3)), 2),
                             "systematic_spread": round(float(spread), 2)},
           "snr_weight": {"on": on["metrics"], "off": off["metrics"]}}
    with open(os.path.join(TAKES, "noise_study.json"), "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, indent=2)
    print("\nsaved takes/noise_study.json")


if __name__ == "__main__":
    main()
