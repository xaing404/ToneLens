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
# 噪声底差超过此值即视为"跨噪声条件"，闭环误差不可直接比较（FIX-04）
NOISE_DRIFT_WARN_DB = 3.0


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
    # 复测曲线每次独立在 500–2000 Hz 归零，而 EQ 在该段内有增益，会带来常数偏移。
    # 偏移不是声学变化，是归一化口径造成的，必须单独报告而不是混进形状误差（FIX-03）。
    raw = m1a - pred
    offset = float(np.median(raw[band]))
    diff = raw - offset
    return {
        "take": take,
        "level_offset_db": round(offset, 2),
        "pred_vs_meas_rms": round(float(np.sqrt(np.mean(diff[band] ** 2))), 2),
        "pred_vs_meas_max": round(float(np.max(np.abs(diff[band]))), 2),
        "corr": round(float(np.corrcoef(pred[band], m1a[band])[0, 1]), 3),
        "target_before": round(float(np.sqrt(np.mean((m0a - tgt)[band] ** 2))), 2),
        "target_after": round(float(np.sqrt(np.mean((m1a - tgt)[band] ** 2))), 2),
        "improvement_pct": round(float(
            (1 - np.sqrt(np.mean((m1a - tgt)[band] ** 2)) /
             np.sqrt(np.mean((m0a - tgt)[band] ** 2))) * 100), 1),
    }


def noise_floor(tag: str) -> float | None:
    """取 take 的噪声底，用于判断两次测量是否处于同一噪声条件。"""
    p = os.path.join(TAKES, f"{tag}_result.json")
    try:
        with open(p, encoding="utf-8") as fh:
            return float(json.load(fh)["quality"]["noise_floor_dbfs"])
    except (OSError, KeyError, json.JSONDecodeError):
        return None


def main() -> None:
    rows = [rms_vs_target(t) for t in ("base1", "base2", "base3")]
    print("== 基线（相对目标，700–7000 Hz）==")
    for r in rows:
        print(r)

    print("\n== 闭环 ==")
    # FIX-04 方法学修正：闭环对比必须使用同一噪声条件下的基线与复测。
    # 用干净基线（−60.4 dBFS）对比噪声复测（−57.7 dBFS）会把噪声差直接算成模型误差
    # （2.64 dB，相关 −0.23），同噪声条件下降到 1.12 dB、相关 0.878。
    # 因此这里对每个组合都显式标注噪声底差，超过 3 dB 的标为"跨噪声条件"。
    pairs = [("base1", "eq_harman2", "eq_harman_room.json"),
             ("base1", "eq_cut", "eq_cutonly.json"),
             ("base4", "eq_harman4", "eq_harman_room.json")]
    cl = []
    for base, take, eqf in pairs:
        try:
            row = closed_loop(base, take, os.path.join(TAKES, eqf))
        except FileNotFoundError as e:
            print("skip", take, e)
            continue
        nb, nt = noise_floor(base), noise_floor(take)
        if nb is not None and nt is not None:
            row["baseline_noise_dbfs"] = nb
            row["take_noise_dbfs"] = nt
            row["noise_delta_db"] = round(nt - nb, 1)
            row["same_noise_condition"] = bool(abs(nt - nb) <= NOISE_DRIFT_WARN_DB)
        row["baseline"] = base
        cl.append(row)
    for c in cl:
        flag = "" if c.get("same_noise_condition", True) else "  ← 跨噪声条件，误差虚高"
        print(c, flag)

    out = {"baseline": rows, "closed_loop": cl, "band_hz": list(BAND),
           "note": "闭环对比须使用同一噪声条件的基线与复测（FIX-04）"}
    with open(os.path.join(TAKES, "evaluation.json"), "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, indent=2)
    print("\nsaved evaluation.json")


if __name__ == "__main__":
    main()
