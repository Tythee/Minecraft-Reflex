package io.tythee.compat;

import io.tythee.ReflexClient;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * GGTU / NeoGGTU（{@code com.maxim.resolutionscaler} / {@code neoggtu.resolutionscaler}）零编译依赖运行时兼容桥接层
 * （纯 Java 8，全版本通用，覆盖 Fabric / NeoForge / Forge 1.16.5–26.4）。
 *
 * <p>职责与协同策略（均可在无头单元测试中通过 {@link #setTestOverride(Snapshot)} 精确覆盖验证）：</p>
 * <ol>
 *   <li><b>仅插帧让位、单超分共存</b>：GGTU 仅在开启帧生成（Frame Generation）时才激活自身的刷新率网格后置休眠
 *       （{@code FramePacer}）与 Render Pass 级队列限流（{@code FrameThrottle}）；仅启用 GGTU 超分（关闭插帧）时，
 *       Reflex 保持全功能低延迟调度运行；当 GGTU 帧生成处于活跃状态时，Reflex 自动让出软件帧首休眠与原厂低延迟后端，
 *       保留被动观测与 F3 状态反馈，杜绝双重节拍器碰撞；</li>
 *   <li><b>原版限帧入口放行</b>：GGTU 通过 {@code FramerateLimiterMixin} 挂钩 {@code limitDisplayFPS} 窗口投放中段合成帧，
 *       在 GGTU 帧生成活跃期间强制不跳过原版限帧调用；</li>
 *   <li><b>自动禁用态识别</b>：在 MC 26.4 Vulkan 等 GGTU 自动禁用（{@code FailSafe.isTripped()} 或
 *       {@code TemporalUpscalerConfig.isBackendBlocked()}）环境下，自动判定 GGTU 未激活，Reflex 绝不误让位；</li>
 *   <li><b>未来 Vulkan 化前瞻保护</b>：预留 {@link #shouldBypassFrameWarp()} 与 {@link #shouldDisableOverscan()} 门控，
 *       若后续 GGTU 扩展 Vulkan 支持，自动旁路 Frame Warp（{@code ggtu-framegen}）并在缩放/插帧期间暂停超视场。</li>
 * </ol>
 */
public final class GgtuBridge {
    private static final String[] PACKAGE_PREFIXES = new String[] {
            "com.maxim.resolutionscaler",
            "neoggtu.resolutionscaler"
    };

    private static final String[] CONFIG_SIMPLE_NAMES = new String[] {
            "TemporalUpscalerConfig",
            "ResolutionScalerConfig"
    };

    /** 不可变单帧兼容快照（无锁读、热路径零分配）。 */
    public static final class Snapshot {
        public static final Snapshot ABSENT = new Snapshot(
                false, false, false, false, false, false,
                0, null, false, false, false, -1, -1, 1.0f);

        public final boolean modPresent;
        public final boolean backendBlocked;
        public final boolean failSafeTripped;
        public final boolean upscaleActive;
        public final boolean frameGenConfigured;
        public final boolean frameGenActive;
        public final int frameGenMultiplier;
        public final String frameGenModeName;
        public final boolean lowLatencySplitEnabled;
        public final boolean asyncPresenterActive;
        public final boolean frameThrottleActive;
        public final int renderWidth;
        public final int renderHeight;
        public final float renderScale;

        public Snapshot(
                boolean modPresent,
                boolean backendBlocked,
                boolean failSafeTripped,
                boolean upscaleActive,
                boolean frameGenConfigured,
                boolean frameGenActive,
                int frameGenMultiplier,
                String frameGenModeName,
                boolean lowLatencySplitEnabled,
                boolean asyncPresenterActive,
                boolean frameThrottleActive,
                int renderWidth,
                int renderHeight,
                float renderScale) {
            this.modPresent = modPresent;
            this.backendBlocked = backendBlocked;
            this.failSafeTripped = failSafeTripped;
            this.upscaleActive = upscaleActive;
            this.frameGenConfigured = frameGenConfigured;
            this.frameGenActive = frameGenActive;
            this.frameGenMultiplier = frameGenMultiplier;
            this.frameGenModeName = frameGenModeName;
            this.lowLatencySplitEnabled = lowLatencySplitEnabled;
            this.asyncPresenterActive = asyncPresenterActive;
            this.frameThrottleActive = frameThrottleActive;
            this.renderWidth = renderWidth;
            this.renderHeight = renderHeight;
            this.renderScale = renderScale;
        }
    }

    private static volatile boolean initialized = false;
    private static volatile boolean ggtuPresent = false;
    private static String activePackagePrefix = null;

    // TemporalUpscalerConfig / ResolutionScalerConfig
    private static Method mCfgGet = null;
    private static Method mCfgIsBackendBlocked = null;
    private static Method mCfgIsUpscalingEnabled = null;
    private static Method mCfgGetRenderScale = null;
    private static Method mCfgIsFrameGenerationEnabled = null;
    private static Method mCfgGetFrameGenMultiplier = null;
    private static Method mCfgGetFrameGenMode = null;
    private static Method mCfgIsFrameGenLowLatency = null;

    // render.FailSafe
    private static Method mFailSafeIsTripped = null;

    // render.FramePacer
    private static Method mPacerIsGenerationActive = null;
    private static Method mPacerMultiplier = null;

    // render.WorldRenderHook
    private static Method mWorldRenderWidth = null;
    private static Method mWorldRenderHeight = null;

    // render.AsyncPresenter & render.FrameThrottle
    private static Method mAsyncPresenterIsActive = null;
    private static Method mFrameThrottleIsActive = null;

    private static volatile Snapshot currentSnapshot = Snapshot.ABSENT;
    private static volatile Snapshot testOverride = null;

    private GgtuBridge() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (GgtuBridge.class) {
            if (initialized) {
                return;
            }
            try {
                Class<?> cfgCls = null;
                String matchedPrefix = null;
                for (int i = 0; i < PACKAGE_PREFIXES.length && cfgCls == null; i++) {
                    String prefix = PACKAGE_PREFIXES[i];
                    for (int j = 0; j < CONFIG_SIMPLE_NAMES.length; j++) {
                        Class<?> candidate = findClass(prefix + "." + CONFIG_SIMPLE_NAMES[j]);
                        if (candidate != null) {
                            cfgCls = candidate;
                            matchedPrefix = prefix;
                            break;
                        }
                    }
                }

                if (cfgCls == null || matchedPrefix == null) {
                    ggtuPresent = false;
                    return;
                }

                activePackagePrefix = matchedPrefix;
                mCfgGet = findStaticMethod(cfgCls, "get");
                mCfgIsBackendBlocked = findStaticMethod(cfgCls, "isBackendBlocked");
                mCfgIsUpscalingEnabled = findMethod(cfgCls, "isUpscalingEnabled");
                mCfgGetRenderScale = findMethod(cfgCls, "getRenderScale");
                mCfgIsFrameGenerationEnabled = findMethod(cfgCls, "isFrameGenerationEnabled");
                mCfgGetFrameGenMultiplier = findMethod(cfgCls, "getFrameGenMultiplier");
                mCfgGetFrameGenMode = findMethod(cfgCls, "getFrameGenMode");
                mCfgIsFrameGenLowLatency = findMethod(cfgCls, "isFrameGenLowLatency");

                Class<?> failSafeCls = findClass(matchedPrefix + ".render.FailSafe");
                if (failSafeCls != null) {
                    mFailSafeIsTripped = findStaticMethod(failSafeCls, "isTripped");
                }

                Class<?> pacerCls = findClass(matchedPrefix + ".render.FramePacer");
                if (pacerCls != null) {
                    mPacerIsGenerationActive = findStaticMethod(pacerCls, "isGenerationActive");
                    mPacerMultiplier = findStaticMethod(pacerCls, "multiplier");
                }

                Class<?> worldHookCls = findClass(matchedPrefix + ".render.WorldRenderHook");
                if (worldHookCls != null) {
                    mWorldRenderWidth = findStaticMethod(worldHookCls, "renderWidth");
                    mWorldRenderHeight = findStaticMethod(worldHookCls, "renderHeight");
                }

                Class<?> asyncPresCls = findClass(matchedPrefix + ".render.AsyncPresenter");
                if (asyncPresCls != null) {
                    mAsyncPresenterIsActive = findStaticMethod(asyncPresCls, "isActive");
                }

                Class<?> throttleCls = findClass(matchedPrefix + ".render.FrameThrottle");
                if (throttleCls != null) {
                    mFrameThrottleIsActive = findStaticMethod(throttleCls, "isActive");
                }

                ggtuPresent = (mCfgGet != null);
                if (ggtuPresent) {
                    ReflexClient.LOGGER.info(
                            "[Reflex Compat] 已探测到 GGTU ({})，已启用插帧协同让位与原版限帧放行（仅开超分时 Reflex 保持全功能运行）",
                            matchedPrefix);
                }
            } catch (Throwable t) {
                ggtuPresent = false;
                ReflexClient.LOGGER.warn("[Reflex Compat] GGTU 兼容桥初始化失败，已按独立模式运行: {}", t.toString());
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

    /** 单元测试覆盖入口（传入 null 恢复真实探测状态）。 */
    public static void setTestOverride(Snapshot override) {
        testOverride = override;
    }

    /** 每帧起点刷新一次 GGTU 运行态快照（未安装 GGTU 时零反射开销）。 */
    public static void refresh() {
        if (testOverride != null) {
            return;
        }
        ensureInitialized();
        if (!ggtuPresent) {
            if (currentSnapshot != Snapshot.ABSENT) {
                currentSnapshot = Snapshot.ABSENT;
            }
            return;
        }

        boolean backendBlocked = invokeStaticBool(mCfgIsBackendBlocked, false);
        boolean failSafeTripped = invokeStaticBool(mFailSafeIsTripped, false);
        boolean disabled = backendBlocked || failSafeTripped;

        Object cfg = invokeStaticObj(mCfgGet);
        boolean cfgUpscale = !disabled && invokeInstanceBool(mCfgIsUpscalingEnabled, cfg, false);
        float renderScale = invokeInstanceFloat(mCfgGetRenderScale, cfg, 1.0f);
        if (!Float.isFinite(renderScale) || renderScale <= 0.0f) {
            renderScale = 1.0f;
        }

        boolean cfgFgEnabled = !disabled && invokeInstanceBool(mCfgIsFrameGenerationEnabled, cfg, false);
        boolean pacerGenActive = !disabled && invokeStaticBool(mPacerIsGenerationActive, true);
        boolean fgActive = cfgFgEnabled && pacerGenActive;

        int fgMult = 0;
        if (fgActive) {
            int pacerMult = invokeStaticInt(mPacerMultiplier, 0);
            fgMult = (pacerMult > 1) ? pacerMult : invokeInstanceInt(mCfgGetFrameGenMultiplier, cfg, 2);
        }

        String fgModeName = null;
        if (cfg != null && mCfgGetFrameGenMode != null) {
            Object modeObj = invokeInstanceObj(mCfgGetFrameGenMode, cfg);
            if (modeObj != null) {
                String s = modeObj.toString();
                if (s != null && !s.isEmpty()) {
                    fgModeName = s;
                }
            }
        }

        boolean lowLatSplit = fgActive && invokeInstanceBool(mCfgIsFrameGenLowLatency, cfg, false);
        boolean asyncPres = fgActive && invokeStaticBool(mAsyncPresenterIsActive, false);
        boolean throttle = fgActive && invokeStaticBool(mFrameThrottleIsActive, false);

        int renderW = disabled ? -1 : invokeStaticInt(mWorldRenderWidth, -1);
        int renderH = disabled ? -1 : invokeStaticInt(mWorldRenderHeight, -1);

        Snapshot prev = currentSnapshot;
        if (prev != null
                && prev.modPresent
                && prev.backendBlocked == backendBlocked
                && prev.failSafeTripped == failSafeTripped
                && prev.upscaleActive == cfgUpscale
                && prev.frameGenConfigured == cfgFgEnabled
                && prev.frameGenActive == fgActive
                && prev.frameGenMultiplier == fgMult
                && strEquals(prev.frameGenModeName, fgModeName)
                && prev.lowLatencySplitEnabled == lowLatSplit
                && prev.asyncPresenterActive == asyncPres
                && prev.frameThrottleActive == throttle
                && prev.renderWidth == renderW
                && prev.renderHeight == renderH
                && Float.compare(prev.renderScale, renderScale) == 0) {
            return;
        }

        currentSnapshot = new Snapshot(
                true,
                backendBlocked,
                failSafeTripped,
                cfgUpscale,
                cfgFgEnabled,
                fgActive,
                fgMult,
                fgModeName,
                lowLatSplit,
                asyncPres,
                throttle,
                renderW,
                renderH,
                renderScale);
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
        return ggtuPresent;
    }

    public static String getDetectedPackagePrefix() {
        ensureInitialized();
        return activePackagePrefix;
    }

    public static boolean isUpscaleActive() {
        Snapshot s = getSnapshot();
        return s.modPresent && !s.backendBlocked && !s.failSafeTripped && s.upscaleActive;
    }

    public static boolean isFrameGenerationActive() {
        Snapshot s = getSnapshot();
        return s.modPresent && !s.backendBlocked && !s.failSafeTripped && s.frameGenActive;
    }

    /**
     * 当前是否应由 GGTU 接管帧步调与低延迟休眠（仅当 GGTU 帧生成实际活跃时返回 {@code true}；
     * 仅启用 GGTU 超分、或 GGTU 因 Vulkan 后端/FailSafe 处于禁用态时返回 {@code false}）。
     */
    public static boolean shouldYieldLatencyPacing() {
        return isFrameGenerationActive();
    }

    /** 返回低延迟让位原因标签（供 Internals 与睡眠诊断使用）；未让位返回 null。 */
    public static String getLatencyYieldReason() {
        return shouldYieldLatencyPacing() ? "ggtu-framegen" : null;
    }

    /** 当前是否应旁路 Frame Warp（GGTU 帧生成激活时由 GGTU 接管帧尾呈现）。 */
    public static boolean shouldBypassFrameWarp() {
        return isFrameGenerationActive();
    }

    /** 当前是否应自动暂停 Frame Warp 超视场（避免与 GGTU 世界目标尺寸假设冲突）。 */
    public static boolean shouldDisableOverscan() {
        Snapshot s = getSnapshot();
        return s.modPresent
                && !s.backendBlocked
                && !s.failSafeTripped
                && (s.upscaleActive || s.frameGenActive);
    }

    /** F3 面板状态提示行（仅当发生兼容让位时返回非 null）。 */
    public static String getStatusNoticeForF3() {
        Snapshot s = getSnapshot();
        if (!s.modPresent || s.backendBlocked || s.failSafeTripped || !s.frameGenActive) {
            return null;
        }
        String multTag = (s.frameGenMultiplier > 1) ? (" x" + s.frameGenMultiplier) : "";
        return "§6[Reflex Compat] §e已协同让位 GGTU 帧生成" + multTag + " §7(低延迟、限帧与重投影已自动让位)";
    }

    /** 诊断日志 Internals 附加字段；未安装 GGTU 时返回 null。 */
    public static String getInternalsSuffix() {
        Snapshot s = getSnapshot();
        if (!s.modPresent) {
            return null;
        }
        if (s.backendBlocked) {
            return "ggtu{disabled:backend}";
        }
        if (s.failSafeTripped) {
            return "ggtu{disabled:failsafe}";
        }
        String fgTag;
        if (s.frameGenActive) {
            fgTag = (s.frameGenMultiplier > 1) ? ("x" + s.frameGenMultiplier) : "on";
        } else if (s.frameGenConfigured) {
            fgTag = "bypassed";
        } else {
            fgTag = "off";
        }
        String sizeTag = (s.renderWidth > 0 && s.renderHeight > 0)
                ? (s.renderWidth + "x" + s.renderHeight)
                : "native";
        return String.format(Locale.ROOT,
                "ggtu{up:%s scale:%.2f %s fg:%s ll:%s ap:%s thr:%s}",
                s.upscaleActive ? "on" : "off",
                s.renderScale,
                sizeTag,
                fgTag,
                s.lowLatencySplitEnabled ? "on" : "off",
                s.asyncPresenterActive ? "on" : "off",
                s.frameThrottleActive ? "on" : "off");
    }

    private static boolean invokeStaticBool(Method m, boolean def) {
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

    private static int invokeStaticInt(Method m, int def) {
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

    private static Object invokeStaticObj(Method m) {
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeInstanceBool(Method m, Object target, boolean def) {
        if (m == null || target == null) {
            return def;
        }
        try {
            Object v = m.invoke(target);
            return (v instanceof Boolean) ? (Boolean) v : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int invokeInstanceInt(Method m, Object target, int def) {
        if (m == null || target == null) {
            return def;
        }
        try {
            Object v = m.invoke(target);
            return (v instanceof Number) ? ((Number) v).intValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static float invokeInstanceFloat(Method m, Object target, float def) {
        if (m == null || target == null) {
            return def;
        }
        try {
            Object v = m.invoke(target);
            return (v instanceof Number) ? ((Number) v).floatValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static Object invokeInstanceObj(Method m, Object target) {
        if (m == null || target == null) {
            return null;
        }
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean strEquals(String a, String b) {
        return (a == null) ? (b == null) : a.equals(b);
    }
}