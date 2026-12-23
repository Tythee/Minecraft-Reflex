package io.tythee;

/**
 * 统一生产者-消费者帧截止点策略抽象（纯 Java 8，零 Vulkan/MC 依赖，可无头单测）。
 *
 * <p>核心模型：消费者只汇报客观物理消费信号 {@link ConsumerSignal}（{@link ConsumerKind#FREE} /
 * {@link ConsumerKind#VRR} / {@link ConsumerKind#FIXED_RATE}），不夹带任何限速经验常数；
 * 任意一级上游生产者（纯 Reflex 1 世界渲染、解耦异步世界渲染、或异步重投影接收器）根据下游信号与自身特性，
 * 按同一套正交规则自主决定本级调度模式：</p>
 * <ul>
 *   <li>{@link DeadlineMode#ALIGN_CONSUMER}：下游为带新鲜相位的固定频率消费者（{@link ConsumerKind#FIXED_RATE}
 *       且 {@code anchorNs > 0}，如显示器 VBlank 或异步重投影接收器拍点），且本级未设锁帧、显式锁帧 &ge; 消费者频率、
 *       或显式锁帧恰好落在消费者频率的整数分频上，同时并行产能充裕（{@code max(estLead, estGpu) < 0.90 * stepPeriod}）。
 *       此时直接瞄准下游采样前一刻完工，<b>由对齐本身完成同频或整数分频锁帧</b>，不再叠加独立软件锁帧定时器；</li>
 *   <li>{@link DeadlineMode#SELF_CAP}：下游为 {@link ConsumerKind#VRR}（由本级策略自行计算防撞顶安全上限）、
 *       或无相位 {@link ConsumerKind#FIXED_RATE} 且本级不直连硬件 FIFO 背压、或下游为 {@link ConsumerKind#FREE}、
 *       或显式锁帧为非整数分频、或硬件瓶颈无法维持目标对齐步长但仍存在有效速率上限时，
 *       使用本级无漂移相位锁步定时器自限帧；</li>
 *   <li>{@link DeadlineMode#GPU_ONLY}：无固定消费者对齐且无有效速率上限（或重负载下自动退让），
 *       仅将提交完工点对齐到 GPU 队列空闲时刻，保持零排队与满吞吐。</li>
 * </ul>
 */
public final class FrameDeadlinePolicy {

    /** 消费者固定采样时钟默认新鲜度窗口（0.5 秒；慢节拍消费者放宽至 4 个周期，上限 4 秒）。 */
    public static final long DEFAULT_CLOCK_STALE_NS = 500_000_000L;
    public static final long MAX_CLOCK_STALE_NS = 4_000_000_000L;

    public enum DeadlineMode {
        GPU_ONLY,
        SELF_CAP,
        ALIGN_CONSUMER
    }

    /** 下游消费者向上游汇报的三类纯物理消费信号。 */
    public enum ConsumerKind {
        /** 自由消费：按需随时消费，无固定采样频率且无刷新率上限约束（例如关闭 V-Sync、窗口最小化）。 */
        FREE,
        /** 可变刷新率（VRR / G-SYNC / FreeSync）：按需消费，仅暴露物理最大刷新率 {@code maxRefreshHz}，安全余量由上游策略自行决定。 */
        VRR,
        /** 固定刷新/采样频率：暴露周期 {@code periodNs} 与可选相位锚点 {@code anchorNs}（{@code >0} 表示有精确相位，{@code 0} 表示无相位）。 */
        FIXED_RATE
    }

    /**
     * 下游消费者向上游暴露的统一物理消费信号（{@code System.nanoTime()} 域）：
     * <ul>
     *   <li>{@link ConsumerKind#FREE}：无约束；</li>
     *   <li>{@link ConsumerKind#VRR}：{@code maxRefreshHz}（原始物理最大刷新率，如 {@code 240.0}）；</li>
     *   <li>{@link ConsumerKind#FIXED_RATE}：{@code (anchorNs, periodNs, reason)}（{@code anchorNs == 0} 表示无相位）。</li>
     * </ul>
     * <p>既支持作为线程本地可复用缓冲（零分配复用），也支持作为跨线程发布的只读快照（发布后不再修改）。</p>
     */
    public static final class ConsumerSignal {
        public ConsumerKind kind = ConsumerKind.FREE;
        public long anchorNs = 0L;
        public long periodNs = 0L;
        public double maxRefreshHz = 0.0;
        public String reason = "consumer";

        public ConsumerSignal() {
            setFree();
        }

        public static ConsumerSignal free() {
            return new ConsumerSignal();
        }

        public static ConsumerSignal vrr(double maxRefreshHz) {
            ConsumerSignal s = new ConsumerSignal();
            s.setVrr(maxRefreshHz);
            return s;
        }

        public static ConsumerSignal fixedRate(long anchorNs, long periodNs, String reason) {
            ConsumerSignal s = new ConsumerSignal();
            s.setFixedRate(anchorNs, periodNs, reason);
            return s;
        }

        public static ConsumerSignal fixedRateUnphased(double hz, String reason) {
            ConsumerSignal s = new ConsumerSignal();
            s.setFixedRateUnphased(hz, reason);
            return s;
        }

        public void setFree() {
            this.kind = ConsumerKind.FREE;
            this.anchorNs = 0L;
            this.periodNs = 0L;
            this.maxRefreshHz = 0.0;
            this.reason = "consumer";
        }

        public void setVrr(double maxRefreshHz) {
            if (maxRefreshHz > 20.0 && Double.isFinite(maxRefreshHz)) {
                this.kind = ConsumerKind.VRR;
                this.anchorNs = 0L;
                this.periodNs = 0L;
                this.maxRefreshHz = maxRefreshHz;
                this.reason = "vrr";
            } else {
                setFree();
            }
        }

        public void setFixedRate(long anchorNs, long periodNs, String reason) {
            if (periodNs > 0L) {
                this.kind = ConsumerKind.FIXED_RATE;
                this.anchorNs = Math.max(0L, anchorNs);
                this.periodNs = periodNs;
                this.maxRefreshHz = 0.0;
                this.reason = (reason != null && !reason.isEmpty()) ? reason : "consumer";
            } else {
                setFree();
            }
        }

        public void setFixedRateUnphased(double hz, String reason) {
            if (hz > 1.0 && Double.isFinite(hz)) {
                long period = Math.max(1L, Math.round(1_000_000_000.0 / hz));
                setFixedRate(0L, period, reason);
            } else {
                setFree();
            }
        }

        public void copyFrom(ConsumerSignal other) {
            if (other == null) {
                setFree();
                return;
            }
            this.kind = (other.kind != null) ? other.kind : ConsumerKind.FREE;
            this.anchorNs = other.anchorNs;
            this.periodNs = other.periodNs;
            this.maxRefreshHz = other.maxRefreshHz;
            this.reason = other.reasonOrDefault();
        }

        public boolean isFree() {
            return kind == ConsumerKind.FREE;
        }

        public boolean isVrr() {
            return kind == ConsumerKind.VRR && maxRefreshHz > 20.0 && Double.isFinite(maxRefreshHz);
        }

        public boolean isFixedRate() {
            return kind == ConsumerKind.FIXED_RATE && periodNs > 0L;
        }

        public boolean hasFixedPhase() {
            return isFixedRate() && anchorNs > 0L;
        }

        public double getFixedRateHz() {
            return isFixedRate() ? (1_000_000_000.0 / (double) periodNs) : 0.0;
        }

        public boolean isFixedPhaseFreshAt(long nowNs) {
            if (!hasFixedPhase()) {
                return false;
            }
            if (nowNs <= 0L) {
                return true;
            }
            long maxStaleNs = (periodNs > (MAX_CLOCK_STALE_NS / 4L))
                    ? MAX_CLOCK_STALE_NS
                    : Math.max(DEFAULT_CLOCK_STALE_NS, periodNs * 4L);
            return Math.abs(nowNs - anchorNs) < maxStaleNs;
        }

        public String reasonOrDefault() {
            return (reason != null && !reason.isEmpty()) ? reason : "consumer";
        }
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

        public boolean usesConsumerAlignment() {
            return mode == DeadlineMode.ALIGN_CONSUMER
                    && baseLatticePeriodNs > 0L
                    && stepPeriodNs > 0L;
        }
    }

    private FrameDeadlinePolicy() {
    }

    /**
     * 上游生产者侧的默认 VRR 防撞顶低延迟上限策略（NVIDIA Reflex 实测经验公式：{@code 1 / (1 / R + 1 / 3600)}）。
     * 例：60Hz → 59.02，144Hz → 138.46，165Hz → 157.77，240Hz → 225.00，360Hz → 327.27。
     * <p>此公式属于上游生产者的控制余量策略而非显示器物理属性，后续不同生产者（如低抖动接收器）可按需采用独立余量。</p>
     */
    public static double computeVrrSafeFps(double maxRefreshHz) {
        if (maxRefreshHz <= 20.0 || Double.isNaN(maxRefreshHz) || Double.isInfinite(maxRefreshHz)) {
            return 0.0;
        }
        return 1.0 / (1.0 / maxRefreshHz + 1.0 / 3600.0);
    }

    /**
     * 计算生产者相对固定频率消费者的整数步进分频比：
     * <ul>
     *   <li>{@code explicitCapHz <= 0}（未设锁帧）或 {@code explicitCapHz >= consumerHz - 0.5}：
     *       返回 {@code 1}（1:1 同频对齐，用对齐让生产速率等于消费者采样速率）；</li>
     *   <li>{@code consumerHz / explicitCapHz} 接近整数 {@code k >= 2}：
     *       返回 {@code k}（每 {@code k} 拍对齐一次，由对齐代替独立锁帧定时器）；</li>
     *   <li>非整数分频或参数无效：返回 {@code 0}（退出消费者对齐，交由生产者自限帧）。</li>
     * </ul>
     */
    public static int computeConsumerStepDivisor(double explicitCapHz, long consumerPeriodNs) {
        if (consumerPeriodNs <= 0L) {
            return 0;
        }
        if (explicitCapHz <= 0.0) {
            return 1;
        }
        if (!Double.isFinite(explicitCapHz)) {
            return 0;
        }
        double consumerHz = 1_000_000_000.0 / (double) consumerPeriodNs;
        if (explicitCapHz >= consumerHz - 0.5) {
            return 1;
        }
        double ratio = consumerHz / explicitCapHz;
        int k = (int) Math.round(ratio);
        double tol = Math.min(0.20, 0.02 * k);
        if (k >= 2 && k <= 1000 && Math.abs(ratio - k) <= tol) {
            return k;
        }
        return 0;
    }

    /**
     * 将本级显式锁帧上限与下游物理消费信号合并为本级有效限速上限（Hz）：
     * <ul>
     *   <li>下游为 {@link ConsumerKind#VRR}：由本级策略通过 {@link #computeVrrSafeFps(double)} 自行算出安全上限并取 {@code min}；</li>
     *   <li>下游为无相位 {@link ConsumerKind#FIXED_RATE} 且 {@code capUnphasedFixedRate=true}
     *       （例如不直连交换链硬件 FIFO 背压的解耦上游）：按消费者固定频率 {@code 1 / periodNs} 限速防写爆队列；</li>
     *   <li>其余情况（{@link ConsumerKind#FREE}、带相位 {@link ConsumerKind#FIXED_RATE} 或直连 FIFO 硬件背压）：
     *       仅保留本级显式锁帧上限。</li>
     * </ul>
     */
    public static double combineCapHz(
            double ownExplicitCapHz,
            ConsumerSignal consumerSignal,
            boolean capUnphasedFixedRate) {
        double effectiveCapHz = (ownExplicitCapHz > 0.0 && Double.isFinite(ownExplicitCapHz))
                ? ownExplicitCapHz : 0.0;
        if (consumerSignal == null) {
            return effectiveCapHz;
        }
        if (consumerSignal.isVrr()) {
            double vrrSafeHz = computeVrrSafeFps(consumerSignal.maxRefreshHz);
            if (vrrSafeHz > 0.0) {
                effectiveCapHz = (effectiveCapHz > 0.0) ? Math.min(effectiveCapHz, vrrSafeHz) : vrrSafeHz;
            }
        } else if (capUnphasedFixedRate && consumerSignal.isFixedRate() && !consumerSignal.hasFixedPhase()) {
            double fixedHz = consumerSignal.getFixedRateHz();
            if (fixedHz > 0.0) {
                effectiveCapHz = (effectiveCapHz > 0.0) ? Math.min(effectiveCapHz, fixedHz) : fixedHz;
            }
        }
        return effectiveCapHz;
    }

    public static void resolve(
            long nowNs,
            ConsumerSignal consumerSignal,
            double ownExplicitCapHz,
            boolean allowConsumerAlign,
            Long estLeadNs,
            Long estGpuNs,
            DeadlinePlan out) {
        resolve(nowNs, consumerSignal, ownExplicitCapHz, allowConsumerAlign, false, estLeadNs, estGpuNs, out);
    }

    /**
     * 统一解析任意一级生产者的帧截止点计划。
     *
     * @param nowNs                当前 {@code System.nanoTime()}
     * @param consumerSignal       紧邻下游消费者暴露的物理消费信号（{@code null} 等价于 {@link ConsumerKind#FREE}）
     * @param ownExplicitCapHz     本级自身显式锁帧目标（Hz，{@code <= 0} 表示无显式上限）
     * @param allowConsumerAlign   是否允许启用带相位 {@link ConsumerKind#FIXED_RATE} 对齐（不影响 VRR 限速）
     * @param capUnphasedFixedRate 当下游为无相位 {@link ConsumerKind#FIXED_RATE} 时，是否按其频率自限速
     *                             （不直连硬件 FIFO 背压的上游为 {@code true}，直连交换链者为 {@code false}）
     * @param estLeadNs            本级 CPU 提前量估计（ns，{@code null} 表示尚未测得）
     * @param estGpuNs             本级 GPU 执行耗时估计（ns，{@code null} 表示尚未测得）
     * @param out                  输出计划对象（会被就地重置并填充）
     */
    public static void resolve(
            long nowNs,
            ConsumerSignal consumerSignal,
            double ownExplicitCapHz,
            boolean allowConsumerAlign,
            boolean capUnphasedFixedRate,
            Long estLeadNs,
            Long estGpuNs,
            DeadlinePlan out) {
        out.reset();
        double effectiveCapHz = combineCapHz(ownExplicitCapHz, consumerSignal, capUnphasedFixedRate);
        long capIntervalNs = (effectiveCapHz > 0.0)
                ? Math.round(1_000_000_000.0 / effectiveCapHz) : 0L;
        out.effectiveFpsCap = effectiveCapHz;
        out.capIntervalNs = capIntervalNs;

        if (allowConsumerAlign
                && consumerSignal != null
                && consumerSignal.isFixedPhaseFreshAt(nowNs)
                && estLeadNs != null
                && estGpuNs != null) {
            int stepDiv = computeConsumerStepDivisor(effectiveCapHz, consumerSignal.periodNs);
            if (stepDiv >= 1) {
                long stepPeriodNs = consumerSignal.periodNs * stepDiv;
                if (DeadlinePacer.canSustainRefreshRate(estLeadNs, estGpuNs, stepPeriodNs)) {
                    out.mode = DeadlineMode.ALIGN_CONSUMER;
                    out.deadlineAnchorNs = consumerSignal.anchorNs;
                    out.baseLatticePeriodNs = consumerSignal.periodNs;
                    out.stepMultiple = stepDiv;
                    out.stepPeriodNs = stepPeriodNs;
                    out.debugReason = consumerSignal.reasonOrDefault();
                    return;
                }
            }
        }

        if (capIntervalNs > 0L) {
            out.mode = DeadlineMode.SELF_CAP;
            out.debugReason = "fps-cap";
        } else {
            out.mode = DeadlineMode.GPU_ONLY;
            out.debugReason = "sleep";
        }
    }
}