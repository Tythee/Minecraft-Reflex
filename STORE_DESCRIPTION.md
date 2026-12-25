<div align="center">

# ⚡ Reflex AntiLag

**Software Frame Warp Async Reprojection & Overscan (26.3+ Vulkan) + Native NVIDIA Reflex & AMD Anti-Lag 2 (26.2+ Vulkan) + Vendor-Neutral Low-Latency Frame Pacing — on ANY GPU.**
**软件 Frame Warp 异步重投影与超视场渲染（26.3+ Vulkan）+ 原生 NVIDIA Reflex / AMD Anti-Lag 2（26.2+ Vulkan）+ 全显卡通用的帧对齐低延迟调度。**

[![Modrinth Downloads](https://img.shields.io/modrinth/dt/reflex-antilag?logo=modrinth&label=Modrinth&color=00AF5C)](https://modrinth.com/mod/reflex-antilag)
[![CurseForge Downloads](https://img.shields.io/curseforge/dt/reflex-antilag?logo=curseforge&label=CurseForge&color=F16436)](https://www.curseforge.com/minecraft/mc-mods/reflex-antilag)
[![GitHub Stars](https://img.shields.io/github/stars/Tythee/Minecraft-Reflex?logo=github&label=Stars&color=181717)](https://github.com/Tythee/Minecraft-Reflex)

*Client-Only • Fabric, NeoForge & Forge (1.7.10 – 26.4.1) • NVIDIA / AMD / Intel • OpenGL & Vulkan*

</div>

---

## ⚡ What is Reflex AntiLag? / 这是什么？

When your GPU is the bottleneck (heavy shaders, high render distance), vanilla Minecraft lets the CPU run far ahead, so draw calls pile up **1–3 frames deep** in the driver and hardware queues. Your crosshair moves, but the frame showing it hasn't even started rendering.

**Reflex AntiLag** eliminates render-queue buildup with **Just-in-Time rendering**, integrates **native NVIDIA Reflex (`VK_NV_low_latency2`)** and **AMD Anti-Lag 2 (`VK_AMD_anti_lag`)** on Minecraft **26.2–26.4.1 Vulkan**, and provides **Software Frame Warp (3DoF / 6DoF async Vulkan Compute reprojection + 0–40% Overscan rendering)** on **MC 26.3–26.4.1 Vulkan** — decoupling presentation from heavy world frames for ultra-responsive camera movement even under demanding Iris shaders. On OpenGL, Intel GPUs, or older versions, it runs the vendor-neutral software scheduler with unified consumer-signal pacing (`FREE` / `VRR` / `FIXED_RATE`), frame-start exact FPS capping, VRR auto safe cap, parallel VBlank pacing (including integer-divisor V-Sync alignment), and Vulkan semaphore interrupt wakeup.

当显卡成为瓶颈时（高画质光影、高视距），原版 Minecraft 会让 CPU 远远跑在前面，导致渲染指令在驱动与显卡队列里**积压 1~3 帧**。你的准星已经动了，但显示这一帧的画面还没开始渲染。

**Reflex AntiLag** 在每帧起点精确休眠实现“即提即渲”，在 Minecraft **26.2–26.4.1 Vulkan** 下原生接入 **NVIDIA Reflex（`VK_NV_low_latency2`）** 与 **AMD Anti-Lag 2（`VK_AMD_anti_lag`）**，并在 **MC 26.3–26.4.1 Vulkan** 提供自研 **软件 Frame Warp（3DoF / 6DoF 独立线程异步重投影 + 0–40% 超视场渲染）**——将世界渲染与屏幕上屏解耦，即使在重度 Iris 光影下也能以最新相机姿态完成上屏前扭曲与补帧；在 OpenGL、Intel 显卡或老版本中则自动运行全显卡通用软件调度器（统一消费者信号调度、帧首精准锁帧、VRR 自动安全上限、固定 V-Sync 同频/整数分频并行 VBlank 上屏对齐与 Vulkan 信号量硬件中断唤醒）。

---

## 🌟 Highlights / 核心亮点

* 🌀 **Software Frame Warp Async Reprojection & Overscan on MC 26.3–26.4.1 Vulkan (软件 Frame Warp 异步重投影与超视场渲染)**:
  * **Decoupled 3DoF & 6DoF Reprojection + 0–40% Overscan**: Dedicated async Vulkan Compute receiver thread with a 4-slot `FrameMailbox`, high-priority queue support, and pixel-density-preserving symmetric Overscan (with zero-blur stationary cropping and automatic VRAM OOM degradation) to minimize rapid-turn edge artifacts.
  * **1:1 Latency-Only or Targeted Async FPS**: Set output FPS to `0` for 1:1 latency-only warping (coexists natively with NVIDIA Reflex / AMD Anti-Lag 2), or `1–1000` FPS for async reprojection frame generation.
  * **Iris Shaders, Layered Hand/HUD, F2 Screenshots & 3-Stage Hole Filling**: Pixel-exact `depthtex1/depthtex2` hand masking for Iris, isolated hand & crisp unwarped HUD layers, full-resolution F2 screenshot compositing, vanilla `Camera`/`bobView` rigid-body folding, and a 6-shader Depth-Aware disocclusion filler.
  * **Unified Consumer-Signal V-Sync Alignment**: Follows Minecraft's single V-Sync toggle — warps Just-in-Time right before hardware VBlank and paces world rendering via unified `DisplayConsumer` (`FREE` / `VRR` / `FIXED_RATE`) signals to finish right before the next warp.
* 🚀 **Native Vendor Low-Latency on Vulkan 26.2–26.4.1 (原生原厂抗延迟)**:
  * **NVIDIA Reflex (`VK_NV_low_latency2`)**: Native driver sleep, full 7-stage pipeline markers, optional **Reflex + Boost**, FPS limit sync (no double-capping), and unified-clock driver telemetry.
  * **AMD Anti-Lag 2 (`VK_AMD_anti_lag`)**: Native input/present stage pairing and FPS limit sync (including MC 26.4+ experimental DXGI Present).
  * **Zero Native DLLs & Auto Fallback**: Direct LWJGL Vulkan extension calls with automatic circuit-breaker fallback to the software scheduler if unsupported.
* 🎯 **Vendor-Neutral Software Scheduler (全显卡软件帧对齐)**: Works on **NVIDIA, AMD & Intel** across **OpenGL & Vulkan**, aligning `RENDER_SUBMIT_END` to the previous frame's GPU completion with wall-clock-bounded timestamp validation, outlier-resistant estimators, zero accumulated drift, and Vulkan Timeline Semaphore interrupt wakeup.
* ⏱️ **Frame-Start Exact FPS Cap & VRR Auto Cap (帧首精准锁帧 & VRR 自动上限)**:
  * Skips vanilla's end-of-frame limiter when active to eliminate double-capping jitter.
  * Supports **1–1000 FPS** exact limits (1-FPS steps) plus an optional **VRR Auto Low-Latency Cap** (`1 / (1/R + 1/3600)`) to keep G-SYNC / FreeSync + V-Sync displays inside the low-latency VRR window.
* 🖥️ **Parallel Fixed V-Sync VBlank Pacing (固定垂直同步并行 VBlank 对齐)**: On Windows (MC 1.13+), uses explicit primary-monitor detection (SDL3/GLFW) and DWM/QPC timing with DirectFlip extrapolation to pace fixed FIFO V-Sync just ahead of hardware VBlank — plus `VK_KHR_present_wait` queue-depth ceiling protection on Vulkan.
* 📊 **Upgraded F3 Pipeline Gantt & Async Warp Telemetry (增强型 F3 实时甘特图)**:
  * Displays `Last`, `Input`, `Sim`, `Submit`, `Present`, and `GPU` stages with a **signed alignment error (`AlignErr`)**, active `@<cap>` / `VSync` badges, `[Async Warp]` live output FPS, and **4Hz anti-flicker refresh**.
  * On native NVIDIA Reflex, additionally reveals driver-side **`Drv` (Driver)** and **`OSQ` (OS Render Queue)** stages, and splits **GPU Hardware Queue (`▒`)** vs **Pure Execution (`█`)**.
  * Adapts dynamically to **MC 26.4+'s dual-column card F3 overlay** using real measured column widths to avoid overlap.
* 🧠 **Zero Config Required (开箱即用)**: Clean two-tab settings (**General** & **Display & Debug**) with sensible defaults; power users can enable Software Frame Warp, switch between Auto / Force Software, toggle Boost, enable VRR Auto Cap, set an exact FPS cap, or tune an unrestricted Manual Alignment Offset.

**Supported Versions / 支持版本:**
- **Fabric**: `1.14 – 1.21.11`, `26.1 – 26.4.1`
- **NeoForge**: `1.20.5 – 1.21.11`, `26.1 – 26.4.1`
- **Forge**: `1.16.4 – 1.20.1` (`1.20.1`, `1.19.4`, `1.19 – 1.19.2`, `1.18 – 1.18.2`, `1.17.1`, `1.16.4 – 1.16.5`), plus Legacy Forge `1.7.10`, `1.8 – 1.12.2` *(1.7.10–1.12.2 require MixinBootstrap)*

---

## ❓ Frequently Asked Questions / 常见问题

* **Q: Do I need to configure anything? / 需要手动调参吗？**
  **A**: **No.** On Vulkan 26.2+ it automatically activates native NVIDIA Reflex / AMD Anti-Lag 2 when supported, and falls back to the self-tuning software scheduler everywhere else. Software Frame Warp (MC 26.3–26.4.1 Vulkan) is off by default and can be switched on anytime in settings.
  **完全不用。** 26.2+ Vulkan 环境下会自动启用原厂 NVIDIA Reflex / AMD Anti-Lag 2，其它环境自动走自适应软件调度，安装即用；MC 26.3–26.4.1 Vulkan 的软件 Frame Warp 默认关闭，可按需在设置中开启 3DoF / 6DoF 与超视场渲染。

* **Q: Native Reflex vs Software Scheduler — which should I use? / 原厂和软件调度怎么选？**
  **A**: **Auto** (default) uses native vendor low-latency when available (near-zero GPU starvation and driver telemetry on NVIDIA) and coexists with 1:1 Frame Warp (`targetFps = 0`). **Force Software** targets zero-margin submission alignment and supports parallel VBlank pacing and Manual Alignment Offset.
  默认**自动模式**优先使用原厂抗延迟（NVIDIA 下几乎零 GPU 饿死且提供驱动级遥测），并可与 1:1 Frame Warp 并存；如果想追求更极限的零余量对齐、启用并行 VBlank 对齐或自行微调偏置，可随时切到**强制软件调度**。

* **Q: What about Intel XeLL? / 支持 Intel XeLL 吗？**
  **A**: Intel XeLL currently only ships a DirectX 12 C++ API with no Vulkan extension yet, so Intel GPUs automatically run the software scheduler (and can still use Software Frame Warp on MC 26.3–26.4.1 Vulkan!).
  目前 Intel XeLL 官方仅提供 DirectX 12 接口、暂无 Vulkan 扩展，因此 Intel 显卡会自动使用软件调度器，且在 MC 26.3–26.4.1 Vulkan 下同样支持软件 Frame Warp。

* **Q: Compatible with Sodium & Iris shaders? / 兼容“钠”和光影包吗？**
  **A**: **Yes.** Compatible with Sodium, Iris, and Embeddium (including MC 26.3–26.4.1 Vulkan Iris with pixel-exact hand masking and `MixinModelViewBobbing` support for Frame Warp). Because latency savings scale with GPU load, shader packs benefit the most.
  **完美兼容！** 与 Sodium、Iris（含 26.3–26.4.1 Vulkan 版像素级手部掩码与视角摇晃适配）、Embeddium 等优化与光影模组协同工作；显卡负载越高，延迟降低越明显。

---

<div align="center">

![Reflex Latency Contrast](https://cdn.modrinth.com/data/cached_images/cf911396805809653483761101bd2f8f1d4ca3ef_0.webp)

*Give it a star on [GitHub](https://github.com/Tythee/Minecraft-Reflex) if you enjoy the responsiveness!*

</div>