package io.tythee;

/**
 * 并行 CPU/GPU VBlank 精准对齐调度器兼容门面（纯 Java 8，零原生依赖）。
 *
 * <p>核心实现已收口至统一离散截止点节拍内核 {@link DeadlinePacer}（{@link DeadlinePacer.Config#worldFrame()}）
 * 与统一对齐观测探针 {@link AlignmentMonitor}，本类仅保留既有静态数学与方法签名委托，避免双份逻辑漂移。</p>
 */
public final class VBlankPacer {
    public static final int JITTER_WINDOW_SIZE = DeadlinePacer.WORLD_JITTER_WINDOW_SIZE;
    public static final long BASE_CUSHION_MIN_NS = DeadlinePacer.WORLD_BASE_CUSHION_MIN_NS;
    public static final long BASE_CUSHION_MAX_NS = DeadlinePacer.WORLD_BASE_CUSHION_MAX_NS;
    public static final double BASE_CUSHION_RATIO = DeadlinePacer.WORLD_BASE_CUSHION_RATIO;
    public static final double MAX_ADAPTIVE_EXTRA_RATIO = DeadlinePacer.WORLD_MAX_ADAPTIVE_EXTRA_RATIO;
    public static final double MAX_TOTAL_MARGIN_RATIO = DeadlinePacer.WORLD_MAX_TOTAL_MARGIN_RATIO;
    public static final double PARALLEL_CAPACITY_RATIO = DeadlinePacer.PARALLEL_CAPACITY_RATIO;
    public static final long ADAPTIVE_BUMP_NS = DeadlinePacer.WORLD_ADAPTIVE_BUMP_NS;
    public static final long ADAPTIVE_DECAY_STEP_NS = DeadlinePacer.WORLD_ADAPTIVE_DECAY_STEP_NS;
    public static final long ADAPTIVE_DECAY_WARMUP_NS = DeadlinePacer.WORLD_ADAPTIVE_DECAY_WARMUP_NS;

    private final DeadlinePacer delegate = DeadlinePacer.forWorldFrame();

    public DeadlinePacer unwrap() {
        return delegate;
    }

    public AlignmentMonitor getMonitor() {
        return delegate.getMonitor();
    }

    public void resetTarget() {
        delegate.resetTarget();
    }

    public void resetAll() {
        delegate.resetAll();
    }

    public boolean isActiveLastFrame() {
        return delegate.isActiveLastFrame();
    }

    public long getLastPeriodNs() {
        return delegate.getLastPeriodNs();
    }

    public long getEstSubmitGapNs() {
        return delegate.getEstSubmitGapNs();
    }

    public long getSmoothedPosJitterNs() {
        return delegate.getSmoothedPosJitterNs();
    }

    public long getAdaptiveExtraNs() {
        return delegate.getAdaptiveExtraNs();
    }

    public long getLastSafetyMarginNs() {
        return delegate.getLastSafetyMarginNs();
    }

    public long getLastEndErrorNs() {
        return delegate.getLastEndErrorNs();
    }

    public int getLateCount() {
        return (int) delegate.getLateCount();
    }

    public static boolean canSustainRefreshRate(long estLeadNs, long estGpuNs, long periodNs) {
        return DeadlinePacer.canSustainRefreshRate(estLeadNs, estGpuNs, periodNs);
    }

    public static long computeBaseCushionNs(long periodNs) {
        if (periodNs <= 0L) {
            return BASE_CUSHION_MIN_NS;
        }
        long scaled = Math.round(periodNs * BASE_CUSHION_RATIO);
        return Math.max(BASE_CUSHION_MIN_NS, Math.min(BASE_CUSHION_MAX_NS, scaled));
    }

    public long computeSafetyMarginNs(long periodNs) {
        return delegate.computeSafetyMarginNs(periodNs);
    }

    public static long snapToLattice(long t, long anchor, long period) {
        return DeadlinePacer.snapToLattice(t, anchor, period);
    }

    public static long ceilToLattice(long minTime, long anchor, long period) {
        return DeadlinePacer.ceilToLattice(minTime, anchor, period);
    }

    public long selectTargetVBlank(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long vblankAnchorNs,
            long periodNs) {
        return delegate.selectTarget(nowNs, estLeadNs, estGpuNs, vblankAnchorNs, periodNs, 1);
    }

    public long selectTargetVBlank(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long vblankAnchorNs,
            long baseLatticePeriodNs,
            int stepMultiple) {
        return delegate.selectTarget(nowNs, estLeadNs, estGpuNs, vblankAnchorNs, baseLatticePeriodNs, stepMultiple);
    }

    public long computeRemainingWaitNs(
            long nowNs,
            long targetVBlankNs,
            long estLeadNs,
            long estGpuNs,
            long periodNs) {
        return delegate.computeRemainingWaitNs(nowNs, targetVBlankNs, estLeadNs, estGpuNs, periodNs);
    }

    public void commitFrameWake(long targetVBlankNs, long periodNs) {
        delegate.commitTarget(targetVBlankNs, periodNs);
    }

    public void recordCompletedFrame(
            long pureCpuNs,
            long gpuDurationNs,
            long submitGapNs,
            long targetVBlankNs,
            long gpuEndNs,
            long estLeadBeforeNs,
            long estGpuBeforeNs) {
        delegate.recordCompletedFrame(
                pureCpuNs, gpuDurationNs, submitGapNs,
                targetVBlankNs, gpuEndNs, estLeadBeforeNs, estGpuBeforeNs);
    }

    public String formatInternals() {
        return delegate.formatInternals();
    }
}