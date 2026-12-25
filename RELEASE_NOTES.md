## 中文更新说明 (v2.1.6)

### 新增与改进
- **Frame Warp 6DoF 原生重投影抗锯齿管线（MC `26.3 – 26.4.1` Vulkan）**：
  - **连续表面各向异性超额 RGSS 抗走样**：在异步 6DoF 像素映射阶段（`WARP_INIT_GLSL`）按表面雅可比逐轴计算源像素压缩超额量，在发生缩小的方向上自动展开 4-tap 深度保护旋转网格超采样（RGSS），显著消除后退及斜向平移时的方块纹理闪烁与走样；未压缩区域无缝退化为单次硬件双线性采样，旋转与前进保持完全锐利；
  - **深度轮廓解析覆盖率抗锯齿（Pass 4）**：新增独立异步计算 Pass（`WARP_SILHOUETTE_AA_GLSL`），在 HUD 合成前仅对 6DoF 深度断崖执行抗锯齿；利用 18×18 共享内存早退跳过 95%+ 连续表面像素，沿轮廓追踪最远 `64px` 单调阶梯并计算解析覆盖率，在近似线性光空间混合纯净前景与新背景，消除重投影斜边锯齿且完全不模糊纹理与 HUD 文本。
- **SuperResolution 缩放深度两阶段颜色引导联合双边上采样（MC `26.3 – 26.4.1` Vulkan）**：
  - 解决开启 SuperResolution 缩放渲染（如 `0.50x` DLSS / FSR / XeSS）时低分辨率深度放大形成 2×2 块状断崖与极浅角阶梯锯齿的问题；
  - 在 `onAfterLevelRender` 紧凑提取低分辨率世界深度与 Iris 手部掩码（`CAPTURE_SR_RAW_GLSL`），在 `onAfterWorldPostEffects` 捕获高分辨率超分彩色后调度颜色引导联合双边上采样（`CAPTURE_SR_GUIDED_GLSL`）：连续表面直接执行 Reversed-Z 双线性深度重构，轮廓断崖处利用未跨边污染的引导色选择离散深度层并做同层插值，将深度轮廓精准对齐回 1px 高分辨率画面边缘。

### 测试与工程验证
- 扩展无头校验单测 `N9d` 覆盖全部 9 个 Frame Warp Vulkan Compute Shader 的 SPIR-V 编译与管线布局验证。

---

## English Changelog (v2.1.6)

### Additions & Improvements
- **Native 6DoF Async Reprojection Anti-Aliasing Pipeline (MC `26.3 – 26.4.1` Vulkan)**:
  - **Per-Axis Excess Anisotropic RGSS for Continuous Surfaces**: Computes per-axis source footprint excess from the surface Jacobian in `WARP_INIT_GLSL`, smoothly engaging depth-guarded 4-tap rotated-grid supersampling (RGSS) strictly along minified axes to eliminate texture aliasing during backward/oblique translation, while collapsing cleanly to exact single bilinear sampling during rotation and forward motion;
  - **Depth-Silhouette Analytic Coverage AA (Pass 4)**: Added `WARP_SILHOUETTE_AA_GLSL` ahead of HUD compositing to smooth 6DoF depth-cliff silhouettes without blurring textures or UI text. Uses 18×18 shared-memory early-out for continuous regions, traces monotonic occlusion steps up to `64px` with corner preservation, and blends foreground/background in approximate linear light while respecting temporal hole fade-in.
- **Two-Stage Color-Guided Joint Bilateral Depth Upsampling for SuperResolution (MC `26.3 – 26.4.1` Vulkan)**:
  - Eliminates 2×2 block depth cliffs and shallow-angle stair-stepping when combining 6DoF Frame Warp with scaled SuperResolution rendering (e.g., `0.50x` DLSS / FSR / XeSS);
  - Compactly captures scaled world depth and Iris hand bits in `onAfterLevelRender` (`CAPTURE_SR_RAW_GLSL`), then runs color-guided joint bilateral reconstruction in `onAfterWorldPostEffects` (`CAPTURE_SR_GUIDED_GLSL`) against the upscaled world color: continuous surfaces use zero-color-tap Reversed-Z bilinear depth, while silhouette discontinuities select discrete depth layers via uncontaminated outer-quarter guide samples and apply same-layer interpolation to align depth silhouettes back to 1px high-resolution edges.

### Verification
- Expanded headless validation test `N9d` to compile and validate SPIR-V across all 9 Frame Warp Vulkan Compute Shaders.
