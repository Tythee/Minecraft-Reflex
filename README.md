# Minecraft-Reflex (Reflex AntiLag)

[English](#english) | [中文说明](#中文说明)

---

## 中文说明

**Minecraft-Reflex (Reflex AntiLag)** 是一个面向 Minecraft 的低延迟帧同步与异步重投影优化模组：
- 在 **MC 26.3–26.4.1 Vulkan 后端** 上提供自研 **软件 Frame Warp（3DoF / 6DoF 独立线程异步重投影 + 0–40% 超视场渲染）**，兼顾 1:1 极致降延迟（可与原厂 Reflex / Anti-Lag 2 并存）与指定帧率异步补帧，原生兼容 Iris 光影、手部/HUD 分层、F2 截图与深度感知补洞；
- 在 **MC 26.2–26.4.1 Vulkan 后端** 上原生接入 **NVIDIA Reflex（`VK_NV_low_latency2`）** 与 **AMD Anti-Lag 2（`VK_AMD_anti_lag`）** 驱动级抗延迟；
- 在 **OpenGL、Intel 显卡、MC 26.4+ DXGI Present（针对 NVIDIA）以及老版本（1.7.10 – 26.1.2）** 上自动无缝运行全显卡通用的软件帧对齐调度器，支持帧首精准锁帧、VRR 自动安全上限、固定 V-Sync 并行 VBlank 上屏对齐与 Vulkan 信号量硬件中断唤醒，在保持显卡满载的前提下消除渲染队列积压，大幅降低操作输入延迟。

### 支持范围

| 维度 | 支持详情 |
| :--- | :--- |
| **Minecraft 版本** | **Fabric**：`1.14 – 1.21.11`、`26.1 – 26.4.1`<br>**NeoForge**：`1.20.5 – 1.21.11`、`26.1 – 26.4.1`<br>**Forge**：`1.16.4 – 1.20.1`（`1.20.1` / `1.19.4` / `1.19 – 1.19.2` / `1.18 – 1.18.2` / `1.17.1` / `1.16.4 – 1.16.5`）、`1.7.10`、`1.8 – 1.12.2`（1.7.10–1.12.2 需 MixinBootstrap） |
| **显卡与低延迟后端** | **NVIDIA**（26.2+ Vulkan 原生 `VK_NV_low_latency2`，其余自动软件调度）<br>**AMD**（26.2+ Vulkan 原生 `VK_AMD_anti_lag` / Anti-Lag 2，其余自动软件调度）<br>**Intel**（XeLL 暂无 Vulkan 扩展，自动使用软件调度） |
| **软件 Frame Warp** | **MC 26.3–26.4.1 Vulkan**：3DoF / 6DoF 独立线程异步重投影 + 0–40% 超视场渲染（含 Iris 光影、独立高优先级队列、三层深度感知补洞，DXGI Surface 自动回退同步模式） |
| **渲染后端** | **26.2+**：原生 Vulkan / OpenGL（含 RenderPearl、Sodium & Iris 兼容）<br>**< 26.2**：OpenGL 异步 `GL_TIMESTAMP`（含 AMD APU 回退标定与漂移补偿） |

---

### 核心原理与解决的问题

1. **消灭渲染队列积压（Render Queue Elimination）**：
   在显卡负载较高（GPU-Bound）的场景下，原版引擎会让 CPU 远超 GPU 运行，使渲染指令在驱动与显卡硬件队列中积压 1~3 帧。
   Reflex 调度器在每帧起点（`pollEvents` 输入采样前）精确休眠，让 CPU 在上一帧 GPU 即将完成时醒来，依次完成“新鲜输入采样 → 游戏逻辑模拟 → 渲染提交”，实现“即提即渲”（Just-in-Time）。
2. **软件 Frame Warp 异步重投影与超视场渲染（MC 26.3–26.4.1 Vulkan）**：
   即使消除了排队积压，重度光影下单帧 GPU 耗时本身仍会带来几十毫秒的操作到显示延迟。
   Frame Warp 将世界渲染与屏幕呈现解耦：独立 `AsyncWarpReceiver` 线程通过 4 槽 `FrameMailbox` 与高优先级 Vulkan 队列，在每帧上屏前一刻读取主线程基于原版 `Camera` 与 `bobHurt/bobView` 实时产出的最新位姿，对已完工的世界帧执行 3DoF/6DoF 深度重投影并叠加高清 HUD 与独立手部层。
   - **对称超视场渲染（0–40%）**：按像素密度不变的方式同步扩大世界渲染缓冲与视锥，大幅减少快速甩动视角时的边缘裁切与补洞伪影，静止帧严格整数裁切零模糊，显存不足时自动降级并提示；
   - **三层补洞**：当前帧正向 Splat + 反向重投影 → 历史世界帧 3D 缓存回填 → 半分辨率深度优先 JFA+1（Jump Flooding Algorithm）间接稀疏补洞与自适应空洞时域淡入；
   - **零猜测连续性**：由引擎精确传送/切维事件驱动 `continuityEpoch`，兼顾零外推与高速移动/飞行 Mod 兼容性；
   - **统一消费者信号与垂直同步**：通过 `DisplayConsumer`（`FREE / VRR / FIXED_RATE`）与 `FrameDeadlinePolicy` 统一两级调度，开启原版 V-Sync 后自动在硬件 VBlank 前一刻扭曲上屏，世界渲染自动按同频或整数分频对齐在扭曲前完工。
3. **输入采样时刻对齐与帧首精准锁帧**：
   帧休眠严格位于 `RenderSystem.pollEvents()` 之前，唤醒后第一时间采集键鼠输入。启用帧率上限时，由原厂驱动或软件帧首锁帧统一接管并跳过原版帧尾限帧，消除双重锁帧相位打架；同时支持 1 FPS 步进的精确上限与面向 G-SYNC / FreeSync 显示器的 VRR 自动安全上限。
4. **固定 V-Sync 并行 VBlank 对齐与队列上限保护**：
   在固定垂直同步（FIFO V-Sync）且显卡可跑满刷新率时，Windows（MC 1.13+）通过显式主屏门控的 DWM/QPC 硬件 VBlank 时钟（支持 DirectFlip 模周期续推，同频/异频副屏自动安全退让）让 CPU 与 GPU 保持并行流水线，直接以硬件上屏信号前的**单侧正向抖动 P95 安全垫**为目标点唤醒；Vulkan 软件模式下叠加 `VK_KHR_present_wait` 并行队列深度上限兜底与 Timeline Semaphore 硬件中断唤醒。
5. **原生驱动级抗延迟（26.2+ Vulkan）**：
   - **NVIDIA Reflex**：纯 LWJGL 直调 `VK_NV_low_latency2` + `VK_KHR_present_id` / `present_id2`（无需外部 DLL），完整打通 7 阶段管线 Marker、`vkLatencySleepNV`、Reflex + Boost、FPS 上限同步及驱动单时钟域遥测回读。
   - **AMD Anti-Lag 2**：直调 `VK_AMD_anti_lag`，在输入采集与呈现阶段进行帧号配对并同步 FPS 上限（兼容 26.4+ 实验性 DXGI Present）。
   - **熔断回退**：任意原生接口异常都会自动熔断并无缝切换至软件调度器，不影响游戏运行。

---

### 功能特性

* **软件 Frame Warp（MC 26.3–26.4.1 Vulkan）**：支持 3DoF / 6DoF 异步重投影、0–40% 超视场渲染（含 OOM 自动降级）、1:1 仅降延迟（兼容原厂 Reflex / Anti-Lag 2）与 1~1000 FPS 指定输出帧率补帧、手部与 HUD 分层、Iris 光影深度掩码、F2 截图与深度感知补洞。
* **原生 + 软件双轨调度**：Vulkan 26.2+ 默认自动启用原厂抗延迟，也可在配置中一键强制切换软件调度器进行对比或微调。
* **软件帧首锁帧与 VRR 自动安全上限**：
  支持 1–1000 FPS（1 FPS 步进）精确帧率上限与 VRR 自动上限（`Cap = 1 / (1/R + 1/3600)`），接管限帧时自动跳过原版帧尾限帧，彻底避免双重锁帧。
* **统一消费者信号策略 + 并行 VBlank 上屏对齐（软件调度器）**：
  * 通过 `DisplayConsumer`（`FREE / VRR / FIXED_RATE` 三态物理信号）与 `FrameDeadlinePolicy` 统一管理纯 Reflex 1 与两级异步重投影对齐（含固定 V-Sync 下的同频与整数分频 VBlank 对齐替代独立锁帧）；内置物理壁钟 GPU 时间戳健全性校验（兼容 300~500ms 合法慢帧）、`estGpu` 2× 抗离群钳制与纳秒级自适应自旋阈值。
  * 固定 FIFO V-Sync 且性能充足时自动启用并行 VBlank 对齐，并在 Vulkan 软件模式下结合 `VK_KHR_present_wait` 队列上限与 `submitSemaphore` 硬件中断唤醒。
* **增强型 F3 实时延迟面板（4Hz 防闪烁节流）**：
  * **软件模式**：展示 `Last / Input / Sim / Submit / Present / GPU (纯执行)` 六行甘特图、带符号 `AlignErr`，以及 `@<cap>` 锁帧与 `VSync` / `VSync-2` 状态标识。
  * **异步 Frame Warp**：额外展示 `[Async Warp]` 实时输出帧率、呈现模式与独立队列状态行。
  * **原厂 NVIDIA Reflex 模式**：额外展开软件层拿不到的 **`Drv`（驱动派发）** 与 **`OSQ`（系统队列）** 两行，并将 Windows WDDM 下驱动报出的 GPU 跨度按紧邻上一帧同域结束时刻拆分为 **GPU 硬件队列排队（`▒`）+ 纯执行（`█`）**。
  * **MC 26.4+ 双列卡片自适应**：实测对侧列卡片真实占宽，动态收缩轨道格数与紧凑文案，避免与右栏卡片重叠遮挡。
* **多级结构化诊断日志**：开启诊断日志后每秒输出 `[Reflex Summary]`、`[Reflex Timestamps]`、`[Reflex NativeTimings]` 与 `[Reflex Internals]`（含 Frame Warp 角度/位移/缓存/队列与 VBlank 安全垫细分）。
* **配置状态入日志 & 严格热重载**：启动与改配置落盘时记录 `[Reflex Config]`，运行时每 250ms 严格解析 `config/reflex.json` 变更自动热重载。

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

*(关闭「时序流程图展示」后退化为单行紧凑模式；软件模式下不包含 `Drv` 与 `OSQ` 行，并在 `GPU` 行显示 `GPU: xx.xxms (纯执行) | Oversleep: xx.xxms`；开启 Frame Warp 时另附 `[Async Warp]` 实时帧率行。)*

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
4. **软件 Frame Warp 重投影 (26.3+ Vulkan)**（默认 `关闭`，仅 MC 26.3+）：在「关闭 / 3DoF 帧尾视角重投影 / 6DoF 旋转+位移深度重投影」间切换；垂直同步统一跟随 Minecraft 原版视频设置。
5. **Frame Warp 重投影输出帧数 (0=1:1 仅降延迟)**（默认 `0`，范围 `0~1000`，仅 MC 26.3+）：设为 `0` 为 1:1 仅降延迟（不额外补帧，兼容原厂 Reflex / Anti-Lag 2）；设为 `1~1000` 开启指定帧数异步重投影补帧（原版/精确帧率上限控制世界本体渲染帧率）。
6. **Frame Warp 超视场渲染 (Overscan)**（默认 `关闭 / 0%`，范围 `0%~40%`，仅 MC 26.3+）：以不变像素密度对称扩大世界渲染范围与视锥，减轻快速转身时的边缘黑边与补洞伪影；静止帧零模糊整数裁切，显存不足时自动降级。
7. **VRR 自动低延迟帧率上限**（默认关闭）：适用于 G-SYNC / FreeSync + 垂直同步显示器，按当前刷新率自动施加略低于刷新率的上限（如 144Hz→138.5、240Hz→225），避免顶满刷新率退化为高延迟固定 V-Sync。
8. **精确帧率上限 (0=跟随原版)**（默认 `0`，范围 `0~1000`）：1 FPS 步进的精确帧率上限（设为 `0` 则沿用原版视频设置中的帧率滑块），同时作用于软件帧首锁帧与原厂驱动透传。

**显示与调试（Display & Debug）**
9. **显示实时延迟指标 (Reflex Metrics)**（默认开启）：控制是否在 F3 调试面板中显示 Reflex 卡片。
10. **时序流程图展示 (Timeline Diagram)**（默认开启）：在 F3 中展示多行甘特图，关闭则退回单行摘要。
11. **启用诊断日志 (Diagnostic Logging)**（开发环境默认开启，生产环境默认关闭）：每秒向日志输出结构化诊断信息。
12. **手动对齐偏置 (毫秒)**（默认 `0.0ms`，无硬性上下限）：偏置软件调度的对齐目标时间点（直接对应目标 `AlignErr`）：正数推迟提交，负数提前提交（提前量以不休眠为下限）。

*(提示：`syncNativeFpsLimit`、`frameStartFpsCap`、`vulkanPresentWait`、`vulkanSemaphoreWait` 四项底层自动优化默认全部开启，为保持界面简洁已从 UI 隐藏，如需调试仍可直接在 `config/reflex.json` 中修改。)*

---

## English

**Minecraft-Reflex (Reflex AntiLag)** brings **Software Frame Warp async reprojection**, **native GPU vendor low-latency extensions**, and a **vendor-neutral software frame-pacing scheduler** to Minecraft:
- **MC 26.3–26.4.1 Vulkan Software Frame Warp**: Decoupled async 3DoF / 6DoF Vulkan Compute reprojection with 0–40% Overscan rendering, dedicated high-priority queue support, Iris shader depth compatibility, layered hand & HUD rendering, F2 screenshot support, 3-stage depth-aware hole filling, 1:1 latency-only mode (coexisting with native Reflex / Anti-Lag 2), and configurable async output FPS.
- **MC 26.2–26.4.1 Vulkan Native Low-Latency**: Native **NVIDIA Reflex (`VK_NV_low_latency2`)** and **AMD Anti-Lag 2 (`VK_AMD_anti_lag`)** directly via LWJGL Vulkan extensions (zero external DLLs), with automatic circuit-breaker fallback.
- **OpenGL, Intel GPUs, MC 26.4+ DXGI Present (for NVIDIA), and MC 1.7.10 – 26.1.2**: Vendor-neutral software scheduler aligning `RENDER_SUBMIT_END` to the previous frame's GPU completion, complete with frame-start exact FPS capping, VRR auto safe cap, primary-monitor-gated parallel VBlank pacing under fixed V-Sync, and Vulkan Timeline Semaphore interrupt wakeup.

### Supported Matrix

- **Fabric**: `1.14 – 1.21.11`, `26.1 – 26.4.1`
- **NeoForge**: `1.20.5 – 1.21.11`, `26.1 – 26.4.1`
- **Forge**: `1.16.4 – 1.20.1` (`1.20.1`, `1.19.4`, `1.19 – 1.19.2`, `1.18 – 1.18.2`, `1.17.1`, `1.16.4 – 1.16.5`), plus Legacy Forge `1.7.10`, `1.8 – 1.12.2` *(1.7.10–1.12.2 require MixinBootstrap)*

### Key Highlights

1. **Software Frame Warp Async Reprojection & Overscan (26.3–26.4.1 Vulkan)**:
   Decouples world rendering from presentation via a 4-slot `FrameMailbox` and dedicated `AsyncWarpReceiver` thread. Supports 3DoF & 6DoF reprojection, 0–40% symmetric Overscan rendering (with zero-blur center crop and OOM auto-degradation), 1:1 latency-only mode (`0`, compatible with native Reflex / Anti-Lag 2) or targeted async FPS (`1–1000`), exact vanilla `Camera`/`bobView` rigid-body folding (Iris compatible), event-driven `continuityEpoch` teleport handling, layered hand/HUD, F2 screenshots, and a 6-shader Depth-Priority JFA+1 disocclusion filler with zero-hole indirect dispatch and adaptive temporal hole fade-in. V-Sync follows Minecraft's single Video Settings toggle with Just-in-Time pre-VBlank warping.
2. **Native NVIDIA Reflex & AMD Anti-Lag 2 (26.2+ Vulkan)**:
   Full 7-stage Reflex markers, driver-side sleep, optional **Reflex + Boost**, FPS limit forwarding (skipping vanilla end-of-frame capping), and unified-clock driver telemetry on NVIDIA; input/present stage pairing and FPS limit forwarding on AMD Anti-Lag 2.
3. **Frame-Start Exact FPS Cap & VRR Auto Cap**:
   Paces framerate limits at frame start (before `pollEvents()`) and skips vanilla's end-of-frame limiter to prevent double-capping jitter. Includes a `1–1000` 1-FPS-step exact cap (`0` = follow vanilla) and optional VRR auto cap (`Cap = 1 / (1/R + 1/3600)`) for G-SYNC / FreeSync + V-Sync displays.
4. **Unified Consumer-Signal Pacing, Parallel VBlank Alignment & Vulkan Interrupt Wakeup (Software Scheduler)**:
   - Models the display as a pure physical `DisplayConsumer` (`FREE` / `VRR` / `FIXED_RATE`) feeding `FrameDeadlinePolicy` across both pure Reflex 1 (including integer-divisor VBlank pacing under fixed V-Sync) and two-stage Async Frame Warp.
   - Aligns `RENDER_SUBMIT_END` to the previous frame's GPU completion when GPU-bound — zero accumulated drift, wall-clock-bounded GPU timestamp validation (handling heavy 300–500ms shader frames), outlier-clamped estimators, and adaptive nanosecond spin-wait threshold.
   - Under fixed FIFO V-Sync on Windows (MC 1.13+), uses explicit primary-monitor detection (SDL3/GLFW) and DWM/QPC timing with DirectFlip extrapolation and a one-sided positive-jitter P95 safety cushion.
   - On Vulkan 26.2+, adds `VK_KHR_present_wait` queue-depth ceiling protection and `submitSemaphore` (`vkWaitSemaphores`) hardware-interrupt wakeup instead of 1ms polling.
5. **Upgraded F3 Pipeline Gantt & Async Warp FPS Line (4Hz Anti-Flicker)**:
   Shows per-stage timings, signed `AlignErr`, active `@<cap>` / `VSync` badges, and `[Async Warp]` live output FPS; on native NVIDIA Reflex also exposes `Drv` (Driver), `OSQ` (OS Queue), and splits GPU hardware queue wait (`▒`) from pure GPU execution (`█`). Dynamically measures opposite-column card width on MC 26.4+ to prevent overlap.
6. **Streamlined Two-Tab Config & Strict Hot-Reload**:
   Organized into **General** and **Display & Debug** tabs in Mod Menu / Cloth Config (and strictly hot-reloaded at 4Hz from `config/reflex.json`).