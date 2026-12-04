#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
tonegen.py — 音响调音测试音生成器（Android App 资产 / 离线分析共用）

生成内容:
  1. sweep_full.wav   20 Hz - 20 kHz 对数扫频（主测量信号，Farina 扫频）
  2. sweep_low.wav    20 Hz - 300 Hz 低频长扫频（提升低频 SNR 与模态分辨率）
  3. multitone.wav    对数分布多音（快速 SNR / 失真 / 通道检查）
  4. pink.wav         粉红噪声（RTA 快速预览，非精确测量）
  5. cal_1k.wav       1 kHz 参考音（电平标定）
  6. meta.json        参数清单（App 侧必须与之一致，否则反卷积失败）

设计约束:
  - 48 kHz / 16-bit PCM / 单声道：Android MediaPlayer、ExoPlayer、SoundPool 全兼容
  - 峰值 <= -3 dBFS：给功放与蓝牙编码器留 headroom，避免链路削波
  - 首尾 raised-cosine 淡入淡出：消除起止爆音（爆音会污染脉冲响应）
  - 扫频相位连续：保证群延时与反卷积结果可用

用法:
  python tonegen.py --out ../out/tones
  python tonegen.py --out ../out/tones --sweep-dur 15 --amp-db -9
"""

from __future__ import annotations

import argparse
import json
import os

import numpy as np
from scipy.io import wavfile

FS_DEFAULT = 48_000


# ---------------------------------------------------------------- 基础工具

def db2amp(db: float) -> float:
    return float(10.0 ** (db / 20.0))


def fade_edges(x: np.ndarray, fs: int, ms: float = 20.0) -> np.ndarray:
    """两端 raised-cosine 淡入淡出，避免起止瞬态。"""
    n = int(fs * ms / 1000.0)
    if n <= 0 or 2 * n >= x.size:
        return x
    ramp = 0.5 - 0.5 * np.cos(np.pi * np.arange(n) / n)
    y = x.copy()
    y[:n] *= ramp
    y[-n:] *= ramp[::-1]
    return y


def write_wav(path: str, x: np.ndarray, fs: int) -> dict:
    """写 16-bit PCM，返回实际峰值/有效值信息。"""
    peak = float(np.max(np.abs(x))) if x.size else 0.0
    if peak > 0.999:
        raise ValueError(f"{path}: 峰值 {peak:.3f} 超限，请降低幅度")
    pcm = np.round(x * 32767.0).astype(np.int16)
    wavfile.write(path, fs, pcm)
    rms = float(np.sqrt(np.mean(x.astype(np.float64) ** 2)))
    return {
        "file": os.path.basename(path),
        "fs": fs,
        "bits": 16,
        "channels": 1,
        "duration_s": round(x.size / fs, 3),
        "peak_dbfs": round(20 * np.log10(max(peak, 1e-12)), 2),
        "rms_dbfs": round(20 * np.log10(max(rms, 1e-12)), 2),
    }


# ---------------------------------------------------------------- 扫频

def exp_sweep(f1: float, f2: float, dur: float, fs: int,
              amp_db: float = -6.0, fade_ms: float = 20.0) -> np.ndarray:
    """Farina 指数（对数）扫频: x(t)=sin(2*pi*f1*L*(exp(t/L)-1)), L=T/ln(f2/f1)。"""
    n = int(round(dur * fs))
    t = np.arange(n) / fs
    L = dur / np.log(f2 / f1)
    phase = 2.0 * np.pi * f1 * L * (np.exp(t / L) - 1.0)
    x = np.sin(phase) * db2amp(amp_db)
    return fade_edges(x, fs, fade_ms)


def inverse_filter(sweep: np.ndarray, f1: float, f2: float, fs: int) -> np.ndarray:
    """
    扫频逆滤波器（用于时域反卷积 / App 端实时求脉冲响应）。

    对数扫频幅度谱约 -3 dB/oct；反转后与自身卷积为 -6 dB/oct，故需乘
    f/f1 = exp((T-t)/L) 的线性频率斜率补偿。归一化后 conv(sweep, inv) ≈ δ，
    实测 100 Hz-10 kHz 内起伏 < 0.1 dB。
    """
    n = sweep.size
    dur = n / fs
    L = dur / np.log(f2 / f1)
    t = np.arange(n) / fs
    env = np.exp((dur - t) / L)
    inv = sweep[::-1] * env
    energy = np.sqrt(np.sum(inv.astype(np.float64) ** 2))
    return (inv / max(energy, 1e-12)).astype(np.float64)


def sweep_ir_flatness(sweep: np.ndarray, inv: np.ndarray, fs: int,
                      band=(100.0, 10_000.0)) -> float:
    """自检: 扫频与逆滤波卷积后的幅度谱在 band 内的峰峰值起伏 (dB)。"""
    n = 1 << int(np.ceil(np.log2(sweep.size * 2)))  # 必须 >= 信号长度，否则 rfft 会截断
    h = np.fft.irfft(np.fft.rfft(sweep, n) * np.fft.rfft(inv, n), n)
    H = np.abs(np.fft.rfft(h, n))
    f = np.fft.rfftfreq(n, 1 / fs)
    m = (f >= band[0]) & (f <= band[1])
    db = 20 * np.log10(np.maximum(H[m], 1e-12))
    return float(np.max(db) - np.min(db))


# ---------------------------------------------------------------- 其他信号

def multitone(f_lo: float, f_hi: float, count: int, dur: float, fs: int,
              amp_db: float = -12.0, seed: int = 7) -> np.ndarray:
    """
    对数分布多音，Schroeder 相位降低峰均比。
    用途: 快速查看各频段 SNR、发现窄带干扰/啸叫、粗查失真。
    """
    n = int(round(dur * fs))
    t = np.arange(n) / fs
    freqs = np.geomspace(f_lo, f_hi, count)
    # 对齐到整数频点，减少非整周期泄漏
    freqs = np.round(freqs * dur) / dur
    per_amp = db2amp(amp_db) / np.sqrt(count)
    x = np.zeros(n)
    for k, fk in enumerate(freqs):
        ph = -np.pi * k * (k - 1) / count
        x += per_amp * np.sin(2 * np.pi * fk * t + ph)
    peak = np.max(np.abs(x))
    limit = db2amp(-3.0)
    if peak > limit:
        x *= limit / peak
    return fade_edges(x, fs, 10.0)


def pink_noise(dur: float, fs: int, amp_db: float = -12.0, seed: int = 11) -> np.ndarray:
    """频域整形粉噪 (-3 dB/oct)，用于 RTA 快速预览。"""
    rng = np.random.default_rng(seed)
    n = int(round(dur * fs))
    nfft = 1 << int(np.ceil(np.log2(n)))
    spec = np.fft.rfft(rng.standard_normal(nfft))
    f = np.fft.rfftfreq(nfft, 1 / fs)
    shape = np.ones_like(f)
    nz = f > 0
    shape[nz] = 1.0 / np.sqrt(f[nz])
    x = np.fft.irfft(spec * shape, nfft)[:n]
    x /= max(np.sqrt(np.mean(x ** 2)), 1e-12)
    x *= db2amp(amp_db)
    peak = np.max(np.abs(x))
    limit = db2amp(-3.0)
    if peak > limit:
        x *= limit / peak
    return fade_edges(x, fs, 20.0)


def cal_tone(freq: float, dur: float, fs: int, amp_db: float = -18.0) -> np.ndarray:
    n = int(round(dur * fs))
    t = np.arange(n) / fs
    return fade_edges(np.sin(2 * np.pi * freq * t) * db2amp(amp_db), fs, 10.0)


# ---------------------------------------------------------------- 主流程

def build(out_dir: str, fs: int, sweep_dur: float, amp_db: float,
          with_lead_in: bool) -> dict:
    os.makedirs(out_dir, exist_ok=True)
    meta = {"fs": fs, "bit_depth": 16, "channels": 1,
            "generator": "tonegen.py v1.0", "assets": []}

    # 1) 全频扫频
    sw = exp_sweep(20.0, 20_000.0, sweep_dur, fs, amp_db)
    inv = inverse_filter(sw, 20.0, 20_000.0, fs)
    flat = sweep_ir_flatness(sw, inv, fs)
    meta["assets"].append({**write_wav(os.path.join(out_dir, "sweep_full.wav"), sw, fs),
                           "type": "log_sweep", "f1": 20, "f2": 20000,
                           "inverse_flatness_db": round(flat, 2)})

    # 2) 低频长扫频（20-300 Hz，时长 x3，低频能量更足）
    sw_low = exp_sweep(20.0, 300.0, sweep_dur * 3, fs, amp_db)
    meta["assets"].append({**write_wav(os.path.join(out_dir, "sweep_low.wav"), sw_low, fs),
                           "type": "log_sweep_low", "f1": 20, "f2": 300})

    # 3) 多音
    mt = multitone(30.0, 16_000.0, 20, 3.0, fs, amp_db + 6)
    meta["assets"].append({**write_wav(os.path.join(out_dir, "multitone.wav"), mt, fs),
                           "type": "multitone", "count": 20})

    # 4) 粉噪
    pn = pink_noise(5.0, fs, amp_db + 6)
    meta["assets"].append({**write_wav(os.path.join(out_dir, "pink.wav"), pn, fs),
                           "type": "pink_noise"})

    # 5) 1 kHz 参考音
    cal = cal_tone(1000.0, 1.0, fs, -18.0)
    meta["assets"].append({**write_wav(os.path.join(out_dir, "cal_1k.wav"), cal, fs),
                           "type": "sine_1k", "amp_dbfs": -18.0})

    # 6) 带引导段的扫频（引导段=0.5s 静音 + 1kHz 短音，便于低 SNR 下定位）
    if with_lead_in:
        lead = np.concatenate([np.zeros(int(0.5 * fs)),
                               cal_tone(1000.0, 0.15, fs, -24.0),
                               np.zeros(int(0.1 * fs))])
        meta["assets"].append({**write_wav(os.path.join(out_dir, "sweep_full_lead.wav"),
                                           np.concatenate([lead, sw]), fs),
                               "type": "log_sweep_with_lead_in"})

    meta["inverse_filter_flatness_db"] = round(flat, 2)
    with open(os.path.join(out_dir, "meta.json"), "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False, indent=2)
    return meta


def main() -> None:
    ap = argparse.ArgumentParser(description="生成音响调音测试音")
    ap.add_argument("--out", default="out/tones", help="输出目录")
    ap.add_argument("--fs", type=int, default=FS_DEFAULT)
    ap.add_argument("--sweep-dur", type=float, default=10.0)
    ap.add_argument("--amp-db", type=float, default=-6.0)
    ap.add_argument("--no-lead", action="store_true")
    args = ap.parse_args()

    meta = build(args.out, args.fs, args.sweep_dur, args.amp_db, not args.no_lead)
    print(json.dumps(meta, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
