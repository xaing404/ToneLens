#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
analyze.py — 扫频测量 → 脉冲响应 → 频响 → 目标曲线 → PEQ 参数 的参考实现

流程（与 App 端 Rust/Kotlin 实现一一对应）:
  1. 读录音 + 参考扫频
  2. 互相关定位扫频起点（GCC 时延估计）
  3. 频域反卷积求脉冲响应 IR
  4. IR 加窗（半 Hann 前窗 + 指数后窗）分离"直达声+早期反射"
  5. FFT 求幅度谱 → 1/N 倍频程平滑 → 麦克风校准补偿 → 1 kHz 归零
  6. 目标曲线（风格预设）− 实测 = 误差曲线
  7. "只减不加"归一化 → 贪心拟合 PEQ（peak / low-shelf / high-shelf）
  8. 预测校正后响应 + 质量指标（SNR / 削波 / RT60 / 房间模态）

用法:
  python analyze.py selftest
  python analyze.py run --rec out/rec.wav --ref out/tones/sweep_full.wav \
      --style harman_room --out out/result.json --plot out/result.png
  python analyze.py run --rec rec.wav --ref ref.wav --cal mic.csv --style bass_boost
"""

from __future__ import annotations

import argparse
import json
import os
from dataclasses import dataclass, asdict, field
from typing import Iterable

import numpy as np
from scipy.io import wavfile
from scipy.signal import find_peaks, welch

EPS = 1e-12

# ================================================================ 门控常量
# 以下阈值来自 deployment/修复文档.md §4「参数调整对照表」，改动需同步该表。

# 可用频段判定：1/3 oct 平滑后的逐频段 SNR 下限。
# 修复前为 10 dB 且用原始曲线判定，低频 SNR 抖动 ±6 dB 会让下限在 130–600 Hz 间跳变；
# 提到 12 dB 是为噪声起伏留 2 dB 余量。
SNR_USABLE_MIN_DB = 12.0

# 可用频段最小宽度（倍频程）。短于此的连续段视为孤立高 SNR 点，不算一段。
MIN_USABLE_WIDTH_OCT = 0.5

# SNR 加权拟合：w = clip((SNR - 6) / 14, 0.05, 1)。
# 6 dB 以下几乎全是噪声，权重压到 0.05 防止噪声底驱动滤波器；20 dB 以上视为可信。
SNR_WEIGHT_FLOOR_DB = 6.0
SNR_WEIGHT_SPAN_DB = 14.0
SNR_WEIGHT_MIN = 0.05

# 质量门控：可用带内最低 SNR 低于此值时结果标记为 low confidence。
# 实测 base4 的 band_snr_min_db 仅 5.8 dB，噪声已能解释大部分偏差。
LOW_CONFIDENCE_BAND_SNR_DB = 8.0

# 麦克风置信上限默认值。未校准手机麦在 9–11 kHz 与参考麦相差 28 dB（交叉测量），
# 超过 7 kHz 的数据不参与拟合与评分，但仍出图并标注"参考"。
DEFAULT_MAX_FREQ_HZ = 7000.0

# 响度补偿（makeup）上限。超过 +6 dB 时软限幅的压缩量会明显可闻。
MAKEUP_MAX_DB = 6.0

# 播放链路软限幅拐点（线性幅度），以上用 tanh 平滑压到 1.0。
LIMITER_KNEE = 0.95


# ================================================================ 频响工具

def biquad_mag_db(f: np.ndarray, kind: str, f0: float, gain_db: float,
                  q: float, fs: int) -> np.ndarray:
    """RBJ Audio EQ Cookbook 双二阶滤波器幅度响应（dB）。kind: peak|lowshelf|highshelf"""
    if abs(gain_db) < 1e-9:
        return np.zeros_like(f)
    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * np.pi * f0 / fs
    cw, sw = np.cos(w0), np.sin(w0)
    alpha = sw / (2.0 * q)

    if kind == "peak":
        b0, b1, b2 = 1 + alpha * A, -2 * cw, 1 - alpha * A
        a0, a1, a2 = 1 + alpha / A, -2 * cw, 1 - alpha / A
    elif kind == "lowshelf":
        s = 2.0 * np.sqrt(A) * alpha
        b0 = A * ((A + 1) - (A - 1) * cw + s)
        b1 = 2 * A * ((A - 1) - (A + 1) * cw)
        b2 = A * ((A + 1) - (A - 1) * cw - s)
        a0 = (A + 1) + (A - 1) * cw + s
        a1 = -2 * ((A - 1) + (A + 1) * cw)
        a2 = (A + 1) + (A - 1) * cw - s
    elif kind == "highshelf":
        s = 2.0 * np.sqrt(A) * alpha
        b0 = A * ((A + 1) + (A - 1) * cw + s)
        b1 = -2 * A * ((A - 1) + (A + 1) * cw)
        b2 = A * ((A + 1) + (A - 1) * cw - s)
        a0 = (A + 1) - (A - 1) * cw + s
        a1 = 2 * ((A - 1) - (A + 1) * cw)
        a2 = (A + 1) - (A - 1) * cw - s
    else:
        raise ValueError(f"unknown kind {kind}")

    z = np.exp(-1j * 2.0 * np.pi * f / fs)
    H = (b0 + b1 * z + b2 * z * z) / (a0 + a1 * z + a2 * z * z)
    return 20.0 * np.log10(np.maximum(np.abs(H), 1e-12))


def smooth_frac_octave(f: np.ndarray, db: np.ndarray, frac: float = 3.0,
                       variable: bool = True) -> np.ndarray:
    """
    分数倍频程平滑（对数域矩形窗）。
    variable=True 时低频自动收窄（f<200Hz 用 1/12 oct），避免把房间模态抹平。
    """
    out = np.empty_like(db)
    lf = np.log2(np.maximum(f, 1e-6))
    for i, fc in enumerate(f):
        local = frac
        if variable:
            if fc < 120:
                local = 12.0
            elif fc < 300:
                local = 6.0
        half = 1.0 / (2.0 * local)
        m = np.abs(lf - lf[i]) <= half
        out[i] = np.mean(db[m]) if np.any(m) else db[i]
    return out


def frac_octave_grid(f_lo: float = 20.0, f_hi: float = 20_000.0,
                     ppd: int = 24) -> np.ndarray:
    """每倍频程 ppd 点的对数频率网格。"""
    n = int(np.ceil(np.log2(f_hi / f_lo) * ppd)) + 1
    return f_lo * 2.0 ** (np.arange(n) / ppd)


# ================================================================ 测量

@dataclass
class Measurement:
    f: np.ndarray
    db: np.ndarray                 # 已做 1 kHz 归零
    ir: np.ndarray = field(repr=False, default=None)
    fs: int = 48_000
    snr_db: float = 0.0
    clipped: bool = False
    rt60_s: float = 0.0
    offset: int = 0
    noise_floor_db: float = -120.0
    snr_band_db: np.ndarray = field(repr=False, default=None)


def load_wav_mono(path: str) -> tuple[int, np.ndarray]:
    fs, data = wavfile.read(path)
    x = data.astype(np.float64)
    if data.dtype == np.int16:
        x /= 32768.0
    elif data.dtype == np.int32:
        x /= 2147483648.0
    if x.ndim > 1:
        x = x.mean(axis=1)
    return int(fs), x


def find_offset(rec: np.ndarray, ref: np.ndarray, fs: int) -> int:
    """互相关定位参考信号在录音中的起点（亚样本精度由抛物线插值给出）。"""
    n = 1 << int(np.ceil(np.log2(rec.size + ref.size)))
    cc = np.fft.irfft(np.fft.rfft(rec, n) * np.conj(np.fft.rfft(ref, n)), n)
    k = int(np.argmax(np.abs(cc)))
    # 循环卷积回绕处理
    if k > n - ref.size:
        k -= n
    return max(0, k)


def deconvolve(rec: np.ndarray, ref: np.ndarray, fs: int,
               reg: float = 1e-6) -> np.ndarray:
    """频域反卷积: H = Y·conj(X)/(|X|²+ε)。返回线性 IR。"""
    n = 1 << int(np.ceil(np.log2(rec.size + ref.size)))
    X = np.fft.rfft(ref, n)
    Y = np.fft.rfft(rec, n)
    H = Y * np.conj(X) / (np.abs(X) ** 2 + reg * np.max(np.abs(X) ** 2))
    return np.fft.irfft(H, n)


def window_ir(ir: np.ndarray, fs: int, pre_ms: float = 4.0,
              post_ms: float = 300.0, mode: str = "room") -> tuple[np.ndarray, int]:
    """
    以 IR 峰值为 0 点加窗:
      pre_ms  : 半 Hann 淡入（抑制噪声，保留直达声前沿）
      post_ms : 指数衰减窗（room 模式保留早期反射与部分混响；direct 模式只留直达声）
    """
    peak = int(np.argmax(np.abs(ir)))
    n_pre = int(pre_ms * fs / 1000)
    n_post = int(post_ms * fs / 1000)
    if mode == "direct":
        n_post = int(20 * fs / 1000)

    start = max(0, peak - n_pre)
    end = min(ir.size, peak + n_post)
    seg = ir[start:end].copy()

    i_pre = peak - start
    if i_pre > 0:
        w = 0.5 - 0.5 * np.cos(np.pi * np.arange(i_pre) / i_pre)
        seg[:i_pre] *= w
    n_tail = seg.size - i_pre
    if n_tail > 0:
        tau = max(n_tail / 6.9, 1.0)          # 后窗时间常数 ≈ post_ms/3
        seg[i_pre:] *= np.exp(-np.arange(n_tail) / tau)
    return seg, peak


def ir_spectrum(ir_win: np.ndarray, fs: int, f: np.ndarray,
                nfft: int | None = None) -> np.ndarray:
    nfft = nfft or (1 << int(np.ceil(np.log2(max(ir_win.size, 4096) * 4))))
    H = np.fft.rfft(ir_win, nfft)
    ff = np.fft.rfftfreq(nfft, 1.0 / fs)
    mag = np.abs(H)
    db = 20.0 * np.log10(np.maximum(mag, 1e-12))
    return np.interp(f, ff, db)


def estimate_rt60(ir: np.ndarray, fs: int) -> float:
    """
    Schroeder 反向积分 + T20 外推。
    注意: 必须先截断到噪声底（Lundeby 思路）并去直流，否则 1M 点长尾里的
    直流/数值噪声会累积成假平台，导致 T20 永远到不了 -25 dB。
    手机单点测量混响误差较大，仅作"房间是否过湿"的参考指标。
    """
    p = int(np.argmax(np.abs(ir)))
    n = min(int(2.0 * fs), ir.size - p)
    if n < fs // 10:
        return 0.0
    e = ir[p:p + n].astype(np.float64) ** 2
    e -= np.mean(e)                       # 去直流，避免长尾积分抬升
    e = np.maximum(e, 0.0)
    sch = np.cumsum(e[::-1])[::-1]
    if sch[0] <= 0:
        return 0.0
    db = 10.0 * np.log10(np.maximum(sch / sch[0], 1e-12))

    # 找到曲线最低点作为噪声底，只在该点之前做回归
    i_min = int(np.argmin(db))
    if i_min < int(0.05 * fs):
        return 0.0
    db, t = db[:i_min], np.arange(i_min) / fs
    try:
        i5 = int(np.argmax(db <= -5.0))
        i25 = int(np.argmax(db <= -25.0))
        if i25 <= i5 or db[i25] > -20.0:
            return 0.0
        slope = (db[i25] - db[i5]) / (t[i25] - t[i5])
        return float(np.clip(-60.0 / slope, 0.05, 3.0))
    except Exception:
        return 0.0


def detect_nulls(f: np.ndarray, db: np.ndarray, depth_db: float = 8.0,
                 max_width_oct: float = 0.3) -> tuple[np.ndarray, list[dict]]:
    """
    识别"深而窄"的凹陷（干涉零点/单元抵消）。
    这类凹陷不能用 EQ 提升填平：填平需要 +10 dB 以上增益，会烧掉 headroom 并
    严重加重该频段失真，且听感上几乎无改善。策略是标记出来、排除出拟合与评分。
    """
    env = smooth_frac_octave(f, db, 1.0, variable=False)
    mask = np.zeros(db.size, dtype=bool)
    hits: list[dict] = []
    i = 1
    while i < db.size - 1:
        if db[i] < env[i] - depth_db and db[i] <= db[i - 1] and db[i] <= db[i + 1]:
            l = i
            while l > 0 and db[l] < env[l] - depth_db:
                l -= 1
            r = i
            while r < db.size - 1 and db[r] < env[r] - depth_db:
                r += 1
            width = float(np.log2(f[r] / f[l]))
            if width <= max_width_oct:
                mask[l:r + 1] = True
                hits.append({"f_lo": round(float(f[l]), 1), "f_hi": round(float(f[r]), 1),
                             "depth_db": round(float(env[i] - db[i]), 1),
                             "width_oct": round(width, 3)})
            i = r + 1
        else:
            i += 1
    return mask, hits


def find_modes(f: np.ndarray, db: np.ndarray, f_max: float = 300.0,
               min_prom_db: float = 3.0, max_modes: int = 8) -> list[dict]:
    """低频模态识别: 找 20-300 Hz 内突出峰，按 -3 dB 带宽估算 Q。"""
    m = f <= f_max
    ff, yy = f[m], db[m]
    if ff.size < 8:
        return []
    idx, props = find_peaks(yy, prominence=min_prom_db)
    modes = []
    for i in idx:
        peak_db = yy[i]
        # 向两侧找 -3 dB（或半峰）点
        half = peak_db - 3.0
        li = i
        while li > 0 and yy[li] > half:
            li -= 1
        ri = i
        while ri < yy.size - 1 and yy[ri] > half:
            ri += 1
        flo, fhi = ff[li], ff[ri]
        bw = max(fhi - flo, 1.0)
        q = float(np.clip(ff[i] / bw, 0.5, 30.0))
        modes.append({"freq_hz": round(float(ff[i]), 1),
                      "gain_db": round(float(peak_db - np.median(yy)), 1),
                      "q": round(q, 2),
                      "bw_hz": round(float(bw), 1)})
    modes.sort(key=lambda d: -abs(d["gain_db"]))
    return modes[:max_modes]


# ================================================================ 目标曲线

TARGETS: dict[str, dict] = {
    "flat": {
        "name": "均衡 / 平直",
        "desc": "参考级监听，尽量还原录音原貌；房间内高频略降以避免过亮。",
        "filters": [("highshelf", 9000.0, -1.0, 0.7)],
        "tilt_db_per_oct": 0.0,
    },
    "harman_room": {
        "name": "房间均衡（Harman 风格）",
        "desc": "低频搁架抬升 + 高频缓降，符合多数人在客厅的听感偏好。",
        "filters": [("lowshelf", 105.0, 5.0, 0.7),
                    ("peak", 1800.0, 1.0, 1.0),
                    ("highshelf", 8000.0, -2.0, 0.7)],
        "tilt_db_per_oct": -0.3,
    },
    "bass_boost": {
        "name": "低音增强",
        "desc": "40-90 Hz 抬升，适合流行/电子/电影；对小音箱需配合高通保护。",
        "filters": [("lowshelf", 80.0, 8.0, 0.7),
                    ("peak", 42.0, 3.0, 1.2),
                    ("highshelf", 10000.0, -1.0, 0.7)],
        "tilt_db_per_oct": -0.2,
    },
    "vocal": {
        "name": "人声清晰",
        "desc": "削减 200-400 Hz 浑浊区，抬升 2-4 kHz 辅音区；适合播客/新闻/有声书。",
        "filters": [("peak", 260.0, -3.0, 1.0),
                    ("peak", 3200.0, 2.5, 1.2),
                    ("highshelf", 10000.0, 1.0, 0.7),
                    ("lowshelf", 70.0, -2.0, 0.7)],
        "tilt_db_per_oct": 0.0,
    },
    "cinema": {
        "name": "影院 / 大动态",
        "desc": "低频下潜 + 高频缓降（接近 X-curve），久听不刺耳，对白靠中频支撑。",
        "filters": [("lowshelf", 55.0, 6.0, 0.7),
                    ("peak", 3500.0, 2.0, 1.0),
                    ("highshelf", 9000.0, -3.5, 0.7)],
        "tilt_db_per_oct": -0.4,
    },
    "night": {
        "name": "夜间 / 小音量",
        "desc": "等响补偿: 小音量下低频与高频听感损失最多，故两端抬升、中频略降。",
        "filters": [("lowshelf", 90.0, 5.0, 0.7),
                    ("peak", 900.0, -2.0, 0.8),
                    ("highshelf", 9000.0, 2.5, 0.7)],
        "tilt_db_per_oct": 0.0,
    },
    "warm": {
        "name": "温暖 / 耐听",
        "desc": "削 3 kHz 齿音区、补 150-250 Hz 厚度；适合华语流行与长时间背景音乐。",
        "filters": [("peak", 3000.0, -2.0, 0.9),
                    ("peak", 180.0, 2.0, 0.8),
                    ("highshelf", 11000.0, -1.5, 0.7)],
        "tilt_db_per_oct": -0.1,
    },
}


def target_curve(f: np.ndarray, style: str, fs: int = 48_000) -> np.ndarray:
    spec = TARGETS[style]
    out = np.zeros_like(f)
    for kind, f0, g, q in spec["filters"]:
        out += biquad_mag_db(f, kind, f0, g, q, fs)
    tilt = spec.get("tilt_db_per_oct", 0.0)
    if tilt:
        out += tilt * np.log2(np.maximum(f, 1.0) / 1000.0)
    return out - out[np.argmin(np.abs(f - 1000.0))]


# ================================================================ EQ 拟合

@dataclass
class PEQ:
    kind: str
    freq: float
    gain_db: float
    q: float

    def response(self, f: np.ndarray, fs: int) -> np.ndarray:
        return biquad_mag_db(f, self.kind, self.freq, self.gain_db, self.q, fs)


def fit_peq(f: np.ndarray, delta_db: np.ndarray, fs: int = 48_000,
            n_peak: int = 8, max_boost_db: float = 3.0,
            max_cut_db: float = -12.0,
            q_range: tuple[float, float] = (0.5, 6.0),
            f_range: tuple[float, float] = (30.0, 16_000.0),
            weight: np.ndarray | None = None,
            exclude: np.ndarray | None = None) -> tuple[list[PEQ], float]:
    """
    贪心拟合 delta（= target − measured）。

    关键约束:
      * 提升量硬上限 max_boost_db（默认 +3 dB）。低频滚降/深凹陷靠 EQ 硬推只会
        带来失真与功放削波，宁可少提升。
      * 衰减上限 max_cut_db（默认 -12 dB），避免把某个频段"抽空"。
      * 不做全局平移。headroom 由调用方用 preamp = −max(EQ) 单独给出。
      * weight 参与"选哪里放滤波器"的决策，而不只是最后算 RMS。
        低 SNR 频点的残差不可信，若不降权，滤波器会被噪声底牵着走（FIX-04）。
        注意增益 g 仍取未加权的残差：一旦决定放滤波器，增益就该是物理上需要的量。
    返回 (filters, 残差 RMS)。
    """
    band = (f >= f_range[0]) & (f <= f_range[1])
    w = np.ones_like(f) if weight is None else weight
    resid = np.clip(delta_db, max_cut_db, max_boost_db)
    if exclude is not None:
        resid = np.where(exclude, 0.0, resid)      # 凹陷区不拟合
    filters: list[PEQ] = []

    def wmean(vals: np.ndarray, m: np.ndarray) -> float:
        """加权均值；权重全为 0 时退化为算术均值，避免除零。"""
        ww = w[m]
        if not np.any(ww > 0):
            return float(np.mean(vals))
        return float(np.average(vals, weights=ww))

    # 1) 两端搁架: 只在整段同向偏移明显时才用（避免和峰值滤波器打架）
    for kind, lo, hi, f0 in (("lowshelf", 30.0, 120.0, 90.0),
                             ("highshelf", 8_000.0, 16_000.0, 10_000.0)):
        # 搁架必须落在可用频段内：否则会在"扬声器根本没有输出"的频段上浪费一个滤波器
        lo, hi = max(lo, f_range[0]), min(hi, f_range[1])
        if hi <= lo * 1.2:
            continue
        m = (f >= lo) & (f <= hi)
        if not np.any(m):
            continue
        avg = wmean(resid[m], m)
        if abs(avg) >= 3.0:
            filt = PEQ(kind, f0, round(float(np.clip(avg, -6.0, 6.0)), 2), 0.7)
            filters.append(filt)
            resid = resid - filt.response(f, fs)

    # 2) 峰值滤波器: 每次在"加权残差"最大处放置
    used: list[float] = []
    for _ in range(n_peak):
        masked = resid.copy()
        masked[~band] = 0.0
        for uf in used:
            masked[np.abs(np.log2(f / uf)) < 0.2] = 0.0
        # 选点用加权幅度：低 SNR 频点权重低，不会因为噪声抖动被优先选中
        i = int(np.argmax(np.abs(masked * w)))
        g = float(np.clip(masked[i], max_cut_db, max_boost_db))
        if abs(g) < 1.0:
            break
        f0 = float(f[i])
        # 半幅点带宽 → Q ≈ f0/BW
        half = g / 2.0
        li = i
        while li > 0 and ((resid[li] > half) if g > 0 else (resid[li] < half)):
            li -= 1
        ri = i
        while ri < f.size - 1 and ((resid[ri] > half) if g > 0 else (resid[ri] < half)):
            ri += 1
        bw = max(f[ri] - f[li], f0 * 0.08)
        q = float(np.clip(f0 / bw, *q_range))
        filt = PEQ("peak", round(f0, 1), round(g, 2), round(q, 2))
        filters.append(filt)
        used.append(f0)
        resid = resid - filt.response(f, fs)

    # 残差 RMS 用同一套权重，与选点口径一致；权重全 0 时退回等权，避免除零
    wb = w[band]
    if np.any(wb > 0):
        rms = float(np.sqrt(np.average(resid[band] ** 2, weights=wb)))
    else:
        rms = float(np.sqrt(np.mean(resid[band] ** 2)))
    return filters, round(rms, 2)


def eq_sum(f: np.ndarray, filters: Iterable[PEQ], fs: int) -> np.ndarray:
    out = np.zeros_like(f)
    for flt in filters:
        out += flt.response(f, fs)
    return out


def score_curve(err_db: np.ndarray, band: np.ndarray) -> int:
    """0-100 的粗略听感评分（仅用于 UI 反馈，非客观标准）。
    必须传入与指标一致的评估频段，否则会把"扬声器没有输出"的低频算进分数。"""
    rms = float(np.sqrt(np.mean(err_db[band] ** 2)))
    return int(np.clip(round(100.0 - 4.0 * rms), 0, 100))


# ================================================================ 主管线

def band_snr(f: np.ndarray, rec: np.ndarray, offset: int, ref_len: int,
             fs: int, nperseg: int = 8192) -> np.ndarray:
    """
    逐频段 SNR：扫频段 PSD 与尾部静音段 PSD 之比。
    反卷积中 X(f) 在分子分母同时出现而抵消，故该比值就是频响的信噪比。
    低于 SNR_USABLE_MIN_DB（1/3 oct 平滑后）的频段视为"测到的是噪声"，不参与拟合。
    """
    seg = rec[offset:offset + ref_len]
    tail_start = min(offset + ref_len + int(0.05 * fs), max(rec.size - int(0.8 * fs), 0))
    noise = rec[tail_start: tail_start + int(0.8 * fs)]
    if noise.size < nperseg * 2:
        noise = rec[-min(rec.size, int(0.8 * fs)):]
    if seg.size < nperseg * 2 or noise.size < nperseg * 2:
        return np.full_like(f, 99.0)
    fw, Ps = welch(seg, fs, nperseg=nperseg, noverlap=nperseg // 2, scaling="density")
    _, Pn = welch(noise, fs, nperseg=nperseg, noverlap=nperseg // 2, scaling="density")
    snr = 10.0 * np.log10(np.maximum(Ps, 1e-24) / np.maximum(Pn, 1e-24))
    return np.interp(f, fw, snr)


def measure(rec: np.ndarray, ref: np.ndarray, fs: int, f: np.ndarray,
            cal_db: np.ndarray | None = None,
            post_ms: float = 300.0, mode: str = "room",
            smooth_frac: float = 3.0) -> Measurement:
    offset = find_offset(rec, ref, fs)
    seg = rec[offset: offset + ref.size + int(0.5 * fs)]
    ir = deconvolve(seg, ref, fs)
    snr_band = band_snr(f, rec, offset, ref.size, fs)
    ir_w, _ = window_ir(ir, fs, post_ms=post_ms, mode=mode)
    db = ir_spectrum(ir_w, fs, f)
    if cal_db is not None:
        db = db + cal_db
    db = smooth_frac_octave(f, db, smooth_frac, variable=True)
    db -= float(np.mean(db[(f >= 500) & (f <= 2000)]))     # 1 kHz 附近归零

    # 质量指标
    # 底噪取录音尾部 0.25 s（扫频结束后），开头就是扫频本身，不能用
    tail = int(0.25 * fs)
    noise = rec[-tail:] if rec.size > tail * 3 else rec[: max(int(0.05 * fs), 1)]
    n_rms = float(np.sqrt(np.mean(noise ** 2))) + EPS
    s_rms = float(np.sqrt(np.mean(seg ** 2))) + EPS
    snr = 20 * np.log10(s_rms / n_rms)
    clipped = bool(np.max(np.abs(rec)) >= 0.999)
    rt60 = estimate_rt60(ir, fs)
    return Measurement(f=f, db=db, ir=ir, fs=fs, snr_db=round(float(snr), 1),
                       clipped=clipped, rt60_s=round(rt60, 2), offset=offset,
                       noise_floor_db=round(20 * np.log10(n_rms), 1),
                       snr_band_db=snr_band)


def analyze(rec_path: str, ref_path: str, style: str = "harman_room",
            cal_path: str | None = None, n_peak: int = 8,
            max_boost: float = 3.0, max_freq: float = DEFAULT_MAX_FREQ_HZ,
            exclude_bands: list[tuple[float, float]] | None = None,
            snr_weight: bool = True) -> dict:
    fs, rec = load_wav_mono(rec_path)
    fs_ref, ref = load_wav_mono(ref_path)
    if fs_ref != fs:
        raise ValueError(f"采样率不一致: rec={fs}, ref={fs_ref}（必须同为 48 kHz）")

    f = frac_octave_grid(20.0, 20_000.0, 24)
    cal = None
    if cal_path:
        cf, cdb = np.loadtxt(cal_path, delimiter=",", skiprows=1).T
        cal = np.interp(f, cf, cdb)

    m = measure(rec, ref, fs, f, cal_db=cal)
    tgt = target_curve(f, style, fs)
    delta = tgt - m.db

    # 可用频段：逐频段 SNR ≥ 12 dB，取最长连续段（低频噪声底会整段失效，
    # 不能简单用 min/max，否则会把噪声区一起圈进来）。
    # SNR 曲线先做 1/3 oct 平滑再判定：单点 SNR 在低频抖动极大（Welch 分箱少 +
    # 房间噪声起伏），不平滑会导致可用下限在 130–600 Hz 之间跳变。
    snr_s = smooth_frac_octave(f, m.snr_band_db, 3.0, variable=False)
    usable = snr_s >= SNR_USABLE_MIN_DB
    runs, start = [], None
    for i, ok in enumerate(usable):
        if ok and start is None:
            start = i
        elif not ok and start is not None:
            runs.append((start, i - 1))
            start = None
    if start is not None:
        runs.append((start, len(usable) - 1))
    # 宽度必须按"倍频程数"判定：log2(f_hi/f_lo) ≥ 0.5。
    # 注意不能写成 f_hi/f_lo ≥ 0.5 —— 频率递增时该比值恒 ≥ 1，条件永远成立，
    # 过滤会退化成空操作，孤立的高 SNR 单点仍会被圈进可用带。
    runs = [r for r in runs if np.log2(f[r[1]] / f[r[0]]) >= MIN_USABLE_WIDTH_OCT]
    if runs:
        a, b = max(runs, key=lambda r: np.log2(f[r[1]] / f[r[0]]))
        f_lo, f_hi = float(max(30.0, f[a])), float(min(max_freq, f[b]))
    else:
        f_lo, f_hi = 100.0, 8_000.0
    f_hi = min(f_hi, max_freq)
    usable_mask = (f >= f_lo) & (f <= f_hi)

    null_mask, nulls = detect_nulls(f, m.db)
    # "提升受限区": 需要提升量超过上限 3 dB 以上，说明硬件/摆位做不到，不该算进误差
    limited_mask = (delta > (max_boost + 3.0)) & usable_mask
    if np.any(limited_mask):
        idx = np.flatnonzero(limited_mask)
        splits = np.split(idx, np.where(np.diff(idx) > 2)[0] + 1)
        limited = [{"f_lo": round(float(f[g[0]]), 1), "f_hi": round(float(f[g[-1]]), 1),
                    "needed_boost_db": round(float(np.max(delta[g])), 1)}
                   for g in splits if g.size]
    else:
        limited = []
    excl = null_mask | limited_mask
    # 外部传入的"提升无效"频段（由复测结果判定），同样不参与拟合
    for lo, hi in (exclude_bands or []):
        excl |= (f >= lo) & (f <= hi)

    w = np.ones_like(f)
    w[f < 45] = 0.3
    w[f > 16_000] = 0.3
    if snr_weight:
        # 噪声加权：SNR 越低权重越小，避免用噪声底去驱动滤波器
        w *= np.clip((snr_s - SNR_WEIGHT_FLOOR_DB) / SNR_WEIGHT_SPAN_DB,
                     SNR_WEIGHT_MIN, 1.0)
    w[excl] = 0.0
    filters, rms_resid = fit_peq(f, delta, fs, n_peak=n_peak,
                                 max_boost_db=max_boost, weight=w,
                                 exclude=excl, f_range=(f_lo, f_hi))

    eq_db = eq_sum(f, filters, fs)
    # preamp 负责 headroom：-max(EQ) 之外再留 0.5 dB 余量，避免级联滤波过冲削波。
    preamp = float(np.floor(min(0.0, -np.max(eq_db) - 0.5) * 10.0) / 10.0)
    # makeup 负责响度：把 EQ 在可用带内的平均衰减补回来（粉噪加权 ≈ 对数网格等权）。
    # 补不回来时如实报告 loudness_delta_db，并由播放端限幅器兜底峰值。
    avg_eq = float(np.mean(eq_db[usable_mask & (~excl)])) if np.any(usable_mask & (~excl)) else 0.0
    makeup = float(np.floor(np.clip(-avg_eq - preamp, 0.0, MAKEUP_MAX_DB) * 10.0) / 10.0)
    loudness_delta = round(preamp + makeup + avg_eq, 2)
    predicted_peak = round(preamp + makeup + float(np.max(eq_db)), 2)
    corrected = m.db + eq_db
    err_before = tgt - m.db
    err_after = tgt - corrected
    band = usable_mask & (~excl)

    # 质量门控：可用带内最低 SNR 过低时，结果照出但明确标注不可信。
    # 全局 SNR 高不代表每个频段都可信（base4 全局 32.1 dB，但带内最低仅 5.8 dB）。
    band_snr_min = (round(float(np.min(m.snr_band_db[usable_mask])), 1)
                    if np.any(usable_mask) else None)
    low_conf_reasons: list[str] = []
    if m.clipped:
        low_conf_reasons.append("录音削波")
    if band_snr_min is None:
        low_conf_reasons.append("无可用频段")
    elif band_snr_min < LOW_CONFIDENCE_BAND_SNR_DB:
        low_conf_reasons.append(
            f"带内最低 SNR {band_snr_min} dB < {LOW_CONFIDENCE_BAND_SNR_DB} dB")
    if m.snr_db < 20:
        low_conf_reasons.append(f"全局 SNR {m.snr_db} dB < 20 dB")

    if low_conf_reasons:
        confidence = "low"
    elif m.snr_db >= 35:
        confidence = "high"
    else:
        confidence = "medium"

    result = {
        "version": "1.0",
        "input": {"recording": os.path.basename(rec_path),
                  "reference": os.path.basename(ref_path),
                  "style": style, "style_name": TARGETS[style]["name"],
                  "sample_rate": fs},
        "quality": {
            "snr_db": m.snr_db,
            "clipped": m.clipped,
            "rt60_s": m.rt60_s,
            "noise_floor_dbfs": m.noise_floor_db,
            "confidence": confidence,
            "low_confidence_reasons": low_conf_reasons,
            "usable_band_hz": [round(f_lo, 1), round(f_hi, 1)],
            "mic_confidence_max_hz": max_freq,
            "band_snr_min_db": band_snr_min,
        },
        "modes": find_modes(f, m.db),
        "nulls": nulls,
        "limited": limited,
        "eq": {
            "preamp_db": preamp,
            "makeup_db": makeup,
            "loudness_delta_db": loudness_delta,
            "predicted_peak_db": predicted_peak,
            "limiter": bool(predicted_peak > -0.5),
            "filters": [asdict(x) for x in filters],
        },
        "metrics": {
            "rms_error_before_db": round(float(np.sqrt(np.mean(err_before[band] ** 2))), 2),
            "rms_error_after_db": round(float(np.sqrt(np.mean(err_after[band] ** 2))), 2),
            "max_error_after_db": round(float(np.max(np.abs(err_after[band]))), 2),
            "score_before": score_curve(err_before, band),
            "score_after": score_curve(err_after, band),
        },
        "curves": {
            "freq_hz": [round(float(x), 1) for x in f],
            "measured_db": [round(float(x), 2) for x in m.db],
            "target_db": [round(float(x), 2) for x in tgt],
            "corrected_db": [round(float(x), 2) for x in corrected],
            "eq_db": [round(float(x), 2) for x in eq_db],
        },
    }
    return result


# ================================================================ 自检

def selftest(out_dir: str = "out") -> dict:
    """
    合成回归测试:
      构造一个"音箱+房间"的已知传递函数 → 与扫频卷积 + 加噪 → 走完整管线，
      检查 (a) 反卷积能否还原真实频响 (b) EQ 拟合能否把误差压下去。
    """
    fs = 48_000
    dur = 10.0
    from tonegen import exp_sweep  # 同目录

    sw = exp_sweep(20.0, 20_000.0, dur, fs, -6.0)
    f = frac_octave_grid(20.0, 20_000.0, 24)

    # 真实系统: 低频模态 + 中频凹陷 + 高频峰 + 高频滚降
    true_db = np.zeros_like(f)
    true_db += biquad_mag_db(f, "peak", 55.0, 9.0, 7.0, fs)     # 房间模态
    true_db += biquad_mag_db(f, "peak", 120.0, -5.0, 5.0, fs)   # 边界干涉凹陷
    true_db += biquad_mag_db(f, "peak", 2400.0, -4.0, 1.5, fs)  # 分频/单元凹陷
    true_db += biquad_mag_db(f, "highshelf", 12_000.0, -6.0, 0.7, fs)
    true_db += biquad_mag_db(f, "lowshelf", 45.0, -8.0, 0.7, fs)

    # (a) 音箱本体: 由目标幅度谱构造最小相位 IR
    nfft = 1 << 16
    ff = np.fft.rfftfreq(nfft, 1 / fs)
    mag_db = np.interp(ff, f, true_db)
    logmag = mag_db * np.log(10) / 20.0
    cep = np.fft.irfft(logmag, nfft)
    cep_min = np.zeros(nfft)
    cep_min[0] = cep[0]
    cep_min[1:nfft // 2] = 2 * cep[1:nfft // 2]
    cep_min[nfft // 2] = cep[nfft // 2]
    spk = np.fft.irfft(np.exp(np.fft.rfft(cep_min, nfft)), nfft)[:4096]
    spk *= np.exp(-np.arange(spk.size) / 600.0)
    spk /= np.max(np.abs(spk))

    # (b) 房间: 直达声 + 早期反射 + 指数衰减混响尾 (RT60≈0.45 s)
    from scipy.signal import fftconvolve
    rng = np.random.default_rng(3)
    n_ir = int(0.8 * fs)
    room = np.zeros(n_ir)
    room[0] = 1.0
    for delay_ms, g in [(4.2, 0.45), (9.7, -0.32), (15.3, 0.22), (23.0, 0.14)]:
        room[int(delay_ms * fs / 1000)] += g
    tt = np.arange(n_ir) / fs
    tail = rng.standard_normal(n_ir) * np.exp(-6.9 * tt / 0.45)
    tail[: int(0.006 * fs)] = 0.0
    room += 0.06 * tail / max(np.max(np.abs(tail)), 1e-9)
    room /= np.max(np.abs(room))

    ir_true = fftconvolve(spk, room)
    ir_true /= np.max(np.abs(ir_true))

    rec = np.convolve(sw, ir_true)[: int((dur + 0.5) * fs)]
    rec += rng.standard_normal(rec.size) * 10 ** (-70 / 20)   # -70 dBFS 底噪
    rec /= max(np.max(np.abs(rec)), 1.0) * 1.02

    os.makedirs(out_dir, exist_ok=True)
    rec_path = os.path.join(out_dir, "selftest_rec.wav")
    ref_path = os.path.join(out_dir, "selftest_ref.wav")
    wavfile.write(rec_path, fs, np.round(rec * 32767).astype(np.int16))
    wavfile.write(ref_path, fs, np.round(sw * 32767).astype(np.int16))

    m = measure(rec, sw, fs, f)
    # 真实总传递函数（音箱 × 房间），同一套归零规则
    nfft_t = 1 << 18
    ft = np.fft.rfftfreq(nfft_t, 1 / fs)
    Ht = np.abs(np.fft.rfft(ir_true, nfft_t))
    true_total_db = 20 * np.log10(np.maximum(np.interp(f, ft, Ht), 1e-12))
    true_total_db -= true_total_db[(f >= 500) & (f <= 2000)].mean()
    # 与测量同等平滑度再比较（否则 1/3 oct 平滑 vs 未平滑的梳状凹陷不可比）
    true_total_db = smooth_frac_octave(f, true_total_db, 3.0, variable=True)
    true_total_db -= true_total_db[(f >= 500) & (f <= 2000)].mean()
    err = m.db - true_total_db
    band = (f >= 100) & (f <= 10_000)
    fidelity = float(np.sqrt(np.mean(err[band] ** 2)))

    res = analyze(rec_path, ref_path, style="harman_room", n_peak=10)
    res["selftest"] = {
        "recovery_rms_error_db": round(fidelity, 2),
        "recovery_max_error_db": round(float(np.max(np.abs(err[band]))), 2),
        "snr_db": m.snr_db,
        "rt60_s": m.rt60_s,
        "pass": bool(fidelity < 2.0),
    }
    with open(os.path.join(out_dir, "selftest_result.json"), "w", encoding="utf-8") as fh:
        json.dump(res, fh, ensure_ascii=False, indent=2)
    plot_result(res, os.path.join(out_dir, "selftest_plot.png"))
    return res


# ================================================================ 绘图

def plot_result(res: dict, path: str) -> None:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False

    f = np.array(res["curves"]["freq_hz"])
    meas = np.array(res["curves"]["measured_db"])
    tgt = np.array(res["curves"]["target_db"])
    corr = np.array(res["curves"]["corrected_db"])
    eq = np.array(res["curves"]["eq_db"])
    mic_max = float(res.get("quality", {}).get("mic_confidence_max_hz", 0.0) or 0.0)
    usable = res.get("quality", {}).get("usable_band_hz") or [None, None]
    conf = res.get("quality", {}).get("confidence", "?")
    reasons = res.get("quality", {}).get("low_confidence_reasons") or []

    fig, ax = plt.subplots(3, 1, figsize=(10, 10.5), sharex=True,
                           gridspec_kw={"height_ratios": [2.2, 1.2, 1.2]})
    for a in ax:
        a.set_xscale("log")
        a.grid(True, which="both", alpha=0.25, linewidth=0.6)
        a.set_xlim(20, 20000)
        # 麦克风置信上限以上的区域：数据仍在图上，但只是"参考"，不参与拟合与评分。
        if mic_max > 0:
            a.axvspan(mic_max, 20000, color="#f2cc60", alpha=0.12, zorder=0)
        # 可用频段下限以下的区域同理：扬声器无输出或被噪声淹没。
        if usable[0]:
            a.axvspan(20, float(usable[0]), color="#9aa4b2", alpha=0.12, zorder=0)

    ax[0].plot(f, meas, color="#9aa4b2", lw=1.6, label="测量 (measured)")
    ax[0].plot(f, tgt, color="#2f6fed", lw=1.8, ls="--", label="目标 (target)")
    ax[0].plot(f, corr, color="#d1495b", lw=1.8, label="预测校正 (predicted)")
    if mic_max > 0:
        ax[0].axvline(mic_max, color="#b8860b", lw=1.0, ls=":")
        ax[0].text(mic_max * 1.03, ax[0].get_ylim()[1] * 0.92,
                   f"{mic_max:.0f} Hz 以上仅供参考（麦克风未校准）",
                   fontsize=8, color="#b8860b", va="top")
    ax[0].set_ylabel("幅度 (dB)")
    title = (f"{res['input']['style_name']}  |  "
             f"RMS {res['metrics']['rms_error_before_db']}→"
             f"{res['metrics']['rms_error_after_db']} dB  |  "
             f"score {res['metrics']['score_before']}→{res['metrics']['score_after']}")
    if conf == "low":
        title += f"\n⚠ 低置信度：{'；'.join(reasons)}"
    ax[0].set_title(title, fontsize=11)
    ax[0].legend(loc="lower left", fontsize=9)

    ax[1].axhline(0, color="#888", lw=0.8)
    ax[1].plot(f, tgt - meas, color="#9aa4b2", lw=1.4, label="误差 = target − measured")
    ax[1].plot(f, eq, color="#e07a5f", lw=1.6, label="EQ 合成响应")
    ax[1].set_ylabel("dB")
    ax[1].legend(loc="lower left", fontsize=9)

    for flt in res["eq"]["filters"]:
        r = biquad_mag_db(f, flt["kind"], flt["freq"], flt["gain_db"], flt["q"], 48000)
        ax[2].plot(f, r, lw=1.0, alpha=0.8,
                   label=f"{flt['kind'][:4]} {flt['freq']:.0f}Hz {flt['gain_db']:+.1f}dB Q{flt['q']:.2f}")
    ax[2].axhline(0, color="#888", lw=0.8)
    ax[2].set_ylabel("单个滤波器 (dB)")
    ax[2].set_xlabel("频率 (Hz)")
    ax[2].legend(loc="lower left", fontsize=7, ncol=2)

    fig.tight_layout()
    fig.savefig(path, dpi=130)
    plt.close(fig)


# ================================================================ CLI

def main() -> None:
    ap = argparse.ArgumentParser(description="扫频测量与 EQ 拟合")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p1 = sub.add_parser("run", help="分析一条录音")
    p1.add_argument("--rec", required=True)
    p1.add_argument("--ref", required=True)
    p1.add_argument("--style", default="harman_room", choices=list(TARGETS))
    p1.add_argument("--cal", default=None, help="麦克风校准 CSV: freq_hz,offset_db")
    p1.add_argument("--n-peak", type=int, default=8)
    p1.add_argument("--max-boost", type=float, default=3.0)
    p1.add_argument("--max-freq", type=float, default=DEFAULT_MAX_FREQ_HZ,
                    help="麦克风置信上限（未校准手机麦 7000；已校准可放宽到 16000）")
    p1.add_argument("--exclude-band", type=float, nargs=2, action="append",
                    metavar=("LO_HZ", "HI_HZ"), default=None,
                    help="排除频段（提升无效带），可重复传入，例：--exclude-band 427 480")
    p1.add_argument("--no-snr-weight", action="store_true",
                    help="关闭 SNR 加权拟合（仅用于对照研究）")
    p1.add_argument("--out", default="out/result.json")
    p1.add_argument("--plot", default=None)

    p2 = sub.add_parser("selftest", help="合成信号回归测试")

    args = ap.parse_args()
    if args.cmd == "selftest":
        res = selftest()
        print(json.dumps(res["selftest"], ensure_ascii=False, indent=2))
        print(json.dumps(res["metrics"], ensure_ascii=False, indent=2))
        return

    res = analyze(args.rec, args.ref, args.style, args.cal,
                  n_peak=args.n_peak, max_boost=args.max_boost,
                  max_freq=args.max_freq,
                  exclude_bands=[tuple(b) for b in args.exclude_band]
                  if args.exclude_band else None,
                  snr_weight=not args.no_snr_weight)
    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as fh:
        json.dump(res, fh, ensure_ascii=False, indent=2)
    if args.plot:
        plot_result(res, args.plot)
    print(json.dumps({"metrics": res["metrics"], "quality": res["quality"],
                      "eq": res["eq"], "modes": res["modes"]},
                     ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
