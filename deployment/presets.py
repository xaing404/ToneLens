#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从一次基线测量生成 7 套预设参数，并做约束校验（对应验收 C1–C5、D5）。"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import TARGETS, analyze, biquad_mag_db, frac_octave_grid  # noqa: E402

TAKES = os.path.join(ROOT, "deployment", "takes")
REF = os.path.join(ROOT, "android", "app", "assets", "tones", "sweep_full.wav")


def check(plan: dict) -> dict:
    fs, f = 48000, frac_octave_grid(20, 20000, 24)
    fl = plan["filters"]
    total = np.zeros_like(f)
    for x in fl:
        total += biquad_mag_db(f, x["kind"], x["freq"], x["gain_db"], x["q"], fs)
    peak = float(np.max(total) + plan["preamp_db"])
    return {
        "n": len(fl),
        "gain_ok": all(-12.0 <= x["gain_db"] <= 3.0 for x in fl),
        "q_ok": all(0.5 <= x["q"] <= 6.0 for x in fl),
        "freq_ok": all(30.0 <= x["freq"] <= 16000.0 for x in fl),
        "preamp_ok": -6.0 <= plan["preamp_db"] <= 0.0,
        "n_ok": len(fl) <= 10,
        "digital_peak_db": round(peak, 2),
        "headroom_ok": peak <= -0.5,
    }


def main() -> None:
    base = sys.argv[1] if len(sys.argv) > 1 else "base1"
    wav = os.path.join(TAKES, f"{base}.wav")
    rows = []
    for style in TARGETS:
        res = analyze(wav, REF, style=style, max_freq=7000.0)
        eq = res["eq"]
        path = os.path.join(TAKES, f"eq_{style}.json")
        with open(path, "w", encoding="utf-8") as fh:
            json.dump(eq, fh, ensure_ascii=False, indent=2)
        c = check(eq)
        rows.append({
            "style": style, "name": TARGETS[style]["name"],
            "rms_before": res["metrics"]["rms_error_before_db"],
            "rms_after": res["metrics"]["rms_error_after_db"],
            "score": res["metrics"]["score_after"],
            "filters": c["n"], "preamp": eq["preamp_db"],
            "gain_ok": c["gain_ok"], "q_ok": c["q_ok"], "freq_ok": c["freq_ok"],
            "preamp_ok": c["preamp_ok"], "n_ok": c["n_ok"],
            "digital_peak_db": c["digital_peak_db"], "headroom_ok": c["headroom_ok"],
            "limited": res.get("limited", []),
        })
        print(f"{style:12s} {TARGETS[style]['name']:10s} rms {rows[-1]['rms_before']:.2f}->"
              f"{rows[-1]['rms_after']:.2f} n={c['n']} pre={eq['preamp_db']} "
              f"peak={c['digital_peak_db']} gain_ok={c['gain_ok']} q_ok={c['q_ok']}")

    with open(os.path.join(TAKES, "presets.json"), "w", encoding="utf-8") as fh:
        json.dump(rows, fh, ensure_ascii=False, indent=2)
    print("saved", os.path.join(TAKES, "presets.json"))


if __name__ == "__main__":
    main()
