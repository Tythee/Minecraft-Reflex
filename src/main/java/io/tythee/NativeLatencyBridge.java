package io.tythee;

import io.tythee.config.ModConfig;

/**
 * 原生图形后端低延迟桥接层（纯 Java 8 兼容，全版本零 Vulkan 依赖）。
 *
 * 26.2+ 的 Vulkan 后端在设备初始化时把 {@link Hooks} 注册到这里；
 * 26.1.2 及更早版本、OpenGL 后端或无支持硬件时 {@code hooks == null}，
 * 调度器与 F3 面板自动走纯软件路径。
 */
public final class NativeLatencyBridge {

    /** 切片式原生休眠返回值：信号量尚未就绪，调用方可先执行输入/Tick 迭代。 */
    public static final long SLICE_PENDING = Long.MIN_VALUE;

    public interface Hooks {
        /** 当前驱动是否已就绪且可供调度使用（不含 reflexEnabled 开关判断）。 */
        boolean isNativeReady();

        /**
         * 执行一帧原厂低延迟休眠（如 vkLatencySleepNV 或 vkAntiLagUpdateAMD(INPUT)）。
         *
         * @param frameId 单调递增帧编号（>= 1）
         * @return 实际休眠耗时（纳秒）；返回 {@code < 0} 表示本次未由原厂执行，应回退软件休眠
         */
        long sleep(long frameId);

        /**
         * 切片式原厂帧首休眠（供 26.4 1:1 Frame Warp 使用）：
         * 返回 {@link #SLICE_PENDING} 表示本切片超时尚未唤醒；返回 {@code >= 0} 表示唤醒完成（值为总休眠纳秒）；
         * 返回 {@code -1L} 表示未由原厂接管应回退软件。
         */
        default long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
            return sleep(frameId);
        }

        void markInputSample(long frameId);

        void markSimulationStart(long frameId);

        void markSimulationEnd(long frameId);

        void markRenderSubmitStart(long frameId);

        void markRenderSubmitEnd(long frameId);

        void markPresentStart(long frameId);

        void markPresentEnd(long frameId);

        /**
         * 拉取最新一帧已完成的原厂遥测报告（例如 NVIDIA vkGetLatencyTimingsNV）。
         * 无新报告或后端无遥测接口（如 AMD VK_AMD_anti_lag）时返回 null。
         */
        NativeFrameTimingReport pollLatestTimingReport();

        /** 配置热重载或保存时通知原生后端同步驱动侧开关/Boost/FPS 上限。 */
        void onConfigChanged();

        /** 当前原厂驱动是否已接管帧率上限步调（为 true 时跳过原版帧尾 limitDisplayFPS，避免双重锁帧）。 */
        boolean isNativeFpsCapActive();

        /** 简洁的后端标签（用于 F3 标题行），如 "NV Reflex"、"NV Reflex+Boost"、"AMD Anti-Lag 2"。 */
        String getActiveBackendLabel();

        /** F3 状态提示行（如 DXGI 回退或异常熔断提示）；正常时返回 null。 */
        String getStatusNoticeForF3();

        /** 诊断日志 Internals 行附加字段。 */
        String getInternalsTag();
    }

    private static volatile Hooks activeHooks = null;

    private NativeLatencyBridge() {
    }

    public static void register(Hooks hooks) {
        activeHooks = hooks;
    }

    public static void unregister(Hooks hooks) {
        if (activeHooks == hooks) {
            activeHooks = null;
        }
    }

    public static boolean isSoftwareForced() {
        return ModConfig.INSTANCE.isSoftwareBackendForced();
    }

    /** 当前是否由原生厂家抗延迟接管帧首休眠。 */
    private static boolean shouldYieldToExternalCompat() {
        return io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()
                || io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing();
    }

    private static String getExternalYieldReason() {
        String srYield = io.tythee.compat.SuperResolutionBridge.getLatencyYieldReason();
        if (srYield != null) {
            return srYield;
        }
        return io.tythee.compat.GgtuBridge.getLatencyYieldReason();
    }

    public static boolean isNativeSchedulingActive() {
        Hooks h = activeHooks;
        return h != null
                && ModConfig.INSTANCE.isReflexEnabled()
                && !ModConfig.INSTANCE.isSoftwareBackendForced()
                && !shouldYieldToExternalCompat()
                && h.isNativeReady();
    }

    /** 当前原厂驱动是否已接管帧率上限（为 true 时应跳过原版帧尾 limitDisplayFPS，消除双重锁帧打架）。 */
    public static boolean isNativeFpsCapActive() {
        Hooks h = activeHooks;
        return isNativeSchedulingActive()
                && ModConfig.INSTANCE.isSyncNativeFpsLimit()
                && h.isNativeFpsCapActive();
    }

    /** 当前是否存在已注册的原生后端（即使处于关闭态或回退态，仍可汇报状态）。 */
    public static boolean hasRegisteredBackend() {
        return activeHooks != null;
    }

    public static long sleep(long frameId) {
        Hooks h = activeHooks;
        if (h == null
                || !ModConfig.INSTANCE.isReflexEnabled()
                || ModConfig.INSTANCE.isSoftwareBackendForced()
                || shouldYieldToExternalCompat()) {
            return -1L;
        }
        if (!h.isNativeReady()) {
            return -1L;
        }
        return h.sleep(frameId);
    }

    public static long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
        Hooks h = activeHooks;
        if (h == null
                || !ModConfig.INSTANCE.isReflexEnabled()
                || ModConfig.INSTANCE.isSoftwareBackendForced()
                || shouldYieldToExternalCompat()) {
            return -1L;
        }
        if (!h.isNativeReady()) {
            return -1L;
        }
        return h.pollSlicedSleep(frameId, sliceTimeoutNs);
    }

    public static void markInputSample(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markInputSample(frameId);
        }
    }

    public static void markSimulationStart(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markSimulationStart(frameId);
        }
    }

    public static void markSimulationEnd(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markSimulationEnd(frameId);
        }
    }

    public static void markRenderSubmitStart(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markRenderSubmitStart(frameId);
        }
    }

    public static void markRenderSubmitEnd(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markRenderSubmitEnd(frameId);
        }
    }

    public static void markPresentStart(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markPresentStart(frameId);
        }
    }

    public static void markPresentEnd(long frameId) {
        Hooks h = activeHooks;
        if (h != null && !shouldYieldToExternalCompat() && h.isNativeReady()) {
            h.markPresentEnd(frameId);
        }
    }

    public static NativeFrameTimingReport pollLatestTimingReport() {
        Hooks h = activeHooks;
        if (h == null
                || ModConfig.INSTANCE.isSoftwareBackendForced()
                || shouldYieldToExternalCompat()
                || !h.isNativeReady()) {
            return null;
        }
        return h.pollLatestTimingReport();
    }

    public static void onConfigChanged() {
        Hooks h = activeHooks;
        if (h != null) {
            h.onConfigChanged();
        }
    }

    public static String getActiveBackendLabel() {
        Hooks h = activeHooks;
        if (h == null
                || ModConfig.INSTANCE.isSoftwareBackendForced()
                || shouldYieldToExternalCompat()
                || !h.isNativeReady()) {
            return null;
        }
        return h.getActiveBackendLabel();
    }

    public static String getStatusNoticeForF3() {
        Hooks h = activeHooks;
        if (h == null) {
            return null;
        }
        return h.getStatusNoticeForF3();
    }

    public static String getInternalsTag() {
        String extYield = getExternalYieldReason();
        if (extYield != null) {
            return "backend:yielded(" + extYield + ")";
        }
        Hooks h = activeHooks;
        if (h == null) {
            return "backend:software";
        }
        return h.getInternalsTag();
    }
}