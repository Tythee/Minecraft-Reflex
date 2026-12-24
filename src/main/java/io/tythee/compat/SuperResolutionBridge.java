package io.tythee.compat;

import io.tythee.ReflexClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * SuperResolution（{@code io.homo.superresolution}）零编译依赖运行时兼容桥接层（纯 Java 8，全版本通用）。
 *
 * <p>职责与协同策略（均可在无头单元测试中通过 {@link #setTestOverride(Snapshot)} 精确覆盖验证）：</p>
 * <ol>
 *   <li><b>低延迟与帧步调让位</b>：当 SuperResolution 自身启用了低延迟后端（NVIDIA Reflex / AMD Anti-Lag /
 *       Streamline Reflex）或帧生成（DLSS-G / Wisteria 等）时，Reflex 自动让出原厂低延迟 API 与软件帧首休眠，
 *       保持被动观测与 F3 遥测，杜绝双重休眠、双重锁帧与驱动状态机碰撞；</li>
 *   <li><b>Frame Warp 协同门控</b>：当 SuperResolution 帧生成激活时自动旁路 Frame Warp，避免二次重投影
 *       或破坏 {@code hudlessColor/finalColor} 捕获对齐；当仅启用 SuperResolution 超分（无帧生成）时，
 *       允许 Frame Warp 正常协同工作；</li>
 *   <li><b>超视场（Overscan）自动退让</b>：SuperResolution 依据窗口尺寸而非 {@code mainRenderTarget}
 *       计算 {@code SR_SCREEN_WIDTH/HEIGHT} 与缩放视口，因此在 SR 超分或 Vulkan 呈现激活期间自动暂停 Overscan；</li>
 *   <li><b>Iris Vulkan {@code shader_compat} 缩放深度子区域适配</b>：查询 SR 活跃深度区域 {@code [x, y, w, h]}
 *       （优先读取 {@code IrisShaderCompatUpscaleDispatcher.depthTexture.getResolvedRegion()}，回退
 *       {@code SuperResolutionAPI.getRenderWidth()/getRenderHeight()}），使 6DoF 深度采样与手部抠图对齐超分后的全屏颜色；</li>
 *   <li><b>Vulkan 队列外部同步协同</b>：反射桥接 {@code io.homo.superresolution.core.graphics.vulkan.VulkanQueue#submissionLock(VkQueue)}，
 *       在共享队列路径下严格遵循 {@code VulkanQueueLock -> SR submissionLock} 的一致加锁顺序。</li>
 * </ol>
 */
public final class SuperResolutionBridge {
    /** 不可变单帧兼容快照（无锁读、热路径零分配）。 */
    public static final class Snapshot {
        public static final Snapshot ABSENT = new Snapshot(
                false, false, false, false, false, false, false,
                null, null, 0, 0, 0, 0, 1.0f);

        public final boolean modPresent;
        public final boolean upscaleActive;
        public final boolean shaderCompatUpscaleActive;
        public final boolean vulkanPresentationRequested;
        public final boolean vulkanPresentationActive;
        public final boolean lowLatencyActive;
        public final boolean frameGenActive;
        public final String lowLatencyModeId;
        public final String frameGenBackendId;
        public final int renderWidth;
        public final int renderHeight;
        public final int screenWidth;
        public final int screenHeight;
        public final float renderScaleFactor;

        public Snapshot(
                boolean modPresent,
                boolean upscaleActive,
                boolean shaderCompatUpscaleActive,
                boolean vulkanPresentationRequested,
                boolean vulkanPresentationActive,
                boolean lowLatencyActive,
                boolean frameGenActive,
                String lowLatencyModeId,
                String frameGenBackendId,
                int renderWidth,
                int renderHeight,
                int screenWidth,
                int screenHeight,
                float renderScaleFactor) {
            this.modPresent = modPresent;
            this.upscaleActive = upscaleActive;
            this.shaderCompatUpscaleActive = shaderCompatUpscaleActive;
            this.vulkanPresentationRequested = vulkanPresentationRequested;
            this.vulkanPresentationActive = vulkanPresentationActive;
            this.lowLatencyActive = lowLatencyActive;
            this.frameGenActive = frameGenActive;
            this.lowLatencyModeId = lowLatencyModeId;
            this.frameGenBackendId = frameGenBackendId;
            this.renderWidth = renderWidth;
            this.renderHeight = renderHeight;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.renderScaleFactor = renderScaleFactor;
        }

        /** 兼容 13 参便利构造（vulkanPresentationRequested 默认与 active 一致）。 */
        public Snapshot(
                boolean modPresent,
                boolean upscaleActive,
                boolean shaderCompatUpscaleActive,
                boolean vulkanPresentationActive,
                boolean lowLatencyActive,
                boolean frameGenActive,
                String lowLatencyModeId,
                String frameGenBackendId,
                int renderWidth,
                int renderHeight,
                int screenWidth,
                int screenHeight,
                float renderScaleFactor) {
            this(modPresent, upscaleActive, shaderCompatUpscaleActive,
                    vulkanPresentationActive, vulkanPresentationActive,
                    lowLatencyActive, frameGenActive,
                    lowLatencyModeId, frameGenBackendId,
                    renderWidth, renderHeight, screenWidth, screenHeight, renderScaleFactor);
        }

        public boolean isScaledRenderActive() {
            return modPresent && (upscaleActive || shaderCompatUpscaleActive)
                    && renderWidth > 0 && renderHeight > 0
                    && screenWidth > 0 && screenHeight > 0
                    && (renderWidth < screenWidth || renderHeight < screenHeight);
        }
    }

    private static volatile boolean initialized = false;
    private static volatile boolean srPresent = false;

    // SuperResolutionConfig
    private static Method mCfgIsEnableUpscale = null;
    private static Method mCfgIsEnableUpscaleOriginal = null;
    private static Method mCfgGetRenderScaleFactor = null;

    // SuperResolutionAPI
    private static Method mApiGetRenderWidth = null;
    private static Method mApiGetRenderHeight = null;
    private static Method mApiGetScreenWidth = null;
    private static Method mApiGetScreenHeight = null;

    // PresentationBackendManager
    private static Method mPresIsVulkanRequested = null;
    private static Method mPresIsVulkanAvailable = null;

    // LowLatency
    private static Method mLlIsAvailable = null;
    private static Method mLlProvider = null;
    private static Method mLlModeId = null;
    private static Method mLlMode = null;
    private static Method mLlDescGetId = null;

    // FrameGeneration
    private static Method mFgIsEnabled = null;
    private static Method mFgActiveId = null;

    // IrisShaderCompatUtils & IrisShaderCompatUpscaleDispatcher (可选，仅安装 Iris 时存在)
    private static Method mCompatIsUpscaleEnabledForPack = null;
    private static Field fCompatDepthTexture = null;
    private static Method mCompatTexGetResolvedRegion = null;

    // VulkanQueue.submissionLock(VkQueue) (可选，仅 26.3+ Vulkan 存在)
    private static Method mVkQueueSubmissionLock = null;

    private static volatile Snapshot currentSnapshot = Snapshot.ABSENT;
    private static volatile Snapshot testOverride = null;
    private static volatile int[] testDepthRegionOverride = null;

    private SuperResolutionBridge() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (SuperResolutionBridge.class) {
            if (initialized) {
                return;
            }
            try {
                Class<?> cfgCls = Class.forName("io.homo.superresolution.common.config.SuperResolutionConfig");
                mCfgIsEnableUpscale = findStaticMethod(cfgCls, "isEnableUpscale");
                mCfgIsEnableUpscaleOriginal = findStaticMethod(cfgCls, "isEnableUpscaleOriginal");
                mCfgGetRenderScaleFactor = findStaticMethod(cfgCls, "getRenderScaleFactor");

                Class<?> apiCls = findClass("io.homo.superresolution.api.SuperResolutionAPI");
                if (apiCls != null) {
                    mApiGetRenderWidth = findStaticMethod(apiCls, "getRenderWidth");
                    mApiGetRenderHeight = findStaticMethod(apiCls, "getRenderHeight");
                    mApiGetScreenWidth = findStaticMethod(apiCls, "getScreenWidth");
                    mApiGetScreenHeight = findStaticMethod(apiCls, "getScreenHeight");
                }

                Class<?> presCls = findClass("io.homo.superresolution.common.presentation.PresentationBackendManager");
                if (presCls != null) {
                    mPresIsVulkanRequested = findStaticMethod(presCls, "isVulkanPresentationRequested");
                    mPresIsVulkanAvailable = findStaticMethod(presCls, "isVulkanPresentationAvailable");
                }

                Class<?> llCls = findClass("io.homo.superresolution.common.lowlatency.LowLatency");
                if (llCls != null) {
                    mLlIsAvailable = findStaticMethod(llCls, "isAvailable");
                    mLlProvider = findStaticMethod(llCls, "lowLatency");
                    mLlModeId = findStaticMethod(llCls, "modeId");
                    mLlMode = findStaticMethod(llCls, "mode");
                }
                Class<?> llDescCls = findClass("io.homo.superresolution.api.registry.lowlatency.LowLatencyDescription");
                if (llDescCls != null) {
                    mLlDescGetId = findMethod(llDescCls, "getId");
                }

                Class<?> fgCls = findClass("io.homo.superresolution.common.framegeneration.FrameGeneration");
                if (fgCls != null) {
                    mFgIsEnabled = findStaticMethod(fgCls, "isFrameGenerationEnabled");
                    mFgActiveId = findStaticMethod(fgCls, "activeId");
                }

                Class<?> compatUtilsCls = findClass("io.homo.superresolution.shadercompat.IrisShaderCompatUtils");
                if (compatUtilsCls != null) {
                    mCompatIsUpscaleEnabledForPack = findStaticMethod(compatUtilsCls, "isUpscaleEnabledForPack");
                }

                Class<?> compatDispCls = findClass("io.homo.superresolution.shadercompat.IrisShaderCompatUpscaleDispatcher");
                if (compatDispCls != null) {
                    fCompatDepthTexture = findField(compatDispCls, "depthTexture");
                }

                Class<?> compatTexCls = findClass(
                        "io.homo.superresolution.common.minecraft.handler.shadercompat.ShaderCompatTextureInfo");
                if (compatTexCls != null) {
                    mCompatTexGetResolvedRegion = findMethod(compatTexCls, "getResolvedRegion");
                }

                Class<?> srVkQueueCls = findClass("io.homo.superresolution.core.graphics.vulkan.VulkanQueue");
                Class<?> lwjglVkQueueCls = findClass("org.lwjgl.vulkan.VkQueue");
                if (srVkQueueCls != null && lwjglVkQueueCls != null) {
                    mVkQueueSubmissionLock = findStaticMethod(srVkQueueCls, "submissionLock", lwjglVkQueueCls);
                }

                srPresent = true;
                ReflexClient.LOGGER.info(
                        "[Reflex Compat] 已探测到 SuperResolution，已启用低延迟让位、视口/超视场协同与深度子区域适配");
            } catch (ClassNotFoundException ignored) {
                srPresent = false;
            } catch (Throwable t) {
                srPresent = false;
                ReflexClient.LOGGER.warn("[Reflex Compat] SuperResolution 兼容桥初始化失败，已按独立模式运行: {}", t.toString());
            } finally {
                initialized = true;
            }
        }
    }

    private static Class<?> findClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findStaticMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 单元测试覆盖入口（传入 null 恢复真实探测状态）。 */
    public static void setTestOverride(Snapshot override) {
        testOverride = override;
        if (override == null) {
            testDepthRegionOverride = null;
        }
    }

    /** 单元测试覆盖 SR 活跃深度区域（长度 >= 4: [x, y, w, h]；传 null 清除）。 */
    public static void setTestDepthRegionOverride(int[] region) {
        testDepthRegionOverride = (region != null && region.length >= 4)
                ? new int[]{region[0], region[1], region[2], region[3]}
                : null;
    }

    /** 每帧起点刷新一次 SuperResolution 运行态快照（未安装 SR 时零反射开销）。 */
    public static void refresh() {
        if (testOverride != null) {
            return;
        }
        ensureInitialized();
        if (!srPresent) {
            if (currentSnapshot != Snapshot.ABSENT) {
                currentSnapshot = Snapshot.ABSENT;
            }
            return;
        }

        boolean upscale = invokeBool(mCfgIsEnableUpscale, false)
                || invokeBool(mCfgIsEnableUpscaleOriginal, false);
        float scaleFactor = invokeFloat(mCfgGetRenderScaleFactor, 1.0f);
        if (!Float.isFinite(scaleFactor) || scaleFactor <= 0.0f) {
            scaleFactor = 1.0f;
        }

        boolean compatUpscale = invokeBool(mCompatIsUpscaleEnabledForPack, false);

        int renderW = invokeInt(mApiGetRenderWidth, 0);
        int renderH = invokeInt(mApiGetRenderHeight, 0);
        int screenW = invokeInt(mApiGetScreenWidth, 0);
        int screenH = invokeInt(mApiGetScreenHeight, 0);

        boolean vkPresReq = invokeBool(mPresIsVulkanRequested, false);
        boolean vkPresAvail = invokeBool(mPresIsVulkanAvailable, false);
        boolean vkPresActive = vkPresReq && vkPresAvail;

        boolean fgActive = invokeBool(mFgIsEnabled, false);
        String fgId = invokeString(mFgActiveId, null);
        if (fgId != null && fgId.isEmpty()) {
            fgId = null;
        }

        boolean llAvail = invokeBool(mLlIsAvailable, false);
        Object llProvider = invokeObj(mLlProvider);
        String llModeId = invokeString(mLlModeId, null);
        if (llModeId == null && mLlMode != null && mLlDescGetId != null) {
            Object modeObj = invokeObj(mLlMode);
            if (modeObj != null) {
                try {
                    Object idVal = mLlDescGetId.invoke(modeObj);
                    if (idVal instanceof String) {
                        llModeId = (String) idVal;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        boolean llConfigured = llModeId != null && !llModeId.isEmpty() && !"superresolution:none".equals(llModeId);
        boolean llActive = (llProvider != null) || (llAvail && llConfigured);

        Snapshot prev = currentSnapshot;
        if (prev != null
                && prev.modPresent
                && prev.upscaleActive == upscale
                && prev.shaderCompatUpscaleActive == compatUpscale
                && prev.vulkanPresentationRequested == vkPresReq
                && prev.vulkanPresentationActive == vkPresActive
                && prev.lowLatencyActive == llActive
                && prev.frameGenActive == fgActive
                && prev.renderWidth == renderW
                && prev.renderHeight == renderH
                && prev.screenWidth == screenW
                && prev.screenHeight == screenH
                && Float.compare(prev.renderScaleFactor, scaleFactor) == 0
                && strEquals(prev.lowLatencyModeId, llModeId)
                && strEquals(prev.frameGenBackendId, fgId)) {
            return;
        }

        currentSnapshot = new Snapshot(
                true,
                upscale,
                compatUpscale,
                vkPresReq,
                vkPresActive,
                llActive,
                fgActive,
                llModeId,
                fgId,
                renderW,
                renderH,
                screenW,
                screenH,
                scaleFactor);
    }

    public static Snapshot getSnapshot() {
        Snapshot ov = testOverride;
        return (ov != null) ? ov : currentSnapshot;
    }

    public static boolean isPresent() {
        Snapshot ov = testOverride;
        if (ov != null) {
            return ov.modPresent;
        }
        ensureInitialized();
        return srPresent;
    }

    /**
     * 设备创建期查询 SR 是否请求了 Vulkan 呈现后端（用于提前决定是否跳过 Reflex 额外专用队列预留）。
     * 该配置在 SR 中为重启生效项，可在主循环尚未开始前直接查询。
     */
    public static boolean isVulkanPresentationRequestedAtStartup() {
        Snapshot ov = testOverride;
        if (ov != null) {
            return ov.modPresent && ov.vulkanPresentationRequested;
        }
        ensureInitialized();
        if (!srPresent) {
            return false;
        }
        return invokeBool(mPresIsVulkanRequested, false);
    }

    public static boolean isVulkanPresentationActive() {
        Snapshot s = getSnapshot();
        return s.modPresent && (s.vulkanPresentationActive || s.vulkanPresentationRequested);
    }

    public static boolean isLowLatencyActive() {
        Snapshot s = getSnapshot();
        return s.modPresent && s.lowLatencyActive;
    }

    public static boolean isFrameGenerationActive() {
        Snapshot s = getSnapshot();
        return s.modPresent && s.frameGenActive;
    }

    /** 当前是否应由 SuperResolution 接管低延迟休眠与帧步调（Reflex 退回被动观测）。 */
    public static boolean shouldYieldLatencyPacing() {
        Snapshot s = getSnapshot();
        return s.modPresent && (s.lowLatencyActive || s.frameGenActive);
    }

    /** 返回低延迟让位原因标签（供 Internals 与睡眠诊断使用）；未让位返回 null。 */
    public static String getLatencyYieldReason() {
        Snapshot s = getSnapshot();
        if (!s.modPresent) {
            return null;
        }
        if (s.frameGenActive) {
            return "sr-framegen";
        }
        if (s.lowLatencyActive) {
            return "sr-lowlatency";
        }
        return null;
    }

    /** 当前是否应旁路 Frame Warp（SR 帧生成激活时由 SR 接管插帧呈现）。 */
    public static boolean shouldBypassFrameWarp() {
        Snapshot s = getSnapshot();
        return s.modPresent && s.frameGenActive;
    }

    /** 当前是否应自动暂停 Frame Warp 超视场（避免与 SR 窗口级视口尺寸假设冲突）。 */
    public static boolean shouldDisableOverscan() {
        Snapshot s = getSnapshot();
        return s.modPresent
                && (s.upscaleActive
                        || s.shaderCompatUpscaleActive
                        || s.vulkanPresentationRequested
                        || s.vulkanPresentationActive
                        || s.frameGenActive);
    }

    /**
     * 解析当前帧在深度纹理上的有效几何子区域 {@code [rx, ry, rw, rh]}（供 MC 26.3+ {@code CAPTURE_MASK_GLSL} 使用）。
     *
     * <p>优先读取 SR {@code IrisShaderCompatUpscaleDispatcher.depthTexture.getResolvedRegion()}；
     * 若不可用但 SR 缩放渲染已激活，则回退为 {@code [0, 0, renderWidth, renderHeight]}；
     * 若未处于缩放渲染或区域非法，则返回 {@code false}（调用方按 1:1 全图 {@code [0, 0, depthW, depthH]} 采样）。</p>
     *
     * @param mainDepthW 主深度纹理实际宽
     * @param mainDepthH 主深度纹理实际高
     * @param colorW     已超分输出的世界颜色宽（通常等于屏幕宽）
     * @param colorH     已超分输出的世界颜色高（通常等于屏幕高）
     * @param outRegion  长度 >= 4 输出数组：{@code [rx, ry, rw, rh]}
     * @return {@code true} 表示写入了与全屏颜色不同的缩放深度子区域；{@code false} 表示 1:1 无需重映射
     */
    public static boolean resolveActiveDepthRegion(
            int mainDepthW,
            int mainDepthH,
            int colorW,
            int colorH,
            int[] outRegion) {
        if (outRegion == null || outRegion.length < 4 || mainDepthW <= 0 || mainDepthH <= 0
                || colorW <= 0 || colorH <= 0) {
            return false;
        }
        int[] testReg = testDepthRegionOverride;
        if (testReg != null) {
            return acceptRegionIfScaled(
                    testReg[0], testReg[1], testReg[2], testReg[3],
                    mainDepthW, mainDepthH, colorW, colorH, outRegion);
        }

        Snapshot s = getSnapshot();
        if (!s.modPresent) {
            return false;
        }

        // 1) 优先从 IrisShaderCompatUpscaleDispatcher.depthTexture 读取 SR 权威解析区域
        if (testOverride == null && fCompatDepthTexture != null && mCompatTexGetResolvedRegion != null) {
            try {
                Object depthInfo = fCompatDepthTexture.get(null);
                if (depthInfo != null) {
                    Object regObj = mCompatTexGetResolvedRegion.invoke(depthInfo);
                    if (regObj instanceof int[]) {
                        int[] reg = (int[]) regObj;
                        if (reg.length >= 4
                                && acceptRegionIfScaled(
                                        reg[0], reg[1], reg[2], reg[3],
                                        mainDepthW, mainDepthH, colorW, colorH, outRegion)) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 2) 回退：SR 缩放渲染激活且 renderSize < colorSize
        if (s.isScaledRenderActive() && s.renderWidth <= mainDepthW && s.renderHeight <= mainDepthH) {
            return acceptRegionIfScaled(
                    0, 0, s.renderWidth, s.renderHeight,
                    mainDepthW, mainDepthH, colorW, colorH, outRegion);
        }

        // 3) 物理深度纹理本身被缩放为 renderSize（尺寸小于 colorW x colorH）
        if ((s.upscaleActive || s.shaderCompatUpscaleActive)
                && (mainDepthW != colorW || mainDepthH != colorH)) {
            return acceptRegionIfScaled(
                    0, 0, mainDepthW, mainDepthH,
                    mainDepthW, mainDepthH, colorW, colorH, outRegion);
        }

        return false;
    }

    private static boolean acceptRegionIfScaled(
            int rx, int ry, int rw, int rh,
            int texW, int texH, int colorW, int colorH,
            int[] outRegion) {
        if (rx < 0 || ry < 0 || rw <= 0 || rh <= 0) {
            return false;
        }
        if ((long) rx + (long) rw > texW || (long) ry + (long) rh > texH) {
            return false;
        }
        if (rx == 0 && ry == 0 && rw == colorW && rh == colorH) {
            return false;
        }
        outRegion[0] = rx;
        outRegion[1] = ry;
        outRegion[2] = rw;
        outRegion[3] = rh;
        return true;
    }

    /**
     * 获取 SuperResolution 为指定 LWJGL {@code VkQueue} 维护的外部同步监视器对象；
     * 未安装 SR 或非 26.3+ Vulkan 环境时返回 {@code null}。
     */
    public static Object getVulkanQueueSubmissionLock(Object vkQueue) {
        if (vkQueue == null || testOverride != null) {
            return null;
        }
        ensureInitialized();
        Method m = mVkQueueSubmissionLock;
        if (!srPresent || m == null) {
            return null;
        }
        try {
            return m.invoke(null, vkQueue);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** F3 面板状态提示行（仅当发生兼容让位或协同调整时返回非 null）。 */
    public static String getStatusNoticeForF3() {
        Snapshot s = getSnapshot();
        if (!s.modPresent) {
            return null;
        }
        if (s.frameGenActive) {
            return "§6[Reflex Compat] §e已协同让位 SuperResolution 帧生成 §7(低延迟与 Frame Warp 已自动暂停)";
        }
        if (s.lowLatencyActive) {
            return "§6[Reflex Compat] §e已协同让位 SuperResolution 低延迟模式 §7(避免双重休眠与限帧)";
        }
        return null;
    }

    /** 诊断日志 Internals 附加字段；未安装 SR 时返回 null。 */
    public static String getInternalsSuffix() {
        Snapshot s = getSnapshot();
        if (!s.modPresent) {
            return null;
        }
        return String.format(Locale.ROOT,
                "sr{up:%s compat:%s scale:%.2f %dx%d->%dx%d vkPres:%s ll:%s fg:%s}",
                s.upscaleActive ? "on" : "off",
                s.shaderCompatUpscaleActive ? "on" : "off",
                s.renderScaleFactor,
                s.renderWidth, s.renderHeight,
                s.screenWidth, s.screenHeight,
                s.vulkanPresentationActive ? "on" : (s.vulkanPresentationRequested ? "req" : "off"),
                s.lowLatencyActive ? "on" : "off",
                s.frameGenActive ? (s.frameGenBackendId != null ? s.frameGenBackendId : "on") : "off");
    }

    private static boolean invokeBool(Method m, boolean def) {
        if (m == null) {
            return def;
        }
        try {
            Object v = m.invoke(null);
            return (v instanceof Boolean) ? (Boolean) v : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int invokeInt(Method m, int def) {
        if (m == null) {
            return def;
        }
        try {
            Object v = m.invoke(null);
            return (v instanceof Number) ? ((Number) v).intValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static float invokeFloat(Method m, float def) {
        if (m == null) {
            return def;
        }
        try {
            Object v = m.invoke(null);
            return (v instanceof Number) ? ((Number) v).floatValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String invokeString(Method m, String def) {
        if (m == null) {
            return def;
        }
        try {
            Object v = m.invoke(null);
            return (v instanceof String) ? (String) v : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static Object invokeObj(Method m) {
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean strEquals(String a, String b) {
        return (a == null) ? (b == null) : a.equals(b);
    }
}