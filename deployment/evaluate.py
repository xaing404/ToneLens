#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
evaluate.py — 统一口径计算所有 take 的目标偏差与闭环精度。

对齐规则：每条曲线在 1 kHz 处与目标对齐（去掉整体电平差），
再在 700–7000 Hz 内计算 RMS。这样不同 take 之间的数字才可比。
"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import biquad_mag_db, target_curve  # noqa: E402

TAKES = os.path.join(ROOT, "deployment", "takes")
BAND = (700.0, 7000.0)


def curve(tag: str) -> tuple[np.ndarray, np.ndarray]:
    with open(os.path.join(TAKES, f"{tag}_result.json"), encoding="utf-8") as fh:
        d = json.load(fh)
    return np.array(d["curves"]["freq_hz"]), np.array(d["curves"]["measured_db"])


def align(f, y, tgt, lo=500.0, hi=2000.0):
    """与测量端的归零方式保持一致：在 500–2000 Hz 内对齐。
    按 1 kHz 单点对齐会把曲线自身的斜率重复计入，导致误差虚高。"""
    m = (f >= lo) & (f <= hi)
    return y - float(np.mean((y - tgt)[m]))


def rms_vs_target(tag: str, style: str = "harman_room") -> dict:
    f, y = curve(tag)
    tgt = target_curve(f, style)
    y2 = align(f, y, tgt)
    band = (f >= BAND[0]) & (f <= BAND[1])
    e = y2 - tgt
    return {"tag": tag, "rms": round(float(np.sqrt(np.mean(e[band] ** 2))), 2),
            "max": round(float(np.max(np.abs(e[band]))), 2),
            "score": int(np.clip(round(100 - 4 * np.sqrt(np.mean(e[band] ** 2))), 0, 100))}


def closed_loop(base: str, take: str, eq_file: str, style: str = "harman_room") -> dict:
    f, m0 = curve(base)
    _, m1 = curve(take)
    tgt = target_curve(f, style)
    m0a, m1a = align(f, m0, tgt), align(f, m1, tgt)

    plan = json.load(open(eq_file, encoding="utf-8"))
    eqd = np.zeros_like(f)
    for x in plan["filters"]:
        eqd += biquad_mag_db(f, x["kind"], x["freq"], x["gain_db"], x["q"], 48000)
    pred = m0a + eqd

    band = (f >= BAND[0]) & (f <= BAND[1])
    diff = (m1a - pred) - np.median((m1a - pred)[band])
    return {
        "take": take,
        "pred_vs_meas_rms": round(float(np.sqrt(np.mean(diff[band] ** 2))), 2),
        "pred_vs_meas_max": round(float(np.max(np.abs(diff[band]))), 2),
        "corr": round(float(np.corrcoef(pred[band], m1a[band])[0, 1]), 3),
        "target_before": round(float(np.sqrt(np.mean((m0a - tgt)[band] ** 2))), 2),
        "target_after": round(float(np.sqrt(np.mean((m1a - tgt)[band] ** 2))), 2),
        "improvement_pct": round(
            (1 - np.sqrt(np.mean((m1a - tgt)[band] ** 2)) /
             np.sqrt(np.mean((m0a - tgt)[band] ** 2))) * 100, 1),
    }


def main() -> None:
    rows = [rms_vs_target(t) for t in ("base1", "base2", "base3")]
    print("== 基线（相对目标，700–7000 Hz）==")
    for r in rows:
        print(r)

    print("\n== 闭环 ==")
    cl = []
    for take, eqf in (("eq_harman2", "eq_harman_room.json"),
                      ("eq_cut", "eq_cutonly.json")):
        try:
            cl.append(closed_loop("base1", take, os.path.join(TAKES, eqf)))
        except FileNotFoundError as e:
            print("skip", take, e)
    for c in cl:
        print(c)

    out = {"baseline": rows, "closed_loop": cl, "band_hz": list(BAND)}
    with open(os.path.join(TAKES, "evaluation.json"), "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, indent=2)
    print("\nsaved evaluation.json")


if __name__ == "__main__":
    main()
