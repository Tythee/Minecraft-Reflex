## 中文更新说明 (v2.1.0)

### 核心新功能
- **Frame Warp 超视场渲染（Overscan Rendering，0–40%）**：
  - 新增像素密度不变的对称超视场渲染（可在设置中按 `0% ~ 40%` 调节）：同步扩大世界渲染缓冲与投影视锥，在快速甩动视角或移动时预先保留屏幕外画面，大幅减少边缘黑边与补洞伪影；静止帧采用严格整数像素中心裁切，画质零模糊。
  - 完整兼容 Iris 光影、第一人称手部层与 2D HUD 分离；逼近 GPU `maxTextureSize` 上限时自动等比钳制，避免超宽屏纵横比失配导致的 Iris 手部水平微偏。
  - 新增显存不足（OOM）细粒度自动降级与 F3 黄色提示（`Overscan auto-disabled (VRAM limit ...)` / Internals `os:oom-off`），调低超视场比例或分辨率后自动恢复。
- **MC 26.3（Fabric & NeoForge）完整 Frame Warp 支持**：
  - 将全套软件 Frame Warp（3DoF / 6DoF 独立线程异步重投影、超视场渲染、Iris 光影深度掩码、手部/HUD 分层、高优先级独立队列与 F2 截图适配）从 MC 26.4 扩展至 **MC 26.3–26.4 Vulkan（RenderPearl）**。
- **统一生产者-消费者三态物理信号调度模型（`DisplayConsumer` + `FrameDeadlinePolicy`）**：
  - 抽离纯物理显示器消费者模块 `DisplayConsumer`，仅向上游汇报三类客观物理信号：`FREE`（无约束）、`VRR(maxRefreshHz)`（可变刷新率原始上限）与 `FIXED_RATE(anchorNs, periodNs)`（固定刷新率，支持有相位 VBlank 与无相位 FIFO）；防撞顶安全余量与对齐决策完全收口至上游策略层 `FrameDeadlinePolicy`。
  - 统一纯 Reflex 1 与异步重投影两级调度：补齐**纯 Reflex 1 固定 V-Sync 下的整数分频 VBlank 对齐**（如 240Hz 下锁 120 / 80 / 60 FPS 直接由对齐代替独立软件锁帧定时器），并消除同步路径下对齐与锁帧双定时器竞争。
  - 多倍异步重投影下 VRR 自动上限仅施加于出口接收器侧，世界渲染自动对齐接收器节拍（兼容固定刷 VBlank、VRR、非 V-Sync 定时补帧与无时钟 FIFO），且不叠加冗余软件锁帧；1:1 透传模式下原样透传显示器物理信号，继续兼容原厂 NVIDIA Reflex / AMD Anti-Lag 2。

### 架构重构与稳定性修复
- **模块化抽离与 Mixin 兼容性升级**：
  - 抽离共享管线录制器 `WarpComputeRecorder`、超视场生命周期管理器 `OverscanManager` 与实时位姿采样器 `LivePoseSampler`，统一帧尾清理状态机。
  - 将 MC 26.1+ / 26.3+ 活动 `@Redirect` 钩子全面迁移至 MixinExtras `@WrapOperation`，大幅提升与其它渲染/光影/HUD 模组的共存兼容性。
- **截图、菜单模糊与显存管理修复**：
  - 修复开启 Frame Warp + 超视场渲染时原版 `F2` 与自动截图的画面裁切及高清 HUD 叠加，确保截图精确输出名义窗口分辨率且不漏掉 HUD/F3。
  - 修复帧中打开暂停菜单或触发 GUI 背景模糊（`gui-blur`）时的超视场平滑回退还原。
  - 修复 `VulkanFrameWarpEngine` 外部深度 `VkImageView` 缓存的驱动句柄复用隐患（改用 `WeakReference` + 延迟回收队列，避免高频切换光影引发误复用或停顿）。
  - 热切换 Frame Warp 至 `OFF` 时即时释放分辨率相关显存（4 槽 ring、Push-Pull 金字塔、`hudTarget`、`screenshotTarget`），同时保留已编译的 Compute Pipeline 以便再次开启秒切。

---

## English Changelog (v2.1.0)

### Major New Features
- **Frame Warp Overscan Rendering (0–40%)**:
  - Adds symmetric, pixel-density-preserving Overscan rendering (`0%–40%` configurable): expands the world render target and camera frustum in lockstep to retain off-screen margins for rapid camera turns and movement, drastically reducing disocclusion edge artifacts while performing exact integer-pixel center cropping (zero blur) on stationary frames.
  - Fully compatible with Iris shaders, layered first-person hand rendering, and crisp 2D HUD compositing; enforces uniform aspect-ratio clamping near the GPU `maxTextureSize` limit to eliminate horizontal hand-layer drift on ultrawide displays.
  - Adds fine-grained VRAM OOM auto-degradation with a yellow F3 warning (`Overscan auto-disabled (VRAM limit ...)` / Internals `os:oom-off`) that clears automatically once Overscan % or resolution is lowered.
- **Full Software Frame Warp Support for MC 26.3 (Fabric & NeoForge)**:
  - Extends the entire Software Frame Warp pipeline (3DoF/6DoF async reprojection, Overscan rendering, Iris depth hand masking, layered hand/HUD, dedicated high-priority queue, and F2 screenshot support) from MC 26.4 to **MC 26.3–26.4 Vulkan (RenderPearl)**.
- **Unified Producer–Consumer Three-State Physical Signal Pacing (`DisplayConsumer` + `FrameDeadlinePolicy`)**:
  - Introduces a pure physical `DisplayConsumer` abstraction reporting only objective display facts — `FREE`, `VRR(maxRefreshHz)`, and `FIXED_RATE(anchorNs, periodNs)` (phased VBlank or unphased FIFO) — leaving safety headroom and pacing policy exclusively to upstream producers in `FrameDeadlinePolicy`.
  - Unifies pure Reflex 1 and two-stage Async Frame Warp pacing: adds **integer-divisor VBlank alignment for pure Reflex 1 under fixed V-Sync** (e.g., 120 / 80 / 60 FPS on 240Hz aligns directly to VBlank instead of running an unanchored software cap) and removes dual-timer contention on the sync path.
  - Under multi-frame async reprojection, VRR auto safe capping is absorbed exclusively at the receiver output while world rendering aligns to the receiver's beat (`PRE_WARP`) across fixed V-Sync, VRR, non-V-Sync timed pacing, and unphased FIFO; 1:1 latency-only mode passes display signals through and continues coexisting with native NVIDIA Reflex / AMD Anti-Lag 2.

### Refactoring & Stability Fixes
- **Modularization & Mixin Compatibility**:
  - Extracts `WarpComputeRecorder`, `OverscanManager`, and `LivePoseSampler`, unifying end-of-frame cleanup.
  - Migrates active MC 26.1+ / 26.3+ `@Redirect` hooks to MixinExtras `@WrapOperation` for improved third-party mod compatibility.
- **Screenshots, GUI Blur Fallback & VRAM Lifecycle Fixes**:
  - Fixes vanilla `F2` and automated screenshots under Frame Warp + Overscan so captures always output exact nominal window resolution with crisp HUD/F3 composited.
  - Fixes mid-frame Overscan fallback when opening pause screens or GUI background blur (`gui-blur`).
  - Fixes a `VkImage` handle-reuse hazard in `VulkanFrameWarpEngine`'s external depth `VkImageView` cache using `WeakReference` matching and deferred retirement.
  - Releases resolution-dependent VRAM buffers (4-slot ring, Push-Pull pyramid, `hudTarget`, `screenshotTarget`) when hot-switching Frame Warp to `OFF` while keeping compiled compute pipelines warm for instant re-enable.