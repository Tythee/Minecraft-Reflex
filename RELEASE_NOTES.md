## 中文更新说明 (v1.2.1)

### 新增功能
- **软件帧首精准锁帧 & 消除双重锁帧（全版本 1.7.10–26.4）**：
  - 当原厂驱动（NVIDIA Reflex / AMD Anti-Lag 2）或软件帧首锁帧接管帧率限制时，自动跳过原版帧尾限帧（`FramerateLimiter#limitDisplayFPS` / `RenderSystem#limitDisplayFPS` / `Window#limitDisplayFPS` / `Display#sync`），彻底消除帧首/帧尾双重锁帧的相位打架与额外延迟。
  - 新增 **精确帧率上限**（`1~1000` FPS，1 FPS 步进，`0` = 跟随原版视频设置），同时作用于软件帧首锁帧与原厂驱动透传；同步修复 `1~3 FPS` 极低上限下的休眠截止时间、时间戳保鲜窗口及 NVIDIA 驱动等待超时。
  - 新增 **VRR 自动低延迟帧率上限**：适用于 G-SYNC / FreeSync + 垂直同步显示器，按 `Cap = 1 / (1/R + 1/3600)` 自动将上限锁在刷新率安全区内（如 60Hz→59.0、144Hz→138.5、240Hz→225.0、360Hz→327.3），避免顶满刷新率退化为高延迟固定 V-Sync。
- **固定 V-Sync 并行 CPU/GPU VBlank 上屏对齐与 `VK_KHR_present_wait` 队列上限保护**：
  - 在 Windows（MC 1.13+，LWJGL 3）下接入零堆分配 DWM/QPC 硬件 VBlank 时钟源，在固定垂直同步（FIFO V-Sync）且未达 GPU 瓶颈时保持 CPU/GPU 并行流水线，以硬件 VBlank 信号前的**单侧正向抖动 P95 安全垫**为唤醒目标（早完成记 0、仅对晚完成建立安全垫，带闭环迟到补偿、抗饱和钳制与连续稳定 5 秒缓慢回探），实测 240Hz V-Sync 下满刷新率无掉帧且 PC 延迟压至 ~1.6ms。
  - 当渲染负载超过单刷新周期（如开启重度光影）时自动平滑退让回标准 GPU 对齐模式；在 Vulkan 软件模式下配合 `VK_KHR_present_wait` 并行队列深度上限兜底（VBlank 对齐生效时 `ceil3`，Linux 或 GPU 瓶颈回退时 `ceil2`），带 4 次连续超时自动熔断与切屏恢复。
- **Vulkan Timeline Semaphore 硬件中断唤醒（MC 26.2–26.4 软件模式）**：
  - 复用引擎内部的 `submitSemaphore`（`vkWaitSemaphores`）替代原先的 1ms `LockSupport.parkNanos` 轮询，在途 GPU 帧完成瞬间即时中断唤醒并重算对齐目标，消除轮询锯齿。

### 界面与体验优化
- **配置界面精简与双标签页分组**：
  - 拆分配置页为 **常规设置（General）** 与 **显示与调试（Display & Debug）** 两个标签页。
  - 隐藏 4 项始终建议保持开启的底层自动优化开关（`syncNativeFpsLimit`、`frameStartFpsCap`、`vulkanPresentWait`、`vulkanSemaphoreWait`），保持默认开启并继续保留于 `config/reflex.json` 供高级用户调整。
- **F3 面板与诊断日志增强**：
  - 软件模式状态徽章补充当前精准锁帧上限（`@<cap>`）及 V-Sync 状态（`VSync` / `VSync-2`），并在 `present_wait` 发生超时熔断等异常时展示提示。
  - `[Reflex Internals]` 日志新增 `[fps-cap]`、`[vblank]`、`sem:irq/poll` 与 VBlank 安全垫细分观测。

---

## English Changelog (v1.2.1)

### What's New
- **Frame-Start Software FPS Cap & Double-Capping Elimination (All Versions 1.7.10–26.4)**:
  - Automatically skips vanilla's end-of-frame FPS limiter (`FramerateLimiter#limitDisplayFPS` / `RenderSystem#limitDisplayFPS` / `Window#limitDisplayFPS` / `Display#sync`) whenever native vendor limiting or software frame-start capping is active, eliminating double-capping phase jitter and extra latency.
  - Added **Exact FPS Limit** (`1–1000` FPS in 1-FPS steps; `0` = follow vanilla video settings), applied to both software frame-start pacing and native driver forwarding. Also fixed sleep deadlines, sample freshness windows, and NVIDIA `vkWaitSemaphores` timeouts for ultra-low `1–3 FPS` caps.
  - Added **VRR Auto Low-Latency FPS Cap** for G-SYNC / FreeSync + V-Sync displays using `Cap = 1 / (1/R + 1/3600)` (e.g., 60Hz→59.0, 144Hz→138.5, 240Hz→225.0, 360Hz→327.3) to keep frames safely inside the VRR range without hitting the high-latency V-Sync queue wall.
- **Parallel CPU/GPU VBlank Pacing & `VK_KHR_present_wait` Queue Ceiling**:
  - Added a zero-allocation Windows DWM/QPC hardware VBlank clock source (MC 1.13+, LWJGL 3) paired with a parallel VBlank pacer for fixed FIFO V-Sync: keeps CPU and GPU pipelined in parallel while aiming just ahead of the hardware VBlank signal with a **one-sided positive-jitter P95 safety cushion** (early finishes count as 0; only late overshoots raise the cushion, with anti-windup closed-loop late bump and gradual decay after 5s of clean frames).
  - Automatically yields back to standard GPU-completion alignment when GPU-bound (e.g., heavy shaders). In Vulkan software mode, pairs with `VK_KHR_present_wait` as a parallel queue-depth ceiling (`ceil3` while VBlank pacing is active; `ceil2` fallback on Linux or GPU-bound scenes) with a 4-timeout circuit breaker and swapchain-recreate reset.
- **Vulkan Timeline Semaphore Interrupt Wakeup (MC 26.2–26.4 Software Mode)**:
  - Uses the engine's `submitSemaphore` (`vkWaitSemaphores`) instead of 1ms `LockSupport.parkNanos` polling in Vulkan software mode, waking immediately on GPU completion to recalculate the exact alignment target with lower wakeup jitter.

### UI & Diagnostics
- **Streamlined Two-Tab Config Screen**:
  - Organized Cloth Config options into **General** and **Display & Debug** tabs.
  - Hid 4 always-optimal low-level toggles (`syncNativeFpsLimit`, `frameStartFpsCap`, `vulkanPresentWait`, `vulkanSemaphoreWait`) from the UI while keeping them enabled by default and configurable in `config/reflex.json`.
- **F3 Overlay & Diagnostic Logging**:
  - Software mode badge now shows active FPS cap (`@<cap>`) and V-Sync state (`VSync` / `VSync-2`), plus circuit-breaker notices if `present_wait` trips.
  - Added `[fps-cap]`, `[vblank]`, `sem:irq/poll`, and VBlank cushion telemetry to `[Reflex Internals]`.