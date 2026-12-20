## 中文更新说明 (v2.0.0)

### 里程碑新功能：软件 Frame Warp 异步重投影（MC 26.4 Vulkan）
- **独立解耦异步重投影架构（Async Frame Warp）**：
  - 主线程渲染与异步重投影接收器彻底解耦：通过 4 槽 `FrameMailbox` 与独立 `AsyncWarpReceiver` 线程接管 Vulkan Swapchain，在等待 GPU 渲染世界帧期间主线程仍可保持高频键鼠输入采集与准点 20Hz 游戏 Tick，彻底消除卡顿期输入滞后与憋 Tick。
  - 支持 **3DoF（纯视角旋转）** 与 **6DoF（旋转 + 深度视差位移）** 两种重投影模式，以及 **1:1 仅降延迟（`0`）** 与 **指定输出帧率异步补帧（`1~1000` FPS）** 两种工作方式。
  - 优先向支持多队列的 Vulkan 显卡申请独立高优先级队列（`1.0f` vs 主队列 `0.5f`），降低异步重投影与重度光影世界渲染之间的队列争用。
- **纯几何黑盒重投影核 + 原版相机刚体归一适配器**：
  - 主线程直接调用原版 `Camera` 与 `GameRenderer#bobHurt / bobView`（通过亚毫秒只读 `SubMsDeltaTracker`，严格零跨 Tick 外推），经代数刚体归一（`foldLocalViewPose`）与最终组合 `VP` 矩阵核对后送入纯几何重投影核，原生兼容原版视角摇晃与 Iris `MixinModelViewBobbing`。
  - 天空与无穷远采用纯方向无视差重投影，彻底消除移动时的天空拉扯与停步回弹。
  - 传送与切维度检测完全由 MC 引擎精确事件（`ClientPacketListener` 硬传送包、`Entity#snapTo/absSnapTo/teleportSetPosition` 及世界/相机实体切换）驱动 `continuityEpoch`，不再依赖距离或速度阈值猜测，确保加速药水急停折返与任意高速飞行 Mod 零误杀。
- **手部 / HUD 分层、Iris 光影深度兼容与三层空洞填补**：
  - 原版路径将第一人称手部独立分层（`hand:layer`），Iris 光影路径借助 `depthtex1 / depthtex2` 差分提取像素级手部掩码（`hand:iris-mask`），HUD 独立渲染并在重投影后高清叠加，避免准星、文字与持握物品被世界重投影扭曲。
  - 6 个 Vulkan Compute Shader 组成三层补洞管线：**当前帧正向 Splat + 反向重投影 → 历史世界帧 3D 缓存回填 → 深度感知 Push-Pull 金字塔背景扩散**，显著减轻大位移/遮挡揭露边缘撕裂。
- **统一垂直同步、`FrameDeadlinePolicy` 与原厂抗延迟并存**：
  - 垂直同步统一由 Minecraft 原版视频设置开关驱动：开启异步重投影与原版 V-Sync 时，接收器自动在硬件 VBlank 前一刻执行 Just-in-Time 扭曲上屏（闭环 `VkQueryPool` GPU 耗时测量 + 自适应提前量），世界渲染同步对齐到下一次扭曲起跑前完工。
  - 抽离统一截止点策略 `FrameDeadlinePolicy`，并在 **1:1 仅降延迟模式（目标帧率 `0`）** 下完整支持与 **NVIDIA Reflex (`VK_NV_low_latency2`) / AMD Anti-Lag 2 (`VK_AMD_anti_lag`)** 原厂调度并存；VRR 自动上限在异步补帧与世界渲染两侧一致生效。
- **F3 面板与诊断增强**：
  - F3 面板新增 `[Async Warp]` 实时异步输出帧率、呈现模式与独立队列状态行，窄列自适应防遮挡。

### 跨版本底层稳健性修复（1.7.10 – 26.4）
- **`DisplayVBlankClock` 显式主副屏识别 + DirectFlip 模周期续推**：
  - 通过窗口系统直接识别当前窗口是否位于系统主显示器（`26.3+` SDL3 `SDL_GetDisplayForWindow / SDL_GetPrimaryDisplay`，`1.14.4–26.2` GLFW `glfwGetPrimaryMonitor`），彻底解决同刷新率双屏场景下副屏误锁主屏 DWM VBlank 相位的问题。
  - 新增 `AnchorCache` 模周期续推，解决 Windows Vulkan DirectFlip / 独占全屏下 DWM 暂停更新 `qpcVBlank` 导致的间歇失锁。
- **`ReflexScheduler` 物理壁钟 GPU 时间戳健全性校验**：
  - 将 `gpuSpan` 与 `anchor-suspect` 校验从固定 `250ms` 上限升级为基于真实物理壁钟与在途帧深度的动态上限，不再误杀 300~500ms 的重度光影/着色器编译合法慢帧，同时在高速帧下对异常时间戳校验更严格。
- **配置热重载严格解析与安全退出**：
  - `ModConfig` 热重载改为严格 JSON 解析防半截写盘误覆盖，并修复退出游戏或切屏时的 Swapchain 并发获取死锁。

---

## English Changelog (v2.0.0)

### Major New Feature: Software Frame Warp — Async Reprojection (MC 26.4 Vulkan)
- **Decoupled Asynchronous Reprojection Architecture**:
  - Decouples world rendering from display presentation via a 4-slot `FrameMailbox` and a dedicated `AsyncWarpReceiver` thread owning the Vulkan swapchain. While waiting on heavy GPU world frames, the main thread stays responsive for high-frequency mouse/keyboard polling and on-time 20Hz game ticks.
  - Supports **3DoF (rotation-only)** and **6DoF (rotation + depth-based translation)** reprojection in either **1:1 latency-only mode (`0`)** or **targeted async output FPS (`1–1000` FPS)**.
  - Requests a dedicated high-priority Vulkan queue (`1.0f` vs `0.5f`) when supported to minimize contention between async warp passes and heavy shader world frames.
- **Pure Geometric Reprojection Kernel + Vanilla Camera Rigid-Body Adapter**:
  - Samples the exact vanilla `Camera` and `GameRenderer#bobHurt / bobView` on the main thread via a read-only sub-millisecond `SubMsDeltaTracker` (strictly zero cross-tick extrapolation), folds local camera poses algebraically (`foldLocalViewPose`), and verifies the combined `VP` matrix — natively compatible with vanilla view bobbing and Iris `MixinModelViewBobbing`.
  - Uses parallax-free directional reprojection for sky/infinity pixels to prevent sky stretching and stop-motion snapback.
  - Replaces distance/velocity teleport heuristics with exact engine continuity events (`ClientPacketListener` hard position packets, `Entity#snapTo / absSnapTo / teleportSetPosition`, and level/camera-entity changes) driving `continuityEpoch` — zero false positives under speed-potion strafing or high-speed flight mods.
- **Layered Hand & HUD, Iris Shader Compatibility, and 3-Stage Hole Filling**:
  - Isolates first-person hand rendering via a dedicated layer (`hand:layer`) in vanilla and pixel-exact `depthtex1 / depthtex2` masking (`hand:iris-mask`) under Iris shaders, and composites crisp unwarped HUD on top.
  - Runs a 6-shader Vulkan compute pipeline: **current-frame depth splat + reverse warp → 3D history world-frame cache → Depth-Aware Push-Pull Pyramid** background disocclusion filling.
- **Unified V-Sync, `FrameDeadlinePolicy` & Native Reflex / Anti-Lag 2 Coexistence**:
  - V-Sync is unified under Minecraft's single Video Settings toggle: when V-Sync is on, `AsyncWarpReceiver` warps Just-in-Time right before hardware VBlank (with closed-loop `VkQueryPool` GPU timing), and world rendering aligns to finish right before the next warp beat.
  - Introduces a unified `FrameDeadlinePolicy` abstraction and allows **1:1 latency-only Frame Warp (`targetFps = 0`)** to coexist seamlessly with native **NVIDIA Reflex (`VK_NV_low_latency2`)** and **AMD Anti-Lag 2 (`VK_AMD_anti_lag`)**.
- **F3 Overlay Enhancements**:
  - Adds a dedicated `[Async Warp]` real-time output FPS, present mode, and queue status line with narrow-column layout adaptation.

### Cross-Version Reliability Fixes (1.7.10 – 26.4)
- **Explicit Primary/Secondary Monitor Detection for `DisplayVBlankClock` + DirectFlip Extrapolation**:
  - Queries the window system directly (`SDL_GetDisplayForWindow` / `SDL_GetPrimaryDisplay` on 26.3+, `glfwGetPrimaryMonitor` on 1.14.4–26.2) to gate DWM primary-display VBlank timing, preventing same-refresh-rate secondary monitors from locking onto the primary monitor's VBlank phase.
  - Adds `AnchorCache` modulo-period extrapolation to remain locked during Windows Vulkan DirectFlip / exclusive fullscreen when DWM pauses `qpcVBlank` updates.
- **Wall-Clock-Bounded GPU Timestamp Sanity Checks (`ReflexScheduler`)**:
  - Replaces hardcoded `250ms` GPU span and anchor-ahead caps with physical wall-clock elapsed bounds and dynamic in-flight depth scaling so legitimate 300–500ms shader-compilation / heavy-shader frames are no longer falsely discarded.
- **Strict Config Hot-Reload & Shutdown Deadlock Fix**:
  - Guards `ModConfig` hot-reload with strict JSON parsing against partial writes and fixes swapchain acquire deadlock during shutdown and screen transitions.