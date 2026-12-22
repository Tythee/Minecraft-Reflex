package io.tythee;

import java.util.Locale;

/**
 * Vulkan {@code VK_KHR_present_wait} 固定刷新率 V-Sync 并行队列深度上限控制器
 * （纯 Java 8，零 Vulkan 依赖，供运行期控制与无头单元测试共用）。
 *
 * <p>设计定位（配合 {@link VBlankPacer} 并行 VBlank 对齐）：
 *   - 始终只等待 {@code N - 2}（{@code lastSubmittedPresentId - 1}），绝不串行化 CPU 与 GPU；
 *   - 正常运行时由 {@link VBlankPacer} 在上屏信号前留单侧正向安全垫唤醒本帧，{@code N - 2} 已提前呈现，
 *     此处几乎零阻塞；一旦出现突发性重载或处于无 DWM VBlank 时钟的平台（如 Linux），
 *     则作为硬顶把 Swapchain FIFO 队列深度稳稳封顶在 2 帧，杜绝 3~4 帧积压；
 *   - 超时保护与熔断：单次超时硬钳制在 {@code [50ms, 150ms]}，连续 4 次 {@code VK_TIMEOUT} 触发会话级熔断，
 *     {@code OUT_OF_DATE} / {@code SUBOPTIMAL} / {@code SURFACE_LOST} 属于正常切屏事件，不计入超时熔断。</p>
 */
public final class PresentWaitPolicy {
    public static final int MAX_CONSECUTIVE_TIMEOUTS = 4;

    public static final long MIN_TIMEOUT_NS = 50_000_000L;
    public static final long DEFAULT_TIMEOUT_NS = 100_000_000L;
    public static final long MAX_TIMEOUT_NS = 150_000_000L;
    /** 后台上屏观测器在刷新率未知/无效（<= 0 / NaN / Infinity）时的回退切片（2 × 60Hz 周期）。 */
    public static final long DEFAULT_OBSERVER_SLICE_TIMEOUT_NS = 33_333_334L;
    /** 后台观测器在无法查询 Swapchain 图像数时的保守默认图像数（常见三缓冲）。 */
    public static final int DEFAULT_SWAPCHAIN_IMAGE_COUNT = 3;
    /** 后台观测器销毁排空时在单次切片上限之上追加的 OS 调度裕量（ms）。 */
    public static final long OBSERVER_DRAIN_SCHED_MARGIN_MS = 100L;

    public enum WaitOutcome {
        SUCCESS,
        TIMEOUT,
        OUT_OF_DATE,
        ERROR
    }

    private int consecutiveTimeouts = 0;
    private boolean circuitBroken = false;
    private String circuitBreakReason = null;
    private boolean activeThisSession = false;

    public void resetForSwapchainChange() {
        // 切屏/缩放后仅保留会话级熔断态，无需保留任何切档状态
    }

    public void resetAll() {
        this.consecutiveTimeouts = 0;
        this.circuitBroken = false;
        this.circuitBreakReason = null;
        this.activeThisSession = false;
    }

    public boolean isCircuitBroken() {
        return circuitBroken;
    }

    public String getCircuitBreakReason() {
        return circuitBreakReason;
    }

    public boolean isActiveThisSession() {
        return activeThisSession;
    }

    public int getConsecutiveTimeouts() {
        return consecutiveTimeouts;
    }

    /** 根据当前刷新率计算单次 {@code vkWaitForPresentKHR} 超时保护上限（[50ms, 150ms]）。 */
    public static long computeTimeoutNs(double refreshRateHz) {
        if (refreshRateHz <= 1.0 || Double.isNaN(refreshRateHz) || Double.isInfinite(refreshRateHz)) {
            return DEFAULT_TIMEOUT_NS;
        }
        long refreshPeriodNs = Math.round(1_000_000_000.0 / refreshRateHz);
        long candidate = refreshPeriodNs * 2L;
        if (candidate < MIN_TIMEOUT_NS) {
            return MIN_TIMEOUT_NS;
        }
        return Math.min(candidate, MAX_TIMEOUT_NS);
    }

    /**
     * 计算后台上屏观测器单次 {@code vkWaitForPresentKHR} 阻塞切片时长：{@code 2 / refreshRateHz}。
     * 仅剔除数学上无意义的 {@code <= 0 / NaN / Infinity}（回退 2×60Hz），不对合法刷新率做人为区间钳制；
     * 返回值严格 {@code >= 1L}（Vulkan 规范中 {@code timeout == 0} 为非阻塞轮询）。
     */
    public static long computeObserverSliceTimeoutNs(double refreshRateHz) {
        if (!(refreshRateHz > 0.0 && Double.isFinite(refreshRateHz))) {
            return DEFAULT_OBSERVER_SLICE_TIMEOUT_NS;
        }
        double twoPeriodsNs = 2_000_000_000.0 / refreshRateHz;
        if (!Double.isFinite(twoPeriodsNs) || twoPeriodsNs >= (double) Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(1L, Math.round(twoPeriodsNs));
    }

    /**
     * 基于当前在途 {@code vkWaitForPresentKHR} 切片时长动态推导 Swapchain/Device 销毁前的排空等待上限（ms），
     * 避免硬编码毫秒值在低刷新率显示器上早于单次切片超时退出。
     */
    public static long computeObserverDrainLimitMs(long activeSliceTimeoutNs) {
        long safeSliceNs = (activeSliceTimeoutNs > 0L) ? activeSliceTimeoutNs : DEFAULT_OBSERVER_SLICE_TIMEOUT_NS;
        long sliceMs = (safeSliceNs >= Long.MAX_VALUE - 999_999L)
                ? (safeSliceNs / 1_000_000L)
                : ((safeSliceNs + 999_999L) / 1_000_000L);
        if (sliceMs >= Long.MAX_VALUE - OBSERVER_DRAIN_SCHED_MARGIN_MS) {
            return Long.MAX_VALUE;
        }
        return sliceMs + OBSERVER_DRAIN_SCHED_MARGIN_MS;
    }

    /**
     * Swapchain 图像数鸽笼判据：判断正在观测的 {@code waitingPresentId} 是否已在物理上必然离开交换链。
     * 若在 {@code waitingPresentId} 之后已有至少 {@code swapchainImageCount + 2} 帧成功完成
     * {@code vkQueuePresentKHR}，说明旧图像早已复用，此时 {@code vkWaitForPresentKHR} 仍返回超时即判定该帧卡死。
     * 该判据与帧率无关：1 FPS 或着色器编译长卡顿下不会递增 {@code latestSubmittedPresentId}，永不误丢。
     */
    public static boolean shouldDropStaleObservation(
            long waitingPresentId, long latestSubmittedPresentId, int swapchainImageCount) {
        if (waitingPresentId <= 0L || latestSubmittedPresentId <= waitingPresentId) {
            return false;
        }
        int effectiveImages = (swapchainImageCount > 0)
                ? Math.max(2, swapchainImageCount)
                : DEFAULT_SWAPCHAIN_IMAGE_COUNT;
        return (latestSubmittedPresentId - waitingPresentId) >= (effectiveImages + 2L);
    }

    private int lastDepthCeiling = 2;

    /**
     * 计算并行安全上限对应的目标 {@code presentId}（绝不等待 {@code N - 1}，保证 CPU 与 GPU 流水线并行）：
     *   - {@code depthCeiling == 2}（默认/无 VBlank 时钟回退）：等待 {@code N - 2}（{@code lastSubmittedPresentId - 1}）；
     *   - {@code depthCeiling == 3}（{@link VBlankPacer} 接管精准上屏对齐时）：等待 {@code N - 3}（{@code lastSubmittedPresentId - 2}），
     *     防止 Windows DWM 约 1.8 VBlank 的 present_wait 信号延迟提前阻塞并行唤醒，同时仍兜底拦截 3+ 帧积压。
     */
    public long selectTargetPresentId(long lastSubmittedPresentId, int depthCeiling) {
        int clamped = Math.max(2, Math.min(3, depthCeiling));
        this.lastDepthCeiling = clamped;
        long lag = clamped - 1L;
        if (circuitBroken || lastSubmittedPresentId <= lag) {
            return 0L;
        }
        return lastSubmittedPresentId - lag;
    }

    /** 兼容入口：默认并行深度 2 上限（等待 {@code N - 2}）。 */
    public long selectTargetPresentId(long lastSubmittedPresentId) {
        return selectTargetPresentId(lastSubmittedPresentId, 2);
    }

    /** 记录一次等待结果，驱动超时熔断与切屏恢复。 */
    public void recordWaitResult(WaitOutcome outcome, String errorDetail) {
        if (outcome == null) {
            return;
        }
        switch (outcome) {
            case SUCCESS:
                activeThisSession = true;
                consecutiveTimeouts = 0;
                break;
            case TIMEOUT:
                consecutiveTimeouts++;
                if (consecutiveTimeouts >= MAX_CONSECUTIVE_TIMEOUTS) {
                    circuitBroken = true;
                    circuitBreakReason = "consecutive timeouts (" + consecutiveTimeouts + ")";
                }
                break;
            case OUT_OF_DATE:
                // 窗口缩放/切屏/最小化触发的 Swapchain 失效属于正常事件，不计入超时熔断
                resetForSwapchainChange();
                break;
            case ERROR:
                circuitBroken = true;
                circuitBreakReason = (errorDetail != null && !errorDetail.isEmpty()) ? errorDetail : "vulkan error";
                break;
        }
    }

    public String formatInternals() {
        if (circuitBroken) {
            return String.format(Locale.ROOT, "pw{broken:%s to:%d}", circuitBreakReason, consecutiveTimeouts);
        }
        return String.format(Locale.ROOT, "pw{ceil%d to:%d}", lastDepthCeiling, consecutiveTimeouts);
    }
}
