package io.tythee.warp;

import io.tythee.AlignmentMonitor;
import io.tythee.DeadlinePacer;
import io.tythee.FrameDeadlinePolicy;
import io.tythee.SleepOvershootTracker;
import io.tythee.config.ModConfig;

/**
 * Frame Warp 输出帧率节拍、VBlank Just-in-Time 对齐与垂直同步呈现模式解析（纯 Java 8，零 Vulkan 依赖）。
 *
 * <p>供 {@link AsyncWarpReceiver}、{@link FrameWarpController}、{@link FrameWarpState} 及无头单元测试共用。</p>
 */
public final class FrameWarpPacing {
    public static final int MODE_IMMEDIATE = 0;
    public static final int MODE_MAILBOX = 1;
    public static final int MODE_FIFO = 2;
    public static final int MODE_FIFO_RELAXED = 3;

    /** Just-in-Time VBlank 唤醒默认安全余量：用于无状态静态入口与冷启动回退（0.80ms）。 */
    public static final long VBLANK_SAFETY_CUSHION_NS = 800_000L;
    /** 接收器 GPU Warp 耗时冷启动默认估计（0.50ms）。 */
    public static final long DEFAULT_RX_GPU_WORK_NS = 500_000L;
    /** 解耦主线程收键鼠、走完 runTick 非渲染杂务并发布最新相机位姿的 CPU 预留窗口（0.70ms）：宁可提前 0.4ms 也不晚于拍点 0.1ms 掉整拍（+8.33ms）。 */
    public static final long POSE_SAMPLE_CPU_NS = 700_000L;
    /** 解耦主线程切片末段精准自旋上限（3.0ms）：覆盖 Windows 常见 2~2.5ms parkNanos 尾部过冲，避免提前采位姿垫高视角延迟；仅超粗定时器把溢出部分前移。 */
    public static final long MAX_SLICE_SPIN_NS = 3_000_000L;
    /** 既无 Tick 计时器又无消费者节拍时的兜底切片（1 个标准 20Hz Tick = 50ms）。 */
    public static final long FALLBACK_DECOUPLED_SLICE_NS = 50_000_000L;

    /** 空洞时域淡入窗口下限（10ms）：高世界帧率（>=60fps）下 2~3 拍快速收敛。 */
    public static final long HOLE_FADE_MIN_DURATION_NS = 10_000_000L;
    /** 空洞时域淡入窗口上限（40ms）：10fps 等低世界帧率下约 8~10 拍丝滑过渡，显著消除 10Hz 替换闪烁。 */
    public static final long HOLE_FADE_MAX_DURATION_NS = 40_000_000L;
    /** 未知世界帧间隔时的默认淡入窗口（18ms）。 */
    public static final long HOLE_FADE_DEFAULT_DURATION_NS = 18_000_000L;
    /** 相邻呈现间隔超过此阈值（120ms）视为卡顿/切屏，直接跳过旧历史淡入防止拖影。 */
    public static final long HOLE_FADE_MAX_GAP_NS = 120_000_000L;

    private FrameWarpPacing() {
    }

    /**
     * 计算新世界帧覆盖旧脱遮挡空洞时的自适应时域淡入总时长（纯 Java 8，可无头单测）：
     * 取 {@code worldFrameIntervalNs * 0.35} 并钳制到 {@code [10ms, 40ms]}，
     * 使 10fps 世界帧在 240Hz 下以 ~35ms（约 8~9 拍）平滑消融闪烁，60fps 下 10ms（2~3 拍）利落收敛。
     */
    public static long computeHoleFadeDurationNs(long worldFrameIntervalNs, long presentDtNs) {
        if (worldFrameIntervalNs <= 0L) {
            return HOLE_FADE_DEFAULT_DURATION_NS;
        }
        long scaled = Math.round((double) worldFrameIntervalNs * 0.35);
        long clamped = Math.max(HOLE_FADE_MIN_DURATION_NS, Math.min(HOLE_FADE_MAX_DURATION_NS, scaled));
        if (presentDtNs > 0L && presentDtNs < HOLE_FADE_MAX_GAP_NS) {
            // 至少覆盖 ~2 拍呈现，避免单拍硬切
            clamped = Math.max(clamped, Math.min(HOLE_FADE_MAX_DURATION_NS, presentDtNs * 2L));
        }
        return clamped;
    }

    /**
     * 计算本拍空洞淡入衰减步长 {@code fadeStep ∈ [0.06, 1.0]}：
     * 卡顿/间隔非法时返回 {@code 1.0}（本拍立即直出新帧不留残影）。
     */
    public static float computeHoleFadeStep(long presentDtNs, long worldFrameIntervalNs) {
        if (presentDtNs <= 0L || presentDtNs >= HOLE_FADE_MAX_GAP_NS) {
            return 1.0f;
        }
        long durationNs = computeHoleFadeDurationNs(worldFrameIntervalNs, presentDtNs);
        double step = (double) presentDtNs / (double) Math.max(1L, durationNs);
        if (!Double.isFinite(step) || step >= 1.0) {
            return 1.0f;
        }
        return (float) Math.max(0.06, step);
    }

    /**
     * 异步重投影接收器的闭环自适应节拍器（纯 Java 8，可无头单测）：
     * 组合统一的 {@link SleepOvershootTracker}（睡眠过冲 P99.2 自旋门槛）与
     * {@link DeadlinePacer}（{@link DeadlinePacer.Config#asyncWarp()} 离散截止点内核 + 内嵌 {@link AlignmentMonitor}），
     * 消除与世界侧节拍器的双份算法重复。
     */
    public static final class AdaptivePacer {
        public static final long MIN_SPIN_THRESHOLD_NS = SleepOvershootTracker.DEFAULT_MIN_SPIN_THRESHOLD_NS;
        public static final long MIN_PARK_BUDGET_NS = SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS;

        public static final long BASE_CPU_RECORD_NS = DeadlinePacer.RX_BASE_CPU_RECORD_NS;
        public static final long MIN_EXTRA_LEAD_NS = DeadlinePacer.RX_MIN_EXTRA_LEAD_NS;
        public static final long INITIAL_EXTRA_LEAD_NS = DeadlinePacer.RX_INITIAL_EXTRA_LEAD_NS;

        private final SleepOvershootTracker parkTracker = new SleepOvershootTracker();
        private final DeadlinePacer deadlinePacer = DeadlinePacer.forAsyncWarp();

        public DeadlinePacer getDeadlinePacer() {
            return deadlinePacer;
        }

        public AlignmentMonitor getMonitor() {
            return deadlinePacer.getMonitor();
        }

        /** 重置 VBlank 提前量与 GPU 耗时状态（交换链重建或模式切换时调用），保留已测得的 OS 定时器特性。 */
        public void resetSession() {
            deadlinePacer.resetSession();
        }

        /** 仅清零下一拍锁定目标（例如 1:1 空闲或切换 VSync 模式时）。 */
        public void resetTarget() {
            deadlinePacer.resetTarget();
        }

        /** 完全重置（含 OS 定时器过冲估计与观测累计，主要用于单元测试）。 */
        public void resetAll() {
            deadlinePacer.resetAll();
            parkTracker.reset();
        }

        /**
         * 记录一次节拍 {@code LockSupport.parkNanos(budgetNs)} 的实测耗时。
         * 委托统一 {@link SleepOvershootTracker} 自动过滤外部 {@code unpark()} 提前唤醒并执行 P99.2 尾部追踪。
         */
        public void recordParkElapsedNs(long elapsedNs, long budgetNs) {
            parkTracker.recordElapsedNs(elapsedNs, budgetNs);
        }

        public long getEstimatedParkOvershootNs() {
            return parkTracker.getEstimatedOvershootNs();
        }

        /** 返回当前应从 park 切换为末段自旋的剩余时间门槛（ns）。 */
        public long getSpinThresholdNs() {
            return parkTracker.getSpinThresholdNs();
        }

        /**
         * 计算本轮安全的 {@code parkNanos} 睡眠预算：
         * 若扣除自适应自旋门槛后剩余不足 {@link #MIN_PARK_BUDGET_NS}，返回 {@code 0} 指示直接末段自旋。
         */
        public long computeParkBudgetNs(long remainNs, long maxChunkNs) {
            return parkTracker.computeSleepBudgetNs(remainNs, maxChunkNs);
        }

        /** 记录一次真实硬件 GPU 时间戳（Warp + Blit 或 Submit->Fence 周转）耗时（ns）。 */
        public void recordMeasuredGpuWorkNs(long gpuDurationNs) {
            deadlinePacer.recordMeasuredWorkNs(gpuDurationNs);
        }

        public long getSmoothedGpuWorkNs() {
            return deadlinePacer.getSmoothedWorkNs();
        }

        public long getTailGpuWorkNs() {
            return deadlinePacer.getTailWorkNs();
        }

        public long getExtraVBlankLeadNs() {
            return deadlinePacer.getAdaptiveExtraNs();
        }

        /**
         * 基于实测 32 帧尾部 GPU Warp+Blit 耗时（覆盖周期性重光影并发尖峰）与闭环自适应余量计算当前 Just-in-Time VBlank 唤醒提前量。
         */
        public long computeVBlankLeadNs(long vblankPeriodNs) {
            return deadlinePacer.computeLeadNs(vblankPeriodNs);
        }

        /**
         * 物理可赶上窗口：仅当距目标 VBlank 仍大于 {@code smoothedGpuWork + 100us} 时才继续提交本拍，
         * 避免既浪费掉还能赶上的拍子，又避免把必迟到的提交塞进 FIFO 队列。
         */
        public long computeMinCommitWindowNs(long rxLeadNs) {
            return deadlinePacer.computeMinCommitWindowNs(rxLeadNs);
        }

        /** 在硬件 VBlank 网格上选取本拍目标 VBlank（同时完成跳拍判定）。 */
        public long selectVBlankTarget(
                long nowNs,
                long vblankAnchorNs,
                long vblankPeriodNs,
                int stepMultiple,
                long rxLeadNs,
                long minCommitWindowNs,
                boolean expectContinuousBeats) {
            return deadlinePacer.selectJustInTimeTarget(
                    nowNs, vblankAnchorNs, vblankPeriodNs, stepMultiple,
                    rxLeadNs, minCommitWindowNs, expectContinuousBeats);
        }

        public boolean wasLastSelectionSkipped() {
            return deadlinePacer.wasLastSelectionSkipped();
        }

        public void commitVBlankTarget(long targetVBlankNs, long stepPeriodNs) {
            deadlinePacer.commitTarget(targetVBlankNs, stepPeriodNs);
        }

        /** 闭环 VBlank 反馈（同时写入内嵌 {@link AlignmentMonitor} 与单边余量校准）。 */
        public void recordVBlankOutcome(boolean missedBeat, long lateByNs, long vblankPeriodNs) {
            deadlinePacer.recordOutcome(missedBeat, lateByNs, vblankPeriodNs);
        }

        /** 事后硬件围栏证实晚于目标 VBlank 时补记迟到并抬升余量（不重复增加样本数）。 */
        public void recordFenceLateCorrection(long actualLateNs, long vblankPeriodNs) {
            deadlinePacer.recordLateCorrection(actualLateNs, vblankPeriodNs);
        }
    }

    /**
     * 解析异步重投影接收器的有效输出频率（Hz）：
     * <ul>
     *   <li>当用户指定 {@code configuredTargetFps > 0} 时：
     *       <ul>
     *         <li>开启 VRR 自动安全上限时（无论是否开启 V-Sync），统一在重投影输出侧施加
     *             {@code ReflexScheduler.computeVrrSafeFps(displayHz)} 封顶，确保显示器留在 VRR 低延迟区间；</li>
     *         <li>普通垂直同步开启时，受物理刷新率 {@code displayHz} 封顶；</li>
     *         <li>垂直同步关闭且未开 VRR 上限时，精确按 {@code configuredTargetFps} 输出；</li>
     *       </ul>
     *   </li>
     *   <li>当 {@code configuredTargetFps == 0}（1:1 仅降延迟）时：返回显示器有效上限作为安全参考周期。</li>
     * </ul>
     */
    public static double resolveEffectiveOutputHz(
            int configuredTargetFps,
            double displayRefreshHz,
            boolean vsyncMode) {
        return resolveEffectiveOutputHz(configuredTargetFps, displayRefreshHz, vsyncMode, false);
    }

    public static double resolveEffectiveOutputHz(
            int configuredTargetFps,
            double displayRefreshHz,
            boolean vsyncMode,
            boolean vrrAutoCap) {
        double displayHz = (displayRefreshHz > 1.0 && Double.isFinite(displayRefreshHz))
                ? Math.max(20.0, Math.min(1000.0, displayRefreshHz))
                : 60.0;
        double vrrSafe = vrrAutoCap ? FrameDeadlinePolicy.computeVrrSafeFps(displayHz) : 0.0;
        double ceilingHz = (vrrSafe > 1.0) ? Math.min(displayHz, vrrSafe) : displayHz;
        if (configuredTargetFps > 0) {
            double req = Math.max(1.0, Math.min(1000.0, (double) configuredTargetFps));
            if (vsyncMode) {
                return Math.min(req, ceilingHz);
            }
            return (vrrSafe > 1.0) ? Math.min(req, vrrSafe) : req;
        }
        return Math.max(30.0, ceilingHz);
    }

    /**
     * 计算 Just-in-Time VBlank 唤醒提前量：在 VBlank 扫描前预留 {@code smoothedRxGpuNs + 0.80ms}，
     * 使鼠标与相机位姿尽可能贴近扫描瞬间采样，同时避免 FIFO 交换链队列积压超过 1 帧。
     */
    public static long computeRxVBlankLeadNs(long smoothedRxGpuNs, long vblankPeriodNs) {
        if (vblankPeriodNs <= 0L) {
            return DEFAULT_RX_GPU_WORK_NS + VBLANK_SAFETY_CUSHION_NS;
        }
        long gpuWork = (smoothedRxGpuNs > 0L) ? smoothedRxGpuNs : DEFAULT_RX_GPU_WORK_NS;
        long raw = Math.max(300_000L, gpuWork) + VBLANK_SAFETY_CUSHION_NS;
        long minLead = Math.min(900_000L, vblankPeriodNs / 2L);
        long maxLead = Math.max(minLead, Math.round(vblankPeriodNs * 0.70));
        return Math.max(minLead, Math.min(maxLead, raw));
    }

    /**
     * 判断目标输出帧率是否精确落在显示器 VBlank 的整数分频上（例如 240Hz 下的 240/120/80/60 FPS）：
     * <ul>
     *   <li>返回 {@code 1} 表示每 1 个 VBlank 呈现一次（满刷同步）；</li>
     *   <li>返回 {@code k >= 2} 表示每 {@code k} 个 VBlank 呈现一次（零抖动整倍分频）；</li>
     *   <li>返回 {@code 0} 表示非整数分频（如 240Hz 下指定 100 FPS），交由连续相位锁步定时器驱动。</li>
     * </ul>
     */
    public static int computeVBlankStepDivisor(double targetOutputHz, long vblankPeriodNs) {
        if (targetOutputHz <= 0.0) {
            return 0;
        }
        return FrameDeadlinePolicy.computeConsumerStepDivisor(targetOutputHz, vblankPeriodNs);
    }

    /**
     * 按统一的三态物理消费信号传递规则，为异步重投影接收器解析向上游世界渲染暴露的消费信号（纯 Java 8，可无头单测）：
     * <ul>
     *   <li><b>多倍异步补帧（{@code multiFrameAsync=true}）</b>：接收器自身消化显示器的 VRR / V-Sync 约束并运行在独立节拍上，
     *       优先向上游暴露接收器已发布的带相位 {@code FIXED_RATE} 拍点；首帧冷启动尚未产拍时，仅当显示器为带相位固定刷新
     *       才把 VBlank 提前 {@code preWarpLeadNs} 作为临时拍点，VRR 约束由接收器出口吸收、不透传给世界侧；</li>
     *   <li><b>1:1 透传模式（{@code multiFrameAsync=false}）</b>：接收器无独立补帧节拍，直接将显示器物理信号透传给世界侧——
     *       {@code VRR(maxRefreshHz)} 与无相位 {@code FIXED_RATE} 原样透传，带相位 {@code FIXED_RATE}
     *       提前 {@code preWarpLeadNs} 映射为 {@code pre-warp}，{@code FREE} 原样透传。</li>
     * </ul>
     */
    public static void resolveReceiverUpstreamSignal(
            long nowNs,
            boolean multiFrameAsync,
            FrameDeadlinePolicy.ConsumerSignal displaySignal,
            FrameDeadlinePolicy.ConsumerSignal publishedReceiverSignal,
            long preWarpLeadNs,
            FrameDeadlinePolicy.ConsumerSignal out) {
        if (out == null) {
            return;
        }
        if (multiFrameAsync) {
            if (publishedReceiverSignal != null && publishedReceiverSignal.isFixedPhaseFreshAt(nowNs)) {
                out.copyFrom(publishedReceiverSignal);
                return;
            }
            if (displaySignal != null && displaySignal.hasFixedPhase()) {
                long lead = (preWarpLeadNs > 0L)
                        ? Math.min(preWarpLeadNs, Math.round(displaySignal.periodNs * 0.70))
                        : 0L;
                out.setFixedRate(displaySignal.anchorNs - lead, displaySignal.periodNs, "pre-warp");
                return;
            }
            out.setFree();
            return;
        }

        // 1:1 透传模式：按紧邻下游（显示器）的真实物理信号即时映射，热切换 VRR / V-Sync 零滞后
        if (displaySignal == null || displaySignal.isFree()) {
            out.setFree();
            return;
        }
        if (displaySignal.isVrr()) {
            out.copyFrom(displaySignal);
            return;
        }
        if (displaySignal.hasFixedPhase()) {
            if (publishedReceiverSignal != null && publishedReceiverSignal.isFixedPhaseFreshAt(nowNs)) {
                out.copyFrom(publishedReceiverSignal);
                return;
            }
            long lead = (preWarpLeadNs > 0L)
                    ? Math.min(preWarpLeadNs, Math.round(displaySignal.periodNs * 0.70))
                    : 0L;
            out.setFixedRate(displaySignal.anchorNs - lead, displaySignal.periodNs, "pre-warp");
            return;
        }
        // 无相位 FIXED_RATE（例如副屏/Linux FIFO）：原样透传给上游，由不直连交换链的世界侧自行按固定频率限速
        out.copyFrom(displaySignal);
    }

    public static long selectNextVBlankTarget(
            long nowNs,
            long prevTargetVBlankNs,
            long vblankAnchorNs,
            long vblankPeriodNs,
            long rxLeadNs,
            int stepMultiple) {
        long defaultCommitWindow = Math.min(300_000L, Math.max(0L, rxLeadNs));
        return selectNextVBlankTarget(
                nowNs, prevTargetVBlankNs, vblankAnchorNs, vblankPeriodNs,
                rxLeadNs, defaultCommitWindow, stepMultiple);
    }

    /**
     * 在硬件 VBlank 网格上选取本帧应命中的目标 VBlank 时刻 {@code V_target}，
     * 严格步进 {@code stepMultiple} 个刷新周期并自动重锚，防止 FIFO 队列积压与晶振漂移。
     *
     * @param minCommitWindowNs 物理上仍来得及在目标 VBlank 前完成提交与 Warp 的最小剩余窗口（ns）
     */
    public static long selectNextVBlankTarget(
            long nowNs,
            long prevTargetVBlankNs,
            long vblankAnchorNs,
            long vblankPeriodNs,
            long rxLeadNs,
            long minCommitWindowNs,
            int stepMultiple) {
        if (vblankPeriodNs <= 0L) {
            return nowNs + Math.max(0L, rxLeadNs);
        }
        int step = Math.max(1, stepMultiple);
        long stepNs = vblankPeriodNs * step;
        long earliestReachable = DeadlinePacer.ceilToLattice(nowNs + Math.max(0L, rxLeadNs), vblankAnchorNs, vblankPeriodNs);
        if (prevTargetVBlankNs <= 0L) {
            return earliestReachable;
        }
        long next = DeadlinePacer.snapToLattice(prevTargetVBlankNs + stepNs, vblankAnchorNs, vblankPeriodNs);
        long commitWindow = Math.max(0L, Math.min(minCommitWindowNs, Math.max(0L, rxLeadNs)));
        if (next < nowNs + commitWindow || (next - nowNs) > stepNs * 2L) {
            return earliestReachable;
        }
        return next;
    }

    /**
     * 无累积漂移的相位锁步目标推进（用于指定帧数模式）：
     * 正常命中时从上一次目标步进 {@code +intervalNs}；落后或超前超过半帧周期时从当前时刻重锚，避免爆发追帧。
     */
    public static long advancePhaseTarget(long prevTargetNs, long nowNs, long intervalNs) {
        if (intervalNs <= 0L) {
            return 0L;
        }
        if (prevTargetNs <= 0L) {
            return nowNs + intervalNs;
        }
        long lagNs = nowNs - prevTargetNs;
        if (lagNs > (intervalNs >>> 1) || lagNs < -(intervalNs >>> 1)) {
            return nowNs + intervalNs;
        }
        return prevTargetNs + intervalNs;
    }

    /**
     * 纯物理截止点解耦切片计算（无半刷新周期魔法数、无写死 {@code [1ms, 4ms]} 钳制，纯 Java 8 可无头单测）：
     * <ol>
     *   <li><b>下一次游戏 Tick 截止点</b>（{@code toNextTickNs >= 0}）：直接取距下次原版 {@code advanceGameTime} 触发的剩余纳秒；</li>
     *   <li><b>下一次消费者重投影采样截止点</b>（{@code nextWarpStartNs > 0}）：在接收器起跑时刻前预留
     *       {@code POSE_SAMPLE_CPU_NS + mainSleepOvershootNs}（当已知周期 {@code rxPeriodNs > 0} 时不超过半周期），
     *       使主线程在 OS 定时器实测过冲下仍能准点于重投影开工前完成键鼠轮询与位姿发布；
     *       若本拍采样窗口内已发布过最新位姿（{@code lastPosePublishNs >= targetSampleNs}），自动步进至下一拍（{@code +rxPeriodNs}），
     *       避免同拍重复空转。</li>
     * </ol>
     * 返回所有有效物理截止点中的最小值（{@code >= 0}，{@code 0} 表示已有截止点到期应立即让出睡眠）。
     */
    public static long computeDecoupledWaitSliceNs(
            long nowNs,
            long toNextTickNs,
            long nextWarpStartNs,
            long rxPeriodNs,
            long lastPosePublishNs,
            long mainSleepOvershootNs) {
        long sliceNs = Long.MAX_VALUE;
        if (toNextTickNs >= 0L) {
            sliceNs = toNextTickNs;
        }
        if (nextWarpStartNs > 0L) {
            long safeOvershoot = Math.max(0L, mainSleepOvershootNs);
            // 常规 OS 过冲（含基础安全余量 <= MAX_SLICE_SPIN_NS）由主线程切片末段短自旋精准吃平，
            // 目标采样点紧贴 beatStartNs - POSE_SAMPLE_CPU_NS (0.25ms)，把位姿龄压至亚毫秒；
            // 仅当超粗定时器（如 15.6ms）过冲超过末段自旋上限时，才把超出部分提前到目标采样点前（封顶半拍）。
            long maxSpinCoverableOvershoot = Math.max(0L, MAX_SLICE_SPIN_NS - SleepOvershootTracker.DEFAULT_BASE_SAFETY_NS);
            long excessOvershoot = Math.max(0L, safeOvershoot - maxSpinCoverableOvershoot);
            long poseLeadNs = POSE_SAMPLE_CPU_NS + excessOvershoot;
            if (rxPeriodNs > 0L) {
                poseLeadNs = Math.min(poseLeadNs, rxPeriodNs >>> 1);
            }
            long beatStartNs = nextWarpStartNs;
            if (nowNs >= beatStartNs) {
                if (rxPeriodNs > 0L) {
                    long steps = (nowNs - beatStartNs) / rxPeriodNs + 1L;
                    beatStartNs += steps * rxPeriodNs;
                } else {
                    beatStartNs = 0L;
                }
            }
            if (beatStartNs > 0L) {
                long targetSampleNs = beatStartNs - poseLeadNs;
                boolean alreadySampledForBeat = (lastPosePublishNs > 0L
                        && lastPosePublishNs >= targetSampleNs - 50_000L
                        && lastPosePublishNs <= nowNs);
                if (alreadySampledForBeat) {
                    if (rxPeriodNs > 0L) {
                        targetSampleNs += rxPeriodNs;
                        long toSampleNs = Math.max(0L, targetSampleNs - nowNs);
                        if (toSampleNs < sliceNs) {
                            sliceNs = toSampleNs;
                        }
                    }
                } else {
                    long toSampleNs = Math.max(0L, targetSampleNs - nowNs);
                    if (toSampleNs < sliceNs) {
                        sliceNs = toSampleNs;
                    }
                }
            }
        }
        return (sliceNs == Long.MAX_VALUE) ? FALLBACK_DECOUPLED_SLICE_NS : sliceNs;
    }

    /**
     * 判断主线程在 {@code pollEvents()} 之后、进入即将发生的阻塞区（{@code tick()} 或 {@code renderFrame()}）之前，
     * 是否有必要提前消费鼠标并发布一次最新视角位姿（纯 Java 8，可无头单测）：
     * <ul>
     *   <li>若本轮既不跑 {@code tick()} 也不跑 {@code renderFrame()}（{@code expectedBlockNs <= 0}），
     *       几十微秒后便会进入常规 {@code onDecoupledTickOnlyIteration} 发布位姿，返回 {@code false} 避免无意义双发；</li>
     *   <li>若即将进入阻塞区且消费者下一次重投影起跑点落在 {@code [nowNs - POSE_SAMPLE_CPU_NS, nowNs + expectedBlockNs + POSE_SAMPLE_CPU_NS]}
     *       内（或消费者无固定拍点 {@code nextWarpStartNs <= 0}），返回 {@code true} 指示在阻塞前先抢发最新视角。</li>
     * </ul>
     */
    public static boolean shouldPrePublishPoseBeforeBlock(
            long nowNs,
            long expectedBlockNs,
            long nextWarpStartNs,
            long rxPeriodNs) {
        if (expectedBlockNs <= 0L) {
            return false;
        }
        if (nextWarpStartNs <= 0L) {
            return true;
        }
        long beatStartNs = nextWarpStartNs;
        if (nowNs - beatStartNs > POSE_SAMPLE_CPU_NS) {
            if (rxPeriodNs > 0L) {
                long steps = (nowNs - beatStartNs - POSE_SAMPLE_CPU_NS) / rxPeriodNs + 1L;
                beatStartNs += steps * rxPeriodNs;
            } else {
                return false;
            }
        }
        return beatStartNs <= nowNs + expectedBlockNs + POSE_SAMPLE_CPU_NS;
    }

    /**
     * 统一位姿拍点碰撞判断（供 {@code tick()} 结束后、进入 {@code renderFrame()} 前决定是否先让位读一次最新鼠标，纯 Java 8 可单测）：
     * 不设任何“Tick 算多久算慢”的硬阈值，直接与 {@link #shouldPrePublishPoseBeforeBlock} 共用同一把拍点尺子——
     * 仅当同时满足以下条件时返回 {@code true}：
     * <ol>
     *   <li>异步接收器存在独立的重投影起跑拍点（{@code nextWarpStartNs > 0}，排除 1:1 透传模式）；</li>
     *   <li>即将进入的 {@code renderFrame()} 录制耗时（{@code expectedRenderCpuNs}）会覆盖下一拍重投影起跑点；</li>
     *   <li>主线程上一次 {@code pollEvents()} 已早于本拍采样窗口（且距今超过 {@link #POSE_SAMPLE_CPU_NS}），
     *       说明本轮确实欠异步重投影一拍新的鼠标输入。</li>
     * </ol>
     */
    public static boolean shouldYieldRenderForPoseBeat(
            long nowNs,
            long lastInputPollNs,
            long expectedRenderCpuNs,
            long nextWarpStartNs,
            long rxPeriodNs) {
        if (nextWarpStartNs <= 0L || expectedRenderCpuNs <= 0L) {
            return false;
        }
        if (lastInputPollNs > 0L && nowNs - lastInputPollNs <= POSE_SAMPLE_CPU_NS) {
            return false;
        }
        long beatStartNs = nextWarpStartNs;
        if (nowNs - beatStartNs > POSE_SAMPLE_CPU_NS) {
            if (rxPeriodNs > 0L) {
                long steps = (nowNs - beatStartNs - POSE_SAMPLE_CPU_NS) / rxPeriodNs + 1L;
                beatStartNs += steps * rxPeriodNs;
            } else {
                return false;
            }
        }
        if (beatStartNs > nowNs + expectedRenderCpuNs + POSE_SAMPLE_CPU_NS) {
            return false;
        }
        long targetSampleNs = beatStartNs - POSE_SAMPLE_CPU_NS;
        return lastInputPollNs <= 0L || lastInputPollNs < targetSampleNs - 50_000L;
    }

    /**
     * 统一按 Minecraft 原版垂直同步开关解析底层 Vulkan {@code VkPresentModeKHR}：
     * <ul>
     *   <li>Frame Warp 关闭时：严格保持原版行为（V-Sync 开选 FIFO，关选 IMMEDIATE）；</li>
     *   <li>Frame Warp 开启且原版 V-Sync 关闭：选 {@code IMMEDIATE}（允许撕裂以追求最低延迟）；</li>
     *   <li>Frame Warp 开启且原版 V-Sync 开启：固定刷新率且硬件 VBlank 时钟可用时优先选 {@code MAILBOX}
     *       （零撕裂且无 FIFO 阻塞背压，由接收器在每次 VBlank 前一刻扭曲上屏），
     *       VRR 模式或无硬件 VBlank 时钟时选 {@code FIFO}。</li>
     * </ul>
     */
    public static int selectPresentModeCode(
            ModConfig.FrameWarpMode warpMode,
            boolean vanillaVsync,
            boolean vrrAutoCap,
            boolean hasVBlankClock,
            boolean hasImmediate,
            boolean hasMailbox,
            boolean hasFifo,
            boolean hasFifoRelaxed) {
        return selectPresentModeCode(
                warpMode, true, vanillaVsync, vrrAutoCap, hasVBlankClock,
                hasImmediate, hasMailbox, hasFifo, hasFifoRelaxed);
    }

    /**
     * 统一按 Minecraft 原版垂直同步开关解析底层 Vulkan {@code VkPresentModeKHR}：
     * <ul>
     *   <li>Frame Warp 关闭时：严格保持原版行为（V-Sync 开选 FIFO，关选 IMMEDIATE）；</li>
     *   <li>Frame Warp 开启且原版 V-Sync 关闭：选 {@code IMMEDIATE}（允许撕裂以追求最低延迟）；</li>
     *   <li>Frame Warp 开启且原版 V-Sync 开启：
     *       <ul>
     *         <li>异步多倍补帧（{@code multiFrameAsync=true}）且固定刷新率 + 硬件 VBlank 时钟可用时优先选 {@code MAILBOX}
     *             （零撕裂且无 FIFO 阻塞背压，由接收器在每次 VBlank 前一刻扭曲上屏）；</li>
     *         <li>1:1 同帧仅降延迟（{@code multiFrameAsync=false}）、VRR 模式或无硬件 VBlank 时钟时选 {@code FIFO}
     *             （原生兼容 NV Reflex / AMD Anti-Lag 2 与 G-SYNC/FreeSync 硬件同步）。</li>
     *       </ul>
     *   </li>
     * </ul>
     */
    public static int selectPresentModeCode(
            ModConfig.FrameWarpMode warpMode,
            boolean multiFrameAsync,
            boolean vanillaVsync,
            boolean vrrAutoCap,
            boolean hasVBlankClock,
            boolean hasImmediate,
            boolean hasMailbox,
            boolean hasFifo,
            boolean hasFifoRelaxed) {
        if (warpMode == null || warpMode == ModConfig.FrameWarpMode.OFF) {
            if (vanillaVsync) {
                return hasFifo ? MODE_FIFO : (hasMailbox ? MODE_MAILBOX : MODE_IMMEDIATE);
            }
            if (hasImmediate) return MODE_IMMEDIATE;
            if (hasMailbox) return MODE_MAILBOX;
            return MODE_FIFO;
        }
        if (!vanillaVsync) {
            if (hasImmediate) return MODE_IMMEDIATE;
            if (hasMailbox) return MODE_MAILBOX;
            return MODE_FIFO;
        }
        // V-Sync 开启：多倍异步补帧且固定刷新率具备 VBlank 时钟时优先 MAILBOX，避免重光影偶发抢占引发 FIFO 背压掉拍；
        // 1:1 仅降延迟模式、VRR（G-SYNC/FreeSync）或无 VBlank 时钟时选 FIFO，确保原生 Reflex/Anti-Lag 与 VRR 零冲突。
        if (multiFrameAsync && !vrrAutoCap && hasVBlankClock && hasMailbox) {
            return MODE_MAILBOX;
        }
        if (hasFifo) return MODE_FIFO;
        if (hasMailbox) return MODE_MAILBOX;
        if (hasFifoRelaxed) return MODE_FIFO_RELAXED;
        return MODE_IMMEDIATE;
    }

    public static String presentModeTag(int vkPresentMode) {
        switch (vkPresentMode) {
            case MODE_IMMEDIATE: return "imm";
            case MODE_MAILBOX: return "mbx";
            case MODE_FIFO: return "fifo";
            case MODE_FIFO_RELAXED: return "adap";
            default: return "unk";
        }
    }

    public static String presentModeBadge(int vkPresentMode) {
        return presentModeBadge(vkPresentMode, vkPresentMode != MODE_IMMEDIATE && vkPresentMode >= 0);
    }

    public static String presentModeBadge(int vkPresentMode, boolean vsyncActive) {
        if (!vsyncActive) {
            return null;
        }
        switch (vkPresentMode) {
            case MODE_MAILBOX:
            case MODE_FIFO:
            case MODE_FIFO_RELAXED:
                return "VSync";
            default:
                return null;
        }
    }
}