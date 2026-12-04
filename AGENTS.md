# AGENTS.md

本文件面向在本仓库工作的开发者与 AI 代理。**先读这里，再改代码。**

---

## 1. 项目目标

**ToneLens（声镜）**：用手机麦克风 + 一段扫频测试音，测出扬声器在真实空间中的频率响应，推导可用的 PEQ 参数，并在设备上闭环验证。

**做**：单点/近场的相对频响测量、房间模态与凹陷诊断、目标曲线匹配、7 套风格预设、EQ 参数导出、端侧播放链路施加 EQ。

**不做**：绝对声压级标定（需参考麦）、多声道/家庭影院、实时自适应校正、修复时域问题（混响、群延时、深度凹陷）。

**当前阶段**：真机验收已完成（有条件通过，20 PASS / 4 FAIL），核心缺口是响度补偿与"提升有效性检测"。详见 `deployment/验收报告.md`。

---

## 2. 技术栈

| 层 | 选型 | 版本/位置 |
|---|---|---|
| 分析/工具 | Python + numpy + scipy + matplotlib | 3.13 / 2.5.5 / 1.18.1 / 3.11.2 |
| 交叉测量 | sounddevice（PortAudio） | 可选依赖，仅 `cross_measure.py` 用 |
| Android App | Java 8（无 Kotlin、无 Gradle） | minSdk 24 / targetSdk 33 |
| 构建 | aapt2 + javac + d8 + zipalign + apksigner | `D:\android-sdk\build-tools\34.0.0` |
| SDK | platform android-33 | `D:\android-sdk\platforms\android-33` |
| JDK | OpenJDK 17 | `C:\Program Files\Java\jdk-17` |
| 设备控制 | adb | 36.0.0 |
| 测试设备 | OPPO PHJ110 / Android 13 / API 33 / MT6833 | 内置扬声器 + 内置麦克风 |

> 不引入 Gradle 是刻意选择：构建链只有 6 步，可完整脚本化，避免 AGP 版本与网络依赖。新增依赖前先证明脚本方案做不到。

---

## 3. 目录结构

```
.
├── report/
│   └── 音响调音方案报告.md      # 原理调研 + 可行性 + Android 方案（3 万字，改动前必读）
├── tools/
│   ├── tonegen.py               # 测试音生成：扫频/低频扫频/多音/粉噪/1kHz 参考音
│   └── analyze.py               # 分析内核：对齐→反卷积→加窗→平滑→目标曲线→PEQ 拟合
├── android/
│   ├── build.sh                 # 单次构建（需在 ASCII 路径下执行）
│   ├── build_apk.sh             # 包装器：复制到 /d/audiotune_build 构建后回拷
│   ├── package_apk.py           # 把 classes.dex 写入 aapt2 产出的 APK
│   ├── debug.keystore           # 固定调试签名（勿删，删了会导致覆盖安装失败）
│   └── app/
│       ├── AndroidManifest.xml
│       ├── assets/tones/        # 6 个 WAV + meta.json（由 tonegen.py 生成，git 忽略 *.wav）
│       ├── res/values/strings.xml
│       └── src/com/wb/audiotune/
│           ├── MainActivity.java    # intent 驱动的无 UI 探针（measure/play/info/dsptest）
│           ├── AudioEngine.java     # AudioTrack 播放 + AudioRecord 同步采集
│           ├── Biquad.java          # RBJ 双二阶（与 Python 模型逐点一致）
│           ├── EqChain.java         # PEQ 级联 + preamp
│           └── WavLoader.java       # PCM16 WAV 解析
├── deployment/
│   ├── acceptance.md            # 部署前制定的量化验收标准（不可事后修改）
│   ├── 验收报告.md              # 真机验收结果与未达标项分析
│   ├── run_take.py              # 单次测量：启动 App → 轮询 → 拉取 → 分析
│   ├── presets.py               # 7 套预设生成 + C1–C5 约束校验
│   ├── closed_loop.py           # 预测 vs 实测
│   ├── evaluate.py              # 统一口径评估（基线/闭环）
│   ├── cross_measure.py         # 笔记本麦克风交叉测量
│   ├── refine.py                # 提升无效带检测 + 二轮重拟合
│   ├── noise_study.py           # 噪声影响量化（单次 vs 平均、SNR 加权开关）
│   ├── summary.png / .csv       # 汇总图与数据
│   └── takes/                   # 每次测量的 JSON/PNG/WAV（WAV 与 PCM 被 git 忽略）
└── out/                         # 自检产物与临时输出（*.wav 忽略）
```

---

## 4. 核心模块职责

| 模块 | 职责 | 不要在这里做的事 |
|---|---|---|
| `tonegen.py` | 生成测试音与逆滤波器；保证峰值 ≤−3 dBFS、首尾淡入淡出、扫频相位连续 | 不要放分析逻辑 |
| `analyze.py` | 从录音反推频响、目标曲线、PEQ 参数、诊断指标、绘图 | 不要读设备状态、不要调 adb |
| `MainActivity` | 解析 intent extras，调度测量/播放/DSP 自检，写 `meta_*.json` 与 `done_*.json` | 不要做信号处理 |
| `AudioEngine` | 48 kHz 单声道 FLOAT 的播放与采集；录音源回退链 | 不要写文件格式解析 |
| `Biquad` / `EqChain` | 实时滤波；系数必须与 `biquad_mag_db` 完全一致 | 不要改公式而不改 Python 侧 |
| `run_take.py` | 设备侧一次完整测量的编排与落盘 | 不要内联分析算法 |
| `presets.py` | 由一次基线生成 7 套参数并做约束校验 | 不要放宽 C1–C5 |
| `closed_loop.py` / `evaluate.py` | 结果对比与统一口径打分 | 不要改对齐方式（见 §7） |
| `refine.py` | 复测后判定"提升是否兑现"，排除无效带重拟合 | 判定前必须先扣掉归零偏移 |
| `noise_study.py` | 噪声对可用频段/重复性/闭环误差的量化 | 只做研究，不进生产管线 |

---

## 5. 构建与运行

### 5.1 生成测试音

```bash
python tools/tonegen.py --out android/app/assets/tones
```

输出 6 个 48 kHz/16-bit WAV。`meta.json` 里的 `inverse_filter_flatness_db` 应为 **0.02**，若明显变大说明扫频/逆滤波器被改动过。

### 5.2 构建 APK

```bash
bash android/build_apk.sh          # 自动在 D:\audiotune_build 构建并回拷
```

**三条硬约束**（违反会直接构建失败）：

1. 工作路径必须是 ASCII —— aapt2 打不开含中文的目录，所以 `build_apk.sh` 会把工程复制到 `D:\audiotune_build` 再编译。
2. `javac` 的 `@argfile` 里只能写相对路径 —— `/d/...` 这类 MSYS 路径不会被原生程序转换。
3. `keytool` 不在 PATH —— 必须用 `C:\Program Files\Java\jdk-17\bin\keytool.exe`。

### 5.3 安装与授权

```bash
adb install -r android/build/audiotune.apk
adb shell am start -n com.wb.audiotune/.MainActivity --es mode info --es tag probe
```

首次安装会被 OPPO 安装器拦截（敏感权限确认 → 风险勾选 → 滑块验证）。**不要尝试用 `pm grant` 或 `appops set` 授权**，ColorOS 已收回 shell 权限；正确做法是应用内申请 + `uiautomator dump` 定位按钮后点击。首次安装可走本地文件通道绕开 PC 通道：

```bash
adb push android/build/audiotune.apk /sdcard/Download/at.apk
adb shell am start -a android.intent.action.VIEW -d file:///sdcard/Download/at.apk \
  -t application/vnd.android.package-archive
```

> **不要 `adb uninstall`**：会丢麦克风授权，需要重走整套安装与授权流程。改包名同理。

### 5.4 测量与分析

```bash
python deployment/run_take.py --tag base1 --volume 9
python deployment/run_take.py --tag eq_harman --volume 9 --eq deployment/takes/eq_harman_room.json
```

- 音量固定 **9/16**：16 会削波，6 以下低频 SNR 不足。
- `--eq` 传入 JSON 文件路径，脚本会自动压缩并加单引号——**这是必须的**，否则设备端 shell 会把 JSON 拆成多个 token，应用静默回退 identity，等于没下发。

### 5.5 无设备时验证

```bash
python tools/analyze.py selftest
```

合成"音箱+房间"→ 加噪 → 全管线。通过标准：还原误差 ≤2.0 dB（当前 **1.16**）、拟合残差 ≤2.0 dB（当前 **1.72**）。

---

## 6. 开发与测试命令

| 目的 | 命令 | 期望 |
|---|---|---|
| 分析内核回归 | `python tools/analyze.py selftest` | 1.16 dB RMS / 通过 |
| 单次测量 | `python deployment/run_take.py --tag X --volume 9` | `status: ok`，无削波 |
| 预设与约束 | `python deployment/presets.py base1` | 7/7，`gain_ok/q_ok/freq_ok` 全 True |
| 闭环精度 | `python deployment/closed_loop.py base1 eq_harman2 harman_room deployment/takes/eq_harman_room.json 1000 7000` | ≤2.0 dB |
| 统一评估 | `python deployment/evaluate.py` | 输出 `takes/evaluation.json` |
| 端侧 DSP | `mode=dsptest` + 频谱比对 | 与模型误差 **0.000 dB** |
| 交叉麦克风 | `python deployment/cross_measure.py --tag xmic1 --volume 9` | 仅记录，不作判定 |

---

## 7. 度量口径（改代码前必须遵守）

这些口径决定了数字能否互相比较，**不要各自发明**：

1. **归零**：测量曲线在 500–2000 Hz 均值归零。评估目标偏差时也用同一段对齐，**不要按 1 kHz 单点对齐**——会把曲线自身斜率重复计入，误差虚高约 2 dB。
2. **麦克风置信上限**：未校准手机麦默认 `max_freq=7000`。该机型 9–11 kHz 与参考麦相差 28 dB，超过 7 kHz 的数据不可用于拟合。
3. **可用频段**：逐频段 SNR（扫频段 PSD / 尾部静音段 PSD）经 1/3 oct 平滑后 ≥12 dB 的最长连续段。
4. **不可校正区**：`delta > max_boost + 3` 记为"提升受限"，深窄凹陷（>8 dB、<0.3 oct）记为 null，两者都从误差统计中排除。
5. **评分**：`100 − 4 × RMS`，且必须传入与指标一致的频段掩码，否则会把"扬声器没输出"的低频算进分数。
6. **preamp**：`floor(min(0, −max(EQ) − 0.5) × 10)/10`，向下取整保证数字峰值 ≤−0.5 dBFS。

---

## 8. 编码规范

### Python

- 4 空格；类型注解；中文 docstring 说明"为什么"而不只是"做什么"。
- 单位进变量名：`gain_db`、`freq_hz`、`dur_s`、`pre_ms`。频率一律 Hz，不用 kHz。
- 采样率显式传参，不读全局；默认 48 000 只出现在 CLI 层。
- 禁止裸 `except:`；数值计算前检查除零与空数组。
- 新增目标曲线只改 `TARGETS` 字典，不要在 `fit_peq` 里写 if-else。

### Java

- 包名 `com.wb.audiotune`（暂不改，见 §10）。
- 采样用 `float`，滤波器系数与状态用 `double`。
- 音频线程内不分配对象、不打日志、不抛异常。
- `Biquad` 的 RBJ 公式与 `analyze.py::biquad_mag_db` 必须逐字对应；改一侧必须同步另一侧。

### 通用

- JSON 键用 snake_case，值可用中文。
- 不在代码里硬编码设备型号；机型差异走参数或校准文件。
- 新增常量放文件顶部并注释来源（公式或实测依据）。

---

## 9. 提交约定

采用 Conventional Commits，scope 限定为：`report` / `tools` / `android` / `deployment` / `docs`。

```
feat(android): 加入响度补偿，校正前后响度差 ≤1 dB
fix(tools): 修正 1/3 oct 平滑在低频的窗口宽度
docs(report): 补充蓝牙时钟漂移的分段对齐方案
```

- 标题 ≤50 字，中文，动词开头。
- 正文写**为什么**，以及**改动前后的实测数字**（有数字的提交才有评审价值）。
- 一次提交只做一件事；格式化与逻辑修改分开。
- 不提交二进制：`*.wav`、`*.pcm`、`*.apk`、`android-sdk/`、`android/build/` 已在 `.gitignore`。
- 不 force push `main`；不改写已推送历史。
- 密钥、token、设备序列号不进仓库。

---

## 10. 供 AI 代理遵循的协作规则

### 开工前

1. 读 `report/音响调音方案报告.md` 的 §3（推导链）与 §4（可行性边界），再动 DSP 相关代码。
2. 读 `deployment/acceptance.md`。**验收阈值是部署前定的，不得为了让结果通过而修改。**
3. 明确当前任务属于哪一层：报告 / 分析内核 / App / 部署脚本。跨层改动要拆提交。

### 硬约束（违反即视为回归）

| 约束 | 原因 |
|---|---|
| 单滤波器增益 ∈[−12, +3] dB、Q ∈[0.5, 6]、≤10 段、preamp ∈[−6, 0] | 超出会失真、相位累积、抽空频段 |
| 修改 `biquad_mag_db` 必须同步 `Biquad.java`，并用 `dsptest` 验证 0.000 dB | 端侧与离线不一致会让所有闭环结论失效 |
| 修改 `analyze.py` 后必须跑 `selftest`，还原误差不得劣于 1.2 dB | 防止反卷积/加窗被无意破坏 |
| `--eq` 必须经 `run_take.py` 下发（压缩 + 单引号） | 直接 `am start --es eq {...}` 会被 shell 拆词，静默失效 |
| 不改 `applicationId`、不 `adb uninstall` | 会丢设备授权，需重走 OPPO 安装流程 |
| 二进制不进 git | 仓库 5 MB，SDK 294 MB |

### 改动后自检清单

- [ ] `python tools/analyze.py selftest` 通过且数字未劣化
- [ ] `python deployment/presets.py base1` 7/7 且约束全 True
- [ ] 涉及 App 改动：`bash android/build_apk.sh` 成功 + `aapt dump badging` 的 `application-label` 正确
- [ ] 涉及闭环：`closed_loop.py` 在 1–7 kHz ≤2 dB
- [ ] 报告/验收文档中的数字与最新实测一致（不要留旧数字）

### 判断边界

- 用户要求"让曲线更好看"时，先确认是改目标曲线还是改拟合；**不允许通过放宽约束或裁剪频段来"达标"**。
- 用户要求"支持更多设备"时，先补校准与置信度，而不是扩大拟合频段。
- 遇到物理限制（扬声器压缩、麦克风谐振），**如实标注为不可校正区**，不要用 EQ 硬推。

### 已知坑（都踩过）

1. `np.fft.rfft(x, n)` 当 `n < len(x)` 会**静默截断**，导致频谱斜率完全错误（曾出现 −41 dB/dec vs 正确 −10）。
2. Schroeder 积分不去直流、不截断噪声底，RT60 会永远返回 0。
3. 全局 `preamp = max(delta) − 3` 式的平移会把整条曲线压低 12 dB；正确做法是限制单滤波器提升量，preamp 只做 headroom。
4. 用 1 kHz 单点对齐评估目标偏差会虚高约 2 dB。
5. OPPO 的 `UNPROCESSED` 属性为 false 但仍能初始化，实际走 AGC，同条件两次测量电平可差 9 dB。

---

## 11. 术语

| 术语 | 含义 |
|---|---|
| IR | 脉冲响应 |
| PEQ | 参数均衡器（RBJ biquad） |
| preamp | 为 EQ 提升预留的全局衰减 |
| 可用频段 | 逐频段 SNR ≥12 dB 的最长连续段 |
| 提升受限区 | 需要提升量超过 +3 dB 上限、物理上做不到的频段 |
| null | 深窄凹陷，EQ 无法填平 |
| take | 一次完整的"播放+采集"测量 |
