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

sys.path.insert(0, os.path.join(ROOT, "tools"))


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
    return meta


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", required=True)
    ap.add_argument("--signal", default="sweep_full")
    ap.add_argument("--volume", type=int, default=10)
    ap.add_argument("--eq", default=None, help="EQ JSON 文件路径")
    ap.add_argument("--style", default="harman_room")
    ap.add_argument("--max-freq", type=float, default=7000.0,
                    help="未校准手机麦的置信上限")
    ap.add_argument("--no-analyze", action="store_true")
    args = ap.parse_args()

    eq_json = None
    if args.eq:
        eq_json = open(args.eq, encoding="utf-8").read()

    meta = measure(args.tag, args.signal, args.volume, eq_json)
    print(json.dumps({k: meta[k] for k in ("tag", "source", "frames", "peak_meas",
                                           "clip_frac", "volume", "elapsed_ms")},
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
    print(json.dumps({"metrics": res["metrics"], "quality": res["quality"],
                      "filters": len(res["eq"]["filters"]),
                      "preamp": res["eq"]["preamp_db"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
