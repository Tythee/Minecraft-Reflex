# Minecraft-Reflex (Reflex AntiLag)

[English](#english) | [中文说明](#中文说明)

---

## 中文说明

**Minecraft-Reflex (Reflex AntiLag)** 是一个面向 Minecraft 的低延迟帧同步优化模组：
- 在 **MC 26.2–26.4 Vulkan 后端** 上原生接入 **NVIDIA Reflex（`VK_NV_low_latency2`）** 与 **AMD Anti-Lag 2（`VK_AMD_anti_lag`）** 驱动级抗延迟；
- 在 **OpenGL、Intel 显卡、MC 26.4 DXGI Present（针对 NVIDIA）以及老版本（1.7.10 – 26.1.2）** 上自动无缝运行全显卡通用的软件帧对齐调度器，支持帧首精准锁帧、VRR 自动安全上限、固定 V-Sync 并行 VBlank 上屏对齐与 Vulkan 信号量硬件中断唤醒，在保持显卡满载的前提下消除渲染队列积压，大幅降低操作输入延迟。

### 支持范围

| 维度 | 支持详情 |
| :--- | :--- |
| **Minecraft 版本** | **Fabric**：`1.14 – 1.21.11`、`26.1 – 26.4`<br>**NeoForge**：`1.20.5 – 1.21.11`、`26.1 – 26.4`<br>**Forge**：`1.7.10`、`1.8 – 1.12.2`（需 MixinBootstrap） |
| **显卡与低延迟后端** | **NVIDIA**（26.2+ Vulkan 原生 `VK_NV_low_latency2`，其余自动软件调度）<br>**AMD**（26.2+ Vulkan 原生 `VK_AMD_anti_lag` / Anti-Lag 2，其余自动软件调度）<br>**Intel**（XeLL 暂无 Vulkan 扩展，自动使用软件调度） |
| **渲染后端** | **26.2+**：原生 Vulkan / OpenGL（含 RenderPearl、Sodium & Iris 兼容）<br>**< 26.2**：OpenGL 异步 `GL_TIMESTAMP`（含 AMD APU 回退标定与漂移补偿） |

---

### 核心原理与解决的问题

1. **消灭渲染队列积压（Render Queue Elimination）**：
   在显卡负载较高（GPU-Bound）的场景下，原版引擎会让 CPU 远超 GPU 运行，使渲染指令在驱动与显卡硬件队列中积压 1~3 帧。
   Reflex 调度器在每帧起点（`pollEvents` 输入采样前）精确休眠，让 CPU 在上一帧 GPU 即将完成时醒来，依次完成“新鲜输入采样 → 游戏逻辑模拟 → 渲染提交”，实现“即提即渲”（Just-in-Time）。
2. **输入采样时刻对齐与帧首精准锁帧**：
   帧休眠严格位于 `RenderSystem.pollEvents()` 之前，唤醒后第一时间采集键鼠输入。启用帧率上限时，由原厂驱动或软件帧首锁帧统一接管并跳过原版帧尾限帧，消除双重锁帧相位打架；同时支持 1 FPS 步进的精确上限与面向 G-SYNC / FreeSync 显示器的 VRR 自动安全上限。
3. **固定 V-Sync 并行 VBlank 对齐与队列上限保护**：
   在固定垂直同步（FIFO V-Sync）且显卡可跑满刷新率时，Windows（MC 1.13+）通过 DWM/QPC 硬件 VBlank 时钟让 CPU 与 GPU 保持并行流水线，直接以硬件上屏信号前的**单侧正向抖动 P95 安全垫**为目标点唤醒；Vulkan 软件模式下叠加 `VK_KHR_present_wait` 并行队列深度上限兜底与 Timeline Semaphore 硬件中断唤醒。
4. **原生驱动级抗延迟（26.2+ Vulkan）**：
   - **NVIDIA Reflex**：纯 LWJGL 直调 `VK_NV_low_latency2` + `VK_KHR_present_id` / `present_id2`（无需外部 DLL），完整打通 7 阶段管线 Marker、`vkLatencySleepNV`、Reflex + Boost、FPS 上限同步及驱动单时钟域遥测回读。
   - **AMD Anti-Lag 2**：直调 `VK_AMD_anti_lag`，在输入采集与呈现阶段进行帧号配对并同步 FPS 上限（兼容 26.4 实验性 DXGI Present）。
   - **熔断回退**：任意原生接口异常都会自动熔断并无缝切换至软件调度器，不影响游戏运行。

---

### 功能特性

* **原生 + 软件双轨调度**：Vulkan 26.2+ 默认自动启用原厂抗延迟，也可在配置中一键强制切换软件调度器进行对比或微调。
* **软件帧首锁帧与 VRR 自动安全上限**：
  支持 1–1000 FPS（1 FPS 步进）精确帧率上限与 VRR 自动上限（`Cap = 1 / (1/R + 1/3600)`），接管限帧时自动跳过原版帧尾限帧，彻底避免双重锁帧。
* **单一带符号对齐目标 + 并行 VBlank 上屏对齐（软件调度器）**：
  * GPU 瓶颈下将本帧 `RENDER_SUBMIT_END` 对齐到上一帧 GPU 完成时刻，每帧由新实测重新锚定、相位不累积；内置 `estGpu`（`alpha = 1/3` EWMA + 2× 抗离群钳制）、`estSim`/`estSub` 抗毛刺钳制、未开工帧提交下界保护以及纳秒级自适应自旋阈值。
  * 固定 FIFO V-Sync 且性能充足时自动启用并行 VBlank 对齐，并在 Vulkan 软件模式下结合 `VK_KHR_present_wait` 队列上限与 `submitSemaphore` 硬件中断唤醒。
* **增强型 F3 实时延迟面板（4Hz 防闪烁节流）**：
  * **软件模式**：展示 `Last / Input / Sim / Submit / Present / GPU (纯执行)` 六行甘特图、带符号 `AlignErr`，以及 `@<cap>` 锁帧与 `VSync` / `VSync-2` 状态标识。
  * **原厂 NVIDIA Reflex 模式**：额外展开软件层拿不到的 **`Drv`（驱动派发）** 与 **`OSQ`（系统队列）** 两行，并将 Windows WDDM 下驱动报出的 GPU 跨度按紧邻上一帧同域结束时刻拆分为 **GPU 硬件队列排队（`▒`）+ 纯执行（`█`）**。
  * **MC 26.4 双列卡片自适应**：实测对侧列卡片真实占宽，动态收缩轨道格数与紧凑文案，避免与右栏卡片重叠遮挡。
* **多级结构化诊断日志**：开启诊断日志后每秒输出：
  * `[Reflex Summary]` —— 平滑总览（FPS / PC Latency / CPU / Oversleep / GPU / Sleep / AlignErr / Starve / Mode）；
  * `[Reflex Timestamps]` —— 软件时间戳抽样帧的全标记时刻、空档、对齐误差与真实 PC 延迟；
  * `[Reflex NativeTimings]` —— 原厂驱动全链路遥测（含 `Driver`、`OSQueue`、`GPU(Exec)`、`GPU(Queue)`、`GPU(Total)`）；
  * `[Reflex Internals]` —— 休眠决策全过程与全部估计量（`sleep` / `vblank` / `fps-cap` / `native` / `too-short` / `CPU-bound` / `no-anchor` / `no-estimate` / `capped` / `anchor-suspect` / `disabled`，以及 Vulkan `sem:irq/poll` 与 VBlank 安全垫细分）。
* **配置状态入日志 & 热重载**：启动与改配置落盘时记录 `[Reflex Config]`，运行时每 250ms 检测 `config/reflex.json` 变更自动热重载。

---

### F3 调试面板指标说明

开启「时序流程图展示」后，F3 以**多行甘特图**展示实测管线（4Hz 刷新节流，避免百赫兹频闪）。横轴时刻相对本帧起点（`T+0`）：

```text
[Reflex Pipeline] PC: 18.2ms (Sleep: 8.1ms | Drv: 1.85ms | OSQ: 0.05ms | NV Reflex)
├─ Last    │ ░░░░░░░░░░░|░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ 上帧GPU完成: T+4.92ms | AlignErr: -1.80ms
├─ Input   │ ░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ Input: T+0.07ms | →Sim: 0.00ms
├─ Sim     │ █▒▒░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ Simulation: 0.00ms | →RenderSubmit: 0.61ms
├─ Submit  │ ░░███████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ RenderSubmit: 2.33ms | →Present: 0.15ms
├─ Present │ ░░░░░░░░░█░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ Present: 0.18ms
├─ Drv     │ ░░░░░░░░░█████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ Driver: 1.85ms (驱动派发)
├─ OSQ     │ ░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ OSQueue: 0.05ms (系统排队)
├─ GPU     │ ░░░░░░░░░░▒▒▒▒██████████████████████████████████ GPU: 13.28ms (执行) + 1.65ms (排队) | PC: 18.20ms
```

*(关闭「时序流程图展示」后退化为单行紧凑模式；软件模式下不包含 `Drv` 与 `OSQ` 行，并在 `GPU` 行显示 `GPU: xx.xxms (纯执行) | Oversleep: xx.xxms`。)*

#### 核心指标含义

| 指标 | 物理含义 |
| :--- | :--- |
| **PC** | **端到端计算延迟** = 本帧 GPU 完成时刻 − 帧起点（软件模式从唤醒返回起算，原厂模式从驱动同域 `inputSample` 起算） |
| **Sleep** | **本帧实际休眠时长**（原厂 `vkLatencySleepNV` / `vkAntiLagUpdateAMD` 或软件对齐/锁帧/VBlank 休眠） |
| **AlignErr** | **对齐误差** = `RENDER_SUBMIT_END − 上一帧 GPU 完成时刻`：`0` 完美对齐；`>0` 提交晚了（GPU 等指令）；`<0` 提交早了（指令入队） |
| **Drv** | *(原厂 NV)* 驱动线程处理并派发渲染命令的耗时 |
| **OSQ** | *(原厂 NV)* Windows WDDM 系统渲染队列等待耗时（`osRenderQueueStart → gpuRenderStart`） |
| **GPU** | 显卡渲染耗时：软件模式为 Timestamp Query 纯执行时间；原厂模式通过紧邻上一帧同域结束点拆出 **执行（`█`）** 与 **硬件队列排队（`▒`）** |
| **Oversleep** | *(软件模式)* 真正因休眠导致的 GPU 帧间空转 = `min(Sleep, 本帧 GPU 开工 − 上一帧 GPU 完成)` |

---

### 配置选项说明

游戏内通过 Mod Menu / Cloth Config（或编辑 `config/reflex.json`）进行配置，分为两个标签页：

**常规设置（General）**
1. **启用 Reflex**（默认开启）：功能总开关。
2. **低延迟后端模式 (Vulkan)**（默认 `自动`，仅 MC 26.2+）：在「自动（优先原厂抗延迟）」与「强制软件调度」间切换。
3. **NVIDIA Reflex + Boost**（默认关闭，仅 MC 26.2+）：仅原生 NVIDIA Reflex 生效时有效，保持较高 GPU 频率以降低 CPU 瓶颈场景延迟。
4. **VRR 自动低延迟帧率上限**（默认关闭）：适用于 G-SYNC / FreeSync + 垂直同步显示器，按当前刷新率自动施加略低于刷新率的上限（如 144Hz→138.5、240Hz→225），避免顶满刷新率退化为高延迟固定 V-Sync。
5. **精确帧率上限 (0=跟随原版)**（默认 `0`，范围 `0~1000`）：1 FPS 步进的精确帧率上限（设为 `0` 则沿用原版视频设置中的帧率滑块），同时作用于软件帧首锁帧与原厂驱动透传。

**显示与调试（Display & Debug）**
6. **显示实时延迟指标 (Reflex Metrics)**（默认开启）：控制是否在 F3 调试面板中显示 Reflex 卡片。
7. **时序流程图展示 (Timeline Diagram)**（默认开启）：在 F3 中展示多行甘特图，关闭则退回单行摘要。
8. **启用诊断日志 (Diagnostic Logging)**（开发环境默认开启，生产环境默认关闭）：每秒向日志输出结构化诊断信息。
9. **手动对齐偏置 (毫秒)**（默认 `0.0ms`，无硬性上下限）：偏置软件调度的对齐目标时间点（直接对应目标 `AlignErr`）：正数推迟提交，负数提前提交（提前量以不休眠为下限）。

*(提示：`syncNativeFpsLimit`、`frameStartFpsCap`、`vulkanPresentWait`、`vulkanSemaphoreWait` 四项底层自动优化默认全部开启，为保持界面简洁已从 UI 隐藏，如需调试仍可直接在 `config/reflex.json` 中修改。)*

---

## English

**Minecraft-Reflex (Reflex AntiLag)** brings both **native GPU vendor low-latency extensions** and a **vendor-neutral software frame-pacing scheduler** to Minecraft:
- **MC 26.2–26.4 Vulkan**: Native **NVIDIA Reflex (`VK_NV_low_latency2`)** and **AMD Anti-Lag 2 (`VK_AMD_anti_lag`)** directly via LWJGL Vulkan extensions (zero external DLLs), with automatic circuit-breaker fallback.
- **OpenGL, Intel GPUs, MC 26.4 DXGI Present (for NVIDIA), and MC 1.7.10 – 26.1.2**: Vendor-neutral software scheduler aligning `RENDER_SUBMIT_END` to the previous frame's GPU completion, complete with frame-start exact FPS capping, VRR auto safe cap, parallel CPU/GPU VBlank pacing under fixed V-Sync, and Vulkan Timeline Semaphore interrupt wakeup.

### Supported Matrix

- **Fabric**: `1.14 – 1.21.11`, `26.1 – 26.4`
- **NeoForge**: `1.20.5 – 1.21.11`, `26.1 – 26.4`
- **Forge**: `1.7.10`, `1.8 – 1.12.2` *(requires MixinBootstrap)*

### Key Highlights

1. **Native NVIDIA Reflex & AMD Anti-Lag 2 (26.2+ Vulkan)**:
   Full 7-stage Reflex markers, driver-side sleep, optional **Reflex + Boost**, FPS limit forwarding (skipping vanilla end-of-frame capping), and unified-clock driver telemetry on NVIDIA; input/present stage pairing and FPS limit forwarding on AMD Anti-Lag 2.
2. **Frame-Start Exact FPS Cap & VRR Auto Cap**:
   Paces framerate limits at frame start (before `pollEvents()`) and skips vanilla's end-of-frame limiter to prevent double-capping jitter. Includes a `1–1000` 1-FPS-step exact cap (`0` = follow vanilla) and optional VRR auto cap (`Cap = 1 / (1/R + 1/3600)`) for G-SYNC / FreeSync + V-Sync displays.
3. **Render Queue Elimination, Parallel VBlank Pacing & Vulkan Interrupt Wakeup (Software Scheduler)**:
   - Aligns `RENDER_SUBMIT_END` to the previous frame's GPU completion when GPU-bound — zero accumulated drift, outlier-clamped GPU/CPU estimators, and adaptive nanosecond spin-wait threshold.
   - Under fixed FIFO V-Sync on Windows (MC 1.13+), keeps CPU and GPU pipelined in parallel targeting just before hardware VBlank via DWM/QPC timing and a one-sided positive-jitter P95 safety cushion, yielding automatically when GPU-bound.
   - On Vulkan 26.2+, adds `VK_KHR_present_wait` queue-depth ceiling protection and `submitSemaphore` (`vkWaitSemaphores`) hardware-interrupt wakeup instead of 1ms polling.
4. **Upgraded F3 Pipeline Gantt (4Hz Anti-Flicker)**:
   Shows per-stage timings, signed `AlignErr`, active `@<cap>` / `VSync` badges; on native NVIDIA Reflex also exposes `Drv` (Driver), `OSQ` (OS Queue), and splits GPU hardware queue wait (`▒`) from pure GPU execution (`█`). Dynamically measures opposite-column card width on MC 26.4 to prevent overlap.
5. **Streamlined Two-Tab Config & Hot-Reload**:
   Organized into **General** and **Display & Debug** tabs in Mod Menu / Cloth Config (and hot-reloaded at 4Hz from `config/reflex.json`).