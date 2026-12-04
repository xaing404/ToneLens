# ToneLens 声镜

> 听见之前，先看见。

用手机麦克风和一段扫频，测出扬声器在真实空间里的频率响应，推导出可用的 PEQ 参数，并在设备上闭环验证。仓库包含原理调研、可运行的参考实现、Android 测量 App 与真机验收数据。

一套可复现的「测试音 → 手机麦克风采集 → 频响分析 → PEQ 调音方案」交付物。

## 目录

```
bose/
├── report/
│   └── 音响调音方案报告.md      # 主报告：原理调研 / 可行性 / Android 方案 / 风险验证
├── tools/
│   ├── tonegen.py               # 测试音生成（扫频、低频扫频、多音、粉噪、参考音）
│   └── analyze.py               # 反卷积、加窗、平滑、目标曲线、PEQ 拟合、自检、绘图
└── out/
    ├── tones/                   # 6 个 48k/16bit WAV + meta.json
    ├── selftest_result.json     # 合成回归结果
    ├── selftest_plot.png        # 拟合效果图
    ├── result_bass.json/png     # 低音增强预设结果
```

## 快速开始

```bash
# 1. 生成测试音资产
python tools/tonegen.py --out out/tones

# 2. 合成回归自检（不需要真实设备）
python tools/analyze.py selftest

# 3. 分析一条真实录音
python tools/analyze.py run --rec out/rec.wav --ref out/tones/sweep_full.wav \
       --style harman_room --out out/result.json --plot out/result.png

# 4. 换风格（只改目标曲线，测量复用）
python tools/analyze.py run --rec out/rec.wav --ref out/tones/sweep_full.wav \
       --style bass_boost --out out/result_bass.json
```

依赖：`numpy`、`scipy`、`matplotlib`（Python 3.10+）。

## 已验证数据

| 项目 | 结果 |
|---|---|
| 逆滤波器平坦度（100 Hz–10 kHz） | 0.02 dB |
| 反卷积还原误差（合成房间，含反射与 −70 dBFS 底噪） | 1.16 dB RMS / 3.84 dB max |
| EQ 拟合（房间均衡预设） | 2.49 → 1.57 dB RMS，10 个滤波器，preamp −3.4 dB |
| EQ 拟合（低音增强预设） | 2.06 → 1.23 dB RMS，8 个滤波器 |
| 不可校正区识别 | 101–131 Hz 需 +14.5 dB，判定为硬件受限 |

## 核心结论

1. 手机麦克风方案在 **150 Hz–8 kHz** 可用（±2–3 dB 相对精度）；**<60 Hz 与 >16 kHz 不可信**。
2. 必须用**扫频 + 反卷积**，不能用粉噪 + RTA 推导 EQ（拿不到相位/IR，SNR 也低 20 dB）。
3. EQ 的能力边界是**削峰**；凹陷、SBIR、混响、群延时都修不了，必须在 UI 上明示。
4. 提升量硬限 +3 dB、Q ≤ 6、preamp = −max(EQ)，是防止"越调越差"的三条硬约束。
5. 风格预设只改目标曲线，测量与求解完全复用——保证多风格一致、可实时切换。

## 真机部署（2026-12-04）

已在 OPPO PHJ110（Android 13）上完成端到端部署与验收，详见 `deployment/验收报告.md`。

- 自建无 Gradle APK：`android/`（aapt2 + javac + d8 + apksigner）
- 实测：基线 6.44 dB → 校正后 4.04 dB（改善 37.4%），1–7 kHz 闭环误差 1.03 dB
- 端侧 DSP 与模型误差 **0.000 dB**
- 结论：**有条件通过**——链路成立，绝对精度与响度补偿未达标

## 报告结构

- §1 调音原理（链路、频响、时域、房间模态、心理声学、能力边界）
- §2 八种常见方法对比与选型
- §3 测量 → 目标曲线 → PEQ 的完整推导链
- §4 分频段可行性矩阵、四类局限、14 条常见问题、不该用 EQ 的场景
- §5 Android 方案：架构、选型、10 个模块、测试音参数、采集/分析流程、7 套预设、展示与使用步骤、JSON 契约、关键代码
- §6 风险登记、验证矩阵、验收指标、6 周里程碑
- §7 术语、频段听感表、参考文献
