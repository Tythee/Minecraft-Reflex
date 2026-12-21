package io.tythee.warp;

import io.tythee.FrameDeadlinePolicy;
import io.tythee.VBlankPacer;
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

    private FrameWarpPacing() {
    }

    /**
     * 异步重投影接收器的闭环自适应节拍器（纯 Java 8，可无头单测）：
     * <ol>
     *   <li><b>实测 {@code LockSupport.parkNanos} 过冲自适应自旋门槛</b>：
     *       采用快升慢降非对称 EMA 追踪当前操作系统定时器的真实唤醒过冲，自动收敛出精确的
     *       {@code spinThresholdNs} 与 {@code parkBudgetNs}，取代写死的 2.0ms 自旋常量；</li>
     *   <li><b>闭环单边 VBlank 提前量校准</b>：
     *       以真实 GPU 时间戳耗时（{@code VkQueryPool}）+ 基础录制开销为基线，
     *       结合错拍/迟交反馈单边抬升安全余量，并在持续准点命中后缓慢回调至紧贴扫描边沿，
     *       取代开环写死的 0.80ms 安全余量与 0.30ms 过冲容差。</li>
     * </ol>
     */
    public static final class AdaptivePacer {
        public static final long MIN_SPIN_THRESHOLD_NS = 250_000L;
        public static final long MAX_SPIN_THRESHOLD_NS = 3_000_000L;
        public static final long MIN_PARK_BUDGET_NS = 100_000L;
        private static final long SPIN_BASE_SAFETY_NS = 200_000L;
        private static final double INITIAL_PARK_OVERSHOOT_NS = 900_000.0;
        private static final long MAX_PARK_OVERSHOOT_SAMPLE_NS = 2_500_000L;

        public static final long BASE_CPU_RECORD_NS = 250_000L;
        public static final long MIN_EXTRA_LEAD_NS = 150_000L;
        public static final long INITIAL_EXTRA_LEAD_NS = 350_000L;
        private static final int DECAY_STREAK_REQUIRED = 48;
        private static final long DECAY_STEP_NS = 20_000L;
        private static final long MIN_LATE_BUMP_NS = 150_000L;
        private static final long MAX_LATE_BUMP_NS = 600_000L;

        private double parkOvershootNs = INITIAL_PARK_OVERSHOOT_NS;
        private boolean parkMeasured = false;

        private double smoothedGpuWorkNs = DEFAULT_RX_GPU_WORK_NS;
        private boolean gpuMeasured = false;
        private long extraVBlankLeadNs = INITIAL_EXTRA_LEAD_NS;
        private int onTimeVBlankStreak = 0;

        /** 重置 VBlank 提前量与 GPU 耗时状态（交换链重建或模式切换时调用），保留已测得的 OS 定时器特性。 */
        public void resetSession() {
            smoothedGpuWorkNs = DEFAULT_RX_GPU_WORK_NS;
            gpuMeasured = false;
            extraVBlankLeadNs = INITIAL_EXTRA_LEAD_NS;
            onTimeVBlankStreak = 0;
        }

        /** 完全重置（含 OS 定时器过冲估计，主要用于单元测试）。 */
        public void resetAll() {
            resetSession();
            parkOvershootNs = INITIAL_PARK_OVERSHOOT_NS;
            parkMeasured = false;
        }

        /**
         * 记录一次节拍 {@code LockSupport.parkNanos(budgetNs)} 的实测耗时。
         * 若线程被外部 {@code unpark()} 提前唤醒（{@code elapsedNs < budgetNs - 50us}），
         * 则不计入 OS 定时器过冲统计，避免人为拉低自旋门槛。
         */
        public void recordParkElapsedNs(long elapsedNs, long budgetNs) {
            if (budgetNs <= 0L || elapsedNs < 0L) {
                return;
            }
            if (elapsedNs < budgetNs - 50_000L) {
                return;
            }
            long rawOverNs = Math.max(0L, elapsedNs - budgetNs);
            double clamped = Math.min((double) rawOverNs, (double) MAX_PARK_OVERSHOOT_SAMPLE_NS);
            if (!parkMeasured) {
                parkOvershootNs = clamped;
                parkMeasured = true;
            } else if (clamped > parkOvershootNs) {
                // 快升：OS 定时器抖动突然变大时迅速抬高门槛，防止过冲丢拍
                parkOvershootNs = parkOvershootNs * 0.60 + clamped * 0.40;
            } else {
                // 慢降：定时器稳定后平滑收敛，避免高刷下白烧自旋 CPU
                parkOvershootNs = parkOvershootNs * 0.90 + clamped * 0.10;
            }
        }

        public long getEstimatedParkOvershootNs() {
            return Math.round(parkOvershootNs);
        }

        /** 返回当前应从 park 切换为末段自旋的剩余时间门槛（ns）。 */
        public long getSpinThresholdNs() {
            long raw = SPIN_BASE_SAFETY_NS + Math.round(parkOvershootNs);
            return Math.max(MIN_SPIN_THRESHOLD_NS, Math.min(MAX_SPIN_THRESHOLD_NS, raw));
        }

        /**
         * 计算本轮安全的 {@code parkNanos} 睡眠预算：
         * 若扣除自适应自旋门槛后剩余不足 {@link #MIN_PARK_BUDGET_NS}，返回 {@code 0} 指示直接末段自旋。
         */
        public long computeParkBudgetNs(long remainNs, long maxChunkNs) {
            long spinThreshold = getSpinThresholdNs();
            long budget = remainNs - spinThreshold;
            if (budget < MIN_PARK_BUDGET_NS) {
                return 0L;
            }
            return (maxChunkNs > 0L) ? Math.min(budget, maxChunkNs) : budget;
        }

        /** 记录一次真实硬件 GPU 时间戳（Warp + Blit）耗时（ns）。 */
        public void recordMeasuredGpuWorkNs(long gpuDurationNs) {
            if (gpuDurationNs <= 0L || gpuDurationNs > 20_000_000L) {
                return;
            }
            if (!gpuMeasured) {
                smoothedGpuWorkNs = gpuDurationNs;
                gpuMeasured = true;
            } else if (gpuDurationNs > smoothedGpuWorkNs) {
                smoothedGpuWorkNs = smoothedGpuWorkNs * 0.70 + gpuDurationNs * 0.30;
            } else {
                smoothedGpuWorkNs = smoothedGpuWorkNs * 0.88 + gpuDurationNs * 0.12;
            }
        }

        public long getSmoothedGpuWorkNs() {
            return Math.round(smoothedGpuWorkNs);
        }

        public long getExtraVBlankLeadNs() {
            return extraVBlankLeadNs;
        }

        /**
         * 基于实测 GPU Warp+Blit 耗时与闭环自适应余量计算当前 Just-in-Time VBlank 唤醒提前量。
         */
        public long computeVBlankLeadNs(long vblankPeriodNs) {
            long gpuWork = Math.max(150_000L, Math.round(smoothedGpuWorkNs));
            long raw = gpuWork + BASE_CPU_RECORD_NS + extraVBlankLeadNs;
            if (vblankPeriodNs <= 0L) {
                return raw;
            }
            long minLead = Math.min(400_000L, vblankPeriodNs / 2L);
            long maxLead = Math.max(minLead, Math.round(vblankPeriodNs * 0.70));
            return Math.max(minLead, Math.min(maxLead, raw));
        }

        /**
         * 物理可赶上窗口：仅当距目标 VBlank 仍大于 {@code smoothedGpuWork + 100us} 时才继续提交本拍，
         * 避免既浪费掉还能赶上的拍子，又避免把必迟到的提交塞进 FIFO 队列。
         */
        public long computeMinCommitWindowNs(long rxLeadNs) {
            long physMin = Math.max(180_000L, Math.round(smoothedGpuWorkNs) + 100_000L);
            return Math.min(Math.max(0L, rxLeadNs), physMin);
        }

        /**
         * 闭环 VBlank 反馈：
         * <ul>
         *   <li>若发生跳拍（{@code missedBeat}）或预计/实测 GPU 完成晚于目标 VBlank（{@code lateByNs > 0}），
         *       立刻单边抬高 {@code extraVBlankLeadNs} 并清零准点连击；</li>
         *   <li>若持续准点命中达到 {@link #DECAY_STREAK_REQUIRED} 拍，缓慢回调 {@code extraVBlankLeadNs} 逼近最低延迟。</li>
         * </ul>
         */
        public void recordVBlankOutcome(boolean missedBeat, long lateByNs, long vblankPeriodNs) {
            long maxExtra = (vblankPeriodNs > 0L)
                    ? Math.max(INITIAL_EXTRA_LEAD_NS, Math.round(vblankPeriodNs * 0.45))
                    : 2_500_000L;
            if (missedBeat || lateByNs > 0L) {
                long bump = Math.max(MIN_LATE_BUMP_NS, Math.min(MAX_LATE_BUMP_NS,
                        lateByNs > 0L ? (lateByNs / 2L + 100_000L) : 250_000L));
                extraVBlankLeadNs = Math.min(maxExtra, extraVBlankLeadNs + bump);
                onTimeVBlankStreak = 0;
            } else {
                onTimeVBlankStreak++;
                if (onTimeVBlankStreak >= DECAY_STREAK_REQUIRED) {
                    extraVBlankLeadNs = Math.max(MIN_EXTRA_LEAD_NS, extraVBlankLeadNs - DECAY_STEP_NS);
                    onTimeVBlankStreak = DECAY_STREAK_REQUIRED - 8;
                }
            }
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
        long earliestReachable = VBlankPacer.ceilToLattice(nowNs + Math.max(0L, rxLeadNs), vblankAnchorNs, vblankPeriodNs);
        if (prevTargetVBlankNs <= 0L) {
            return earliestReachable;
        }
        long next = VBlankPacer.snapToLattice(prevTargetVBlankNs + stepNs, vblankAnchorNs, vblankPeriodNs);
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