#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
run_take.py — 控制端：驱动手机 App 完成一次"播放+采集"，拉回 PCM，跑分析。

用法:
  python deployment/run_take.py --tag base1 --volume 10
  python deployment/run_take.py --tag eq_harman --volume 10 --eq deployment/eq_harman.json
  python deployment/run_take.py --tag multi --signal multitone --volume 10 --no-analyze
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import subprocess
import sys
import time

import numpy as np
from scipy.io import wavfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PKG = "com.wb.audiotune"
DEV_DIR = "/sdcard/Android/data/com.wb.audiotune/files"
TAKES = os.path.join(ROOT, "deployment", "takes")
TONE_DIR = os.path.join(ROOT, "android", "app", "assets", "tones")

# 固定测量音量 9/16（FIX-06）：12 档削波，6 档以下低频 SNR 不足。
# 实测 6→9 档电平 +10.3 dB，与 ColorOS 每档约 3.4 dB 的曲线吻合，
# 未出现 AGC 应有的压缩平台 —— 因此不引入 AGC 补偿，只固定档位。
DEFAULT_VOLUME = 9

# 跨 take 噪声底差超过此值时提示"环境变化，建议重测"（FIX-06）。
NOISE_DRIFT_WARN_DB = 3.0

sys.path.insert(0, os.path.join(ROOT, "tools"))
from analyze import DEFAULT_MAX_FREQ_HZ  # noqa: E402


def adb(*args: str, timeout: int = 60) -> subprocess.CompletedProcess:
    return subprocess.run(["adb", *args], capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def measure(tag: str, signal: str, volume: int, eq_json: str | None,
            timeout: int = 90) -> dict:
    os.makedirs(TAKES, exist_ok=True)
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "rm", "-f", f"{DEV_DIR}/done_{tag}.json")

    cmd = ["shell", "am", "start", "-n", f"{PKG}/.MainActivity",
           "--es", "mode", "measure",
           "--es", "signal", signal,
           "--es", "tag", tag,
           "--ei", "volume", str(volume)]
    if eq_json:
        # adb shell 会在设备端再解析一次命令行：必须压缩 JSON 并加单引号，
        # 否则 {"a":1} 会被拆成多个 token，应用收到 "{" 后回退 identity。
        compact = json.dumps(json.loads(eq_json), separators=(",", ":"))
        cmd += ["--es", "eq", "'" + compact + "'"]
    r = adb(*cmd)
    if "Error" in (r.stdout or "") + (r.stderr or ""):
        raise RuntimeError(r.stdout + r.stderr)

    t0 = time.time()
    while time.time() - t0 < timeout:
        time.sleep(1.0)
        if adb("shell", "ls", f"{DEV_DIR}/done_{tag}.json").returncode == 0:
            break
    else:
        raise TimeoutError(f"take {tag} timeout after {timeout}s")

    done = json.loads(adb("shell", "cat", f"{DEV_DIR}/done_{tag}.json").stdout)
    if done.get("status") != "ok":
        raise RuntimeError(f"take {tag} failed: {done}")

    adb("pull", f"{DEV_DIR}/rec_{tag}.pcm", os.path.join(TAKES, f"rec_{tag}.pcm"))
    adb("pull", f"{DEV_DIR}/meta_{tag}.json", os.path.join(TAKES, f"meta_{tag}.json"))

    pcm = np.fromfile(os.path.join(TAKES, f"rec_{tag}.pcm"), dtype="<f4")
    wav_path = os.path.join(TAKES, f"{tag}.wav")
    wavfile.write(wav_path, 48000, pcm.astype(np.float32))

    meta = json.load(open(os.path.join(TAKES, f"meta_{tag}.json"), encoding="utf-8"))
    meta["elapsed_wall_s"] = round(time.time() - t0, 1)
    meta["pcm_frames"] = int(pcm.size)
    meta["peak_meas"] = float(np.max(np.abs(pcm))) if pcm.size else 0.0
    meta["clip_frac"] = float(np.mean(np.abs(pcm) >= 0.999)) if pcm.size else 0.0
    meta["wav"] = wav_path

    # FIX-08 的守卫：EQ 是否真的下发成功。
    # 这个 bug 不会报错，只会让应用静默回退 identity，所有闭环结论变成"EQ 没用"。
    # 因此必须比对"应用实际收到的 eq"与"我们发出的 eq"，不一致就立刻失败。
    if eq_json:
        sent = json.loads(eq_json)
        try:
            got = json.loads(meta.get("eq") or "{}")
        except json.JSONDecodeError:
            got = None
        if got is None or got.get("filters") != sent.get("filters") \
                or got.get("preamp_db") != sent.get("preamp_db"):
            raise RuntimeError(
                f"take {tag}: EQ 未正确下发，应用收到的 eq={meta.get('eq')!r} "
                f"与发送的 {len(sent.get('filters', []))} 段不符。"
                f"应用极可能已静默回退 identity，本次测量作废。")
        meta["eq_delivered"] = True
    else:
        meta["eq_delivered"] = None

    # FIX-01：测量链路必须线性。若端侧报告非 linear，说明 makeup 或限幅污染了测试音，
    # 测到的是"限幅后"的响应，闭环验证失去意义。
    if meta.get("eq_linear") is False:
        raise RuntimeError(
            f"take {tag}: 测量链路非线性的（eq_linear=false），"
            f"makeup/限幅会污染测试音，本次测量作废。")
    return meta


def noise_drift_report(noise_floor_db: float, tag: str,
                       baseline: str | None = None) -> dict | None:
    """
    与 takes/ 下其它 take 的噪声底比较，差值超过阈值时提示环境变化（FIX-06）。

    跨 take 的电平差异主要来自环境噪声突变（噪声底 −61 → −54 dBFS），
    不是麦克风 AGC。把噪声底差显式报出来，比事后猜原因可靠。

    baseline 给定时只与该基线比较 —— 复测必须与**自己的**基线在同一噪声条件下
    完成，否则噪声差会被直接算成模型误差（FIX-04：跨噪声条件 2.64 dB vs
    同噪声条件 1.12 dB）。未给定时退化为与噪声底最接近的 take 比较。

    噪声底优先取 meta_<tag>.json（run_take 分析后回写），取不到则退回
    <tag>_result.json 的 quality.noise_floor_dbfs —— 历史 take 只有后者。
    """
    others: dict[str, float] = {}
    for pattern, getter in (
            ("meta_*.json", lambda d: d.get("noise_floor_dbfs")),
            ("*_result.json", lambda d: (d.get("quality") or {}).get("noise_floor_dbfs"))):
        for p in sorted(glob.glob(os.path.join(TAKES, pattern))):
            name = os.path.basename(p)
            if pattern.startswith("meta_"):
                name = name[len("meta_"):-len(".json")]
            else:
                name = name[:-len("_result.json")]
            if name == tag or name in others:
                continue
            if baseline is not None and name != baseline:
                continue
            try:
                d = json.load(open(p, encoding="utf-8"))
            except (json.JSONDecodeError, OSError):
                continue
            v = getter(d)
            if v is not None:
                others[name] = float(v)
    if not others:
        return None
    nearest = min(others.items(), key=lambda kv: abs(kv[1] - noise_floor_db))
    delta = noise_floor_db - nearest[1]
    return {
        "this_take": tag,
        "this_noise_floor_dbfs": noise_floor_db,
        "nearest_take": nearest[0],
        "nearest_noise_floor_dbfs": nearest[1],
        "compared_with": baseline or "nearest",
        "delta_db": round(delta, 1),
        "warn": bool(abs(delta) > NOISE_DRIFT_WARN_DB),
        "message": ("环境变化，建议重测（与 %s 噪声底相差 %.1f dB）"
                    % (nearest[0], delta)) if abs(delta) > NOISE_DRIFT_WARN_DB else None,
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", required=True)
    ap.add_argument("--signal", default="sweep_full")
    ap.add_argument("--volume", type=int, default=DEFAULT_VOLUME,
                    help=f"测量音量档位，固定 {DEFAULT_VOLUME}/16（12 削波，6 以下 SNR 不足）")
    ap.add_argument("--eq", default=None, help="EQ JSON 文件路径")
    ap.add_argument("--style", default="harman_room")
    ap.add_argument("--max-freq", type=float, default=DEFAULT_MAX_FREQ_HZ,
                    help="未校准手机麦的置信上限")
    ap.add_argument("--baseline", default=None,
                    help="复测时指定基线 take，只与它比较噪声底（FIX-04 同噪声条件要求）")
    ap.add_argument("--no-analyze", action="store_true")
    args = ap.parse_args()

    eq_json = None
    if args.eq:
        eq_json = open(args.eq, encoding="utf-8").read()

    meta = measure(args.tag, args.signal, args.volume, eq_json)
    print(json.dumps({k: meta[k] for k in ("tag", "source", "frames", "peak_meas",
                                           "clip_frac", "volume", "elapsed_ms",
                                           "eq_delivered")},
                     ensure_ascii=False))

    if args.no_analyze:
        return

    from analyze import analyze, plot_result  # noqa: E402

    ref = os.path.join(TONE_DIR, f"{args.signal}.wav")
    res = analyze(meta["wav"], ref, style=args.style, max_freq=args.max_freq)
    out_json = os.path.join(TAKES, f"{args.tag}_result.json")
    with open(out_json, "w", encoding="utf-8") as fh:
        json.dump(res, fh, ensure_ascii=False, indent=2)
    plot_result(res, os.path.join(TAKES, f"{args.tag}_result.png"))

    # 把噪声底回写进 meta，供后续 take 做跨 take 漂移比较
    meta["noise_floor_dbfs"] = res["quality"]["noise_floor_dbfs"]
    with open(os.path.join(TAKES, f"meta_{args.tag}.json"), "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False, indent=2)

    drift = noise_drift_report(res["quality"]["noise_floor_dbfs"], args.tag,
                               baseline=args.baseline)
    if drift and drift["warn"]:
        print("⚠ " + drift["message"])

    print(json.dumps({"metrics": res["metrics"], "quality": res["quality"],
                      "filters": len(res["eq"]["filters"]),
                      "preamp": res["eq"]["preamp_db"],
                      "makeup": res["eq"]["makeup_db"],
                      "loudness_delta": res["eq"]["loudness_delta_db"],
                      "limiter": res["eq"]["limiter"],
                      "noise_drift": drift},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
