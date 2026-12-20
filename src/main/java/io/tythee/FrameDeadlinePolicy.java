package io.tythee;

import io.tythee.warp.FrameWarpPacing;

/**
 * Reflex 1 世界帧截止点策略抽象（纯 Java 8，零 Vulkan/MC 依赖，可无头单测）。
 *
 * <p>将原先散落在同步 {@code sleep()} 与解耦 {@code pollDecoupledFrameWake()} 中的对齐决策收口为四个正交目标模式：
 * <ul>
 *   <li>{@link DeadlineMode#GPU_ONLY}：仅将提交完工点对齐到 GPU 空闲时刻（无垂直同步/无锁帧，或 GPU 瓶颈自动退让）；</li>
 *   <li>{@link DeadlineMode#FPS_CAP}：以帧首相位锁步定时器执行精确限帧（手动限帧、VRR 安全上限或非整数分频）；</li>
 *   <li>{@link DeadlineMode#VBLANK_SCANOUT}：固定刷新率传统 V-Sync 下，将世界帧 GPU 完工对齐到显示器 VBlank 前安全垫；</li>
 *   <li>{@link DeadlineMode#PRE_WARP}：开启 Frame Warp + 原版 V-Sync（兼容固定刷新率与 VRR）且产能充裕时，
 *       将世界帧 GPU 完工对齐到异步重投影接收器「下一次重投影起跑前一刻」。</li>
 * </ul>
 * </p>
 */
public final class FrameDeadlinePolicy {

    public enum DeadlineMode {
        GPU_ONLY,
        FPS_CAP,
        VBLANK_SCANOUT,
        PRE_WARP
    }

    /**
     * 单帧解析产出的可复用截止点计划（零每帧堆分配）。
     */
    public static final class DeadlinePlan {
        public DeadlineMode mode = DeadlineMode.GPU_ONLY;
        public long deadlineAnchorNs = 0L;
        public long baseLatticePeriodNs = 0L;
        public int stepMultiple = 1;
        public long stepPeriodNs = 0L;
        public long capIntervalNs = 0L;
        public double effectiveFpsCap = 0.0;
        public String debugReason = "sleep";

        public void reset() {
            this.mode = DeadlineMode.GPU_ONLY;
            this.deadlineAnchorNs = 0L;
            this.baseLatticePeriodNs = 0L;
            this.stepMultiple = 1;
            this.stepPeriodNs = 0L;
            this.capIntervalNs = 0L;
            this.effectiveFpsCap = 0.0;
            this.debugReason = "sleep";
        }

        public boolean usesPeriodicDeadline() {
            return (mode == DeadlineMode.VBLANK_SCANOUT || mode == DeadlineMode.PRE_WARP)
                    && baseLatticePeriodNs > 0L && stepPeriodNs > 0L;
        }
    }

    private FrameDeadlinePolicy() {
    }

    /**
     * 解析传统同步路径（非解耦主循环）的世界帧截止点计划。
     */
    public static void resolveSync(
            double effectiveFpsCap,
            boolean fixedVsyncActive,
            boolean vrrAutoCap,
            boolean windowIconified,
            boolean allowVBlankPacing,
            boolean hasVBlankClock,
            long vblankAnchorNs,
            long vblankPeriodNs,
            Long estLeadNs,
            Long estGpuNs,
            DeadlinePlan out) {
        out.reset();
        long capIntervalNs = (effectiveFpsCap > 0.0) ? Math.round(1_000_000_000.0 / effectiveFpsCap) : 0L;
        out.effectiveFpsCap = effectiveFpsCap;
        out.capIntervalNs = capIntervalNs;

        if (allowVBlankPacing
                && !vrrAutoCap
                && !windowIconified
                && fixedVsyncActive
                && hasVBlankClock
                && vblankPeriodNs > 0L
                && estLeadNs != null
                && estGpuNs != null) {
            if ((capIntervalNs == 0L || capIntervalNs <= vblankPeriodNs)
                    && VBlankPacer.canSustainRefreshRate(estLeadNs, estGpuNs, vblankPeriodNs)) {
                out.mode = DeadlineMode.VBLANK_SCANOUT;
                out.deadlineAnchorNs = vblankAnchorNs;
                out.baseLatticePeriodNs = vblankPeriodNs;
                out.stepMultiple = 1;
                out.stepPeriodNs = vblankPeriodNs;
                out.debugReason = "vblank";
                return;
            }
        }

        if (capIntervalNs > 0L) {
            out.mode = DeadlineMode.FPS_CAP;
            out.debugReason = "fps-cap";
        } else {
            out.mode = DeadlineMode.GPU_ONLY;
            out.debugReason = "sleep";
        }
    }

    /**
     * 解析解耦路径（26.4 Vulkan Frame Warp）的世界帧截止点计划：
     * <ul>
     *   <li>若开启原版垂直同步且接收器已发布周期节拍（无论是固定刷新率 VBlank 网格，还是 VRR 相位锁步拍点），
     *       且世界帧目标步进周期在当前 CPU/GPU 并行产能之内，则选用 {@link DeadlineMode#PRE_WARP}，
     *       使世界帧刚好在接收器启动重投影前一刻完工；</li>
     *   <li>重光影等 GPU 瓶颈无法维持该周期时，自动退回 {@link DeadlineMode#FPS_CAP} 或 {@link DeadlineMode#GPU_ONLY}，
     *       绝不腰斩世界帧率。</li>
     * </ul>
     */
    public static void resolveDecoupled(
            long nowNs,
            double effectiveWorldFpsCap,
            boolean vsyncActive,
            boolean vrrAutoCap,
            boolean windowIconified,
            boolean hasVBlankClock,
            long vblankAnchorNs,
            long vblankPeriodNs,
            long rxBeatNs,
            long rxPeriodNs,
            boolean rxBeatIsVBlank,
            long rxWarpLeadNs,
            Long estLeadNs,
            Long estGpuNs,
            DeadlinePlan out) {
        out.reset();
        long capIntervalNs = (effectiveWorldFpsCap > 0.0)
                ? Math.round(1_000_000_000.0 / effectiveWorldFpsCap) : 0L;
        out.effectiveFpsCap = effectiveWorldFpsCap;
        out.capIntervalNs = capIntervalNs;

        boolean canEvaluatePreWarp = vsyncActive
                && !windowIconified
                && estLeadNs != null
                && estGpuNs != null;

        if (canEvaluatePreWarp) {
            // 优先使用接收器实时发布的拍点（兼容固定刷 VBlank 奇偶拍与 VRR 连续相位拍）
            boolean rxBeatFresh = rxBeatNs > 0L
                    && rxPeriodNs > 0L
                    && Math.abs(nowNs - rxBeatNs) < 500_000_000L;

            if (rxBeatFresh) {
                int stepDiv = (effectiveWorldFpsCap > 0.0)
                        ? FrameWarpPacing.computeVBlankStepDivisor(effectiveWorldFpsCap, rxPeriodNs)
                        : 1;
                if (stepDiv >= 1) {
                    long stepPeriodNs = rxPeriodNs * stepDiv;
                    if (VBlankPacer.canSustainRefreshRate(estLeadNs, estGpuNs, stepPeriodNs)) {
                        long preWarpLead = (rxBeatIsVBlank && rxWarpLeadNs > 0L)
                                ? Math.min(rxWarpLeadNs, Math.round(rxPeriodNs * 0.70))
                                : 0L;
                        out.mode = DeadlineMode.PRE_WARP;
                        out.deadlineAnchorNs = rxBeatNs - preWarpLead;
                        out.baseLatticePeriodNs = rxPeriodNs;
                        out.stepMultiple = stepDiv;
                        out.stepPeriodNs = stepPeriodNs;
                        out.debugReason = "pre-warp";
                        return;
                    }
                }
            } else if (!vrrAutoCap && hasVBlankClock && vblankPeriodNs > 0L) {
                // 接收器尚未产出首拍时的固定刷新率冷启动兜底
                int stepDiv = (effectiveWorldFpsCap > 0.0)
                        ? FrameWarpPacing.computeVBlankStepDivisor(effectiveWorldFpsCap, vblankPeriodNs)
                        : 1;
                if (stepDiv >= 1) {
                    long stepPeriodNs = vblankPeriodNs * stepDiv;
                    if (VBlankPacer.canSustainRefreshRate(estLeadNs, estGpuNs, stepPeriodNs)) {
                        long preWarpLead = (rxWarpLeadNs > 0L)
                                ? Math.min(rxWarpLeadNs, Math.round(vblankPeriodNs * 0.70))
                                : 0L;
                        out.mode = DeadlineMode.PRE_WARP;
                        out.deadlineAnchorNs = vblankAnchorNs - preWarpLead;
                        out.baseLatticePeriodNs = vblankPeriodNs;
                        out.stepMultiple = stepDiv;
                        out.stepPeriodNs = stepPeriodNs;
                        out.debugReason = "pre-warp";
                        return;
                    }
                }
            }
        }

        if (capIntervalNs > 0L) {
            out.mode = DeadlineMode.FPS_CAP;
            out.debugReason = "fps-cap";
        } else {
            out.mode = DeadlineMode.GPU_ONLY;
            out.debugReason = "sleep";
        }
    }
}