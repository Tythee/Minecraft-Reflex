## 中文更新说明 (v2.1.3)

### 新增与改进
- **全面兼容 SuperResolution（覆盖 MC `1.20.1 – 26.4` OpenGL / Vulkan 与 Iris 光影管线）**：
  - **消除 `1.15 – 1.21.11` Mixin 启动冲突**：新增可链式共存的 `RenderSystemMixin`（`@Inject(HEAD, cancellable=true)`）替代原有对 `RenderSystem#limitDisplayFPS` 的 `@Redirect`，彻底解决与 SuperResolution `MinecraftReflexMixin` 的冲突；`26.1+` 保持 MixinExtras `@WrapOperation` 链式共存。
  - **零依赖运行期协同桥接（`SuperResolutionBridge`）**：纯 Java 8 反射探测 SR 超分、Iris `shader_compat`、Vulkan 呈现后端、`LowLatency` 与 `FrameGeneration` 状态，无编译期依赖且未安装 SR 时零反射开销。
  - **低延迟与帧步调自动让位与恢复**：当 SR 开启低延迟模式或帧生成时，Reflex 自动暂停原厂 Reflex / Anti-Lag 调用与软件帧首休眠，F3 面板切换为 `Yielded (SR)` 徽章并展示协同提示；SR 关闭对应功能后自动恢复。
  - **Frame Warp / Overscan / Iris 缩放深度适配（MC `26.3+`）**：
    - 仅启用 SR 超分时保留 Frame Warp 协同工作，自动暂停 Overscan 避免与 SR 窗口级尺寸假设冲突；
    - 扩展 `CAPTURE_MASK_GLSL` Push Constants 至 32B，支持 Iris `shader_compat` 缩放深度子区域到全屏超分色彩的精确映射与手部抠图；
    - SR 开启帧生成时自动旁路 Frame Warp（`warp{sr-framegen}`）；SR 启用 Vulkan 呈现后端接管交换链时跳过额外专用队列预留，异步重投影安全降级为同步并在 F3 与日志中给出明确提示与恢复说明；
    - 共享 Vulkan 队列提交与呈现统一按 `VulkanQueueLock -> SR submissionLock` 固定顺序加锁，消除跨 Mod 队列竞态。
- **开发期多版本外部 Mod 兼容挂载（`-Pcompat=...` / `-PrunDir=auto`）**：
  - 新增 `compat-mods` Gradle 构建插件与 `compatMods` 任务，支持按版本与加载器隔离挂载外部测试 `.jar`（Fabric / 现代 Forge 自动触发映射转换，不污染正式打包产物）。
- **单元测试覆盖**：
  - 在 `NativeAndLayoutTest` 中新增 `N10a – N10g` 无头测试套件，完整验证 SR 桥接策略、低延迟让位与恢复、F3 提示/缓存切换、缩放深度子区域解析及 `FrameWarpState` 诊断状态。

---

## English Changelog (v2.1.3)

### Additions & Improvements
- **Comprehensive SuperResolution Compatibility (MC `1.20.1 – 26.4`, OpenGL / Vulkan & Iris)**:
  - **Resolved `1.15 – 1.21.11` Mixin Startup Conflict**: Replaced the `@Redirect` on `RenderSystem#limitDisplayFPS` with a chainable `@Inject(HEAD, cancellable=true)` in `RenderSystemMixin` so Reflex coexists cleanly with SuperResolution's `MinecraftReflexMixin` (`26.1+` continues using MixinExtras `@WrapOperation`).
  - **Zero-Dependency Runtime Bridge (`SuperResolutionBridge`)**: Pure Java 8 reflection bridge probing SR upscaling, Iris `shader_compat`, Vulkan presentation, `LowLatency`, and `FrameGeneration` with zero overhead when SR is absent.
  - **Automatic Low-Latency & Pacing Yield/Recovery**: Automatically yields native Reflex / Anti-Lag calls and software frame-start sleep while SR owns low-latency or frame generation, showing a `Yielded (SR)` F3 badge and notice, and automatically restoring when SR disables them.
  - **Frame Warp, Overscan & Iris Scaled-Depth Adaptation (MC `26.3+`)**:
    - Keeps Frame Warp working alongside SR upscaling while auto-pausing Overscan to avoid viewport/size mismatches with SR's window-sized pipeline;
    - Expands `CAPTURE_MASK_GLSL` push constants to 32B to map Iris `shader_compat` scaled depth sub-regions accurately onto upscaled full-screen color and hand masks;
    - Automatically bypasses Frame Warp (`warp{sr-framegen}`) when SR Frame Generation is active; skips extra warp queue reservation when SR Vulkan presentation is requested at startup, gracefully falls back to sync Frame Warp, and surfaces a clear F3 notice and log hint;
    - Synchronizes shared Vulkan queue submission/present in strict `VulkanQueueLock -> SR submissionLock` order to prevent cross-mod queue races.
- **Per-Version External Compat Mod Mounting (`-Pcompat=...` / `-PrunDir=auto`)**:
  - Added a `compat-mods` Gradle plugin and `compatMods` task to mount local test `.jar` profiles per MC version and loader (with automatic remapping on Fabric / Modern Forge and zero impact on release jars).
- **Headless Test Coverage**:
  - Added `N10a – N10g` tests in `NativeAndLayoutTest` covering SR bridge policies, yield/recovery, F3 notice & cache invalidation, scaled depth region resolution, and `FrameWarpState` diagnostics.