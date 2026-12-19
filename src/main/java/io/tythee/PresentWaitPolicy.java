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
