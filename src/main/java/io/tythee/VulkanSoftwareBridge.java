package io.tythee;

import io.tythee.config.ModConfig;

/**
 * Vulkan 通用软件增强桥接层（纯 Java 8，零 Vulkan 依赖）。
 *
 * <p>与 {@link NativeLatencyBridge}（仅面向 NVIDIA / AMD 私有抗延迟扩展）分离：
 * 只要 26.2+ 运行在任意 Vulkan 设备（NVIDIA / AMD / Intel）上，即由 {@code VulkanLatencyManager} 注册，
 * 为软件帧对齐调度器提供两项跨厂商通用的 Vulkan 底层能力：
 *   1) {@code VK_KHR_present_wait} / {@code VK_KHR_present_wait2} 固定 V-Sync 队列深度控制与自动退让；
 *   2) {@code VulkanCommandEncoder#submitSemaphore}（Timeline Semaphore）硬件中断唤醒替代 1ms 轮询。</p>
 */
public final class VulkanSoftwareBridge {
    /** Timeline Semaphore 等待返回码。 */
    public static final int SEM_WAIT_UNAVAILABLE = -1;
    public static final int SEM_WAIT_TIMEOUT = 0;
    public static final int SEM_WAIT_SIGNALED = 1;

    public interface Hooks {
        /** 通知当前帧编号（即使无原厂后端或强制软件模式，也要同步给 Swapchain PresentID 挂载逻辑）。 */
        void onSoftwareFrameStart(long frameId);

        /**
         * 在软件调度器帧首执行 {@code VK_KHR_present_wait} 并行深度 2 队列上限保护（仅 FIFO / FIFO_RELAXED 下生效）。
         *
         * @return 实际等待耗时（纳秒）；{@code < 0} 表示当前不需要/不可用（非 FIFO、窗口最小化、扩展不支持或已熔断）
         */
        long waitForPresentIfNeeded(
                long nextFrameId,
                double refreshRateHz,
                boolean windowIconified,
                int depthCeiling);

        /** 当前 Vulkan Swapchain 是否处于固定刷新率垂直同步模式（FIFO / FIFO_RELAXED 且非 DXGI 表面）。 */
        boolean isFixedVsyncActive();

        /**
         * 利用 {@code VulkanCommandEncoder#submitSemaphore} 等待指定提交完成或到达超时预算。
         *
         * @return {@link #SEM_WAIT_SIGNALED} / {@link #SEM_WAIT_TIMEOUT} / {@link #SEM_WAIT_UNAVAILABLE}
         */
        int waitForSubmitCompletion(long targetSubmitIndex, long timeoutNs);

        /** 当前是否支持 Timeline Semaphore 中断唤醒。 */
        boolean isSubmitSemaphoreWaitAvailable();

        /** F3 面板状态角标（如 "VSync-1" / "VSync-2"）；当前未激活或非 FIFO 时返回 null。 */
        String getPresentWaitBadgeForF3();

        /** F3 面板软件增强异常提示（如 present_wait 连续超时熔断）；正常返回 null。 */
        String getSoftwareStatusNoticeForF3();

        /** 诊断日志 Internals 附加信息；无内容时返回 null。 */
        String getInternalsSuffix();

        /**
         * 通知同步帧的硬件 GPU 完成时刻（System.nanoTime 域），供 {@code PresentWaitObserver}
         * 与该帧的 {@code vkWaitForPresentKHR} 上屏时刻配对计算真实等 VSync 延迟。
         */
        default void onFrameGpuDone(long frameId, long gpuDoneSystemNs) {
        }

        /**
         * 返回当前 Swapchain 上已提交的最大 {@code presentId}，用于保证跨模式切换后
         * {@code ReflexScheduler.currentFrameId} 严格单调递增，避免违反 {@code VK_KHR_present_id} 规范。
         */
        default long getLastSwapchainPresentId() {
            return 0L;
        }
    }

    private static volatile Hooks activeHooks = null;

    private VulkanSoftwareBridge() {
    }

    public static void register(Hooks hooks) {
        activeHooks = hooks;
    }

    public static void unregister(Hooks hooks) {
        if (activeHooks == hooks) {
            activeHooks = null;
        }
    }

    public static void onSoftwareFrameStart(long frameId) {
        Hooks h = activeHooks;
        if (h != null) {
            h.onSoftwareFrameStart(frameId);
        }
    }

    public static long waitForPresentIfNeeded(
            long nextFrameId,
            double refreshRateHz,
            boolean windowIconified,
            int depthCeiling) {
        Hooks h = activeHooks;
        if (h == null || !ModConfig.INSTANCE.isVulkanPresentWait()) {
            return -1L;
        }
        return h.waitForPresentIfNeeded(nextFrameId, refreshRateHz, windowIconified, depthCeiling);
    }

    public static boolean isFixedVsyncActive() {
        Hooks h = activeHooks;
        return h != null && h.isFixedVsyncActive();
    }

    public static boolean isSubmitSemaphoreWaitAvailable() {
        Hooks h = activeHooks;
        return h != null && ModConfig.INSTANCE.isVulkanSemaphoreWait() && h.isSubmitSemaphoreWaitAvailable();
    }

    public static int waitForSubmitCompletion(long targetSubmitIndex, long timeoutNs) {
        Hooks h = activeHooks;
        if (h == null || !ModConfig.INSTANCE.isVulkanSemaphoreWait() || targetSubmitIndex <= 0L || timeoutNs <= 0L) {
            return SEM_WAIT_UNAVAILABLE;
        }
        return h.waitForSubmitCompletion(targetSubmitIndex, timeoutNs);
    }

    public static String getPresentWaitBadgeForF3() {
        Hooks h = activeHooks;
        if (h == null || !ModConfig.INSTANCE.isVulkanPresentWait()) {
            return null;
        }
        return h.getPresentWaitBadgeForF3();
    }

    public static String getStatusNoticeForF3() {
        Hooks h = activeHooks;
        return (h != null) ? h.getSoftwareStatusNoticeForF3() : null;
    }

    public static String getInternalsSuffix() {
        Hooks h = activeHooks;
        return (h != null) ? h.getInternalsSuffix() : null;
    }

    public static void onFrameGpuDone(long frameId, long gpuDoneSystemNs) {
        Hooks h = activeHooks;
        if (h != null && frameId > 0L && gpuDoneSystemNs > 0L) {
            h.onFrameGpuDone(frameId, gpuDoneSystemNs);
        }
    }

    public static long getLastSwapchainPresentId() {
        Hooks h = activeHooks;
        return (h != null) ? h.getLastSwapchainPresentId() : 0L;
    }
}