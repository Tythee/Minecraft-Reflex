## 中文更新说明 (v2.1.1)

### 核心改进与架构收口
- **四维延迟统一归约与出厂时间戳（`LatencyBreakdownTracker`）**：
  - 将 F3 中的 **`视角 / 移动 / 世界 / 等VSync`** 四个延迟量统一收口为「逐帧出厂时间戳（Component Provenance）+ 单一归约器」模型，并改为在**同步、原生与异步重投影全部模式下常驻显示**（自适应 MC 26.4 窄列防遮挡）。
  - 严格对齐物理含义：常规帧与 3DoF 模式下移动延迟精确继承世界冻结时钟（`DeltaTracker.Timer#lastMs`），同步与异步 6DoF 下按真实插值/位姿采样独立推进；移除 `2s` 时钟差、`50ms` 世界滞后与 `60Hz` 刷新周期兜底猜测，重度卡顿与低刷显示器均按真实周期换算。
  - 原厂 NVIDIA Reflex / AMD Anti-Lag 报告接入同域 `worldLagNs` 换算，保证原厂模式四维延迟读数与物理输入起点严格闭合。
- **跨厂商 Vulkan `VK_KHR_present_wait` 后台上屏观测器（`PresentWaitObserver`）**：
  - 26.2+ Vulkan 设备在固定刷新率 FIFO V-Sync 及异步无丢帧路径下，由独立后台线程实测 `scanoutNs - gpuDoneNs` 真实上屏等待（涵盖单周期 VBlank 余量与 1~2 帧真实交换链排队），优先级高于 `VBlankPacer` 预测值。
  - 采用基于真实交换链图像数的鸽笼深度判据（`latestSubmittedPresentId - pid >= imageCount + 2`）、随刷新率动态调整的 `2 / refreshHz` 阻塞切片（无硬编码毫秒钳制）、以及事件驱动的 `hwVsyncEpoch` 纪元淘汰机制，兼顾 1 FPS 长卡顿与低刷新率显示器零误报。
- **最小括号 CPU/GPU 时钟校准（`GpuClockCalibrator`）与统一睡眠过冲估计器（`SleepOvershootTracker`）**：
  - Vulkan 单域 `VK_TIME_DOMAIN_DEVICE_EXT` 与 OpenGL `GL_TIMESTAMP` 统一采用连续多次最小括号宽度择优采样与防抢占刷新门控，将单次 OS 抢占引入的偏移误差压至微秒级；改用物理因果律校验取代固定 `2s` 窗口，并消除 OpenGL 快路径每帧分配/销毁临时查询对象的冗余开销。
  - 抽出统一的跨平台 `SleepOvershootTracker`（快升慢降非对称 EMA、外部提前 `unpark()` 免疫、完整覆盖 15.6ms 粗定时器），收口主调度器 `ReflexScheduler` 与异步接收器 `AdaptivePacer` 的自旋门槛推导，去除主调度器固定 `1ms` 底噪与异步侧 `3ms` 硬顶。

---

## English Changelog (v2.1.1)

### Core Improvements & Architectural Consolidation
- **Unified Four-Dimension Latency Provenance & Reducer (`LatencyBreakdownTracker`)**:
  - Consolidates the four F3 latency metrics — **View / Move / World / VSync Wait** — into a single per-frame component provenance and reducer model, now always visible across sync, native, and async Frame Warp modes (with MC 26.4 narrow-column width adaptation).
  - Enforces strict physical semantics: standard and 3DoF frames inherit the frozen world simulation clock (`DeltaTracker.Timer#lastMs`), while sync and async 6DoF advance movement independently along clamped/live pose progression. Removes arbitrary `2s` age clamps, `50ms` world-lag caps, and `60Hz` VBlank fallback guesses.
  - Integrates same-domain `worldLagNs` adjustment for native NVIDIA Reflex / AMD Anti-Lag timing reports.
- **Cross-Vendor Vulkan `VK_KHR_present_wait` Scanout Observer (`PresentWaitObserver`)**:
  - Measures true `scanoutNs - gpuDoneNs` wait (covering both VBlank phase slack and 1–2 frames of FIFO swapchain queuing) on a dedicated background thread for 26.2+ Vulkan devices, taking precedence over `VBlankPacer` projections.
  - Uses swapchain image-count pigeonhole stale detection (`latestSubmittedPresentId - pid >= imageCount + 2`), refresh-rate-driven `2 / refreshHz` blocking slices without hardcoded millisecond clamps, and event-driven `hwVsyncEpoch` invalidation for reliable behavior down to 1 FPS or low-refresh displays.
- **Min-Bracket CPU/GPU Clock Calibration (`GpuClockCalibrator`) & Unified `SleepOvershootTracker`**:
  - Replaces single-shot CPU/GPU offset reads with multi-probe minimum-bracket selection, preemption-resistant refresh gating, and physical causality sanity checks across Vulkan (`VK_TIME_DOMAIN_DEVICE_EXT`) and OpenGL (`GL_TIMESTAMP`), removing per-call GL query allocation on the OpenGL fast path.
  - Unifies `ReflexScheduler` and async `AdaptivePacer` onto `SleepOvershootTracker` with fast-rise/slow-decay asymmetric EMA, early-`unpark` immunity, and 16ms coarse-timer coverage (removing the fixed 1ms floor in `ReflexScheduler` and 3ms cap in `AdaptivePacer`).
