package io.tythee;

import java.util.Arrays;
import java.util.Locale;

/**
 * 统一离散截止点节拍内核（纯 Java 8，零原生/图形依赖，供运行期与无头单测共用）。
 *
 * <p>将原本分散在世界侧（原 {@code VBlankPacer}）与异步重投影接收器（原 {@code FrameWarpPacing.AdaptivePacer}）
 * 的两套离散截止点调度合并为单一可配置内核，并通过内嵌的 {@link AlignmentMonitor} 统一输出误差与错拍观测：</p>
 * <ol>
 *   <li><b>硬件网格选拍与跳拍检测</b>：在 {@code anchor + k * basePeriod} 网格上按 {@code stepMultiple} 步进，
 *       自动吸附防晶振漂移、周期跨量级切换时清窗复位，并在目标拍已不可达需要重锚时统一检测 {@code skip}；</li>
 *   <li><b>单侧上尾部滑窗估计</b>：零分配环形滑窗同时覆盖两类需求——
 *       <ul>
 *         <li>{@link TailMode#POSITIVE_OVERSHOOT}（世界侧）：64 帧单侧正向超时 {@code e+ = max(0, actual - expected)}
 *             P95 滑窗（冷启动踢除单峰毛刺）+ 提交到 GPU 开工间隙 EMA，配合基础安全垫防 20Hz Tick 与轻载抖动；</li>
 *         <li>{@link TailMode#WORK_DURATION}（异步接收器侧）：32 帧实测 GPU Warp+Blit/围栏周转次大值（P97）+
 *             非对称平滑均值，罩住每 100ms 重光影并发尖峰同时过滤孤立毛刺；</li>
 *       </ul>
 *   </li>
 *   <li><b>闭环单边安全余量校准</b>：仅在实测晚于截止点或跳拍时单边抬升 {@code adaptiveExtraNs}（支持抗积分饱和），
 *       持续准点后按时间或连击缓慢回调释放冗余延迟；</li>
 *   <li><b>内嵌 {@link AlignmentMonitor}</b>：统一记录每次 {@code skip}、{@code err = actual - target} 与 {@code late}。</li>
 * </ol>
 */
public final class DeadlinePacer {
    /** 并行容量判定门限：仅当 {@code max(estLead, estGpu) < 0.90 * stepPeriod} 时由离散节拍器接管，避免硬件瓶颈期误降帧率。 */
    public static final double PARALLEL_CAPACITY_RATIO = 0.90;

    // ==================== 世界侧默认参数（兼容原 VBlankPacer 常量） ====================
    public static final int WORLD_JITTER_WINDOW_SIZE = 64;
    public static final long WORLD_BASE_CUSHION_MIN_NS = 500_000L;    // 0.50ms
    public static final long WORLD_BASE_CUSHION_MAX_NS = 1_200_000L;  // 1.20ms
    public static final double WORLD_BASE_CUSHION_RATIO = 0.08;
    public static final double WORLD_MAX_ADAPTIVE_EXTRA_RATIO = 0.35;
    public static final double WORLD_MAX_TOTAL_MARGIN_RATIO = 0.45;
    public static final long WORLD_ADAPTIVE_BUMP_NS = 250_000L;       // 每次实测迟到垫高 0.25ms
    public static final long WORLD_ADAPTIVE_DECAY_STEP_NS = 20_000L;  // 稳定后每秒回探 -0.02ms
    public static final long WORLD_ADAPTIVE_DECAY_WARMUP_NS = 5_000_000_000L;

    // ==================== 异步接收器侧默认参数（兼容原 AdaptivePacer 常量） ====================
    public static final int RX_GPU_TAIL_WINDOW_SIZE = 32;
    public static final long RX_DEFAULT_GPU_WORK_NS = 500_000L;
    public static final long RX_BASE_CPU_RECORD_NS = 250_000L;
    public static final long RX_MIN_EXTRA_LEAD_NS = 150_000L;
    public static final long RX_INITIAL_EXTRA_LEAD_NS = 350_000L;
    public static final double RX_MAX_EXTRA_RATIO = 0.45;
    public static final double RX_MAX_LEAD_RATIO = 0.70;
    public static final long RX_MIN_LEAD_FLOOR_NS = 400_000L;

    private static final double SUBMIT_GAP_ALPHA = 0.10;
    private static final long MAX_SUBMIT_GAP_NS = 2_000_000L;

    public enum TailMode {
        /** 追踪单侧正向超时 {@code max(0, actual - expected)} 的 P95 抖动安全垫（世界渲染侧）。 */
        POSITIVE_OVERSHOOT,
        /** 直接追踪实测工作耗时（GPU 时间戳 / Submit->Fence 周转）的次大值上尾部与均值（异步重投影侧）。 */
        WORK_DURATION
    }

    /** 不可变策略配置，用于把世界侧与异步接收器侧的物理角色差异收敛成声明式参数。 */
    public static final class Config {
        public final String defaultLabel;
        public final TailMode tailMode;
        public final int tailWindowSize;
        public final double tailQuantile;
        public final boolean rankSecondMax;

        // 尾部平滑参数
        public final double tailAttackAlpha;
        public final double tailDecayAlpha;
        public final double slowPeriodDecayAlpha;
        public final long slowPeriodThresholdNs;

        // WORK_DURATION 模式下的默认/上下限工作量与基础 CPU 录制时间
        public final long defaultWorkNs;
        public final long minWorkNs;
        public final long maxWorkSampleNs;
        public final long baseCpuRecordNs;
        public final long minLeadFloorNs;
        public final double maxLeadRatio;

        // POSITIVE_OVERSHOOT 模式下的基础安全垫与总安全垫比例上限
        public final long baseCushionMinNs;
        public final long baseCushionMaxNs;
        public final double baseCushionRatio;
        public final double maxTotalMarginRatio;

        // 闭环单边余量参数
        public final long minExtraNs;
        public final long initialExtraNs;
        public final double maxExtraRatio;
        public final boolean antiWindupAgainstMargin;
        public final long lateBumpMinNs;
        public final long lateBumpMaxNs;
        public final double lateBumpProportional;
        public final long lateBumpBiasNs;
        public final long skipBumpNs;

        // 准点缓降策略（时间驱动 vs 连击驱动）
        public final boolean decayByTime;
        public final long decayWarmupNs;
        public final long decayIntervalNs;
        public final int decayStreakRequired;
        public final int decayStreakAfterDecay;
        public final long decayStepNs;

        // 网格重锚策略（strictCommitWindow=true 为 Just-in-Time，false 为允许 1 步并行重叠）
        public final boolean strictCommitWindow;

        private Config(
                String defaultLabel,
                TailMode tailMode,
                int tailWindowSize,
                double tailQuantile,
                boolean rankSecondMax,
                double tailAttackAlpha,
                double tailDecayAlpha,
                double slowPeriodDecayAlpha,
                long slowPeriodThresholdNs,
                long defaultWorkNs,
                long minWorkNs,
                long maxWorkSampleNs,
                long baseCpuRecordNs,
                long minLeadFloorNs,
                double maxLeadRatio,
                long baseCushionMinNs,
                long baseCushionMaxNs,
                double baseCushionRatio,
                double maxTotalMarginRatio,
                long minExtraNs,
                long initialExtraNs,
                double maxExtraRatio,
                boolean antiWindupAgainstMargin,
                long lateBumpMinNs,
                long lateBumpMaxNs,
                double lateBumpProportional,
                long lateBumpBiasNs,
                long skipBumpNs,
                boolean decayByTime,
                long decayWarmupNs,
                long decayIntervalNs,
                int decayStreakRequired,
                int decayStreakAfterDecay,
                long decayStepNs,
                boolean strictCommitWindow) {
            this.defaultLabel = defaultLabel;
            this.tailMode = tailMode;
            this.tailWindowSize = tailWindowSize;
            this.tailQuantile = tailQuantile;
            this.rankSecondMax = rankSecondMax;
            this.tailAttackAlpha = tailAttackAlpha;
            this.tailDecayAlpha = tailDecayAlpha;
            this.slowPeriodDecayAlpha = slowPeriodDecayAlpha;
            this.slowPeriodThresholdNs = slowPeriodThresholdNs;
            this.defaultWorkNs = defaultWorkNs;
            this.minWorkNs = minWorkNs;
            this.maxWorkSampleNs = maxWorkSampleNs;
            this.baseCpuRecordNs = baseCpuRecordNs;
            this.minLeadFloorNs = minLeadFloorNs;
            this.maxLeadRatio = maxLeadRatio;
            this.baseCushionMinNs = baseCushionMinNs;
            this.baseCushionMaxNs = baseCushionMaxNs;
            this.baseCushionRatio = baseCushionRatio;
            this.maxTotalMarginRatio = maxTotalMarginRatio;
            this.minExtraNs = minExtraNs;
            this.initialExtraNs = initialExtraNs;
            this.maxExtraRatio = maxExtraRatio;
            this.antiWindupAgainstMargin = antiWindupAgainstMargin;
            this.lateBumpMinNs = lateBumpMinNs;
            this.lateBumpMaxNs = lateBumpMaxNs;
            this.lateBumpProportional = lateBumpProportional;
            this.lateBumpBiasNs = lateBumpBiasNs;
            this.skipBumpNs = skipBumpNs;
            this.decayByTime = decayByTime;
            this.decayWarmupNs = decayWarmupNs;
            this.decayIntervalNs = decayIntervalNs;
            this.decayStreakRequired = decayStreakRequired;
            this.decayStreakAfterDecay = decayStreakAfterDecay;
            this.decayStepNs = decayStepNs;
            this.strictCommitWindow = strictCommitWindow;
        }

        /** 世界渲染侧预设（对齐显示器 VBlank 或异步重投影 {@code pre-warp} 截止点）。 */
        public static Config worldFrame() {
            return new Config(
                    "world->vblank",
                    TailMode.POSITIVE_OVERSHOOT,
                    WORLD_JITTER_WINDOW_SIZE,
                    0.95,
                    false,
                    0.50,
                    0.05,
                    0.18,
                    30_000_000L,
                    0L,
                    0L,
                    0L,
                    0L,
                    0L,
                    1.0,
                    WORLD_BASE_CUSHION_MIN_NS,
                    WORLD_BASE_CUSHION_MAX_NS,
                    WORLD_BASE_CUSHION_RATIO,
                    WORLD_MAX_TOTAL_MARGIN_RATIO,
                    0L,
                    0L,
                    WORLD_MAX_ADAPTIVE_EXTRA_RATIO,
                    true,
                    WORLD_ADAPTIVE_BUMP_NS,
                    WORLD_ADAPTIVE_BUMP_NS,
                    0.0,
                    0L,
                    WORLD_ADAPTIVE_BUMP_NS,
                    true,
                    WORLD_ADAPTIVE_DECAY_WARMUP_NS,
                    1_000_000_000L,
                    0,
                    0,
                    WORLD_ADAPTIVE_DECAY_STEP_NS,
                    false);
        }

        /** 异步重投影接收器侧预设（Just-in-Time 对齐显示器 VBlank）。 */
        public static Config asyncWarp() {
            return new Config(
                    "warp->vblank",
                    TailMode.WORK_DURATION,
                    RX_GPU_TAIL_WINDOW_SIZE,
                    0.97,
                    true,
                    0.30,
                    0.12,
                    0.12,
                    Long.MAX_VALUE,
                    RX_DEFAULT_GPU_WORK_NS,
                    150_000L,
                    20_000_000L,
                    RX_BASE_CPU_RECORD_NS,
                    RX_MIN_LEAD_FLOOR_NS,
                    RX_MAX_LEAD_RATIO,
                    0L,
                    0L,
                    0.0,
                    RX_MAX_LEAD_RATIO,
                    RX_MIN_EXTRA_LEAD_NS,
                    RX_INITIAL_EXTRA_LEAD_NS,
                    RX_MAX_EXTRA_RATIO,
                    false,
                    150_000L,
                    600_000L,
                    0.50,
                    100_000L,
                    250_000L,
                    false,
                    0L,
                    0L,
                    24,
                    16,
                    40_000L,
                    true);
        }
    }

    private final Config cfg;
    private final AlignmentMonitor monitor;

    private final long[] tailRing;
    private final long[] sortScratch;
    private int ringCursor = 0;
    private int ringCount = 0;

    // POSITIVE_OVERSHOOT 状态
    private long estSubmitGapNs = 0L;
    private boolean hasSubmitGap = false;
    private long smoothedPosJitterNs = 0L;
    private long lastBaseCushionNs = 0L;
    private long lastSafetyMarginNs = 0L;

    // WORK_DURATION 状态
    private double smoothedWorkNs;
    private long tailWorkNs;
    private boolean workMeasured = false;

    // 闭环余量与节拍状态
    private long adaptiveExtraNs;
    private long lastLateAtNs = 0L;
    private long lastDecayAtNs = 0L;
    private int onTimeStreak = 0;

    private long prevTargetNs = 0L;
    private long lastPeriodNs = 0L;
    private boolean activeLastFrame = false;
    private boolean lastSelectionSkipped = false;

    public DeadlinePacer(Config config) {
        this.cfg = (config != null) ? config : Config.worldFrame();
        this.monitor = AlignmentMonitor.deadline(this.cfg.defaultLabel, 0L, true);
        int cap = Math.max(4, this.cfg.tailWindowSize);
        this.tailRing = new long[cap];
        this.sortScratch = this.cfg.rankSecondMax ? null : new long[cap];
        this.smoothedWorkNs = this.cfg.defaultWorkNs;
        this.tailWorkNs = this.cfg.defaultWorkNs;
        this.adaptiveExtraNs = this.cfg.initialExtraNs;
    }

    public static DeadlinePacer forWorldFrame() {
        return new DeadlinePacer(Config.worldFrame());
    }

    public static DeadlinePacer forAsyncWarp() {
        return new DeadlinePacer(Config.asyncWarp());
    }

    public AlignmentMonitor getMonitor() {
        return monitor;
    }

    public void setLabel(String label) {
        monitor.setLabel(label);
    }

    /** 仅清零下一拍锁定目标（例如暂停、退出对齐模式或重锚）。 */
    public void resetTarget() {
        this.prevTargetNs = 0L;
        this.activeLastFrame = false;
        this.lastSelectionSkipped = false;
    }

    /** 重置本会话节拍与尾部工作估计（交换链重建或模式切换时调用），同时清空观测窗口。 */
    public void resetSession() {
        Arrays.fill(tailRing, 0L);
        ringCursor = 0;
        ringCount = 0;
        smoothedWorkNs = cfg.defaultWorkNs;
        tailWorkNs = cfg.defaultWorkNs;
        workMeasured = false;
        smoothedPosJitterNs = 0L;
        adaptiveExtraNs = cfg.initialExtraNs;
        lastLateAtNs = 0L;
        lastDecayAtNs = 0L;
        onTimeStreak = 0;
        prevTargetNs = 0L;
        lastPeriodNs = 0L;
        lastBaseCushionNs = 0L;
        lastSafetyMarginNs = 0L;
        activeLastFrame = false;
        lastSelectionSkipped = false;
        monitor.resetWindow();
    }

    /** 完全复位所有内部状态与累计观测（测试或完全停用时调用）。 */
    public void resetAll() {
        resetSession();
        estSubmitGapNs = 0L;
        hasSubmitGap = false;
        monitor.resetAll();
    }

    // ==================== 静态物理网格数学（全系统唯一真源） ====================

    /** 当前 CPU/GPU 并行吞吐是否足以跑满目标步进周期（硬件瓶颈期退让，避免误压帧率）。 */
    public static boolean canSustainRefreshRate(long estLeadNs, long estGpuNs, long periodNs) {
        if (periodNs <= 0L) {
            return false;
        }
        long bottleneckNs = Math.max(Math.max(0L, estLeadNs), Math.max(0L, estGpuNs));
        return bottleneckNs < Math.round(periodNs * PARALLEL_CAPACITY_RATIO);
    }

    /** 把任意时刻 {@code t} 吸附到最近的硬件网格点 {@code anchor + k * period}。 */
    public static long snapToLattice(long t, long anchor, long period) {
        long diff = t - anchor;
        long k = Math.round((double) diff / (double) period);
        return anchor + k * period;
    }

    /** 选取不早于 {@code minTime} 的最早硬件网格点 {@code anchor + k * period >= minTime}。 */
    public static long ceilToLattice(long minTime, long anchor, long period) {
        long diff = minTime - anchor;
        long k = (long) Math.ceil((double) diff / (double) period);
        long v = anchor + k * period;
        while (v < minTime) {
            v += period;
        }
        return v;
    }

    // ==================== 只读状态查询 ====================

    public boolean isActiveLastFrame() {
        return activeLastFrame;
    }

    public boolean wasLastSelectionSkipped() {
        return lastSelectionSkipped;
    }

    public long getPrevTargetNs() {
        return prevTargetNs;
    }

    public long getLastPeriodNs() {
        return lastPeriodNs;
    }

    public long getEstSubmitGapNs() {
        return estSubmitGapNs;
    }

    public long getSmoothedPosJitterNs() {
        return smoothedPosJitterNs;
    }

    public long getSmoothedWorkNs() {
        return Math.round(smoothedWorkNs);
    }

    public long getTailWorkNs() {
        return workMeasured ? Math.max(Math.round(smoothedWorkNs), tailWorkNs) : Math.round(smoothedWorkNs);
    }

    public long getAdaptiveExtraNs() {
        return adaptiveExtraNs;
    }

    public long getLastSafetyMarginNs() {
        return lastSafetyMarginNs;
    }

    public long getLastEndErrorNs() {
        return monitor.getLastErrNs();
    }

    public long getLateCount() {
        return monitor.getTotalLateCount();
    }

    public long getSkipCount() {
        return monitor.getTotalSkipCount();
    }

    // ==================== 安全垫与提前量计算 ====================

    /** 计算基础安全垫（仅 {@code POSITIVE_OVERSHOOT} 模式使用，覆盖 OS 唤醒微抖动与锁存边沿）。 */
    public long computeBaseCushionNs(long periodNs) {
        if (cfg.baseCushionMaxNs <= 0L) {
            return 0L;
        }
        if (periodNs <= 0L) {
            return cfg.baseCushionMinNs;
        }
        long scaled = Math.round(periodNs * cfg.baseCushionRatio);
        return Math.max(cfg.baseCushionMinNs, Math.min(cfg.baseCushionMaxNs, scaled));
    }

    /** 当前总安全垫 = {@code clamp(base + smoothedPosJitter + adaptiveExtra, <= maxTotalMarginRatio * period)}。 */
    public long computeSafetyMarginNs(long periodNs) {
        long base = computeBaseCushionNs(periodNs);
        this.lastBaseCushionNs = base;
        long raw = base + smoothedPosJitterNs + adaptiveExtraNs;
        long cap = (periodNs > 0L)
                ? Math.round(periodNs * cfg.maxTotalMarginRatio)
                : Math.max(cfg.baseCushionMaxNs, raw);
        long margin = Math.min(Math.max(base, cap), raw);
        this.lastSafetyMarginNs = margin;
        return margin;
    }

    /**
     * 基于实测 32 帧上尾部工作耗时 + 基础 CPU 录制时间 + 闭环余量计算 Just-in-Time 唤醒提前量
     * （{@code WORK_DURATION} 模式核心入口）。
     */
    public long computeLeadNs(long basePeriodNs) {
        long work = Math.max(cfg.minWorkNs, getTailWorkNs());
        long raw = work + cfg.baseCpuRecordNs + adaptiveExtraNs;
        if (basePeriodNs <= 0L) {
            return raw;
        }
        long minLead = Math.min(cfg.minLeadFloorNs, basePeriodNs / 2L);
        long maxLead = Math.max(minLead, Math.round(basePeriodNs * cfg.maxLeadRatio));
        return Math.max(minLead, Math.min(maxLead, raw));
    }

    /**
     * 物理可赶上提交窗口：仅当距目标截止点仍大于 {@code smoothedWork + 100us} 时才继续提交本拍，
     * 防止既浪费尚可赶上的拍子、又避免把必迟到的提交塞进 FIFO 队列。
     */
    public long computeMinCommitWindowNs(long leadNs) {
        long physMin = Math.max(180_000L, Math.round(smoothedWorkNs) + 100_000L);
        return Math.min(Math.max(0L, leadNs), physMin);
    }

    private long totalWorkPredictionNs(long estLeadNs, long estGpuNs) {
        return Math.max(0L, estLeadNs) + Math.max(0L, estGpuNs) + estSubmitGapNs;
    }

    // ==================== 统一目标网格选拍与等待计算 ====================

    /** 世界侧便捷入口（默认步进倍率 1）。 */
    public long selectTarget(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long anchorNs,
            long basePeriodNs) {
        return selectTarget(nowNs, estLeadNs, estGpuNs, anchorNs, basePeriodNs, 1);
    }

    /**
     * 为本帧选取目标离散截止点 {@code D_target}（适用于世界侧，由外部传入 CPU/GPU 预测值）。
     */
    public long selectTarget(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long anchorNs,
            long basePeriodNs,
            int stepMultiple) {
        if (basePeriodNs <= 0L) {
            this.lastSelectionSkipped = false;
            return 0L;
        }
        int step = Math.max(1, stepMultiple);
        long stepPeriodNs = basePeriodNs * step;
        resetOnPeriodScaleSwitch(stepPeriodNs);
        long margin = computeSafetyMarginNs(stepPeriodNs);
        long totalLeadNs = totalWorkPredictionNs(estLeadNs, estGpuNs) + margin;
        return selectTargetCore(nowNs, anchorNs, basePeriodNs, step, totalLeadNs, -1L, true);
    }

    /**
     * 为异步重投影接收器选取目标 VBlank 截止点（使用本节拍器自维护的 {@code leadNs} 与最小提交窗）。
     *
     * @param expectContinuousBeats 多倍固定目标帧率模式为 {@code true}（检测跳拍）；1:1 按需透传为 {@code false}
     */
    public long selectJustInTimeTarget(
            long nowNs,
            long anchorNs,
            long basePeriodNs,
            int stepMultiple,
            long leadNs,
            long minCommitWindowNs,
            boolean expectContinuousBeats) {
        if (basePeriodNs <= 0L) {
            this.lastSelectionSkipped = false;
            return nowNs + Math.max(0L, leadNs);
        }
        int step = Math.max(1, stepMultiple);
        long stepPeriodNs = basePeriodNs * step;
        resetOnPeriodScaleSwitch(stepPeriodNs);
        return selectTargetCore(nowNs, anchorNs, basePeriodNs, step, Math.max(0L, leadNs),
                Math.max(0L, minCommitWindowNs), expectContinuousBeats);
    }

    private void resetOnPeriodScaleSwitch(long stepPeriodNs) {
        if (this.lastPeriodNs > 0L
                && (stepPeriodNs > this.lastPeriodNs * 2L || this.lastPeriodNs > stepPeriodNs * 2L)) {
            Arrays.fill(tailRing, 0L);
            ringCursor = 0;
            ringCount = 0;
            smoothedPosJitterNs = 0L;
            adaptiveExtraNs = cfg.initialExtraNs;
            prevTargetNs = 0L;
            onTimeStreak = 0;
        }
        this.lastPeriodNs = stepPeriodNs;
    }

    private long selectTargetCore(
            long nowNs,
            long anchorNs,
            long basePeriodNs,
            int step,
            long totalLeadNs,
            long minCommitWindowNs,
            boolean expectContinuousBeats) {
        long stepPeriodNs = basePeriodNs * step;
        long earliestReachable = ceilToLattice(nowNs + totalLeadNs, anchorNs, basePeriodNs);
        long target;
        boolean skipped = false;

        if (prevTargetNs > 0L) {
            long expectedNext = snapToLattice(prevTargetNs + stepPeriodNs, anchorNs, basePeriodNs);
            // 防微抖动导致两帧挤进同一网格点
            if (expectedNext <= prevTargetNs + (basePeriodNs >>> 1)) {
                expectedNext += basePeriodNs;
            }
            boolean needReanchor;
            if (cfg.strictCommitWindow && minCommitWindowNs >= 0L) {
                long commitWindow = Math.min(minCommitWindowNs, totalLeadNs);
                needReanchor = (expectedNext < nowNs + commitWindow) || ((expectedNext - nowNs) > stepPeriodNs * 2L);
            } else {
                needReanchor = (expectedNext - totalLeadNs) < (nowNs - stepPeriodNs);
            }
            target = needReanchor ? earliestReachable : expectedNext;
            if (expectContinuousBeats
                    && target > expectedNext + (basePeriodNs >>> 1)
                    && (nowNs - expectedNext) < stepPeriodNs * 4L) {
                skipped = true;
            }
        } else {
            target = earliestReachable;
        }
        this.lastSelectionSkipped = skipped;
        return target;
    }

    /**
     * 在休眠循环中动态计算距目标截止点安全唤醒时刻的剩余等待时长（供世界侧按最新 GPU 回报即时重算）。
     */
    public long computeRemainingWaitNs(
            long nowNs,
            long targetDeadlineNs,
            long estLeadNs,
            long estGpuNs,
            long stepPeriodNs) {
        if (targetDeadlineNs <= 0L || stepPeriodNs <= 0L) {
            return 0L;
        }
        long margin = computeSafetyMarginNs(stepPeriodNs);
        long wakeTargetNs = targetDeadlineNs - totalWorkPredictionNs(estLeadNs, estGpuNs) - margin;
        return Math.max(0L, wakeTargetNs - nowNs);
    }

    /** 本帧结束休眠/提交目标拍时锁存 {@code prevTargetNs}；若本次选拍发生跳拍，一并记入观测器。 */
    public void commitTarget(long targetDeadlineNs, long stepPeriodNs) {
        commitTarget(targetDeadlineNs, stepPeriodNs, null);
    }

    /** 同 {@link #commitTarget(long, long)}，并可动态更新对齐边标签（如 {@code world->pre-warp}）。 */
    public void commitTarget(long targetDeadlineNs, long stepPeriodNs, String labelOverride) {
        if (labelOverride != null && !labelOverride.isEmpty()) {
            monitor.setLabel(labelOverride);
        }
        if (targetDeadlineNs <= 0L || stepPeriodNs <= 0L) {
            this.activeLastFrame = false;
            this.lastSelectionSkipped = false;
            return;
        }
        if (this.lastSelectionSkipped) {
            monitor.recordSkip();
        }
        this.prevTargetNs = targetDeadlineNs;
        this.lastPeriodNs = stepPeriodNs;
        this.activeLastFrame = true;
        this.lastSelectionSkipped = false;
    }

    // ==================== 工作量采样与闭环误差反馈 ====================

    /** 记录一次实测工作耗时（{@code WORK_DURATION} 模式：GPU 时间戳或 Submit->Fence 周转）。 */
    public void recordMeasuredWorkNs(long durationNs) {
        if (durationNs <= 0L || (cfg.maxWorkSampleNs > 0L && durationNs > cfg.maxWorkSampleNs)) {
            return;
        }
        pushTailSample(durationNs);
        this.tailWorkNs = computeTailValue();
        if (!workMeasured) {
            smoothedWorkNs = durationNs;
            workMeasured = true;
        } else if (durationNs > smoothedWorkNs) {
            smoothedWorkNs = smoothedWorkNs * (1.0 - cfg.tailAttackAlpha) + durationNs * cfg.tailAttackAlpha;
        } else {
            smoothedWorkNs = smoothedWorkNs * (1.0 - cfg.tailDecayAlpha) + durationNs * cfg.tailDecayAlpha;
        }
    }

    /**
     * 世界侧已完成帧综合回写：同时更新提交间隙 EMA、单侧正向超时 P95 安全垫、对齐误差观测与闭环余量。
     */
    public void recordCompletedFrame(
            long pureCpuNs,
            long gpuDurationNs,
            long submitGapNs,
            long targetDeadlineNs,
            long actualEndNs,
            long estLeadBeforeNs,
            long estGpuBeforeNs) {
        long periodNs = this.lastPeriodNs;
        long gapBefore = this.estSubmitGapNs;

        // 0) 无排队提交->GPU开工间隙 EMA
        long effectiveGapNs = gapBefore;
        if (submitGapNs >= 0L) {
            long clampedGap = Math.min(MAX_SUBMIT_GAP_NS, submitGapNs);
            effectiveGapNs = clampedGap;
            if (!hasSubmitGap) {
                estSubmitGapNs = clampedGap;
                hasSubmitGap = true;
            } else {
                estSubmitGapNs += Math.round((clampedGap - estSubmitGapNs) * SUBMIT_GAP_ALPHA);
            }
        }

        // 1) 单侧正向波动：早完成严格记 0，晚完成送入 P95 上尾部滑窗
        long actualWorkNs = Math.max(0L, pureCpuNs) + Math.max(0L, gpuDurationNs) + Math.max(0L, effectiveGapNs);
        long expectedWorkNs = Math.max(0L, estLeadBeforeNs) + Math.max(0L, estGpuBeforeNs) + gapBefore;
        if (actualWorkNs > 0L && expectedWorkNs > 0L) {
            long posOvershoot = Math.max(0L, actualWorkNs - expectedWorkNs);
            long outlierCap = (periodNs > 0L)
                    ? Math.max(5_000_000L, periodNs >>> 1)
                    : 8_000_000L;
            pushTailSample(Math.min(posOvershoot, outlierCap));
            long pTail = computeTailValue();
            double decayAlpha = (periodNs >= cfg.slowPeriodThresholdNs)
                    ? cfg.slowPeriodDecayAlpha
                    : cfg.tailDecayAlpha;
            if (pTail >= smoothedPosJitterNs) {
                smoothedPosJitterNs += Math.round((pTail - smoothedPosJitterNs) * cfg.tailAttackAlpha);
            } else {
                smoothedPosJitterNs += Math.round((pTail - smoothedPosJitterNs) * decayAlpha);
            }
        }

        // 2) 离散截止点误差闭环观测与余量校准
        if (targetDeadlineNs > 0L && actualEndNs > 0L && periodNs > 0L) {
            long endErrNs = actualEndNs - targetDeadlineNs;
            boolean notLoadBound = canSustainRefreshRate(estLeadBeforeNs, estGpuBeforeNs, periodNs);
            recordOutcome(false, endErrNs, actualEndNs, periodNs, notLoadBound);
        }
    }

    /**
     * 统一离散截止点结果闭环（供世界侧与异步重投影接收器共用）：
     *
     * @param skipped         本拍是否发生开工前跳拍（已由 {@link #commitTarget} 记入 monitor，这里仅参与余量闭环）
     * @param errNs           实测或预计完成误差 {@code actualDone - targetDeadline}（负=早到，正=越界迟到）
     * @param nowNs           当前时间戳（时间驱动缓降时使用；连击驱动可传 0）
     * @param periodNs        参考周期（用于余量封顶）
     * @param eligibleForBump 是否允许抬高余量（例如世界侧硬件瓶颈期不抬余量）
     */
    public void recordOutcome(
            boolean skipped,
            long errNs,
            long nowNs,
            long periodNs,
            boolean eligibleForBump) {
        if (errNs != Long.MIN_VALUE) {
            monitor.recordDeadline(errNs, 0L);
        }
        boolean late = (errNs != Long.MIN_VALUE && errNs > 0L);
        if ((skipped || late) && eligibleForBump) {
            applyAdaptiveBump(skipped, late ? errNs : 0L, nowNs, periodNs);
        } else if (!skipped && !late) {
            applyAdaptiveDecay(nowNs);
        }
    }

    /** 异步接收器便捷入口（始终允许闭环调余量，采用连击缓降）。 */
    public void recordOutcome(boolean skipped, long errNs, long periodNs) {
        recordOutcome(skipped, errNs, 0L, periodNs, true);
    }

    /**
     * 事后硬件围栏晚到修正：当提交预测未判迟到、但硬件围栏回读证实越过截止点时，
     * 补记一次 {@code late} 并触发单边余量抬升，不重复计入观测样本数 {@code n}。
     */
    public void recordLateCorrection(long actualLateNs, long periodNs) {
        if (actualLateNs <= 0L) {
            return;
        }
        monitor.recordLateCorrection(actualLateNs);
        applyAdaptiveBump(false, actualLateNs, 0L, periodNs);
    }

    private void applyAdaptiveBump(boolean skipped, long lateByNs, long nowNs, long periodNs) {
        lastLateAtNs = nowNs;
        lastDecayAtNs = nowNs;
        onTimeStreak = 0;

        long rawBump;
        if (lateByNs > 0L) {
            if (cfg.lateBumpProportional > 0.0) {
                rawBump = Math.round(lateByNs * cfg.lateBumpProportional) + cfg.lateBumpBiasNs;
            } else {
                rawBump = cfg.lateBumpMinNs;
            }
            rawBump = Math.max(cfg.lateBumpMinNs, Math.min(cfg.lateBumpMaxNs, rawBump));
        } else if (skipped) {
            rawBump = cfg.skipBumpNs;
        } else {
            return;
        }

        long maxExtra;
        if (periodNs > 0L) {
            long ratioCap = Math.max(cfg.initialExtraNs, Math.round(periodNs * cfg.maxExtraRatio));
            if (cfg.antiWindupAgainstMargin) {
                long base = computeBaseCushionNs(periodNs);
                long maxMargin = Math.max(base, Math.round(periodNs * cfg.maxTotalMarginRatio));
                maxExtra = Math.min(ratioCap, Math.max(0L, maxMargin - base - smoothedPosJitterNs));
            } else {
                maxExtra = ratioCap;
            }
        } else {
            maxExtra = 2_500_000L;
        }
        adaptiveExtraNs = Math.min(maxExtra, adaptiveExtraNs + rawBump);
    }

    private void applyAdaptiveDecay(long nowNs) {
        if (adaptiveExtraNs <= cfg.minExtraNs) {
            return;
        }
        if (cfg.decayByTime) {
            if (nowNs <= 0L) {
                return;
            }
            if (lastLateAtNs == 0L || (nowNs - lastLateAtNs) >= cfg.decayWarmupNs) {
                if (lastDecayAtNs == 0L || (nowNs - lastDecayAtNs) >= cfg.decayIntervalNs) {
                    lastDecayAtNs = nowNs;
                    adaptiveExtraNs = Math.max(cfg.minExtraNs, adaptiveExtraNs - cfg.decayStepNs);
                }
            }
        } else {
            onTimeStreak++;
            if (onTimeStreak >= cfg.decayStreakRequired) {
                adaptiveExtraNs = Math.max(cfg.minExtraNs, adaptiveExtraNs - cfg.decayStepNs);
                onTimeStreak = cfg.decayStreakAfterDecay;
            }
        }
    }

    // ==================== 内部零分配上尾部滑窗 ====================

    private void pushTailSample(long valueNs) {
        tailRing[ringCursor] = valueNs;
        ringCursor = (ringCursor + 1) & (tailRing.length - 1);
        if (ringCount < tailRing.length) {
            ringCount++;
        }
    }

    private long computeTailValue() {
        int n = ringCount;
        if (n <= 0) {
            return 0L;
        }
        if (cfg.rankSecondMax) {
            long max1 = 0L;
            long max2 = 0L;
            for (int i = 0; i < n; i++) {
                long v = tailRing[i];
                if (v >= max1) {
                    max2 = max1;
                    max1 = v;
                } else if (v > max2) {
                    max2 = v;
                }
            }
            return (n >= 4) ? max2 : max1;
        }
        System.arraycopy(tailRing, 0, sortScratch, 0, n);
        Arrays.sort(sortScratch, 0, n);
        int idx;
        if (n == tailRing.length) {
            idx = Math.min(n - 1, Math.max(0, (int) Math.floor((n - 1) * cfg.tailQuantile)));
            // 64 帧 P95 保持原下标 60（踢除最极端 3 帧孤立卡顿）
            if (n == 64 && Math.abs(cfg.tailQuantile - 0.95) < 1e-6) {
                idx = 60;
            }
        } else if (n >= 4) {
            // 冷启动排除单次最大加载尖峰，防止进图首帧卡顿把安全垫锁高数秒
            idx = Math.min(n - 2, (int) Math.floor((n - 1) * cfg.tailQuantile));
        } else {
            idx = n - 1;
        }
        return sortScratch[idx];
    }

    // ==================== 统一诊断格式化 ====================

    /**
     * 格式化世界侧诊断片段（纯只读无副作用）：
     * {@code align[world->pre-warp]{n:10 err:-3.51[-4.80..-1.10]ms skip:0 late:0(tot:3) margin:3.69ms(b:1.20+p:1.99+e:0.50) gap:0.53ms}}
     */
    public String formatInternals() {
        if (!activeLastFrame) {
            return null;
        }
        String extra = (cfg.tailMode == TailMode.POSITIVE_OVERSHOOT)
                ? String.format(Locale.ROOT,
                        "margin:%.2fms(b:%.2f+p:%.2f+e:%.2f) gap:%.2fms",
                        lastSafetyMarginNs / 1_000_000.0,
                        lastBaseCushionNs / 1_000_000.0,
                        smoothedPosJitterNs / 1_000_000.0,
                        adaptiveExtraNs / 1_000_000.0,
                        estSubmitGapNs / 1_000_000.0)
                : String.format(Locale.ROOT,
                        "smWork:%.2fms tailWork:%.2fms ex:%.2fms",
                        smoothedWorkNs / 1_000_000.0,
                        getTailWorkNs() / 1_000_000.0,
                        adaptiveExtraNs / 1_000_000.0);
        return monitor.formatWindow(true, extra);
    }
}