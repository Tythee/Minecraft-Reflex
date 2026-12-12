## 中文更新说明 (v1.2.0)

### 新增功能
- **支持 Minecraft 26.4**（Fabric & NeoForge）。
- **原生显卡厂商抗延迟支持（MC 26.2–26.4 Vulkan 后端）**：
  - **NVIDIA Reflex**（`VK_NV_low_latency2` + `VK_KHR_present_id` / `present_id2`）：支持帧首驱动休眠、完整 7 阶段管线 Marker、**Reflex + Boost**、帧率上限同步（`minimumIntervalUs`）以及单时钟域驱动遥测回读。
  - **AMD Anti-Lag 2**（`VK_AMD_anti_lag`）：支持输入/呈现两阶段配对及帧率上限同步（同时兼容 MC 26.4 Windows 实验性 DXGI Present）。
  - **自动回退与熔断保护**：在 OpenGL、26.4 DXGI Present（针对 NVIDIA）、Intel 显卡或驱动异常时自动无缝回退至自研软件调度器；配置界面新增「低延迟后端模式（自动 / 强制软件）」「NVIDIA Reflex + Boost」「同步游戏帧率上限到原厂驱动」三项开关。
- **F3 调试面板全面升级**：
  - **原厂遥测视图**：在启用原生 NVIDIA Reflex 时展开软件层拿不到的 `Driver`（驱动派发）与 `OSQ`（系统队列）两行，并将 Windows WDDM 下合并计入 GPU 跨度的**硬件队列排队（`▒`）**与**纯执行（`█`）**清晰拆分，与软件模式纯执行口径保持一致。
  - **适配 MC 26.4 双列卡片式 F3**：通过实测对侧卡片占宽动态收缩轨道格数与紧凑文案，避免与右栏卡片重叠遮挡。
  - **4Hz（250ms）刷新节流**：大幅降低高帧率下的 F3 甘特图与数值频闪，同时在状态变化或栏宽收窄时立即重算。

### 调度器改进与问题修复
- **修复 MC 26.2+ 软件调度器提交边界**：将 `RENDERSUBMIT_END` 精确落在队列实际提交之后、`awaitSubmitCompletion` 背压阻塞等待之前，避免背压等待污染 `estSub`。
- **修复 MC 26.3/26.4 Windows Vulkan GPU 时间戳校准**：绕开原版在 Windows 上误用 Linux 时钟域导致时钟偏移失真的问题，改用跨平台零阻塞 `VK_TIME_DOMAIN_DEVICE_EXT` 校准。
- **修复软件调度器三处核心 Bug**：
  - 修复 `parkOvershootNs` 毫秒/纳秒单位混用导致自适应自旋阈值失效的问题，并限制极端 OS 抢占过冲上限。
  - 修复 `estGpu` 冷启动前 ~10 帧低估问题（替换为稳态等价的 `alpha = 1/3` EWMA），并补齐 `estSim` / `estSub` 离群毛刺钳制。
  - 修复正向手动对齐偏置或偶发饿死后，未开工在途帧漏算 GPU 空档导致的 `D / 0` 隔帧震荡问题。
- **移除手动对齐偏置的 ±5ms 输入范围限制**，并更新配置文案明确其作用于对齐目标时间点。
- **修复与 Iris 等 Vulkan 扩展 Mod 的兼容冲突**：改为原地向 `VulkanFeatureSets` 追加可选特性集，不再截断其他 Mod 的扩展注入。

---

## English Changelog (v1.2.0)

### What's New
- **Minecraft 26.4 Support** (Fabric & NeoForge).
- **Native GPU Vendor Low-Latency Support (MC 26.2–26.4 Vulkan)**:
  - **NVIDIA Reflex** (`VK_NV_low_latency2` + `VK_KHR_present_id` / `present_id2`): native driver sleep, full 7-stage pipeline markers, **Reflex + Boost**, FPS limit sync (`minimumIntervalUs`), and unified-clock driver telemetry.
  - **AMD Anti-Lag 2** (`VK_AMD_anti_lag`): input/present stage pairing and FPS limit sync (also compatible with MC 26.4 experimental Windows DXGI Present).
  - **Automatic Fallback & Circuit Breaker**: seamlessly falls back to the software scheduler on OpenGL, Intel GPUs, 26.4 DXGI Present (for NVIDIA), or any driver error. Added config options for **Low-Latency Backend (Auto / Force Software)**, **NVIDIA Reflex + Boost**, and **Sync FPS Limit to Native Driver**.
- **Upgraded F3 Latency Overlay**:
  - **Native Telemetry Rows**: exposes driver-only `Driver` and `OSQ` (OS Render Queue) stages on NVIDIA Reflex, and splits WDDM GPU hardware queue wait (`▒`) from pure GPU execution (`█`) so GPU execution time matches software Timestamp Query semantics.
  - **MC 26.4 Dual-Column Card Layout**: measures the opposite column's actual card width to dynamically shrink track cells and labels, preventing overlap.
  - **4Hz (250ms) Display Throttling**: eliminates high-FPS flickering while still re-rendering immediately on config, status, or width changes.

### Improvements & Fixes
- **MC 26.2+ Submit Boundary**: marks `RENDERSUBMIT_END` right after actual queue submission and before `awaitSubmitCompletion` backpressure wait, preventing inflated `estSub`.
- **MC 26.3/26.4 Windows Vulkan Timestamp Calibration**: bypasses vanilla's Linux-only clock domain bug using zero-stall `VK_TIME_DOMAIN_DEVICE_EXT` calibration.
- **Software Scheduler Fixes**:
  - Fixed a ms-vs-ns unit bug in `parkOvershootNs` that disabled adaptive spin-wait threshold adjustment, and capped extreme OS preemption spikes.
  - Fixed `estGpu` cold-start underestimation (replaced 60-slot unnormalized geometric weights with steady-state-equivalent `alpha = 1/3` EWMA) and added outlier clamping to `estSim` / `estSub`.
  - Fixed alternating `D / 0` frame oscillation under positive manual alignment offsets by enforcing `earliestStart = max(gpuFree, submitTime)` for queued frames.
- **Removed the ±5ms clamp** on Manual Alignment Offset in the config screen and clarified its alignment-target tooltip.
- **Iris Compatibility**: appends optional Vulkan feature sets in-place without cancelling other mods' mixins.