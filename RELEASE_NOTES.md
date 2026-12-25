## 中文更新说明 (v2.1.5)

### 新增与改进
- **新增 Minecraft `26.4.1` 完整支持（Fabric & NeoForge）**：
  - 新增 `26.4.1` 构建与发布目标（Fabric API `0.170.1+26.4.1`、NeoForge `26.4.1.5-beta`），同步收窄 `26.4` 构建产物版本区间（Fabric `>=26.4 <26.4.1` / NeoForge `[26.4, 26.4.1)`）避免重叠；
  - 完整适配 `26.4.1` 的 Vulkan 渲染管线、原生低延迟、软件 Frame Warp、双列 F3 面板与 DXGI Present 检测。
- **Frame Warp 深度优先 JFA+1 补洞管线与自适应空洞时域淡入（MC `26.3 – 26.4.1` Vulkan）**：
  - 以 **半分辨率深度优先 Jump Flooding Algorithm（JFA+1）** 替代原 4 级 Push-Pull 金字塔，并引入 **零空洞间接调度（Indirect Dispatch）**——无真实内部遮挡空洞时自动以 0 工作组跳过整套 JFA 与回填 Pass，降低高刷新率下重投影开销；
  - 引入投影对偶极线前景分离与定向去轮廓保护，彻底消除绕物平移时的前景残影、草叶噪点与屋顶边缘残留线条；
  - 新增按世界帧间隔自适应的空洞时域淡入（`10–40ms` 窗口），消除低世界帧率下新帧替换旧空洞时的闪烁感。

### 问题修复
- **修复开启 Frame Warp 最小化窗口时导致游戏崩溃（#26）**：
  - 修复异步重投影线程先于主线程收到 `VK_ERROR_OUT_OF_DATE_KHR` 后，主线程在 `VulkanGpuSurface.acquireNextTexture()` 触发 `IllegalStateException: Attempt to use out of date swapchain` 的问题；
  - 新增跨线程交换链失效状态桥接（`VulkanSwapchainAccess.AsyncInvalidation`）并与 RenderPearl `eatenException` 契约严格同步，确保主线程安全走重建交换链路径；
  - 完善 `OUT_OF_DATE` / `SURFACE_LOST` / `FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT` 可恢复错误的异步信号量重建，并在窗口最小化或零尺寸时及时暂停异步重投影循环；
  - 新增 `N9v`（极线分离与空洞淡入）及 `N9w`（异步交换链失效同步与最小化保护）无头回归单测。

---

## English Changelog (v2.1.5)

### Additions & Improvements
- **Added Full Minecraft `26.4.1` Support (Fabric & NeoForge)**:
  - Added dedicated `26.4.1` build & release targets (Fabric API `0.170.1+26.4.1`, NeoForge `26.4.1.5-beta`), while narrowing `26.4` artifact version ranges (`>=26.4 <26.4.1` on Fabric, `[26.4, 26.4.1)` on NeoForge) to avoid overlap;
  - Full parity for Vulkan native low-latency, Software Frame Warp, dual-column F3 layout, and DXGI Present detection on `26.4.1`.
- **Depth-Priority JFA+1 Disocclusion Filling & Adaptive Temporal Hole Fade-In (MC `26.3 – 26.4.1` Vulkan)**:
  - Replaced the 4-level Push-Pull pyramid with a **half-resolution Depth-Priority Jump Flooding Algorithm (JFA+1)** driven by **zero-hole Indirect Dispatch** — frames without internal disocclusion holes skip JFA and sparse fill passes automatically with 0 workgroups;
  - Added dual epipolar foreground detachment and directional fringe suppression to eliminate foreground ghosting, grass pinholes, and roofline edge artifacts during parallax motion;
  - Added adaptive temporal hole fade-in (`10–40ms` window scaled to world frame interval) to smooth out low-FPS disocclusion replacement flicker.

### Bug Fixes
- **Fixed Crash When Minimizing the Window With Frame Warp Enabled (#26)**:
  - Fixed `IllegalStateException: Attempt to use out of date swapchain` at `VulkanGpuSurface.acquireNextTexture()` caused when the async warp receiver encountered `VK_ERROR_OUT_OF_DATE_KHR` ahead of the main thread;
  - Added cross-thread swapchain invalidation bridging (`VulkanSwapchainAccess.AsyncInvalidation`) synchronized with RenderPearl's `eatenException` contract so the main thread cleanly recreates the swapchain;
  - Added receiver semaphore recreation on recoverable swapchain errors (`OUT_OF_DATE` / `SURFACE_LOST` / `FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT`) and minimize / zero-extent guards across the async lifecycle;
  - Added `N9v` (epipolar separation & hole fade-in) and `N9w` (async swapchain invalidation sync & minimize protection) headless regression tests.