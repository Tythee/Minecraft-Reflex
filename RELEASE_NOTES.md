## 中文更新说明 (v2.1.1)

### 核心改进与架构收口
- **独立硬件异步计算队列与纯物理截止点解耦调度**：
  - 支持 Vulkan 独立硬件 Async Compute 队列（`VK_QUEUE_COMPUTE_BIT`，附带 `VK_KHR_global_priority` / `VK_NV_compute_occupancy_priority` 抢占优先级），将异步重投影与主世界图形队列真正硬件并发隔离；若显卡不支持则自动回退独立图形队列。
  - 解耦主线程切片调度重构为**纯物理截止点模型**（移除人为的半刷新周期硬钳制），同步修复解耦切片路径下的长时间误睡回归与 CPU 重载下的 `等待被截断` 误报；重构重负载帧率/尾部估计（32 帧 GPU 尾部窗口 + 128 样本 P99.2 睡眠过冲追踪 + 3.0ms 自旋上限），消除重度光影下每 100ms 周期性 25–34ms 突发卡顿并显著压低视角延迟。
- **异步 6DoF 无锁现算与无死区自适应 Tick 轨迹缓冲（`TickTrajectoryBuffer`）**：
  - 异步重投影线程直接基于当前 Tick 线性运动段与无锁实时位姿现算 6DoF 相机位移，并在 `tick()` 即将与下一次重投影起跑相撞时于 `pollEvents()` 后即时预发布视角位姿、辅以统一位姿拍让渡规则，降低世界渲染与 `tick()` 竞争引入的视角滞后。
  - 引入**无死区自适应 Tick 轨迹缓冲**（含 1ms 基础安全垫、32 拍次大值单次毛刺滤波、急速追赶批保护与跌破 20 TPS 速率自适应），在 CPU 轻载、高抖动与亚 20 TPS 场景下均保证异步 6DoF 随时具备连续插值段，彻底消除 20Hz 边界停顿/瞬移与加载/截图单次毛刺造成的长尾移动延迟飙升。
- **横纵独立超视场渲染（Overscan X / Y）与手部投影同步**：
  - 将超视场渲染拆分为独立的**水平超视场（0–40%）**与**垂直超视场（0–40%）**（自动平滑迁移旧版单一 `frameWarpOverscanPercent` 配置），支持按需仅增宽水平视野以大幅节省显存与像素填充开销。
  - 新增 `ProjectionWarpMixin` 在非等比横纵超视场与光影/后处理链激活时同步手部透视宽高比，保持手部 1:1 像素比例与零水平微偏，并在显存不足时自动安全降级并给出 F3 提示。
- **统一对齐观测与节拍内核（`AlignmentMonitor` / `DeadlinePacer`）**：
  - 将 GPU 队列连续对齐、世界→VBlank/重投影截止点、重投影→VBlank、位姿→重投影、只读 20Hz Tick 唤醒以及纯连续时间 Tick 轨迹缓冲（`align[tick->tbuf]` 含精确 `dry` / `lag`）统一收口至 `AlignmentMonitor` 与 `DeadlinePacer`，修复原厂 NVIDIA Reflex 下 `align[gpu-queue]` 双重计入问题。
- **四维延迟统一归约与出厂时间戳（`LatencyBreakdownTracker`）**：
  - 将 F3 中的 **`视角 / 移动 / 世界 / 等VSync`** 四个延迟量统一收口为「逐帧出厂时间戳（Component Provenance）+ 单一归约器」模型，并在**同步、原生与异步重投影全部模式下常驻显示**（自适应 MC 26.4 窄列防遮挡）。
  - 严格对齐物理含义：常规帧与 3DoF 模式下移动延迟精确继承世界冻结时钟（`DeltaTracker.Timer#lastMs`），同步与异步 6DoF 下按真实插值/位姿采样独立推进；移除 `2s` 时钟差、`50ms` 世界滞后与 `60Hz` 刷新周期兜底猜测；原厂 NVIDIA Reflex / AMD Anti-Lag 报告接入同域 `worldLagNs` 换算。
- **跨厂商 Vulkan `VK_KHR_present_wait` 后台上屏观测器（`PresentWaitObserver`）**：
  - 26.2+ Vulkan 设备在固定刷新率 FIFO V-Sync 及异步无丢帧路径下，由独立后台线程实测 `scanoutNs - gpuDoneNs` 真实上屏等待（涵盖单周期 VBlank 余量与 1~2 帧真实交换链排队），优先级高于 `VBlankPacer` 预测值；采用交换链鸽笼深度判据、随刷新率动态调整的 `2 / refreshHz` 阻塞切片与事件驱动 `hwVsyncEpoch` 纪元淘汰。
- **最小括号 CPU/GPU 时钟校准（`GpuClockCalibrator`）与统一睡眠过冲估计器（`SleepOvershootTracker`）**：
  - Vulkan 单域 `VK_TIME_DOMAIN_DEVICE_EXT` 与 OpenGL `GL_TIMESTAMP` 统一采用连续多次最小括号宽度择优采样、防抢占刷新门控与物理因果律校验，消除 OpenGL 快路径每帧临时查询对象分配。
  - 抽出统一的跨平台 `SleepOvershootTracker`，收口主调度器与异步接收器的自旋门槛推导，完整覆盖 Windows 15.6ms 粗定时器并免疫外部提前唤醒。

---

## English Changelog (v2.1.1)

### Core Improvements & Architectural Consolidation
- **Dedicated Hardware Async Compute Queue & Pure Physical Deadline Slicing**:
  - Runs async Frame Warp on a dedicated Vulkan hardware Async Compute queue (`VK_QUEUE_COMPUTE_BIT` with `VK_KHR_global_priority` / `VK_NV_compute_occupancy_priority` when supported) for true hardware concurrency alongside heavy world/shader rendering, falling back cleanly to a dedicated graphics queue where unavailable.
  - Refactors decoupled main-loop slicing to a **pure physical deadline model** (removing arbitrary half-refresh clamps), fixes a decoupled long-sleep regression and false `wait capped` warnings under CPU load, and upgrades tail pacing (32-frame GPU tail window, 128-sample P99.2 sleep overshoot tracking, 3.0ms spin ceiling) to eliminate periodic 25–34ms stalls under heavy shaders and reduce view latency.
- **Lock-Free Async 6DoF Evaluation & Deadzone-Free Adaptive Tick Trajectory Buffer (`TickTrajectoryBuffer`)**:
  - Evaluates 6DoF camera displacement lock-free on the async receiver thread directly from completed tick motion segments and live pose samples, paired with collision-gated post-`pollEvents()` pose pre-publish and unified pose-beat render yielding.
  - Introduces a **deadzone-free adaptive tick trajectory buffer** (1ms base safety cushion, 32-tick second-max isolated spike filter, rapid catch-up batch protection, and automatic sub-20 TPS pacing) so async 6DoF always has a continuous interpolation segment without 20Hz boundary stalls/teleports or lingering move-latency spikes after single load/screenshot stalls.
- **Independent Horizontal / Vertical Overscan (X / Y) & Hand Projection Sync**:
  - Splits Overscan into separate **Horizontal (0–40%)** and **Vertical (0–40%)** percentages (auto-migrating legacy `frameWarpOverscanPercent`), allowing horizontal-only overscan to save VRAM and pixel fill-rate.
  - Adds `ProjectionWarpMixin` to synchronize hand perspective aspect ratio under asymmetric overscan with shaders/post-processing active, eliminating subtle hand horizontal offset, plus graceful OOM auto-fallback with F3 feedback.
- **Unified Alignment Telemetry & Discrete Pacing Core (`AlignmentMonitor` / `DeadlinePacer`)**:
  - Consolidates GPU queue tracking, world/warp/pose deadline alignment, a read-only 20Hz tick wakeup probe, and pure continuous-time tick buffer telemetry (`align[tick->tbuf]` with exact `dry` and `lag`) under `AlignmentMonitor` and `DeadlinePacer`, fixing double-counted `align[gpu-queue]` samples under native NVIDIA Reflex.
- **Unified Four-Dimension Latency Provenance & Reducer (`LatencyBreakdownTracker`)**:
  - Consolidates the four F3 latency metrics — **View / Move / World / VSync Wait** — into a single per-frame component provenance and reducer model, always visible across sync, native, and async Frame Warp modes (with MC 26.4 narrow-column adaptation).
  - Enforces strict physical semantics across standard/3DoF/6DoF and native NVIDIA Reflex / AMD Anti-Lag modes, removing arbitrary `2s` age clamps, `50ms` world-lag caps, and `60Hz` VBlank fallback guesses.
- **Cross-Vendor Vulkan `VK_KHR_present_wait` Scanout Observer (`PresentWaitObserver`)**:
  - Measures true `scanoutNs - gpuDoneNs` wait on a dedicated background thread for 26.2+ Vulkan devices, using swapchain image-count pigeonhole stale detection, refresh-rate-driven `2 / refreshHz` slices, and event-driven `hwVsyncEpoch` invalidation.
- **Min-Bracket CPU/GPU Clock Calibration (`GpuClockCalibrator`) & Unified `SleepOvershootTracker`**:
  - Replaces single-shot CPU/GPU offset reads with multi-probe minimum-bracket selection, preemption-resistant gating, and physical causality checks across Vulkan and OpenGL, while unifying spin-threshold estimation across `ReflexScheduler` and `AdaptivePacer`.
