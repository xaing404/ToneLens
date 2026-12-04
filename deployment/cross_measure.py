#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
cross_measure.py — 交叉麦克风验证：手机播扫频，笔记本麦克风同步录音。

用途：区分"扬声器真实响应"与"手机麦克风自身染色"。两支麦克风的共同特征
可归因于扬声器/房间，差异部分即麦克风误差上界。

用法:
  python deployment/cross_measure.py --tag xmic1 --volume 9
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time

import numpy as np
import sounddevice as sd
from scipy.io import wavfile
from scipy.signal import resample_poly

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TAKES = os.path.join(ROOT, "deployment", "takes")
TONE_DIR = os.path.join(ROOT, "android", "app", "assets", "tones")
sys.path.insert(0, os.path.join(ROOT, "tools"))


def record(seconds: float, fs: int, channels: int, device: int | None = None):
    frames = []
    lock = threading.Lock()

    def cb(indata, n, t, status):
        with lock:
            frames.append(indata.copy())

    with sd.InputStream(samplerate=fs, channels=channels, dtype="float32",
                        device=device, callback=cb, blocksize=0):
        time.sleep(seconds)

    with lock:
        if not frames:
            raise RuntimeError("no audio captured")
        data = np.concatenate(frames, axis=0)
    return data


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", default="xmic")
    ap.add_argument("--volume", type=int, default=9)
    ap.add_argument("--seconds", type=float, default=22.0)
    ap.add_argument("--device", type=int, default=3, help="笔记本麦克风设备索引")
    args = ap.parse_args()

    os.makedirs(TAKES, exist_ok=True)
    dev = sd.query_devices(args.device)
    ch = min(2, dev["max_input_channels"])
    fs_try = 48000
    try:
        sd.check_input_settings(device=args.device, channels=ch, samplerate=48000)
    except Exception:
        fs_try = int(dev["default_samplerate"])
    print(f"laptop mic: [{args.device}] {dev['name']} ch={ch} @ {fs_try} Hz")

    result = {}

    def worker():
        try:
            result["audio"] = record(args.seconds, fs_try, ch, args.device)
        except Exception as e:  # noqa: BLE001
            result["error"] = repr(e)

    th = threading.Thread(target=worker)
    th.start()
    time.sleep(0.8)

    subprocess.run(["adb", "shell", "am", "force-stop", "com.wb.audiotune"],
                   capture_output=True)
    subprocess.run(["adb", "shell", "am", "start", "-n",
                    "com.wb.audiotune/.MainActivity",
                    "--es", "mode", "measure", "--es", "signal", "sweep_full",
                    "--es", "tag", args.tag, "--ei", "volume", str(args.volume)],
                   capture_output=True)
    th.join()

    if "audio" not in result:
        raise RuntimeError("laptop recording failed: " + result.get("error", "unknown"))
    audio = result["audio"]
    if fs_try != 48000:
        audio = resample_poly(audio, 48000, fs_try, axis=0)
    mono = audio.mean(axis=1)
    path = os.path.join(TAKES, f"{args.tag}_laptop.wav")
    wavfile.write(path, 48000, mono.astype(np.float32))
    print(f"saved {path}  dur={mono.size/48000:.1f}s peak={np.max(np.abs(mono)):.3f}")

    from analyze import analyze, plot_result  # noqa: E402

    res = analyze(path, os.path.join(TONE_DIR, "sweep_full.wav"), style="harman_room")
    with open(os.path.join(TAKES, f"{args.tag}_laptop_result.json"), "w",
              encoding="utf-8") as fh:
        json.dump(res, fh, ensure_ascii=False, indent=2)
    plot_result(res, os.path.join(TAKES, f"{args.tag}_laptop_result.png"))
    print(json.dumps({"metrics": res["metrics"], "quality": res["quality"]},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
