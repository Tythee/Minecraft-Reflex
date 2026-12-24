## 中文更新说明 (v2.1.4)

### 新增与改进
- **全面兼容 GGTU / NeoGGTU（覆盖 MC `1.16.5 – 26.4` Fabric / NeoForge / Forge）**：
  - **零依赖运行期协同桥接（`GgtuBridge`）**：纯 Java 8 反射同时探测 Modrinth 正式版（`com.maxim.resolutionscaler.TemporalUpscalerConfig`）与 GitHub 开源构建（`neoggtu.resolutionscaler.ResolutionScalerConfig`），无编译期依赖且未安装 GGTU 时零反射开销。
  - **自动禁用态识别**：准确探测 GGTU 在 MC `26.4` Vulkan 后端自动禁用（`isBackendBlocked()`）及熔断态（`FailSafe.isTripped()`），禁用期间绝不误触发 Reflex 让位。
  - **仅插帧让位、单超分共存**：
    - 仅启用 GGTU 超分（关闭帧生成或帧生成处于自动旁路态）时，Reflex 低延迟调度与原厂后端保持全功能运行；
    - 当 GGTU 帧生成实际活跃时，Reflex 自动让出软件帧首休眠与原厂低延迟调用，F3 面板切换为 `Yielded (GGTU)` 徽章并展示协同提示（含 `x2/x3/x4` 倍率），退出插帧后自动恢复。
  - **原版限帧放行与跳过 Present 兜底**：GGTU 帧生成活跃期间强制放行 `limitDisplayFPS`，避免截断 GGTU `FramerateLimiterMixin` 的中段合成帧投放窗口；对 GGTU `FrameSwapMixin` 跳过原版 `present()` 的帧以提交终点兜底，防止 F3 时间轴卡在「等待时间戳就绪」。
  - **Frame Warp 与超视场前瞻保护（MC `26.3+`）**：为未来 GGTU Vulkan 化预留 `warp{ggtu-framegen}` 旁路、交换链呈现模式让位及超视场自动暂停（`os:ggtu-off`）。
- **单元测试覆盖**：
  - 在 `NativeAndLayoutTest` 中新增 `N11a – N11f` 无头测试套件，完整验证 GGTU 未安装默认态、Vulkan `backendBlocked` / `FailSafe` 防误让位、单超分共存、帧生成让位与限帧放行、跳过 `present()` 兜底、退出插帧自动恢复与 `FrameWarpState` 诊断字段。

---

## English Changelog (v2.1.4)

### Additions & Improvements
- **Comprehensive GGTU / NeoGGTU Compatibility (MC `1.16.5 – 26.4`, Fabric / NeoForge / Forge)**:
  - **Zero-Dependency Runtime Bridge (`GgtuBridge`)**: Pure Java 8 reflection bridge probing both Modrinth releases (`com.maxim.resolutionscaler.TemporalUpscalerConfig`) and GitHub source builds (`neoggtu.resolutionscaler.ResolutionScalerConfig`) with zero overhead when GGTU is absent.
  - **Automatic Disabled-State Detection**: Detects GGTU's MC `26.4` Vulkan self-disable (`isBackendBlocked()`) and `FailSafe.isTripped()` states so Reflex never yields while GGTU is inactive.
  - **Yield Only on Active Frame Generation, Coexist with Upscaling**:
    - Keeps Reflex software scheduling and native low-latency backends fully active when only GGTU upscaling is enabled (or when frame generation is bypassed);
    - Automatically yields software frame-start sleep and native low-latency calls while GGTU frame generation is active, displaying a `Yielded (GGTU)` F3 badge and multiplier notice (`x2/x3/x4`), and automatically restoring once frame generation stops.
  - **Vanilla FPS Limiter Pass-Through & Skipped-Present Fallback**: Preserves vanilla `limitDisplayFPS` calls while GGTU frame generation is active so GGTU's `FramerateLimiterMixin` can pace mid-cycle synthetic frames, and falls back to `renderSubmitEndTime` when `FrameSwapMixin` suppresses vanilla `present()` so the F3 timeline never stalls waiting for timestamps.
  - **Forward-Looking Frame Warp & Overscan Guard (MC `26.3+`)**: Pre-wires `warp{ggtu-framegen}` bypass, swapchain present-mode deferral, and automatic Overscan pause (`os:ggtu-off`) in case GGTU adds Vulkan support later.
- **Headless Test Coverage**:
  - Added `N11a – N11f` tests in `NativeAndLayoutTest` verifying absent defaults, `backendBlocked` / `FailSafe` guards, upscaling coexistence, frame-generation yield & limiter pass-through, skipped-present timeline fallback, automatic recovery, and `FrameWarpState` diagnostics.