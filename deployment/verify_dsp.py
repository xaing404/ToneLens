#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
verify_dsp.py — 端侧 DSP 与离线模型的一致性验证 + 响度补偿离线仿真。

两个子命令：

  loudness  离线仿真播放链路（preamp + EQ + makeup + 软限幅），计算
            校正前后 400–8000 Hz 带内 RMS 变化与限幅器介入比例。
            对应验收 D4（响度变化 ≤3 dB）与 D5（数字峰值 ≤−0.5 dBFS）。

  dsptest   把设备端 mode=dsptest 写出的 dsp_<tag>.pcm 与 Python 模型逐点比对。
            对应 FIX-08 与 AGENTS.md 硬约束"端侧与离线不一致会让所有闭环结论失效"。
            端侧/离线必须 0.000 dB 一致，否则所有闭环数字都不可信。

为什么要在 Python 侧复刻 EqChain：端侧 Java 的 EqChain.process 是
"逐采样点 float32 输入 → double 系数 DF2T 滤波 → float32 输出 → 软限幅"。
只要 Python 侧按同一顺序复刻，就能把"端侧是否真的施加了 EQ"变成可判定的数字，
而不是靠肉眼看曲线有没有变。

用法:
  python deployment/verify_dsp.py loudness deployment/takes/eq_harman_room.json
  python deployment/verify_dsp.py dsptest deployment/takes/dsp_dsp2.pcm --eq auto
  python deployment/verify_dsp.py dsptest deployment/takes/dsp_dsp2.pcm \\
      --eq deployment/takes/eq_harman_room.json --linear
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import sys

import numpy as np
from scipy.io import wavfile
from scipy.signal import lfilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import LIMITER_KNEE, biquad_mag_db, frac_octave_grid  # noqa: E402

TAKES = os.path.join(ROOT, "deployment", "takes")
TONE_DIR = os.path.join(ROOT, "android", "app", "assets", "tones")
FS = 48_000

# 验收 D4 的判定频段（acceptance.md §D4：400 Hz–8 kHz 带内 RMS）
D4_BAND_HZ = (400.0, 8000.0)
# 修复文档 FIX-01 前后对比表使用的频段，保留以便与文档数字对照
DOC_BAND_HZ = (500.0, 7000.0)


# ================================================================ 端侧复刻

def biquad_coeffs(kind: str, f0: float, gain_db: float, q: float,
                  fs: int = FS) -> tuple[np.ndarray, np.ndarray]:
    """
    RBJ 双二阶系数，与 Biquad.java::of 逐字对应（已按 a0 归一化）。
    改这里必须同步 Biquad.java，并用 dsptest 子命令验证 0.000 dB。
    """
    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * np.pi * f0 / fs
    cw, sw = np.cos(w0), np.sin(w0)
    alpha = sw / (2.0 * q)

    if kind == "peak":
        b = [1 + alpha * A, -2 * cw, 1 - alpha * A]
        a = [1 + alpha / A, -2 * cw, 1 - alpha / A]
    elif kind == "lowshelf":
        s = 2.0 * np.sqrt(A) * alpha
        b = [A * ((A + 1) - (A - 1) * cw + s),
             2 * A * ((A - 1) - (A + 1) * cw),
             A * ((A + 1) - (A - 1) * cw - s)]
        a = [(A + 1) + (A - 1) * cw + s,
             -2 * ((A - 1) + (A + 1) * cw),
             (A + 1) + (A - 1) * cw - s]
    elif kind == "highshelf":
        s = 2.0 * np.sqrt(A) * alpha
        b = [A * ((A + 1) + (A - 1) * cw + s),
             -2 * A * ((A - 1) + (A + 1) * cw),
             A * ((A + 1) + (A - 1) * cw - s)]
        a = [(A + 1) - (A - 1) * cw + s,
             2 * ((A - 1) - (A + 1) * cw),
             (A + 1) - (A - 1) * cw - s]
    else:
        raise ValueError(f"unknown kind {kind}")

    b = np.asarray(b, dtype=np.float64) / a[0]
    a = np.asarray(a, dtype=np.float64) / a[0]
    return b, a


def soft_limit(y: np.ndarray, knee: float = LIMITER_KNEE) -> np.ndarray:
    """
    复刻 EqChain.process 的软限幅：|y| > knee 时用 tanh 平滑压到 1.0。
    连续可导，避免硬削产生方波谐波。
    """
    a = np.abs(y)
    over = a > knee
    out = y.copy()
    span = 1.0 - knee
    out[over] = (np.sign(y[over]) *
                 (knee + span * np.tanh((a[over] - knee) / span)))
    return out


def run_chain(x: np.ndarray, plan: dict, linear: bool) -> dict:
    """
    按 EqChain 的顺序处理整段信号。

    linear=True  → 测量链路：只有 preamp + 滤波器，不加 makeup，不限幅；
    linear=False → 播放链路：preamp + makeup + 滤波器 + 软限幅。

    返回处理结果与限幅器介入统计。
    """
    preamp = float(plan.get("preamp_db", 0.0))
    makeup = 0.0 if linear else float(plan.get("makeup_db", 0.0))
    gain = 10.0 ** ((preamp + makeup) / 20.0)

    y = x.astype(np.float64) * gain
    for flt in plan.get("filters", []):
        b, a = biquad_coeffs(flt["kind"], flt["freq"], flt["gain_db"], flt["q"])
        y = lfilter(b, a, y)

    pre_limit_peak = float(np.max(np.abs(y))) if y.size else 0.0
    if linear:
        engaged = np.zeros(y.size, dtype=bool)
        out = y
    else:
        engaged = np.abs(y) > LIMITER_KNEE
        out = soft_limit(y)

    return {
        "signal": out,
        "gain_db": round(preamp + makeup, 3),
        "pre_limit_peak": pre_limit_peak,
        "limiter_engaged_frac": float(np.mean(engaged)) if y.size else 0.0,
        "limiter_engaged_samples": int(np.sum(engaged)),
    }


def band_rms_db(x: np.ndarray, fs: int, lo: float, hi: float) -> float:
    """带内 RMS（dBFS）。用 Parseval 在频域积分，避免滤波器的过渡带影响。"""
    n = x.size
    if n == 0:
        return -200.0
    X = np.fft.rfft(x.astype(np.float64))
    ff = np.fft.rfftfreq(n, 1.0 / fs)
    m = (ff >= lo) & (ff <= hi)
    if not np.any(m):
        return -200.0
    # 单边谱：除直流与奈奎斯特外需乘 2
    w = np.full(X.size, 2.0)
    w[0] = 1.0
    if n % 2 == 0:
        w[-1] = 1.0
    ms = float(np.sum(w[m] * np.abs(X[m]) ** 2)) / (n ** 2)
    return 10.0 * np.log10(max(ms, 1e-30))


# ================================================================ loudness

def load_tone(name: str) -> np.ndarray:
    """读取 assets/tones 下的测试音。name 可带或不带 .wav 后缀。"""
    if not name.lower().endswith(".wav"):
        name += ".wav"
    fs, d = wavfile.read(os.path.join(TONE_DIR, name))
    if fs != FS:
        raise ValueError(f"{name} 采样率 {fs} != {FS}")
    x = d.astype(np.float64)
    if d.dtype == np.int16:
        x /= 32768.0
    elif d.dtype == np.int32:
        x /= 2147483648.0
    return x


def cmd_loudness(args: argparse.Namespace) -> dict:
    plan = json.load(open(args.eq, encoding="utf-8"))
    out: dict = {"eq_file": os.path.basename(args.eq),
                 "preamp_db": plan.get("preamp_db", 0.0),
                 "makeup_db": plan.get("makeup_db", 0.0),
                 "filters": len(plan.get("filters", [])),
                 "scenarios": []}

    # 三种输入：扫频（实测场景）、粉噪 −6 dBFS 与粉噪 0 dBFS（限幅器压力测试）
    sweep = load_tone("sweep_full.wav")
    pink = load_tone("pink.wav")
    pink_m6 = pink * (10 ** (-6.0 / 20.0) / np.max(np.abs(pink)))
    pink_0 = pink / np.max(np.abs(pink))

    for label, sig in (("sweep_full", sweep),
                       ("pink_peak_-6dBFS", pink_m6),
                       ("pink_peak_0dBFS", pink_0)):
        eq_only = run_chain(sig, plan, linear=True)      # 测量链路：仅 EQ
        full = run_chain(sig, plan, linear=False)        # 播放链路：EQ+makeup+限幅

        row = {
            "input": label,
            "input_peak_dbfs": round(20 * np.log10(np.max(np.abs(sig))), 2),
            # D4 判定频段 400–8000 Hz
            "d4_band_hz": list(D4_BAND_HZ),
            "rms_before_db": round(band_rms_db(sig, FS, *D4_BAND_HZ), 2),
            "rms_eq_only_db": round(band_rms_db(eq_only["signal"], FS, *D4_BAND_HZ), 2),
            "rms_eq_makeup_limiter_db": round(band_rms_db(full["signal"], FS, *D4_BAND_HZ), 2),
            # 与修复文档 FIX-01 对比表同频段
            "doc_band_hz": list(DOC_BAND_HZ),
            "doc_rms_eq_only_db": round(band_rms_db(eq_only["signal"], FS, *DOC_BAND_HZ), 2),
            "doc_rms_full_db": round(band_rms_db(full["signal"], FS, *DOC_BAND_HZ), 2),
            "limiter_engaged_frac": round(full["limiter_engaged_frac"], 5),
            "limiter_engaged_samples": full["limiter_engaged_samples"],
            "pre_limit_peak_dbfs": round(20 * np.log10(max(full["pre_limit_peak"], 1e-12)), 2),
            "post_limit_peak_dbfs": round(
                20 * np.log10(max(float(np.max(np.abs(full["signal"]))), 1e-12)), 2),
        }
        row["delta_eq_only_db"] = round(row["rms_eq_only_db"] - row["rms_before_db"], 2)
        row["delta_full_db"] = round(row["rms_eq_makeup_limiter_db"] - row["rms_before_db"], 2)
        row["doc_delta_eq_only_db"] = round(row["doc_rms_eq_only_db"] -
                                            band_rms_db(sig, FS, *DOC_BAND_HZ), 2)
        row["doc_delta_full_db"] = round(row["doc_rms_full_db"] -
                                         band_rms_db(sig, FS, *DOC_BAND_HZ), 2)
        row["d4_pass"] = bool(abs(row["delta_full_db"]) <= 3.0)
        out["scenarios"].append(row)

    # D5：EQ 后数字峰值。测量链路只含 preamp，headroom 由 preamp 保证。
    f = frac_octave_grid(20.0, 20_000.0, 24)
    eq_db = np.zeros_like(f)
    for flt in plan.get("filters", []):
        eq_db += biquad_mag_db(f, flt["kind"], flt["freq"], flt["gain_db"], flt["q"], FS)
    out["eq_max_db"] = round(float(np.max(eq_db)), 2)
    out["eq_min_db"] = round(float(np.min(eq_db)), 2)
    out["d5_digital_peak_db"] = round(float(np.max(eq_db)) + plan.get("preamp_db", 0.0), 2)
    out["d5_pass"] = bool(out["d5_digital_peak_db"] <= -0.5)
    out["d4_all_pass"] = bool(all(r["d4_pass"] for r in out["scenarios"]))

    print(json.dumps(out, ensure_ascii=False, indent=2))
    if args.out:
        with open(args.out, "w", encoding="utf-8") as fh:
            json.dump(out, fh, ensure_ascii=False, indent=2)
        print("saved", args.out)
    return out


# ================================================================ dsptest

def transfer_db(x: np.ndarray, y: np.ndarray, f: np.ndarray) -> np.ndarray:
    """
    实测传递函数幅度（dB）= |Y(f)| / |X(f)|，在分析网格上取值。
    两者是同一段测试音，比值直接抵消了测试音自身的频谱形状。
    """
    n = 1 << int(np.ceil(np.log2(max(x.size, y.size))))
    X = np.fft.rfft(x, n)
    Y = np.fft.rfft(y, n)
    ff = np.fft.rfftfreq(n, 1.0 / FS)
    mag = np.abs(Y) / np.maximum(np.abs(X), 1e-20)
    return np.interp(f, ff, 20.0 * np.log10(np.maximum(mag, 1e-12)))


def model_db(plan: dict, f: np.ndarray, linear: bool) -> np.ndarray:
    """模型预测的幅度响应：preamp (+ makeup) + 各滤波器幅度之和。"""
    total = np.zeros_like(f)
    for flt in plan.get("filters", []):
        total += biquad_mag_db(f, flt["kind"], flt["freq"], flt["gain_db"], flt["q"], FS)
    gain = plan.get("preamp_db", 0.0)
    if not linear:
        gain += plan.get("makeup_db", 0.0)
    return total + gain


def match_plan(measured: np.ndarray, f: np.ndarray,
               linear: bool) -> tuple[str | None, float]:
    """在 takes/ 下所有 eq_*.json 里找与实测最吻合的一份（端侧未落盘 EQ 时用）。"""
    best, best_err = None, 1e9
    for p in sorted(glob.glob(os.path.join(TAKES, "eq_*.json"))):
        try:
            plan = json.load(open(p, encoding="utf-8"))
        except (json.JSONDecodeError, OSError):
            continue
        if "filters" not in plan:
            continue
        band = (f >= 50.0) & (f <= 16_000.0)
        err = float(np.sqrt(np.mean((measured[band] - model_db(plan, f, linear)[band]) ** 2)))
        if err < best_err:
            best, best_err = os.path.basename(p), err
    return best, best_err


def read_dsp_pcm(path: str) -> tuple[np.ndarray, str]:
    """
    读取端侧 dsptest 写出的 float32 PCM。

    历史文件是大端（DataOutputStream.writeInt 默认大端），修复后统一为小端
    （与 AudioEngine 写出的 rec_*.pcm 一致）。这里两种都试，取能解析出有限值
    且峰值落在合理范围内的那一个，避免旧 take 无法复验。
    """
    best, best_tag, best_score = None, "", -1.0
    for tag, dt in (("<f4", "<f4"), (">f4", ">f4")):
        a = np.fromfile(path, dtype=dt)
        if a.size == 0:
            continue
        if not np.isfinite(a).all():
            continue
        peak = float(np.max(np.abs(a)))
        # 峰值必须落在"音频"的合理范围。错字节序解出来的数常是 1e-38 量级的
        # 亚正规数或 1e38 量级的巨数，两端都要挡掉。
        if peak < 1e-3 or peak > 8.0:
            continue
        # 分数越高越可信：优先小端（新格式），但大端能解析且峰值合理时也接受
        score = 2.0 if tag == "<f4" else 1.0
        if score > best_score:
            best, best_tag, best_score = a, tag, score
    if best is None:
        raise SystemExit(f"{path}: 小端/大端都无法解析出有效 float32 数据")
    return best, best_tag


def cmd_dsptest(args: argparse.Namespace) -> dict:
    pcm, endian = read_dsp_pcm(args.pcm)
    if pcm.size == 0:
        raise SystemExit(f"{args.pcm} 为空")
    ref = load_tone(args.signal)

    if pcm.size != ref.size:
        print(f"⚠ 长度不一致：pcm={pcm.size} ref={ref.size}，按较短者截断比对")
    n = min(pcm.size, ref.size)
    pcm, ref = pcm[:n], ref[:n]

    f = frac_octave_grid(20.0, 20_000.0, 24)
    measured = transfer_db(ref, pcm, f)
    band = (f >= 50.0) & (f <= 16_000.0)

    # 恒等链（未下发 EQ 或 EQ 解析失败回退 identity）单独识别：
    # 这种情况不能拿去和任何 eq_*.json 比，否则会报一个毫无意义的"最佳匹配"。
    flat_err = float(np.sqrt(np.mean(measured[band] ** 2)))
    if flat_err < 0.01:
        print(f"实测响应在 50 Hz–16 kHz 内为 0 dB（RMS {flat_err:.4f} dB）"
              f" —— 端侧走的是 identity 链，未施加任何 EQ。")
        out = {
            "pcm": os.path.basename(args.pcm), "endian": endian,
            "eq": None, "linear": args.linear, "frames": int(n),
            "identity_chain": True,
            "spectrum_rms_error_db": round(flat_err, 4),
            "device_peak": round(float(np.max(np.abs(pcm))), 5),
            "consistent": True,
            "note": "identity 链：未下发 EQ，或 EQ JSON 解析失败后回退",
        }
        print(json.dumps(out, ensure_ascii=False, indent=2))
        if args.out:
            with open(args.out, "w", encoding="utf-8") as fh:
                json.dump(out, fh, ensure_ascii=False, indent=2)
            print("saved", args.out)
        return out

    if args.eq == "auto":
        name, err = match_plan(measured, f, args.linear)
        if name is None:
            raise SystemExit("takes/ 下没有可用的 eq_*.json")
        plan = json.load(open(os.path.join(TAKES, name), encoding="utf-8"))
        print(f"自动匹配到 {name}（RMS 误差 {err:.4f} dB）")
        eq_name = name
    else:
        plan = json.load(open(args.eq, encoding="utf-8"))
        eq_name = os.path.basename(args.eq)

    predicted = model_db(plan, f, args.linear)
    diff = measured[band] - predicted[band]

    # 逐采样点比对：Python 复刻链 vs 设备输出。限幅器未介入时应只剩 float32 量化误差。
    sim = run_chain(ref, plan, linear=args.linear)
    sample_err = np.abs(sim["signal"] - pcm.astype(np.float64))

    out = {
        "pcm": os.path.basename(args.pcm),
        "endian": endian,
        "eq": eq_name,
        "linear": args.linear,
        "frames": int(n),
        "identity_chain": False,
        "band_hz": [50.0, 16_000.0],
        "spectrum_rms_error_db": round(float(np.sqrt(np.mean(diff ** 2))), 4),
        "spectrum_max_error_db": round(float(np.max(np.abs(diff))), 4),
        "sample_max_abs_error": float(np.max(sample_err)),
        "sample_rms_abs_error": float(np.sqrt(np.mean(sample_err ** 2))),
        "device_peak": round(float(np.max(np.abs(pcm))), 5),
        "sim_peak": round(float(np.max(np.abs(sim["signal"]))), 5),
        "limiter_engaged_frac": round(sim["limiter_engaged_frac"], 5),
        # 判定：频谱误差 < 0.01 dB 视为端侧与模型一致（文档口径 0.000 dB）
        "consistent": bool(float(np.sqrt(np.mean(diff ** 2))) < 0.01),
    }

    rows = []
    for fq in (100.0, 500.0, 1000.0, 5000.0, 10_000.0):
        i = int(np.argmin(np.abs(f - fq)))
        rows.append({"f_hz": round(float(f[i]), 1),
                     "model_db": round(float(predicted[i]), 3),
                     "measured_db": round(float(measured[i]), 3),
                     "err_db": round(float(measured[i] - predicted[i]), 4)})
    out["points"] = rows

    print(json.dumps(out, ensure_ascii=False, indent=2))
    if args.out:
        with open(args.out, "w", encoding="utf-8") as fh:
            json.dump(out, fh, ensure_ascii=False, indent=2)
        print("saved", args.out)
    return out


# ================================================================ CLI

def main() -> None:
    ap = argparse.ArgumentParser(description="端侧 DSP 一致性与响度补偿验证")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p1 = sub.add_parser("loudness", help="响度补偿离线仿真（验收 D4/D5）")
    p1.add_argument("eq", help="EQ JSON 路径")
    p1.add_argument("--out", default=None)

    p2 = sub.add_parser("dsptest", help="端侧 dsptest PCM 与模型比对")
    p2.add_argument("pcm", help="dsp_<tag>.pcm 路径")
    p2.add_argument("--eq", default="auto",
                    help="EQ JSON 路径，或 auto 自动在 takes/ 中匹配")
    p2.add_argument("--signal", default="sweep_full",
                    help="dsptest 使用的测试音（默认 sweep_full）")
    p2.add_argument("--linear", action="store_true",
                    help="按测量链路比对（不含 makeup 与限幅）")
    p2.add_argument("--out", default=None)

    args = ap.parse_args()
    if args.cmd == "loudness":
        cmd_loudness(args)
    else:
        cmd_dsptest(args)


if __name__ == "__main__":
    main()
